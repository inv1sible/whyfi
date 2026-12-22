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
    fun hopCycleCadenceDoesNotResetTheSustainClock() {
        // The default survey hops 36 channels at 400 ms dwell ≈ 14.5 s, so
        // each AP is fed about once per cycle, ~15 s apart (final review
        // finding). Freshness must cover the cycle, or the pair's condition
        // breaks between feeds and the clock resets — far-apart twins (any
        // 2.4-vs-5 GHz pair) would effectively never flag.
        val tracker = MonitorEvilTwin.Tracker()
        var t = 0L
        while (t <= 40_000) {
            val feed = if (t % 15_000L == 0L) listOf(ap(REAL_A), ap(TWIN_B)) else emptyList()
            tracker.add(t, feed)
            t += 1_000
        }
        assertEquals(1, tracker.twins(nowBootMs = 40_000).size)
    }

    @Test
    fun aVanishingApResetsTheSustainClock() {
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..4) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        // Real AP goes quiet for longer than the freshness window (only the
        // twin keeps beaconing).
        for (t in 5..27) tracker.add(t * 1_000L, listOf(ap(TWIN_B)))
        // It comes back; the pair must sustain again from now, not from 0.
        for (t in 28..37) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        assertTrue(tracker.twins(nowBootMs = 38_000).isEmpty())
        for (t in 38..39) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        assertEquals(1, tracker.twins(nowBootMs = 39_000).size)
    }

    @Test
    fun aVanishingApDropsAnEstablishedTwin() {
        // A legit twin investigation moves off; the finding must not linger
        // past the freshness window.
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..11) tracker.add(t * 1_000L, listOf(ap(REAL_A), ap(TWIN_B)))
        assertEquals(1, tracker.twins(nowBootMs = 11_000).size)
        for (t in 12..45) tracker.add(t * 1_000L, listOf(ap(TWIN_B)))
        assertTrue(tracker.twins(nowBootMs = 45_000).isEmpty())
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
    fun aLegitChannelSwitchShowsBrieflyThenDrops() {
        // Beacon on 6, then only on 11 — the old channel entry lives only for
        // the freshness window, so the finding is a few seconds of row (one
        // notification, one mission line — accepted trade-off of a freshness
        // window long enough to cover the hop cycle; final review finding)
        // and then drops for good.
        val tracker = MonitorEvilTwin.Tracker()
        for (t in 0..20) tracker.add(t * 1_000L, listOf(ap(REAL_A, channel = 6)))
        for (t in 21..36) tracker.add(t * 1_000L, listOf(ap(REAL_A, channel = 11)))
        // Evaluated in real time, like the poll loop does.
        assertEquals(1, tracker.twins(nowBootMs = 35_000).size)   // brief, one-shot
        for (t in 37..60) tracker.add(t * 1_000L, listOf(ap(REAL_A, channel = 11)))
        assertTrue(tracker.twins(nowBootMs = 60_000).isEmpty())    // and gone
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

    // ---- one-shot alert re-arming ----

    @Test
    fun aPresentTwinKeyNeverRearms() {
        val goneSince = HashMap<String, Long>()
        val alerted = setOf("evil_twin TWO_CHANNELS HomeNet")
        assertEquals(emptyList<String>(),
            MonitorEvilTwin.rearm(alerted, setOf("evil_twin TWO_CHANNELS HomeNet"), goneSince, nowBootMs = 100_000))
        assertTrue(goneSince.isEmpty())
    }

    @Test
    fun aGoneTwinKeyRearmsOnlyPastTheWindow() {
        // A legit channel switch raises a transient two-channels twin; the
        // one-shot key must not then mask a genuine twin appearing later in
        // the same mission (commit review: detection suppression).
        val goneSince = HashMap<String, Long>()
        val alerted = setOf("evil_twin TWO_CHANNELS HomeNet", "deauth aa:bb:cc:00:00:01")
        // Absent: the gone clock starts, nothing drops inside the window.
        assertTrue(MonitorEvilTwin.rearm(alerted, emptySet(), goneSince, nowBootMs = 1_000).isEmpty())
        assertEquals(emptyList<String>(), MonitorEvilTwin.rearm(alerted, emptySet(), goneSince, nowBootMs = 30_000))
        // Past the window (FRESH + SUSTAIN): the evil-twin key drops, the
        // rate-threat key never does (one-shot for the mission, by design).
        val drop = MonitorEvilTwin.rearm(alerted, emptySet(), goneSince, nowBootMs = 32_000)
        assertEquals(listOf("evil_twin TWO_CHANNELS HomeNet"), drop)
    }

    @Test
    fun aReturningTwinKeyRestartsItsGoneClock() {
        // Flapping within the window must not re-arm (alert spam).
        val goneSince = HashMap<String, Long>()
        val alerted = setOf("evil_twin SAME_SSID Cafe")
        MonitorEvilTwin.rearm(alerted, emptySet(), goneSince, nowBootMs = 1_000)
        // Present again: clock cleared.
        MonitorEvilTwin.rearm(alerted, setOf("evil_twin SAME_SSID Cafe"), goneSince, nowBootMs = 5_000)
        assertTrue(goneSince.isEmpty())
        // Gone again: clock restarts from 5_000, so 10_000 later nothing drops.
        assertTrue(MonitorEvilTwin.rearm(alerted, emptySet(), goneSince, nowBootMs = 20_000).isEmpty())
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
