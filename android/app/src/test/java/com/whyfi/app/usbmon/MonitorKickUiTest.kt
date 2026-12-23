package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorKickUiTest {

    private val pair = MonitorKick.Target("aa:bb:cc:dd:ee:ff", "11:22:33:44:55:66")
    private val bss = MonitorKick.Target("aa:bb:cc:dd:ee:ff", "")

    @Test
    fun toastMacNamesTheClientOfAPairAndTheApOfABssKick() {
        assertEquals("11:22:33:44:55:66", MonitorKickUi.toastMac(pair))
        assertEquals("aa:bb:cc:dd:ee:ff", MonitorKickUi.toastMac(bss))
    }

    @Test
    fun rowIsActiveMatchesBothEndsOfTheRunningKick() {
        assertTrue(MonitorKickUi.rowIsActive("aa:bb:cc:dd:ee:ff", "11:22:33:44:55:66", "aa:bb:cc:dd:ee:ff"))
        assertTrue(MonitorKickUi.rowIsActive("aa:bb:cc:dd:ee:ff", "11:22:33:44:55:66", "11:22:33:44:55:66"))
        assertFalse(MonitorKickUi.rowIsActive("aa:bb:cc:dd:ee:ff", "11:22:33:44:55:66", "ff:ee:dd:cc:bb:aa"))
        // No kick runs: never active.
        assertFalse(MonitorKickUi.rowIsActive(null, null, "aa:bb:cc:dd:ee:ff"))
        // A whole-BSS kick's empty client matches no row (its AP's ⚡ stops it).
        assertFalse(MonitorKickUi.rowIsActive("aa:bb:cc:dd:ee:ff", "", "11:22:33:44:55:66"))
        assertTrue(MonitorKickUi.rowIsActive("aa:bb:cc:dd:ee:ff", "", "aa:bb:cc:dd:ee:ff"))
    }

    @Test
    fun startToastFollowsKickStartsReturnCodeContract() {
        assertEquals("⚡ Kicking 11:22:33:44:55:66 — CSA, ch 6",
            MonitorKickUi.startToast(pair, MonitorKickMode.CSA, 6))
        assertEquals("⚡ Kicking aa:bb:cc:dd:ee:ff — both, AP channel unknown or not holdable — hopping",
            MonitorKickUi.startToast(bss, MonitorKickMode.BOTH, 0))
        assertEquals("Kick failed — adapter missing or TX not armed (start a capture)",
            MonitorKickUi.startToast(pair, MonitorKickMode.DEAUTH, -1))
        assertEquals("CSA needs the AP's channel — deauth still works",
            MonitorKickUi.startToast(pair, MonitorKickMode.CSA, -2))
    }

    @Test
    fun startToastTreatsUnreadableCodesAsTheGenericFailure() {
        assertEquals("Kick failed — adapter missing or TX not armed (start a capture)",
            MonitorKickUi.startToast(pair, MonitorKickMode.DEAUTH, Int.MIN_VALUE))
    }

    @Test
    fun stopToastCountsTheFrames() {
        assertEquals("⚡ Kick stopped (37 frames)", MonitorKickUi.stopToast(37))
        assertEquals("⚡ Kick stopped (0 frames)", MonitorKickUi.stopToast(0))
    }

    @Test
    fun modeAfterRestartFollowsOnlyAStartThatWentLive() {
        // Refused (-2): the chip stays on the mode that still runs.
        assertEquals(MonitorKickMode.DEAUTH,
            MonitorKickUi.modeAfterRestart(MonitorKickMode.DEAUTH, MonitorKickMode.CSA, -2))
        // -1 (no capture): unchanged too.
        assertEquals(MonitorKickMode.CSA,
            MonitorKickUi.modeAfterRestart(MonitorKickMode.CSA, MonitorKickMode.BOTH, -1))
        // Live (≥ 0, held or hopping): the chip takes the new mode.
        assertEquals(MonitorKickMode.BOTH,
            MonitorKickUi.modeAfterRestart(MonitorKickMode.CSA, MonitorKickMode.BOTH, 6))
        assertEquals(MonitorKickMode.CSA,
            MonitorKickUi.modeAfterRestart(MonitorKickMode.DEAUTH, MonitorKickMode.CSA, 0))
    }

    @Test
    fun activityNoteNamesModeAndIntensityForBothEndsOfTheKick() {
        assertEquals("⚡ kicking (deauth, aggressive)",
            MonitorKickUi.activityNote("aa:bb:cc:dd:ee:ff", "11:22:33:44:55:66", "deauth", "aggressive"))
        assertEquals("⚡ kicking (CSA, 1x)",
            MonitorKickUi.activityNote("11:22:33:44:55:66", "aa:bb:cc:dd:ee:ff", "CSA", "1x"))
    }

    @Test
    fun activityNoteIsNullWhenNoKickRuns() {
        assertEquals(null, MonitorKickUi.activityNote(null, null, "deauth", "continuous"))
        assertEquals(null, MonitorKickUi.activityNote("", "", "deauth", "continuous"))
    }
}
