package com.whyfi.app.hunt

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.whyfi.app.diagnostics.DiagnosticTrace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.hypot

/** What is being hunted and how it is heard. */
data class HuntTarget(
    val id: String,
    val label: String,
    val source: HuntSource,
    /** Shown above the Hunt view to verify the target: full MAC, vendor,
     * model, security, … one fact per entry. */
    val details: List<String> = emptyList(),
)

data class HuntState(
    val target: HuntTarget? = null,
    val error: String? = null,
    val lastRaw: Int? = null,
    val smoothed: Float? = null,
    val peak: Float? = null,
    /** Smoothed signal over the last minute, for the sparkline. */
    val history: List<Pair<Long, Float>> = emptyList(),
    val trendDb: Float? = null,
    val lost: Boolean = true,
    val perSecond: Float = 0f,
    val headingDeg: Float? = null,
    /** Signal per compass sector (NaN = none yet), see HuntMath.direction. */
    val bins: FloatArray = FloatArray(HuntMath.BINS) { Float.NaN },
    val direction: HuntDirection = HuntMath.direction(FloatArray(HuntMath.BINS) { Float.NaN }),
    val channel: Int? = null,
    val chainA: Int? = null,
    val chainB: Int? = null,
    val soundOn: Boolean = false,
    val readings: Int = 0,
    /** Stopped by the screen's Start/Stop: nothing listens, the values shown are frozen. */
    val paused: Boolean = true,
    /** The source's own status, e.g. "ch 6 · 120 frames, 118 with signal". */
    val info: String? = null,
    /** Port with the directional antenna (Hunt's aim), OFF = none. */
    val aim: AimAntenna = AimAntenna.OFF,
    /** Directional minus omni in dB (HuntMath.aimDb), null = not measured now. */
    val aimDb: Float? = null,
    /** The meter shows the omni antenna alone (aim with both antennas heard). */
    val meterOmni: Boolean = false,
    /** The aim value that means "level" (HuntMath.aimCentre). */
    val aimCentre: Float = 0f,
    /** Heading from gyro and accelerometer only (no compass): up is still
     * the way the operator faces, but 0° is wherever the hunt began. */
    val headingRelative: Boolean = false,
    /** Steps of the walk going on now (0 = standing). */
    val walkSteps: Int = 0,
    /** The last walk check's result (HuntMath.walkVerdict), shown a while. */
    val walkNote: String? = null,
    /** Antennas delivering signal (USB adapter), null = not known yet. */
    val antennas: Int? = null,
    /** Where the signal rises according to the last walks (HuntMath.walkGradient). */
    val walkBearing: Float? = null,
) {
    /** Aim really works: a port is chosen, the source has two antennas and
     * both deliver (user, 2026-12-21: no aim with one antenna, and the BT
     * hunt kept the USB aim and showed no ring). */
    val aiming: Boolean get() = aim != AimAntenna.OFF && target?.source?.supportsAim == true && antennas != 1
}

/** One hunt: listens to its source, smooths the signal, follows the compass
 * and plays the Geiger sound — only while [setRunning] (the screen's
 * Start/Stop) is on; stopped, the last picture stays frozen (user,
 * 2026-12-20: "if not started, do not update the map/hunt view").
 * Outlives the Hunt screen itself, so switching to the map keeps sound and
 * readings going; [stop] ends it. */
