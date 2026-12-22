package com.whyfi.app.usbmon

/**
 * The Scan tab's "⏱ Seen" filter (user, 2026-11-10): only devices heard in
 * the last few minutes of the capture. Measured from the newest device heard,
 * the same clock as the cards' "3m ago", so a replayed or stopped capture
 * filters the same way. Favorites always stay.
 */
object MonitorAgeFilter {
    /** Minutes offered by the list tabs' chip; 0 = all devices. */
    val OPTIONS = listOf(0, -1, 1, 2, 5, 10, 60)  // -1 = LATEST

    /** Setting value for "latest session": the newest activity back to the
     * first gap over [SESSION_GAP_MS] (the phone's former "Latest" layer). */
    const val LATEST = -1
    const val SESSION_GAP_MS = 30 * 60 * 1000L

    /** The maps' time slider, left to right (user, 2026-12-21: "latest
     * session as the most left step … until the all at the very right");
     * 0 = all. */
    val SLIDER_STEPS = listOf(LATEST, 1, 2, 5, 10, 30, 60, 120, 360, 720, 1440, 2880, 10080, 43200, 0)

    /** Nearest slider step to [minutes] (older settings may hold any value). */
    fun sliderIndex(minutes: Int): Int = when {
        minutes == 0 -> SLIDER_STEPS.lastIndex
        minutes < 0 -> 0
        else -> SLIDER_STEPS.withIndex().filter { it.value > 0 }.minBy { kotlin.math.abs(it.value - minutes) }.index
    }

    /** How many minutes the latest session spans, from devices' last-heard
     * times: the newest back to the first gap over [gapMs]; at least 1. */
    fun sessionMinutes(lastMs: List<Long>, gapMs: Long = SESSION_GAP_MS): Int {
        val sorted = lastMs.sortedDescending()
        if (sorted.isEmpty()) return 1
        var oldest = sorted.first()
        for (t in sorted.drop(1)) { if (oldest - t > gapMs) break; oldest = t }
        return maxOf(1, ((sorted.first() - oldest + 59_999) / 60_000).toInt())
    }

    /** [minutes] as a plain window: [LATEST] becomes the session's span. */
    fun effectiveMinutes(minutes: Int, lastMs: () -> List<Long>): Int =
        if (minutes == LATEST) sessionMinutes(lastMs()) else minutes

    /** "latest", "5 min", "2 h", "7 d", "all". */
    fun span(minutes: Int): String = when {
        minutes < 0 -> "latest"
        minutes == 0 -> "all"
        minutes < 60 -> "$minutes min"
        minutes < 1440 -> "${minutes / 60} h"
        else -> "${minutes / 1440} d"
    }

    fun label(minutes: Int): String = when {
        minutes == 0 -> "⏱ Seen: any time"
        minutes < 0 -> "⏱ Seen: latest session"
        else -> "⏱ Seen ≤ ${span(minutes)}"
    }

    /** Devices of [rows] the filter leaves out, by MAC (for the map).
     *
     * Judged on **wall-clock** spans where [spans] (MonitorSeenClock) has
     * them: [SniffedDevices.Device.lastMs] is ms since *that capture*
     * started, so a device merged in from an earlier session carries the old
     * run's clock — newest-minus-lastMs goes negative and a days-old device
     * passed a "< 1 min" filter (bench report 2026-12-22). Devices no span
     * covers keep the same-run capture-clock comparison. [nowWallMs] is the
     * moment to judge against (replay: the cutoff being viewed).
     *
     * ★ Favorites are filtered like everything else (bench round 2026-12-22:
     * a 4.5-day-old starred AP read as the filter being broken) — an
     * explicit time window beats the pin; "any time" shows all, star kept.
     * [favorites] stays in the signature for callers that pin nothing. */
    fun staleMacs(
        rows: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>,
        minutes: Int,
        favorites: Set<String> = emptySet(),
        spans: Map<String, MonitorSeenClock.Span> = emptyMap(),
        nowWallMs: Long = 0,
    ): Set<String> {
        if (minutes <= 0) return emptySet()
        val windowMs = minutes * 60_000L
        val newest = rows.maxOfOrNull { it.first.lastMs } ?: return emptySet()
        val wall = nowWallMs.takeIf { it > 0 } ?: Long.MAX_VALUE
        return rows.filterNot { (device, _) ->
            when (val span = spans[device.mac]) {
                // No span (or no wall clock to judge it against): the capture
                // clock is the only one shared with the other rows.
                null -> newest - device.lastMs <= windowMs
                else -> span.lastMs >= wall - windowMs
            }
        }.mapTo(hashSetOf()) { it.first.mac }
    }

    fun keep(device: SniffedDevices.Device, newestMs: Long, minutes: Int): Boolean =
        minutes <= 0 || newestMs - device.lastMs <= minutes * 60_000L
}
