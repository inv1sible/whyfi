package com.whyfi.app.hunt

import kotlin.math.abs
import kotlin.math.roundToInt

/** One signal reading of the hunted device. [chainA]/[chainB] are the USB
 * adapter's two antenna paths (null without), kept for directional antennas. */
data class HuntReading(
    val atMs: Long,
    val rssi: Int,
    val chainA: Int? = null,
    val chainB: Int? = null,
    val channel: Int? = null,
)

/** Where the device probably is, from signal against compass heading. */
data class HuntDirection(
    /** Degrees from north the operator should face; null = no clear answer. */
    val bearingDeg: Float?,
    /** Heading with the weakest signal (body shadow), if pronounced. */
    val nullDeg: Float?,
    /** Heading with the strongest signal. */
    val peakDeg: Float?,
    /** How much of the circle has readings, in degrees. */
    val coverageDeg: Int,
    val hint: String,
    /** Aim: a second, weaker lobe at least 60° away, often the real device
     * when the first is a reflection off a wall; null = none. */
    val secondDeg: Float? = null,
)

/** One finished walk of the walk check: which way, how far, what changed. */
data class HuntWalk(val atMs: Long, val headingDeg: Float, val deltaDb: Float, val steps: Int)

/** Which USB antenna port has the directional antenna (the other one has
 * the omni), for Hunt's aim: OFF = no directional antenna. */
enum class AimAntenna(val label: String) { OFF("off"), A("A"), B("B") }

/** Pure signal arithmetic of the Hunt screen, unit-tested (HuntMathTest). */
object HuntMath {
    const val BINS = 36
    const val BIN_DEG = 360f / BINS

    /** A reading older than this no longer counts as "hearing it now". */
    const val LOST_AFTER_MS = 4_000L

    /** Heading readings older than this drop out of the direction ring:
     * the operator moved on, the old picture no longer applies. */
    const val BIN_MAX_AGE_MS = 45_000L

    /** Aiming, sectors age out sooner: pointing at a wall's reflection
     * for a while must not hold the arrow there (user, 2026-12-21). */
    const val AIM_BIN_MAX_AGE_MS = 20_000L

    /** A walk check needs at least this many steps. */
    const val WALK_MIN_STEPS = 5

    /** Median of the last few raw values, then an exponential average: the
     * median removes single-frame spikes, the average steadies the number.
     * Callers pass only the last ~2 s, so a device heard once a second
     * still moves the number at once. */
    fun smooth(previous: Float?, recentRaw: List<Int>, alpha: Float = 0.5f): Float? {
        if (recentRaw.isEmpty()) return previous
        val sorted = recentRaw.takeLast(5).sorted()
        val median = sorted[sorted.size / 2].toFloat()
        return if (previous == null) median else previous + alpha * (median - previous)
    }

    /** Warmer/colder: mean of the last [windowMs] against the [windowMs]
     * before it, in dB; null while either window is empty. */
    fun trendDb(history: List<Pair<Long, Float>>, nowMs: Long, windowMs: Long = 3_000L): Float? {
        val recent = history.filter { it.first > nowMs - windowMs }.map { it.second }
        val before = history.filter { it.first in (nowMs - 2 * windowMs + 1)..(nowMs - windowMs) }.map { it.second }
        if (recent.isEmpty() || before.isEmpty()) return null
        return recent.average().toFloat() - before.average().toFloat()
    }

    fun trendLabel(deltaDb: Float?): String = when {
        deltaDb == null -> "Listening…"
        deltaDb >= 2f -> "Warmer  +%.0f dB".format(deltaDb)
        deltaDb <= -2f -> "Colder  −%.0f dB".format(abs(deltaDb))
        else -> "Steady"
    }

    fun bin(headingDeg: Float): Int = ((normalize(headingDeg) / BIN_DEG).toInt()).coerceIn(0, BINS - 1)

    fun normalize(deg: Float): Float = ((deg % 360f) + 360f) % 360f

