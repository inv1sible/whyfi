package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "⚠ Threats" evil-twin topology rules (docs/net-ops-threats.md): same
 * SSID beaconed by two BSSIDs, or one BSSID on two channels, sustained. */
class MonitorEvilTwinTest {

    private fun ap(mac: String, ssid: String = "HomeNet", channel: Int = 6) =
        MonitorEvilTwin.Sighting(mac, ssid, channel)

    private val REAL_A = "00:11:22:33:44:55"
    private val TWIN_B = "66:77:88:99:aa:bb"

    // ---- same SSID, two BSSIDs ----

    @Test
    fun noTwinWhileTwoApsCoBeaconOnlyBriefly() {
        val tracker = MonitorEvilTwin.Tracker()
        tracker.add(0, listOf(ap(REAL_A), ap(TWIN_B)))
        // Still inside the sustain window: nothing yet.
        assertTrue(tracker.twins(nowBootMs = 5_000).isEmpty())
    }

    @Test
    fun flagsSameSsidOnTwoBssidsOnceSustained() {
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..11) tracker.add(t * 1_000L, listOf(ap(REAL_A, channel = 6), ap(TWIN_B, channel = 11)))
        val twins = tracker.twins(nowBootMs = 11_000)
        assertEquals(1, twins.size)
        val twin = twins.single()
        assertEquals(MonitorEvilTwin.Kind.SAME_SSID, twin.kind)
        assertEquals("HomeNet", twin.ssid)
        assertEquals(listOf(REAL_A, TWIN_B), twin.bssids)
        assertEquals(0L, twin.firstMs)  // condition true since the first poll
        assertEquals(11_000L, twin.lastMs)
    }

    @Test
    fun differentSsidsNeverTwin() {
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..11) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B, ssid = "OtherNet")))
        assertTrue(tracker.twins(nowBootMs = 11_000).isEmpty())
    }

    @Test
    fun aVanishingApResetsTheSustainClock() {
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..4) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        // Real AP goes quiet (only the twin keeps beaconing).
        for (t in 5..15) tracker.add(t * 1_000L, listOf(ap(TWIN_B)))
        // It comes back; the pair must sustain again from now, not from 0.
        for (t in 16..25) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        assertTrue(tracker.twins(nowBootMs = 25_000).isEmpty())
        for (t in 26..27) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        assertEquals(1, tracker.twins(nowBootMs = 27_000).size)
    }

    @Test
    fun aVanishingApDropsAnEstablishedTwin() {
        // A legit twin investigation moves off; the finding must not linger.
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..11) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        assertEquals(1, tracker.twins(nowBootMs = 11_000).size)
        for (t in 12..30) tracker.add(t * 1_000L, listOf(ap(TWIN_B)))
        assertTrue(tracker.twins(nowBootMs = 30_000).isEmpty())
    }

    @Test
    fun blankSsidsAreNotTwinCandidates() {
        // Hidden networks beacon an empty SSID; every hidden AP would "twin"
        // with every other, which says nothing.
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..11) tracker.add(t * 1_000L, listOf(ap(REAL_A, ssid = ""), ap(TWIN_B, ssid = "")))
        assertTrue(tracker.twins(nowBootMs = 11_000).isEmpty())
    }

    // ---- one BSSID, two channels ----

    @Test
    fun flagsOneBssidOnTwoChannelsOnceSustained() {
        val tracker = MonitorEvilTwin.Tracker()
        // A second AP on another channel, but a different SSID: only the
        // two-channels rule may fire here.
        for (t in 0..11) tracker.add(t * 1_000L, listOf(ap(REAL_A, channel = 6), ap(TWIN_B, ssid = "OtherNet", channel = 11)))
        // The same BSSID now heard on both channels at once (spoofed twin on
        // another channel, or the AP herding via CSA without moving).
        for (t in 12..25) tracker.add(t * 1_000L, listOf(ap(REAL_A, channel = 6), ap(REAL_A, channel = 11)))
        val twins = tracker.twins(nowBootMs = 25_000)
        assertEquals(1, twins.size)
        val twin = twins.single()
        assertEquals(MonitorEvilTwin.Kind.TWO_CHANNELS, twin.kind)
        assertEquals(listOf(REAL_A), twin.bssids)
        assertEquals(listOf(6, 11), twin.channels)
    }

    @Test
    fun aLegitChannelSwitchAloneIsNotATwin() {
        // Beacon on 6, then only on 11 — the old channel goes stale, so the
        // one-BSSID-two-channels rule must not fire on normal AP behaviour.
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..20) tracker.add(t * 1_000L, listOf(ap(REAL_A, channel = 6)))
        for (t in 21..60) tracker.add(t * 1_000L, listOf(ap(REAL_A, channel = 11)))
        assertTrue(tracker.twins(nowBootMs = 60_000).isEmpty())
    }

    @Test
    fun oneBssidTwoChannelsAndSameSsidTwoBssidsAreSeparateFindings() {
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..25) tracker.add(
            t * 1_000L,
            listOf(ap(REAL_A, channel = 6), ap(REAL_A, channel = 11), ap(TWIN_B, channel = 11)),
        )
        val twins = tracker.twins(nowBootMs = 25_000)
        assertEquals(2, twins.size)
        assertEquals(setOf(MonitorEvilTwin.Kind.SAME_SSID, MonitorEvilTwin.Kind.TWO_CHANNELS), twins.map { it.kind }.toSet())
    }

    // ---- ignore list (⊘ in the table) ----

    @Test
    fun ignoredSsidKeyHidesTheSameSsidTwin() {
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..11) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        assertTrue(tracker.twins(nowBootMs = 11_000, ignored = setOf("ssid:HomeNet")).isEmpty())
    }

    @Test
    fun ignoredMacHidesFindingsInvolvingIt() {
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..25) tracker.add(
            t * 1_000L,
            listOf(ap(REAL_A, channel = 6), ap(REAL_A, channel = 11), ap(TWIN_B, channel = 11)),
        )
        // ⊘ hides only findings the ignored MAC takes part in.
        val withoutB = tracker.twins(nowBootMs = 25_000, ignored = setOf(TWIN_B))
        assertEquals(1, withoutB.size)  // same-SSID twin gone, two-channels stays
        assertEquals(MonitorEvilTwin.Kind.TWO_CHANNELS, withoutB.single().kind)
        assertTrue(tracker.twins(nowBootMs = 25_000, ignored = setOf(REAL_A)).isEmpty())
    }

    // ---- memory bounds ----

    @Test
    fun apsLongGoneStopBeingTracked() {
        // A 12 h capture must not keep every passing AP forever (same bound
        // as MonitorThreats' sender map).
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..11) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        tracker.add(12_000, listOf(ap(TWIN_B)))
        assertTrue(tracker.twins(nowBootMs = 60 * 60_000L).isEmpty())
        assertEquals(0, tracker.apCount)
    }

    // ---- ordering ----

    @Test
    fun mostRecentFindingFirst() {
        val tracker = MonitorEvilTwin.Tracker()
        // Pair one co-beacons the whole time; pair two appears later (but
        // still sustains long enough to be reported at all).
        for (t in 0..15) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        for (t in 4..15) tracker.add(
            t * 1_000L,
            listOf(ap("00:00:00:00:00:01", ssid = "Cafe"), ap("00:00:00:00:00:02", ssid = "Cafe")),
        )
        val twins = tracker.twins(nowBootMs = 15_000)
        assertEquals(2, twins.size)
        assertEquals("Cafe", twins[0].ssid)  // fresher last sighting
    }
}