class HuntSession(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(HuntState())
    val state: StateFlow<HuntState> = _state.asStateFlow()

    /** Map or Hunt view, shared by the screen that hosts both. */
    var showing by mutableStateOf(false)

    /** The walk on the map: where it starts, its turn and step length. */
    val walkMap = WalkMapState()
    /** Drawn on whichever map shows (Mission or USB). */
    val walkOverlay by lazy { WalkOverlay(walkMap, { record?.steps.orEmpty() }, { !_state.value.paused }) }
    private var lastSaveAt = 0L

    /** Keeps the hunt on the phone (HuntStore) with the walk's alignment,
     * so it can be lined up on the map later (Hunts archive). */
    private fun save() {
        val r = record ?: return
        val copy = r.snapshot(ringShot().takeIf { _state.value.target != null })
        val walk = walkMap.alignment().takeIf { it.anchorLat != null }
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) { runCatching { HuntStore.save(app, copy, walk) } }
    }

    private var source: AutoCloseable? = null
    private var ticker: Job? = null
    private var running = false
    private val raw = ArrayDeque<HuntReading>()
    /** Aim: (time, dBm) per antenna, the last few seconds. */
    private val dirRaw = ArrayDeque<Pair<Long, Int>>()
    private val omniRaw = ArrayDeque<Pair<Long, Int>>()
    /** Aim: directional minus omni of single frames both antennas heard. */
    private val pairRaw = ArrayDeque<Pair<Long, Float>>()
    private var lastAimLog = 0L
    private var lastSampleAt = 0L
    /** The current (or last ended) hunt, for its PDF report. */
    var record: HuntRecord? = null
        private set
    // Walk check: steps from linear acceleration; a walk ends 1.5 s after
    // its last step, is judged, and starts a fresh ring (a new spot).
    private val steps = StepDetector()
    private var walkSteps = 0
    private var lastStepAt = 0L
    private var walkStartAt = 0L
    private var walkStartDbm: Float? = null
    private var walkStartArrow: Float? = null
    private val walkHeadings = mutableListOf<Float>()
    private var walkNoteAt = 0L
    /** Finished walks of this hunt, for the walk arrow. */
    private val walks = ArrayDeque<HuntWalk>()
    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val (x, y, z) = Triple(event.values[0], event.values[1], event.values[2])
            val now = huntNowMs()
            if (!steps.feed(now, kotlin.math.sqrt(x * x + y * y + z * z))) return
            val s = _state.value
            if (now - lastStepAt > 2_000) {
                walkSteps = 0
                walkStartAt = now
                walkStartDbm = s.smoothed
                walkStartArrow = s.direction.bearingDeg
                walkHeadings.clear()
            }
            walkSteps++
            lastStepAt = now
            s.headingDeg?.let(walkHeadings::add)
            record?.step(HuntStep(now, s.headingDeg, s.smoothed))
            _state.value = s.copy(walkSteps = walkSteps)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
    private val prefs = context.getSharedPreferences("hunt", Context.MODE_PRIVATE)
    private val binAt = LongArray(HuntMath.BINS)
    /** Each sector's running mean (HuntMath.binMean) and reading count;
     * the ring shows a sector once it has MIN_BIN_READINGS. */
    private val binMean = FloatArray(HuntMath.BINS) { Float.NaN }
    private val binCount = IntArray(HuntMath.BINS)
    // Aiming, the sound follows the aim (pointing at it = fast); otherwise the signal.
    private val sound = GeigerSound {
        _state.value.takeIf { !it.lost }?.let { s ->
            s.aimDb?.takeIf { s.aiming }?.let { HuntMath.aimLevel(it - s.aimCentre) } ?: s.smoothed?.let(HuntMath::level)
        }
    }
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotation = FloatArray(9)
    private val headingListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            _state.value = _state.value.copy(headingDeg = facingDeg(event.values))
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /** The way the operator faces: the phone's back (-Z) when it is held
     * upright against the chest, its top (Y) when it lies flat. */
    private fun facingDeg(values: FloatArray): Float {
        SensorManager.getRotationMatrixFromVector(rotation, values)
        val backE = -rotation[2]; val backN = -rotation[5]
        val topE = rotation[1]; val topN = rotation[4]
        val (e, n) = if (hypot(backE, backN) > hypot(topE, topN)) backE to backN else topE to topN
        return HuntMath.normalize(Math.toDegrees(atan2(e.toDouble(), n.toDouble())).toFloat())
    }

    /** 🧭 on the map: one compass reading turns the gyro's zero to north,
     * so the walk lies on the map the right way round. The USB adapter
     * next to the phone can throw the compass off; "I'm here" is the
     * better fix then. */
    fun alignWalkToCompass(done: (String) -> Unit) {
        val s = _state.value
        if (!s.headingRelative) { walkMap.turnDeg = 0f; done("The hunt already uses the compass."); return }
        val gyro = s.headingDeg ?: run { done("Start the hunt first: the gyro has no heading yet."); return }
        val compass = sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: run { done("This phone has no compass."); return }
        sensors.registerListener(object : SensorEventListener {
            var seen = 0
            override fun onSensorChanged(event: SensorEvent) {
                if (++seen < 5) return  // let the filter settle
                sensors.unregisterListener(this)
                val north = facingDeg(event.values)
                val now = _state.value.headingDeg ?: gyro
                val turn = ((north - now + 540f) % 360f) - 180f
                walkMap.turnDeg = turn
                done("Turned by the compass: %.0f°. Keep away from the USB adapter for this.".format(turn))
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }, compass, SensorManager.SENSOR_DELAY_UI)
    }

    val active: Boolean get() = _state.value.target != null

    init {
        val saved = prefs.getString(AIM_PREF, null)
        _state.value = _state.value.copy(aim = AimAntenna.entries.firstOrNull { it.name == saved } ?: AimAntenna.OFF)
    }

    /** Which port has the directional antenna; kept across hunts and app starts. */
    fun setAim(aim: AimAntenna) {
        if (aim == _state.value.aim) return
        prefs.edit().putString(AIM_PREF, aim.name).apply()
        DiagnosticTrace.log(context, "hunt aim: directional antenna ${aim.label}")
        _state.value = _state.value.copy(aim = aim)
        record?.event("Aim set to ${aim.label}")
        record?.aimLabel = aim.label
        if (source != null) _state.value.target?.source?.setAim(_state.value.aiming)
        clearAim()
        resetDirection()  // the ring held the other kind of value
    }

    /** The source found how many antennas deliver: aim follows. */
    private fun onAntennas(count: Int) {
        val before = _state.value.aiming
        _state.value = _state.value.copy(antennas = count)
        if (record?.antennas != count) record?.event("Antennas delivering signal: $count")
        record?.antennas = count
        if (_state.value.aiming != before) {
            if (source != null) _state.value.target?.source?.setAim(_state.value.aiming)
            clearAim()
            resetDirection()
        }
    }

    private fun clearAim() {
        dirRaw.clear()
        omniRaw.clear()
        pairRaw.clear()
        _state.value = _state.value.copy(aimDb = null, meterOmni = false)
    }

    /** Hunts [target] from now on; the same target again keeps the hunt.
     * Listens only while [setRunning] is on. */
    fun start(target: HuntTarget) {
        if (_state.value.target?.id == target.id) return
        // stop() hides the view; the phone's Hunt switch shows it first and
        // starts after, so the first tap only flickered (user, 2026-12-21).
        val wasShowing = showing
        stop()
        showing = wasShowing
        _state.value = HuntState(target = target, soundOn = _state.value.soundOn, aim = _state.value.aim)
        DiagnosticTrace.log(context, "hunt target: ${target.label} via ${target.source.name}")
        // A new walk: the pin and turn belonged to the last one; the step length was measured.
        val stepM = walkMap.stepM
        walkMap.clear()
        walkMap.stepM = stepM
        record = HuntRecord(target.label, target.id, target.source.name, target.details).also {
            it.aimLabel = _state.value.aim.label
            com.whyfi.app.scan.LocationSnapshot.lastKnownCandidates(context).maxByOrNull { l -> l.time }?.let { l ->
                it.startLat = l.latitude; it.startLng = l.longitude
            }
            it.event("Target chosen: ${target.label} via ${target.source.name}")
        }
        if (running) listen()
    }

    /** The screen's Start/Stop: on listens, off freezes the picture. */
    fun setRunning(on: Boolean) {
        if (running == on) return
        running = on
        if (on && active) listen() else pause()
    }

    private fun listen() {
        if (source != null) return
        val target = _state.value.target ?: return
        DiagnosticTrace.log(context, "hunt listening: ${target.label}")
        record?.event("Listening started")
        _state.value = _state.value.copy(paused = false, error = null)
        source = target.source.start(scope, object : HuntSink {
            override fun reading(reading: HuntReading) { onReading(reading) }
            override fun error(message: String) {
                _state.value = _state.value.copy(error = message)
                DiagnosticTrace.log(context, "hunt error: $message")
                record?.event("Error: $message")
            }
            override fun info(message: String) { _state.value = _state.value.copy(info = message) }
            override fun log(message: String) { DiagnosticTrace.log(context, message) }
            override fun antennas(count: Int, note: String) { scope.launch { onAntennas(count) } }
        })
        walks.clear()
        _state.value = _state.value.copy(walkBearing = null)
        target.source.setAim(_state.value.aiming)
        // Gyro + accelerometer first: the compass is thrown off by the
        // adapter, its antennas and the cable held right next to the phone
        // (field test 2026-12-21), and the ring only needs angles relative
        // to each other. The compass is the fallback.
        val game = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val heading = game ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        heading?.let { sensors.registerListener(headingListener, it, SensorManager.SENSOR_DELAY_UI) }
        if (game != null || _state.value.headingRelative) resetDirection()  // a new zero
        _state.value = _state.value.copy(headingRelative = game != null)
        record?.headingRelative = game != null
        sensors.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
            sensors.registerListener(stepListener, it, SensorManager.SENSOR_DELAY_GAME)
        }
        ticker = scope.launch { while (isActive) { refresh(); delay(250) } }
        if (_state.value.soundOn) sound.start(scope)
    }

    private fun pause() {
        if (source != null) {
            DiagnosticTrace.log(context, "hunt paused: ${_state.value.readings} readings")
            record?.event("Paused after ${_state.value.readings} readings")
            save()
        }
        source?.close()
        source = null
        ticker?.cancel()
        ticker = null
        sound.stop()
        runCatching { sensors.unregisterListener(headingListener) }
        runCatching { sensors.unregisterListener(stepListener) }
        walkSteps = 0
        _state.value = _state.value.copy(paused = true)
    }

    /** Ends the hunt entirely (another device, leaving the tab, End hunt). */
    fun stop() {
        if (_state.value.target != null) keepRing("Hunt ended")
        if (source == null && record != null && _state.value.target != null) save()
        pause()
        raw.clear()
        clearAim()
        clearBins()
        _state.value = HuntState(soundOn = _state.value.soundOn, aim = _state.value.aim)
        showing = false
    }

    fun setSound(on: Boolean) {
        _state.value = _state.value.copy(soundOn = on)
        if (on && source != null) sound.start(scope) else sound.stop()
    }

    /** Start over at a new spot: peak, history and direction ring. */
    fun reset() {
        keepRing("Reset")
        raw.clear()
        clearAim()
        clearBins()
        walks.clear()
        val empty = FloatArray(HuntMath.BINS) { Float.NaN }
        _state.value = _state.value.copy(peak = _state.value.smoothed, history = emptyList(), trendDb = null,
            bins = empty, direction = HuntMath.direction(empty), walkBearing = null)
    }

    fun resetPeak() { _state.value = _state.value.copy(peak = _state.value.smoothed) }

    /** Forget the direction ring, e.g. after walking to a new spot. */
    fun resetDirection() {
        keepRing(null)
        clearBins()
        val empty = FloatArray(HuntMath.BINS) { Float.NaN }
        _state.value = _state.value.copy(bins = empty, direction = HuntMath.direction(empty))
    }

    /** A walk that ended (no step for 1.5 s): long enough, it is judged
     * against the signal before it and the ring starts over, since the
     * old one was taken at another spot. */
    private fun endWalk(now: Long) {
        val s = _state.value
        if (s.walkNote != null && now - walkNoteAt > 30_000) _state.value = s.copy(walkNote = null)
        if (walkSteps == 0 || now - lastStepAt < 1_500) return
        val start = walkStartDbm
        val end = _state.value.smoothed
        if (walkSteps >= HuntMath.WALK_MIN_STEPS && start != null && end != null) {
            val walkDeg = HuntMath.meanDeg(walkHeadings)
            val note = HuntMath.walkVerdict(walkSteps, end - start, walkDeg, walkStartArrow)
            if (walkDeg != null) walks.addLast(HuntWalk(now, walkDeg, end - start, walkSteps))
            while (walks.isNotEmpty() && walks.first().atMs < now - WALK_MEMORY_MS) walks.removeFirst()
            DiagnosticTrace.log(context, "hunt walk: $note (%.0f → %.0f dBm)".format(start, end))
            record?.walk(HuntWalkRecord(walkStartAt, now, walkSteps, walkDeg, start, end, note))
            resetDirection()
            walkNoteAt = now
            _state.value = _state.value.copy(walkNote = note, walkBearing = HuntMath.walkGradient(walks)?.first)
        }
        walkSteps = 0
        _state.value = _state.value.copy(walkSteps = 0)
    }

    /** The ring as it stands, for the report. */
    fun ringShot(): HuntRingShot {
        val s = _state.value
        return HuntRingShot(huntNowMs(), s.bins.toList(), s.direction.bearingDeg, s.direction.secondDeg, s.direction.coverageDeg, s.aiming)
    }

    /** Hunt report: a copy of the record with the ring as it stands now. */
    fun reportRecord(): HuntRecord? = record?.snapshot(ringShot().takeIf { _state.value.target != null })

    private fun keepRing(why: String?) {
        val r = record ?: return
        r.ring(ringShot())
        why?.let { r.event(it) }
    }

    private fun clearBins() {
        binAt.fill(0)
        binMean.fill(Float.NaN)
        binCount.fill(0)
    }

    private fun onReading(reading: HuntReading) = scope.launch {
        val s = _state.value
        if (s.target == null || s.paused) return@launch
        raw.addLast(reading)
        while (raw.size > 400) raw.removeFirst()
        record?.let { it.readings++ }
        // Aim: each antenna's own readings (on 2.4 GHz they come in turns).
        val aiming = s.aiming
        if (aiming) {
            val (dir, omni) = if (s.aim == AimAntenna.A) reading.chainA to reading.chainB else reading.chainB to reading.chainA
            dir?.let { dirRaw.addLast(reading.atMs to it) }
            omni?.let { omniRaw.addLast(reading.atMs to it) }
            if (dir != null && omni != null) pairRaw.addLast(reading.atMs to (dir - omni).toFloat())
            for (q in listOf(dirRaw, omniRaw, pairRaw)) while (q.isNotEmpty() && q.first().first < reading.atMs - AIM_WINDOW_MS) q.removeFirst()
        }
        // Both antennas in one frame (5 GHz) compare frame by frame; taking
        // turns (2.4 GHz) compares each antenna's recent median.
        val aimDb = when {
            !aiming -> null
            pairRaw.isNotEmpty() -> HuntMath.aimDbPaired(pairRaw.map { it.second })
            else -> HuntMath.aimDb(dirRaw.map { it.second }, omniRaw.map { it.second }, last = 9)
        }
        // The meter: the omni antenna alone while aiming (the directional one
        // swings with where it points), else every reading.
        val meterOmni = aiming && omniRaw.isNotEmpty()
        val recent = if (meterOmni) omniRaw.takeLast(5).map { it.second }
                     else raw.takeLast(5).filter { it.atMs >= reading.atMs - 2_000 }.map { it.rssi }
        val smoothed = if (meterOmni && reading.chainFor(s.aim, omni = true) == null) s.smoothed
                       else HuntMath.smooth(s.smoothed, recent)
        val bins = s.bins
        val heading = s.headingDeg
        val binValue = if (aiming) aimDb else reading.rssi.toFloat()
        val newBins = if (heading == null || binValue == null) bins else bins.copyOf().also { b ->
            val i = HuntMath.bin(heading)
            binMean[i] = HuntMath.binMean(binMean[i], binCount[i], binValue)
            binCount[i]++
            binAt[i] = reading.atMs
            // Aim (many frames a second) waits for a few per sector; one
            // antenna or Bluetooth (about one a second) shows each at once
            // and lends it to empty neighbours, so a slow turn still draws
            // a ring (user, 2026-12-21: BT hunt showed no marks at all).
            if (binCount[i] >= (if (aiming) MIN_BIN_READINGS else 1)) b[i] = binMean[i]
            if (!aiming && s.perSecond < SPARSE_PER_SECOND) for (j in listOf(i - 1, i + 1)) {
                val k = (j + HuntMath.BINS) % HuntMath.BINS
                if (binCount[k] == 0) { b[k] = binMean[i]; binAt[k] = reading.atMs }
            }
        }
        _state.value = s.copy(
            lastRaw = reading.rssi,
            smoothed = smoothed,
            peak = maxOf(s.peak ?: Float.NEGATIVE_INFINITY, smoothed ?: Float.NEGATIVE_INFINITY).takeIf { it.isFinite() },
            history = (s.history + (reading.atMs to (smoothed ?: reading.rssi.toFloat())))
                .dropWhile { it.first < reading.atMs - 60_000 },
            bins = newBins,
            channel = reading.channel ?: s.channel,
            chainA = reading.chainA ?: s.chainA,
            chainB = reading.chainB ?: s.chainB,
            readings = s.readings + 1,
            aimDb = aimDb ?: s.aimDb,
            meterOmni = meterOmni,
        )
    }

    private fun refresh() {
        val now = huntNowMs()
        endWalk(now)
        val s = _state.value
        val bins = s.bins.copyOf()
        val maxAge = if (s.aiming) HuntMath.AIM_BIN_MAX_AGE_MS else HuntMath.BIN_MAX_AGE_MS
        for (i in bins.indices) if (!bins[i].isNaN() && now - binAt[i] > maxAge) {
            bins[i] = Float.NaN; binMean[i] = Float.NaN; binCount[i] = 0
        }
        val aimStale = dirRaw.lastOrNull()?.let { now - it.first > HuntMath.LOST_AFTER_MS } ?: true
        val aiming = s.aiming
        val direction = if (aiming) HuntMath.aimDirection(bins) else HuntMath.direction(bins)
        val aimCentre = if (aiming) HuntMath.aimCentre(bins) else 0f
        // Every 10 s a line for the scan log: what aim saw and concluded.
        if (aiming && now - lastAimLog >= 10_000 && raw.isNotEmpty()) {
            lastAimLog = now
            val filled = bins.filter { !it.isNaN() }
            DiagnosticTrace.log(context, "hunt aim: now %s dB (%s), ring %d° filled, %s, centre %.1f, peak %s, arrow %s, heading %s%s".format(
                s.aimDb?.let { "%+.1f".format(it) } ?: "-",
                if (pairRaw.isNotEmpty()) "per frame, ${pairRaw.size} pairs" else "in turns, ${dirRaw.size}/${omniRaw.size}",
                direction.coverageDeg,
                if (filled.isEmpty()) "no sectors" else "sectors %+.1f..%+.1f".format(filled.min(), filled.max()),
                aimCentre,
                direction.peakDeg?.let { "%.0f°".format(it) } ?: "-",
                direction.bearingDeg?.let { "%.0f°".format(it) } ?: "none",
                s.headingDeg?.let { "%.0f°".format(it) } ?: "-",
                if (s.headingRelative) " (gyro)" else " (compass)"))
        }
        if (now - lastSaveAt >= 60_000) { lastSaveAt = now; save() }
        if (now - lastSampleAt >= 1_000) {
            lastSampleAt = now
            record?.sample(HuntSample(now, s.smoothed, s.headingDeg, s.aimDb.takeIf { !aimStale && aiming },
                s.perSecond, raw.lastOrNull()?.let { now - it.atMs <= HuntMath.LOST_AFTER_MS } ?: false))
        }
        _state.value = s.copy(
            aimDb = s.aimDb.takeIf { !aimStale },
            lost = raw.lastOrNull()?.let { now - it.atMs > HuntMath.LOST_AFTER_MS } ?: true,
            perSecond = raw.count { it.atMs > now - 2_000 } / 2f,
            trendDb = HuntMath.trendDb(s.history, now),
            bins = bins,
            direction = direction,
            aimCentre = aimCentre,
        )
    }

    private companion object {
        const val AIM_PREF = "aim_antenna"
        /** Aim compares readings of the last this many ms per antenna. */
        const val AIM_WINDOW_MS = 1_500L
        /** A direction sector counts once this many readings averaged in it. */
        const val MIN_BIN_READINGS = 3
        /** Fewer readings a second than this: sectors lend to empty neighbours. */
        const val SPARSE_PER_SECOND = 4f
        /** Walks older than this no longer count for the walk arrow. */
        const val WALK_MEMORY_MS = 180_000L
    }
}

private fun HuntReading.chainFor(aim: AimAntenna, omni: Boolean): Int? = when {
    aim == AimAntenna.OFF -> null
    (aim == AimAntenna.A) != omni -> chainA
    else -> chainB
}