    /** Direction from the ring of per-heading signal values (NaN = none).
     *
     * Held against the chest, the body shadows signal from behind by roughly
     * 10–20 dB at 2.4/5 GHz. That dip is narrow and clear while the peak is
     * broad, so the null decides: the device lies opposite it. Without a
     * clear null the strongest heading is the fallback. */
    fun direction(bins: FloatArray): HuntDirection {
        val filled = bins.indices.filter { !bins[it].isNaN() }
        val coverage = (filled.size * BIN_DEG).roundToInt()
        if (filled.size < BINS / 2) {
            return HuntDirection(null, null, null, coverage,
                "Hold the phone against your chest and turn slowly once around.")
        }
        // Each bin averaged with its filled neighbours, against single-frame luck.
        val smoothed = filled.associateWith { i ->
            listOf(i - 1, i, i + 1).map { bins[(it + BINS) % BINS] }.filter { !it.isNaN() }.average().toFloat()
        }
        val median = smoothed.values.sorted()[smoothed.size / 2]
        val (nullBin, nullValue) = smoothed.minBy { it.value }
        val (peakBin, peakValue) = smoothed.maxBy { it.value }
        val nullDeg = centre(nullBin)
        val peakDeg = centre(peakBin)
        val depth = median - nullValue
        val lift = peakValue - median
        return when {
            depth >= 4f -> HuntDirection(normalize(nullDeg + 180f), nullDeg, peakDeg, coverage,
                "Weakest with your back to it (−%.0f dB): face the arrow.".format(depth))
            lift >= 4f -> HuntDirection(peakDeg, null, peakDeg, coverage,
                "Strongest toward the arrow (+%.0f dB).".format(lift))
            else -> HuntDirection(null, null, peakDeg, coverage,
                "No clear direction: very close, or reflections. Move a few metres and turn again.")
        }
    }

    private fun centre(bin: Int) = bin * BIN_DEG + BIN_DEG / 2

    /** Aim: directional minus omni antenna in dB, from the median of each
     * antenna's recent readings; null until both have one. Both antennas
     * hear the same device at the same distance, so this does not depend on
     * how far away it is or how strongly it sends: positive = pointing at
     * it (the directional antenna's gain), negative = pointing away. */
    fun aimDb(directional: List<Int>, omni: List<Int>, last: Int = 5): Float? {
        if (directional.isEmpty() || omni.isEmpty()) return null
        return median(directional.takeLast(last)) - median(omni.takeLast(last))
    }

