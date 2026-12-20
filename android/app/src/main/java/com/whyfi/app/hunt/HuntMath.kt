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
)

/** Pure signal arithmetic of the Hunt screen, unit-tested (HuntMathTest). */
object HuntMath {
    const val BINS = 36
    const val BIN_DEG = 360f / BINS

    /** A reading older than this no longer counts as "hearing it now". */
    const val LOST_AFTER_MS = 4_000L

    /** Heading readings older than this drop out of the direction ring:
     * the operator moved on, the old picture no longer applies. */
    const val BIN_MAX_AGE_MS = 45_000L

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

    /** 0 (−100 dBm) … 1 (−35 dBm and stronger): drives meter and sound. */
    fun level(dbm: Float): Float = ((dbm + 100f) / 65f).coerceIn(0f, 1f)
}
