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
data class HuntTarget(val id: String, val label: String, val source: HuntSource)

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
)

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

    private var source: AutoCloseable? = null
    private var ticker: Job? = null
    private var running = false
    private val raw = ArrayDeque<HuntReading>()
    /** Aim: (time, dBm) per antenna, the last few seconds. */
    private val dirRaw = ArrayDeque<Pair<Long, Int>>()
    private val omniRaw = ArrayDeque<Pair<Long, Int>>()
    private val prefs = context.getSharedPreferences("hunt", Context.MODE_PRIVATE)
    private val binAt = LongArray(HuntMath.BINS)
    // Aiming, the sound follows the aim (pointing at it = fast); otherwise the signal.
    private val sound = GeigerSound {
        _state.value.takeIf { !it.lost }?.let { s ->
            s.aimDb?.takeIf { s.aim != AimAntenna.OFF }?.let(HuntMath::aimLevel) ?: s.smoothed?.let(HuntMath::level)
        }
    }
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotation = FloatArray(9)
    private val headingListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            SensorManager.getRotationMatrixFromVector(rotation, event.values)
            // The way the operator faces: the phone's back (-Z) when it is held
            // upright against the chest, its top (Y) when it lies flat.
            val backE = -rotation[2]; val backN = -rotation[5]
            val topE = rotation[1]; val topN = rotation[4]
            val (e, n) = if (hypot(backE, backN) > hypot(topE, topN)) backE to backN else topE to topN
            val deg = HuntMath.normalize(Math.toDegrees(atan2(e.toDouble(), n.toDouble())).toFloat())
            _state.value = _state.value.copy(headingDeg = deg)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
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
        if (source != null) _state.value.target?.source?.setAim(aim != AimAntenna.OFF)
        clearAim()
        resetDirection()  // the ring held the other kind of value
    }

    private fun clearAim() {
        dirRaw.clear()
        omniRaw.clear()
        _state.value = _state.value.copy(aimDb = null, meterOmni = false)
    }

    /** Hunts [target] from now on; the same target again keeps the hunt.
     * Listens only while [setRunning] is on. */
    fun start(target: HuntTarget) {
        if (_state.value.target?.id == target.id) return
        stop()
        _state.value = HuntState(target = target, soundOn = _state.value.soundOn, aim = _state.value.aim)
        DiagnosticTrace.log(context, "hunt target: ${target.label} via ${target.source.name}")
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
        _state.value = _state.value.copy(paused = false, error = null)
        source = target.source.start(scope, object : HuntSink {
            override fun reading(reading: HuntReading) { onReading(reading) }
            override fun error(message: String) {
                _state.value = _state.value.copy(error = message)
                DiagnosticTrace.log(context, "hunt error: $message")
            }
            override fun info(message: String) { _state.value = _state.value.copy(info = message) }
            override fun log(message: String) { DiagnosticTrace.log(context, message) }
        })
        target.source.setAim(_state.value.aim != AimAntenna.OFF)
        sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensors.registerListener(headingListener, it, SensorManager.SENSOR_DELAY_UI)
        }
        ticker = scope.launch { while (isActive) { refresh(); delay(250) } }
        if (_state.value.soundOn) sound.start(scope)
    }

    private fun pause() {
        if (source != null) DiagnosticTrace.log(context, "hunt paused: ${_state.value.readings} readings")
        source?.close()
        source = null
        ticker?.cancel()
        ticker = null
        sound.stop()
        runCatching { sensors.unregisterListener(headingListener) }
        _state.value = _state.value.copy(paused = true)
    }

    /** Ends the hunt entirely (another device, leaving the tab, End hunt). */
    fun stop() {
        pause()
        raw.clear()
        dirRaw.clear()
        omniRaw.clear()
        binAt.fill(0)
        _state.value = HuntState(soundOn = _state.value.soundOn, aim = _state.value.aim)
        showing = false
    }

    fun setSound(on: Boolean) {
        _state.value = _state.value.copy(soundOn = on)
        if (on && source != null) sound.start(scope) else sound.stop()
    }

    /** Start over at a new spot: peak, history and direction ring. */
    fun reset() {
        raw.clear()
        clearAim()
        binAt.fill(0)
        val empty = FloatArray(HuntMath.BINS) { Float.NaN }
        _state.value = _state.value.copy(peak = _state.value.smoothed, history = emptyList(), trendDb = null,
            bins = empty, direction = HuntMath.direction(empty))
    }

    fun resetPeak() { _state.value = _state.value.copy(peak = _state.value.smoothed) }

    /** Forget the direction ring, e.g. after walking to a new spot. */
    fun resetDirection() {
        binAt.fill(0)
        val empty = FloatArray(HuntMath.BINS) { Float.NaN }
        _state.value = _state.value.copy(bins = empty, direction = HuntMath.direction(empty))
    }

    private fun onReading(reading: HuntReading) = scope.launch {
        val s = _state.value
        if (s.target == null || s.paused) return@launch
        raw.addLast(reading)
        while (raw.size > 400) raw.removeFirst()
        // Aim: each antenna's own readings (on 2.4 GHz they come in turns).
        val aiming = s.aim != AimAntenna.OFF
        if (aiming) {
            val (dir, omni) = if (s.aim == AimAntenna.A) reading.chainA to reading.chainB else reading.chainB to reading.chainA
            dir?.let { dirRaw.addLast(reading.atMs to it) }
            omni?.let { omniRaw.addLast(reading.atMs to it) }
            for (q in listOf(dirRaw, omniRaw)) while (q.isNotEmpty() && q.first().first < reading.atMs - AIM_WINDOW_MS) q.removeFirst()
        }
        val aimDb = if (aiming) HuntMath.aimDb(dirRaw.map { it.second }, omniRaw.map { it.second }) else null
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
            b[i] = if (b[i].isNaN()) binValue else b[i] + 0.4f * (binValue - b[i])
            binAt[i] = reading.atMs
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
        val s = _state.value
        val now = huntNowMs()
        val bins = s.bins.copyOf()
        for (i in bins.indices) if (!bins[i].isNaN() && now - binAt[i] > HuntMath.BIN_MAX_AGE_MS) bins[i] = Float.NaN
        val aimStale = dirRaw.lastOrNull()?.let { now - it.first > HuntMath.LOST_AFTER_MS } ?: true
        _state.value = s.copy(
            aimDb = s.aimDb.takeIf { !aimStale },
            lost = raw.lastOrNull()?.let { now - it.atMs > HuntMath.LOST_AFTER_MS } ?: true,
            perSecond = raw.count { it.atMs > now - 2_000 } / 2f,
            trendDb = HuntMath.trendDb(s.history, now),
            bins = bins,
            direction = if (s.aim != AimAntenna.OFF) HuntMath.aimDirection(bins) else HuntMath.direction(bins),
        )
    }

    private companion object {
        const val AIM_PREF = "aim_antenna"
        /** Aim compares readings of the last this many ms per antenna. */
        const val AIM_WINDOW_MS = 1_500L
    }
}

private fun HuntReading.chainFor(aim: AimAntenna, omni: Boolean): Int? = when {
    aim == AimAntenna.OFF -> null
    (aim == AimAntenna.A) != omni -> chainA
    else -> chainB
}
