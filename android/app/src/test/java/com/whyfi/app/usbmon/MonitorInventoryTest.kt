package com.whyfi.app.usbmon

import org.junit.Assert.*
import org.junit.Test

class MonitorInventoryTest {
    private fun device(mac: String, rssi: Int, ssid: String = "") = SniffedDevices.Device(mac,
        SniffedDevices.ROLE_CLIENT, 1, 1, 0, 0, rssi, listOf(6), ssid, emptyList(), false,
        emptyList(), "", "", "", 1, 2, rssi)

    @Test fun continuationKeepsUnheardDevicesAndUsesLatestSignalForReturningMac() {
        val old = device("00:11:22:33:44:55", -40, "Known")
        val unseen = device("00:11:22:33:44:66", -60)
        val returning = old.copy(ssid = "", bestRssi = -75, lastRssi = -75)
        val merged = MonitorInventory.merge(listOf(old, unseen), listOf(returning))
        assertEquals(2, merged.size)
        assertEquals("Known", merged.first().ssid)
        assertEquals(-75, merged.first().lastRssi)
        assertEquals(setOf(old.mac), MonitorInventory.matches(listOf(old, unseen), listOf(returning)))
    }

    @Test fun matchSortingUsesExactMacThenCurrentRssi() {
        val old = device("da:11:22:33:44:55", -80)
        val better = device("00:11:22:33:44:66", -50)
        val fresh = device("00:11:22:33:44:77", -20)
        val guess = SniffedDevices.Guess(SniffedDevices.Kind.CLIENT, null, emptyList())
        val sorted = listOf(old to guess, fresh to guess, better to guess)
            .sortedWith(MonitorInventory.matchOrder(setOf(old.mac, better.mac)))
        assertEquals(listOf(better.mac, old.mac, fresh.mac), sorted.map { it.first.mac })
        assertTrue(MonitorInventory.matches(listOf(old), listOf(old.copy(mac = "da:11:22:33:44:99"))).isEmpty())
    }

    @Test fun recordedHandshakeEvidenceSurvivesAReHeardDevice() {
        // The bench bug (user 2026-12-31): a pair heard in an earlier capture
        // of the mission vanished the moment the client was heard again — the
        // merge kept only the latest (empty) map.
        val recorded = device("00:11:22:33:44:55", -40).copy(
            handshakes = mapOf("aa:bb:cc:dd:ee:ff" to 0x09))  // M1|M4
        val reHeard = device("00:11:22:33:44:55", -50)
        val merged = MonitorInventory.merge(listOf(recorded), listOf(reHeard))
        assertEquals(mapOf("aa:bb:cc:dd:ee:ff" to 0x09), merged.single().handshakes)
        // A NEW pair in the current capture accumulates, not replaces.
        val again = reHeard.copy(handshakes = mapOf("11:22:33:44:55:66" to 0x03))
        val merged2 = MonitorInventory.merge(listOf(recorded), listOf(again))
        assertEquals(mapOf("aa:bb:cc:dd:ee:ff" to 0x09, "11:22:33:44:55:66" to 0x03), merged2.single().handshakes)
    }
}
