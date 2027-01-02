package com.whyfi.app.usbmon

/**
 * The Start-time mission-center check (user 2027-01-02): when Start is
 * pressed more than an hour after the latest start and the receiver is
 * ≥100 m from the current mission's center, suggest starting a new mission —
 * or, when a FORMER mission's center lies within 100 m of where the
 * receiver now stands, continuing that one instead. Pure logic; the screen
 * reads the fix, the missions' receiver-fix logs and the clock, this
 * decides.
 */
object MissionDrift {

    /** Checked at most an hour apart (user 2027-01-02). */
    const val MIN_INTERVAL_MS: Long = 60L * 60 * 1000

    /** "Significantly differs" (user 2027-01-02: "100 m sounds eligible"). */
    const val DRIFT_RADIUS_M = 100.0

    data class Center(
        val id: String,
        val name: String,
        val lat: Double,
        val lng: Double,
    )

    sealed class Suggestion {
        /** The receiver left the current mission's area — offer a fresh one. */
        data class NewMission(val distanceM: Double) : Suggestion()

        /** A former mission's center is right here — offer to continue it. */
        data class ContinueNearby(val mission: Center, val distanceM: Double) : Suggestion()
    }

    fun verdict(
        nowMs: Long,
        lastStartMs: Long,
        fix: Pair<Double, Double>?,
        currentCenter: Center?,
        others: List<Center>,
    ): Suggestion? {
        if (nowMs - lastStartMs < MIN_INTERVAL_MS) return null
        if (fix == null) return null
        val (lat, lng) = fix
        // A former mission sitting where the receiver stands now always
        // wins — even over "no current center" (a fresh mission has none).
        val nearby = others
            .map { it to com.whyfi.app.mission.Geo.haversineDistanceMeters(it.lat, it.lng, lat, lng) }
            .filter { (_, d) -> d <= DRIFT_RADIUS_M }
            .minByOrNull { (_, d) -> d }
        if (nearby != null) return Suggestion.ContinueNearby(nearby.first, nearby.second)
        val current = currentCenter ?: return null
        val d = com.whyfi.app.mission.Geo.haversineDistanceMeters(current.lat, current.lng, lat, lng)
        return if (d > DRIFT_RADIUS_M) Suggestion.NewMission(d) else null
    }

    /** A mission's center: the centroid of its receiver fixes (null when
     *  the mission recorded none). */
    fun centerOf(fixes: List<Pair<Double, Double>>): Pair<Double, Double>? {
        if (fixes.isEmpty()) return null
        var lat = 0.0
        var lng = 0.0
        for ((a, b) in fixes) { lat += a; lng += b }
        return (lat / fixes.size) to (lng / fixes.size)
    }
}
