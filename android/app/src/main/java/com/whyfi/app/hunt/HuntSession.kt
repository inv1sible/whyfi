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
    private val binAt = LongArray(HuntMath.BINS)
    private val sound = GeigerSound { _state.value.takeIf { !it.lost }?.smoothed?.let(HuntMath::level) }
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

    /** Hunts [target] from now on; the same target again keeps the hunt.
     * Listens only while [setRunning] is on. */
    fun start(target: HuntTarget) {
        if (_state.value.target?.id == target.id) return
        stop()
        _state.value = HuntState(target = target, soundOn = _state.value.soundOn)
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
        binAt.fill(0)
        _state.value = HuntState(soundOn = _state.value.soundOn)
        showing = false
    }

    fun setSound(on: Boolean) {
        _state.value = _state.value.copy(soundOn = on)
        if (on && source != null) sound.start(scope) else sound.stop()
    }

    /** Start over at a new spot: peak, history and direction ring. */
    fun reset() {
        raw.clear()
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
        val smoothed = HuntMath.smooth(s.smoothed, raw.takeLast(5).filter { it.atMs >= reading.atMs - 2_000 }.map { it.rssi })
        val bins = s.bins
        val heading = s.headingDeg
        val newBins = if (heading == null) bins else bins.copyOf().also { b ->
            val i = HuntMath.bin(heading)
            b[i] = if (b[i].isNaN()) reading.rssi.toFloat() else b[i] + 0.4f * (reading.rssi - b[i])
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
        )
    }

    private fun refresh() {
        val s = _state.value
        val now = huntNowMs()
        val bins = s.bins.copyOf()
        for (i in bins.indices) if (!bins[i].isNaN() && now - binAt[i] > HuntMath.BIN_MAX_AGE_MS) bins[i] = Float.NaN
        _state.value = s.copy(
            lost = raw.lastOrNull()?.let { now - it.atMs > HuntMath.LOST_AFTER_MS } ?: true,
            perSecond = raw.count { it.atMs > now - 2_000 } / 2f,
            trendDb = HuntMath.trendDb(s.history, now),
            bins = bins,
            direction = HuntMath.direction(bins),
        )
    }
}