    /** Aim from per-frame differences (both antennas measured the same
     * frame, as on 5 GHz): their median. Fading and the sender's power
     * changes hit both antennas alike and cancel. */
    fun aimDbPaired(differences: List<Float>, last: Int = 9): Float? {
        if (differences.isEmpty()) return null
        val sorted = differences.takeLast(last).sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    private fun median(values: List<Int>): Float {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid].toFloat() else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    /** Direction from the ring of per-heading aim values (NaN = none): where
     * the directional antenna gained the most. Not just the single best
     * sector, which frame-to-frame fading makes jumpy: the sectors within
     * 60° of it, weighted by how far each rises above the ring's median,
     * averaged as angles. A quarter turn suffices, the beam is narrow. */
    fun aimDirection(bins: FloatArray): HuntDirection {
        val filled = bins.indices.filter { !bins[it].isNaN() }
        val coverage = (filled.size * BIN_DEG).roundToInt()
        if (filled.size < BINS / 4) {
            return HuntDirection(null, null, null, coverage, "Point the antenna and turn slowly.")
        }
        val smoothed = filled.associateWith { i ->
            listOf(i - 1, i, i + 1).map { bins[(it + BINS) % BINS] }.filter { !it.isNaN() }.average().toFloat()
        }
        val median = smoothed.values.sorted()[smoothed.size / 2]
        val (peakBin, peakValue) = smoothed.maxBy { it.value }
        val lift = peakValue - median
        if (lift < AIM_MIN_LIFT_DB) {
            return HuntDirection(null, null, centre(peakBin), coverage, "No clear direction: turn further, or move a few metres.")
        }
        val reach = (60f / BIN_DEG).roundToInt()
        var x = 0.0; var y = 0.0
        for ((i, v) in smoothed) {
            val off = ((i - peakBin + BINS + BINS / 2) % BINS) - BINS / 2
            if (kotlin.math.abs(off) > reach) continue
            val w = (v - median).coerceAtLeast(0f).toDouble()
            val a = Math.toRadians(centre(i).toDouble())
            x += w * kotlin.math.cos(a); y += w * kotlin.math.sin(a)
        }
        val bearing = normalize(Math.toDegrees(kotlin.math.atan2(y, x)).toFloat())
        // Strongest sector outside the main lobe, if it also stands out.
        val second = smoothed.filter { (i, _) ->
            kotlin.math.abs(((i - peakBin + BINS + BINS / 2) % BINS) - BINS / 2) > reach
        }.maxByOrNull { it.value }?.takeIf { it.value - median >= AIM_MIN_LIFT_DB }?.key
        return HuntDirection(bearing, null, centre(peakBin), coverage,
            "Antenna gains most toward the arrow (+%.0f dB).".format(lift), second?.let(::centre))
    }

    /** Circular mean of headings in degrees, null for none. */
    fun meanDeg(degs: List<Float>): Float? {
        if (degs.isEmpty()) return null
        val x = degs.sumOf { kotlin.math.cos(Math.toRadians(it.toDouble())) }
        val y = degs.sumOf { kotlin.math.sin(Math.toRadians(it.toDouble())) }
        return normalize(Math.toDegrees(kotlin.math.atan2(y, x)).toFloat())
    }

    /** What a short walk says (walk check): the signal change over the
     * walk, and whether it went the arrow's way. Walking toward the device
     * raises the signal; toward a reflection on a wall it often falls. */
    fun walkVerdict(steps: Int, deltaDb: Float, walkDeg: Float?, arrowDeg: Float?): String {
        val towardArrow = walkDeg != null && arrowDeg != null && kotlin.math.abs(turn(arrowDeg, walkDeg)) <= 45f
        val change = "%+.0f dB".format(deltaDb)
        return when {
            towardArrow && deltaDb >= 3f -> "$steps steps toward the arrow: $change, on track"
            towardArrow && deltaDb <= -3f -> "$steps steps toward the arrow: $change, probably a reflection; try the other arrow"
            towardArrow -> "$steps steps toward the arrow: $change, no change; walk further"
            deltaDb >= 3f -> "$steps steps: $change, warmer this way"
            deltaDb <= -3f -> "$steps steps: $change, colder this way"
            else -> "$steps steps: $change, no change"
        }
    }

    /** Where the signal rises according to [walks]: each walk pulls toward
     * its heading by how much it gained (a loss pulls the other way), the
     * sum's direction is the answer. Works with any one antenna and with
     * Bluetooth, where turning on the spot shows little. Null below
     * [WALK_MIN_DB]; else bearing to strength in dB. */
    fun walkGradient(walks: Collection<HuntWalk>): Pair<Float, Float>? {
        if (walks.isEmpty()) return null
        var x = 0.0; var y = 0.0
        for (w in walks) {
            val a = Math.toRadians(w.headingDeg.toDouble())
            x += w.deltaDb * kotlin.math.cos(a); y += w.deltaDb * kotlin.math.sin(a)
        }
        val strength = kotlin.math.hypot(x, y).toFloat()
        if (strength < WALK_MIN_DB) return null
        return normalize(Math.toDegrees(kotlin.math.atan2(y, x)).toFloat()) to strength
    }

    /** A walk arrow needs the walks to add up to at least this many dB. */
    const val WALK_MIN_DB = 3f

    /** Aim values need a ring median this much below the peak to point. */
    const val AIM_MIN_LIFT_DB = 3f

    /** The aim reading that means "level": the median of the ring once a
     * quarter of it is filled (the two antennas and ports never match
     * exactly), else 0. */
    fun aimCentre(bins: FloatArray): Float {
        val filled = bins.filter { !it.isNaN() }
        if (filled.size < BINS / 4) return 0f
        return filled.sorted()[filled.size / 2]
    }

    /** Running mean of a direction sector: every reading counts while the
     * sector has few, later ones weigh 1/[cap] (the last ~[cap] readings),
     * so a sector settles on the average of many frames instead of the
     * last frame's fading. */
    fun binMean(mean: Float, count: Int, value: Float, cap: Int = 30): Float =
        if (mean.isNaN() || count <= 0) value else mean + (value - mean) / minOf(count + 1, cap)

    /** Signed turn from [headingDeg] to [bearingDeg], −180 … +180, positive = right. */
    fun turn(bearingDeg: Float, headingDeg: Float): Float = ((bearingDeg - headingDeg + 540f) % 360f) - 180f

    fun turnLabel(turnDeg: Float): String = when {
        kotlin.math.abs(turnDeg) <= 15f -> "↑ straight ahead"
        kotlin.math.abs(turnDeg) >= 165f -> "↓ behind you"
        turnDeg > 0 -> "↻ turn %.0f° right".format(turnDeg)
        else -> "↺ turn %.0f° left".format(-turnDeg)
    }

    /** Stronger than this the receiver saturates (the adapter's reports top
     * out near −6 dBm) and reflections dominate: direction no longer works,
     * walking and the number do. */
    const val CLOSE_DBM = -25f

    /** Aim for the Geiger sound: 0 at −10 dB (pointing away) … 1 at +8 dB. */
    fun aimLevel(db: Float): Float = ((db + 10f) / 18f).coerceIn(0f, 1f)

    /** 0 (−100 dBm) … 1 (−35 dBm and stronger): drives meter and sound. */
    fun level(dbm: Float): Float = ((dbm + 100f) / 65f).coerceIn(0f, 1f)
    /** A point of the walked-path sketch in metres from the start (x east/right, y north/up). */
    data class PathPoint(val x: Float, val y: Float, val dbm: Float?)

    /** Dead reckoning in its simplest form: each step [stepM] metres the way
     * the phone faced, turned by [turnDeg]. One point per step (a step
     * without a heading stays in place), so point i is where step i ended
     * and point 0 the start. */
    fun pathPoints(steps: List<HuntStep>, stepM: Float, turnDeg: Float = 0f): List<PathPoint> {
        var x = 0f; var y = 0f
        val out = ArrayList<PathPoint>(steps.size + 1)
        out += PathPoint(0f, 0f, steps.firstOrNull()?.dbm)
        steps.forEach { s ->
            s.headingDeg?.let { h ->
                val rad = Math.toRadians((h + turnDeg).toDouble())
                x += (kotlin.math.sin(rad) * stepM).toFloat()
                y += (kotlin.math.cos(rad) * stepM).toFloat()
            }
            out += PathPoint(x, y, s.dbm)
        }
        return out
    }

    /** Metres east/north from (lat0, lng0) to (lat, lng); fine for a building. */
    fun metresBetween(lat0: Double, lng0: Double, lat: Double, lng: Double): Pair<Double, Double> =
        (lng - lng0) * M_PER_DEG * kotlin.math.cos(Math.toRadians(lat0)) to (lat - lat0) * M_PER_DEG

    /** The point [east]/[north] metres from (lat0, lng0). */
    fun offset(lat0: Double, lng0: Double, east: Double, north: Double): Pair<Double, Double> =
        lat0 + north / M_PER_DEG to lng0 + east / (M_PER_DEG * kotlin.math.max(kotlin.math.cos(Math.toRadians(lat0)), 0.01))

    /** "I'm here now": the turn (degrees) and step length that carry the
     * walked vector ([walkedEast], [walkedNorth], measured with 1 m steps and
     * no turn) onto the vector from the start to where the user tapped.
     * Null when the walk is too short to tell (under [minWalked] steps' worth). */
    fun fitWalk(walkedEast: Double, walkedNorth: Double, tapEast: Double, tapNorth: Double, minWalked: Double = 3.0): Pair<Float, Float>? {
        val walked = kotlin.math.hypot(walkedEast, walkedNorth)
        val tap = kotlin.math.hypot(tapEast, tapNorth)
        if (walked < minWalked || tap < 0.5) return null
        val turn = Math.toDegrees(kotlin.math.atan2(tapEast, tapNorth) - kotlin.math.atan2(walkedEast, walkedNorth)).toFloat()
        val wrapped = ((turn + 540f) % 360f) - 180f
        return wrapped to (tap / walked).toFloat().coerceIn(MIN_STEP_M, MAX_STEP_M)
    }

    const val M_PER_DEG = 111_320.0
    const val MIN_STEP_M = 0.3f
    const val MAX_STEP_M = 1.2f

}

/** Steps from the phone's own acceleration (TYPE_LINEAR_ACCELERATION, no
 * activity-recognition permission needed): a step is a rise above
 * [threshold] m/s², at most one per [refractoryMs]. Unit-tested. */
class StepDetector(private val threshold: Float = 1.6f, private val refractoryMs: Long = 320L) {
    private var above = false
    private var lastStep = -1_000_000L

    /** Feeds one sample; true when it completes a step. */
    fun feed(atMs: Long, magnitude: Float): Boolean {
        if (!above && magnitude > threshold && atMs - lastStep >= refractoryMs) {
            above = true
            lastStep = atMs
            return true
        }
        if (magnitude < threshold * 0.5f) above = false
        return false
    }
}
