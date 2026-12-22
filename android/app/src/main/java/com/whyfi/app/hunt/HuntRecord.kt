package com.whyfi.app.hunt

/** One second of a hunt: what the meter showed and which way the phone faced. */
data class HuntSample(
    val atMs: Long,
    val dbm: Float?,
    val headingDeg: Float?,
    val aimDb: Float?,
    val perSecond: Float,
    val heard: Boolean,
)

/** One detected step, for the walked-path sketch. */
data class HuntStep(val atMs: Long, val headingDeg: Float?, val dbm: Float?)

/** A judged walk (HuntSession.endWalk). */
data class HuntWalkRecord(
    val startMs: Long,
    val atMs: Long,
    val steps: Int,
    val headingDeg: Float?,
    val startDbm: Float,
    val endDbm: Float,
    val note: String,
)

/** The direction ring at one moment, kept when it is cleared after a walk or reset. */
data class HuntRingShot(
    val atMs: Long,
    val bins: List<Float>,
    val bearingDeg: Float?,
    val secondDeg: Float?,
    val coverageDeg: Int,
    val aiming: Boolean,
)

data class HuntEvent(val atMs: Long, val text: String)

/**
 * Everything a hunt report needs, collected while the hunt listens (user,
 * 2026-12-21: "a written PDF report on a tracking"). Times are
 * elapsedRealtime like the readings; [wallAt] turns them into clock time.
 * Kept until the next hunt starts, so End hunt still leaves a report.
 * Bounded: about two hours of samples.
 */
class HuntRecord(
    val label: String,
    val id: String,
    val sourceName: String,
    val details: List<String>,
    val startedMs: Long = huntNowMs(),
    val startedWallMs: Long = System.currentTimeMillis(),
) {
    /** The phone's last known fix when the hunt began: where the map opens. */
    var startLat: Double? = null
    var startLng: Double? = null
    val samples = ArrayList<HuntSample>()
    val steps = ArrayList<HuntStep>()
    val walks = ArrayList<HuntWalkRecord>()
    val rings = ArrayList<HuntRingShot>()
    val events = ArrayList<HuntEvent>()
    var readings = 0
    var antennas: Int? = null
    var aimLabel: String = AimAntenna.OFF.label
    var headingRelative = false

    fun wallAt(atMs: Long): Long = startedWallMs + (atMs - startedMs)

    fun sample(s: HuntSample) { if (samples.size < MAX_SAMPLES) samples += s }
    fun step(s: HuntStep) { if (steps.size < MAX_STEPS) steps += s }
    fun walk(w: HuntWalkRecord) { if (walks.size < MAX_EVENTS) walks += w }
    fun event(text: String, atMs: Long = huntNowMs()) { if (events.size < MAX_EVENTS) events += HuntEvent(atMs, text) }
    fun ring(r: HuntRingShot) {
        if (r.coverageDeg < MIN_RING_COVERAGE) return
        rings += r
        if (rings.size > MAX_RINGS) rings.removeAt(0)
    }

    /** A copy safe to read off the main thread while the hunt goes on. */
    fun snapshot(current: HuntRingShot?): HuntRecord = HuntRecord(label, id, sourceName, details, startedMs, startedWallMs).also {
        it.samples += samples
        it.steps += steps
        it.walks += walks
        it.rings += rings
        current?.let(it::ring)
        it.events += events
        it.readings = readings
        it.antennas = antennas
        it.aimLabel = aimLabel
        it.headingRelative = headingRelative
        it.startLat = startLat
        it.startLng = startLng
    }

    private companion object {
        const val MAX_SAMPLES = 7_200
        const val MAX_STEPS = 10_000
        const val MAX_EVENTS = 1_000
        const val MAX_RINGS = 60
        /** Rings with less of the circle filled say nothing about direction. */
        const val MIN_RING_COVERAGE = 60
    }
}
