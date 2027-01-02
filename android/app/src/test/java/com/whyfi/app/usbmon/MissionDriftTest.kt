package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Start-time mission-center check (user 2027-01-02): suggest a new
 *  mission — or continuing a former one nearby — when the receiver has
 *  drifted ≥100 m from the current mission's center. Checked only when
 *  Start is pressed, at most once an hour. */
class MissionDriftTest {

    private val hour = 60 * 60 * 1000L
    private val now = 1_000_000_000L
    private val center = MissionDrift.Center("active", "Morning walk", 50.0, 7.0)
    private fun fix(dLatM: Double = 0.0, dLngM: Double = 0.0) =
        (50.0 + dLatM / 111_320.0) to (7.0 + dLngM / 74_320.0)

    @Test
    fun `no suggestion within the hour, without a fix, or without a center`() {
        assertNull(MissionDrift.verdict(now, now - 10_000, fix(500.0), center, emptyList()))  // just started
        assertNull(MissionDrift.verdict(now, now - 2 * hour, null, center, emptyList()))        // no location
        assertNull(MissionDrift.verdict(now, now - 2 * hour, fix(500.0), null, emptyList()))  // no center yet
    }

    @Test
    fun `no suggestion while on the mission site`() {
        assertNull(MissionDrift.verdict(now, now - 2 * hour, fix(80.0), center, emptyList()))
    }

    @Test
    fun `drift past 100 m suggests a new mission`() {
        val s = MissionDrift.verdict(now, now - 2 * hour, fix(350.0), center, emptyList())
        assertEquals(MissionDrift.Suggestion.NewMission::class, s?.let { it::class })
        assertEquals(true, (s as MissionDrift.Suggestion.NewMission).distanceM in 340.0..360.0)
    }

    @Test
    fun `a former mission center within 100 m wins over a new mission`() {
        val nearby = listOf(
            MissionDrift.Center("far", "Home", 50.0 + 2.0 / 111_320.0 * 10_000, 7.0),  // ~10 km away
            // ~30 m from where the receiver now stands (350 m out):
            MissionDrift.Center("near", "Cafe Hahn", fix(320.0).first, fix(320.0).second),
        )
        val s = MissionDrift.verdict(now, now - 2 * hour, fix(350.0), center, nearby)
        assertEquals(MissionDrift.Suggestion.ContinueNearby::class, s?.let { it::class })
        val c = s as MissionDrift.Suggestion.ContinueNearby
        assertEquals("near", c.mission.id)
        assertEquals(true, c.distanceM in 20.0..40.0)
    }

    @Test
    fun `a former center must be near the fix, not near the old center`() {
        val behind = listOf(MissionDrift.Center("behind", "Old site", fix(50.0).first, fix(50.0).second))
        val s = MissionDrift.verdict(now, now - 2 * hour, fix(350.0), center, behind)
        assertEquals(MissionDrift.Suggestion.NewMission::class, s?.let { it::class })
    }
}
