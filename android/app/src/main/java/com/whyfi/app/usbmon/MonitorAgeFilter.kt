package com.whyfi.app.usbmon

/**
 * The Scan tab's "⏱ Seen" filter (user, 2026-11-10): only devices heard in
 * the last few minutes of the capture. Measured from the newest device heard,
 * the same clock as the cards' "3m ago", so a replayed or stopped capture
 * filters the same way. Favorites always stay.
 */
object MonitorAgeFilter {
    /** Minutes offered by the list tabs' chip; 0 = all devices. */
    val OPTIONS = listOf(0, 1, 2, 5, 10, 60)

    /** The maps' time slider, left to right (user, 2026-12-21: "from 1 min,
     * 2 min, 5 min to hours, days, all"); 0 = all, at the right end. */
    val SLIDER_STEPS = listOf(1, 2, 5, 10, 30, 60, 120, 360, 720, 1440, 2880, 10080, 43200, 0)

    /** Nearest slider step to [minutes] (older settings may hold any value). */
    fun sliderIndex(minutes: Int): Int =
        if (minutes <= 0) SLIDER_STEPS.lastIndex
        else SLIDER_STEPS.dropLast(1).withIndex().minBy { kotlin.math.abs(it.value - minutes) }.index

    /** "5 min", "2 h", "7 d", "all". */
    fun span(minutes: Int): String = when {
        minutes <= 0 -> "all"
        minutes < 60 -> "$minutes min"
        minutes < 1440 -> "${minutes / 60} h"
        else -> "${minutes / 1440} d"
    }

    fun label(minutes: Int): String = if (minutes <= 0) "⏱ Seen: any time" else "⏱ Seen ≤ ${span(minutes)}"

    /** Devices of [rows] the filter leaves out, by MAC (for the map). */
    fun staleMacs(rows: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>, minutes: Int, favorites: Set<String>): Set<String> {
        if (minutes <= 0) return emptySet()
        val newest = rows.maxOfOrNull { it.first.lastMs } ?: return emptySet()
        return rows.filterNot { keep(it.first, newest, minutes, it.first.mac in favorites) }.mapTo(hashSetOf()) { it.first.mac }
    }

    fun keep(device: SniffedDevices.Device, newestMs: Long, minutes: Int, favorite: Boolean): Boolean =
        minutes <= 0 || favorite || newestMs - device.lastMs <= minutes * 60_000L
}
