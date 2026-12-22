package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorThreatsTest {

    private fun deauth(
        sender: String = "aa:bb:cc:00:00:01",
        target: String = "dc:ee:ff:00:00:02",
        atMs: Long,
        reason: Int = 7,
        channel: Int = 6,
        rssi: Int = -55,
    ) = MonitorThreats.Event(atMs, MonitorThreats.Kind.DEAUTH, sender, target, reason, channel, rssi)

    private fun disassoc(
        sender: String = "aa:bb:cc:00:00:01",
        target: String = "dc:ee:ff:00:00:02",
        atMs: Long,
        reason: Int = 5,
        channel: Int = 6,
        rssi: Int = -55,
    ) = MonitorThreats.Event(atMs, MonitorThreats.Kind.DISASSOC, sender, target, reason, channel, rssi)

    // ---- parse ----

    @Test
    fun parsesNativeTsvLines() {
        val tsv = "12345\tdeauth\t00:11:22:33:44:55\tff:ff:ff:ff:ff:ff\t7\t6\t-55\n" +
            "12346\tdisassoc\t00:11:22:33:44:55\t66:77:88:99:aa:bb\t3\t11\t-60\n"
        val events = MonitorThreats.parse(tsv)
        assertEquals(2, events.size)
        assertEquals(MonitorThreats.Kind.DEAUTH, events[0].kind)
        assertEquals("00:11:22:33:44:55", events[0].sender)
        assertEquals("ff:ff:ff:ff:ff:ff", events[0].target)
        assertEquals(7, events[0].reason)
        assertEquals(6, events[0].channel)
        assertEquals(-55, events[0].rssi)
        assertEquals(12345L, events[0].bootMs)
        assertEquals(MonitorThreats.Kind.DISASSOC, events[1].kind)
    }

    @Test
    fun parseSkipsMalformedLinesAndEmptyInput() {
        assertEquals(emptyList<MonitorThreats.Event>(), MonitorThreats.parse(""))
        val bad = "not-a-line\n" +
            "1\tdeauth\n" +                                 // too few fields
            "abc\tdeauth\taa:aa:aa:aa:aa:aa\tff:ff:ff:ff:ff:ff\t7\t6\t-55\n" + // non-numeric bootMs
            "1\tprobe\t00:11:22:33:44:55\tff:ff:ff:ff:ff:ff\t7\t6\t-55\n" +    // unknown kind
            "2\tdeauth\t00:11:22:33:44:55\tff:ff:ff:ff:ff:ff\t7\t6\t-55\n"       // valid
        assertEquals(1, MonitorThreats.parse(bad).size)
    }

    private fun csa(
        sender: String = "aa:bb:cc:00:00:01",
        atMs: Long,
        newChannel: Int = 11,
        channel: Int = 6,
        rssi: Int = -55,
    ) = MonitorThreats.Event(atMs, MonitorThreats.Kind.CSA, sender, "ff:ff:ff:ff:ff:ff", newChannel, channel, rssi)

    // ---- parse: CSA ----

    @Test
    fun parsesCsaLinesWithTheAnnouncedChannelAsReason() {
        val tsv = "12345\tcsa\t00:11:22:33:44:55\tff:ff:ff:ff:ff:ff\t11\t6\t-55\n"
        val events = MonitorThreats.parse(tsv)
        assertEquals(1, events.size)
        assertEquals(MonitorThreats.Kind.CSA, events[0].kind)
        assertEquals(11, events[0].reason)  // the announced new channel
        assertEquals(6, events[0].channel)  // where we heard it
    }

    // ---- tracker: CSA (own threshold, not the deauth ones) ----

    @Test
    fun noCsaThreatAtOrBelowTheCsaThreshold() {
        // A legitimate AP counts down a channel switch at ~beacon rate for a
        // couple of seconds — that must not cry wolf (docs/net-ops-threats.md
        // "start conservative").
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..30).map { csa(atMs = it * 100L) })
        assertTrue(tracker.threats(nowBootMs = 5_000).isEmpty())
    }

    @Test
    fun flagsCsaAboveTheCsaThreshold() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..31).map { csa(atMs = it * 100L) })
        val threats = tracker.threats(nowBootMs = 5_000)
        assertEquals(1, threats.size)
        val t = threats.single()
        assertEquals(MonitorThreats.Kind.CSA, t.kind)
        assertEquals(31, t.count)
        assertTrue(t.broadcast)  // a switch announcement addresses the whole BSS
        assertEquals(6, t.channel)
        assertEquals(11, t.lastReason)  // herding target channel
    }

    @Test
    fun csaDoesNotFlagAtTheDeauthThresholds() {
        // 21 CSA frames would flag as a deauth unicast flood (threshold 20);
        // CSA must use only its own threshold.
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..21).map { csa(atMs = it * 100L) })
        assertTrue(tracker.threats(nowBootMs = 5_000).isEmpty())
    }

    @Test
    fun csaWindowSlidesLikeTheOthers() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..40).map { csa(atMs = it * 100L) })
        assertEquals(1, tracker.threats(nowBootMs = 5_000).size)
        assertTrue(tracker.threats(nowBootMs = 10 * 60_000L).isEmpty())
    }

    // ---- mission-log summary: CSA ----

    @Test
    fun summaryNamesTheAnnouncedSwitchForCsa() {
        val t = MonitorThreats.Threat(
            MonitorThreats.Kind.CSA, "aa:bb:cc:00:00:01", "ff:ff:ff:ff:ff:ff", 35,
            broadcast = true, firstMs = 100, lastMs = 4_500, channel = 6, lastReason = 11)
        assertEquals("csas 35 in 5 s · ch 6 → 11", MonitorThreats.summary(t))
    }

    // ---- tracker: unicast flood ----

    @Test
    fun noThreatAtOrBelowTheUnicastThreshold() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..20).map { deauth(atMs = it * 100L) })
        assertTrue(tracker.threats(nowBootMs = 5_000).isEmpty())
    }

    @Test
    fun flagsASenderAboveTheUnicastThresholdInTheWindow() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..21).map { deauth(atMs = it * 100L) })
        val threats = tracker.threats(nowBootMs = 5_000)
        assertEquals(1, threats.size)
        val t = threats.single()
        assertEquals(MonitorThreats.Kind.DEAUTH, t.kind)
        assertEquals("aa:bb:cc:00:00:01", t.sender)
        assertEquals("dc:ee:ff:00:00:02", t.target)
        assertEquals(21, t.count)
        assertEquals(6, t.channel)
        assertEquals(100L, t.firstMs)
        assertEquals(2_100L, t.lastMs)
    }

    @Test
    fun windowSlidesSoAnOldBurstAloneDoesNotFlag() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..25).map { deauth(atMs = it * 100L) })        // 0.1 s – 2.5 s
        val during = tracker.threats(nowBootMs = 3_000)
        assertEquals(1, during.size)
        // The same burst, minutes later: outside the 5 s window, no threat.
        assertTrue(tracker.threats(nowBootMs = 10 * 60_000L).isEmpty())
    }

    @Test
    fun kindsAreCountedSeparatelyPerSender() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..10).map { deauth(atMs = it * 100L) })
        tracker.add((1..10).map { disassoc(atMs = it * 100L) })
        assertTrue(tracker.threats(nowBootMs = 5_000).isEmpty())
    }

    @Test
    fun differentSendersAreCountedSeparately() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..11).map { deauth(atMs = it * 100L) })
        tracker.add((1..10).map { deauth(sender = "99:99:99:99:99:99", atMs = it * 100L) })
        assertTrue(tracker.threats(nowBootMs = 5_000).isEmpty())
    }

    // ---- tracker: broadcast ----

    @Test
    fun broadcastDeauthBurstFlagsAtTheLowerThreshold() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..3).map { deauth(target = "ff:ff:ff:ff:ff:ff", atMs = it * 100L) })
        val threats = tracker.threats(nowBootMs = 1_000)
        assertEquals(1, threats.size)
        val t = threats.single()
        assertTrue(t.broadcast)
        assertEquals(3, t.count)
        assertEquals("ff:ff:ff:ff:ff:ff", t.target)
    }

    @Test
    fun groupAddressedTargetsOtherThanAllOnesUseTheBroadcastThreshold() {
        // The native side (isUnicast) classifies by the low bit of the first
        // octet, not by all-ones; a spoofed flood aimed at e.g. 33:33:…
        // (IPv6 multicast) must not need the unicast threshold to flag.
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..3).map { deauth(target = "33:33:00:00:00:01", atMs = it * 100L) })
        val threats = tracker.threats(nowBootMs = 1_000)
        assertEquals(1, threats.size)
        assertTrue(threats.single().broadcast)
    }

    @Test
    fun sendersWhoseWindowClosedStopBeingTracked() {
        // Memory bound: a 12 h capture with random-MAC deauth senders must not
        // accumulate one map entry per sender forever (security review).
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..25).map { deauth(atMs = it * 100L) })
        tracker.threats(nowBootMs = 10 * 60_000L)
        assertEquals(0, tracker.senderCount)
    }

    @Test
    fun ignoredSendersArePrunedToo() {
        // The ignore set gates emission, not memory: an ⊘-ignored sender must
        // also drop out once its window closes (security review follow-up).
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..25).map { deauth(atMs = it * 100L) })
        tracker.threats(nowBootMs = 3_000, ignored = setOf("aa:bb:cc:00:00:01"))
        tracker.threats(nowBootMs = 10 * 60_000L, ignored = setOf("aa:bb:cc:00:00:01"))
        assertEquals(0, tracker.senderCount)
    }

    @Test
    fun unicastAndBroadcastBurstsAreSeparateThreats() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..21).map { deauth(atMs = it * 100L) })
        tracker.add((1..3).map { deauth(target = "ff:ff:ff:ff:ff:ff", atMs = 2_200L + it) })
        val threats = tracker.threats(nowBootMs = 3_000)
        assertEquals(2, threats.size)
        assertTrue(threats.any { it.broadcast })
        assertTrue(threats.any { !it.broadcast })
    }

    // ---- ignore list ----

    @Test
    fun ignoredSendersAreNotReturned() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..21).map { deauth(atMs = it * 100L) })
        assertTrue(tracker.threats(nowBootMs = 5_000, ignored = setOf("aa:bb:cc:00:00:01")).isEmpty())
    }

    // ---- ordering ----

    @Test
    fun mostActiveThreatFirst() {
        val tracker = MonitorThreats.Tracker()
        tracker.add((1..30).map { deauth(atMs = it * 100L) })
        tracker.add((1..21).map { deauth(sender = "99:99:99:99:99:99", atMs = it * 100L) })
        val threats = tracker.threats(nowBootMs = 5_000)
        assertEquals(2, threats.size)
        assertEquals("aa:bb:cc:00:00:01", threats[0].sender)  // 30 frames beats 21
    }

    // ---- mission-log summary ----

    @Test
    fun summaryNamesKindCountWindowChannelAndReason() {
        val t = MonitorThreats.Threat(
            MonitorThreats.Kind.DEAUTH, "aa:bb:cc:00:00:01", "dc:ee:ff:00:00:02", 25,
            broadcast = false, firstMs = 100, lastMs = 2_500, channel = 6, lastReason = 7)
        assertEquals("deauths 25 in 5 s · ch 6 · reason 7", MonitorThreats.summary(t))
        val b = t.copy(broadcast = true, target = "ff:ff:ff:ff:ff:ff", count = 3, lastReason = 1)
        assertEquals("broadcast deauths 3 in 5 s · ch 6 · reason 1", MonitorThreats.summary(b))
    }
}
