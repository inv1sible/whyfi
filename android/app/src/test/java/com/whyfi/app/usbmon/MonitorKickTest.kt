package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MonitorKickTest {

    private fun device(
        mac: String,
        isAp: Boolean,
        bssids: Set<String> = emptySet(),
        ssid: String = "",
        probed: List<String> = emptyList(),
    ): Pair<SniffedDevices.Device, SniffedDevices.Guess> =
        SniffedDevices.parse(
            listOf(mac, if (isAp) 1 else 2, 40, 0, 0, 0, "-60", "6", ssid, probed.joinToString("|"), "0",
                if (bssids.isEmpty()) "" else bssids.joinToString(","), "", "", "", 10, 100).joinToString("\t"),
        ).single().let { it to SniffedDevices.guess(it) { null } }

    @Test
    fun anApRowKicksItsWholeBss() {
        val target = MonitorKick.target(device("00:11:22:33:44:55", isAp = true))
        assertEquals(MonitorKick.Target(ap = "00:11:22:33:44:55", client = ""), target)
    }

    @Test
    fun aClientWithAKnownApKicksThatPair() {
        val target = MonitorKick.target(device("aa:bb:cc:00:00:02", isAp = false,
            bssids = setOf("00:11:22:33:44:55")))
        assertEquals(MonitorKick.Target(ap = "00:11:22:33:44:55", client = "aa:bb:cc:00:00:02"), target)
    }

    @Test
    fun aClientWithNoKnownApCannotBeKicked() {
        // A spoofed deauth needs the AP's address as the source; without a
        // BSSID (and no SSID to infer one from) there is nothing credible
        // to spoof.
        assertNull(MonitorKick.target(device("aa:bb:cc:00:00:02", isAp = false)))
    }

    // ---- client kicks via an inferred AP (user, 2026-12-22: "need to
    // deauthenticate also clients") ----

    @Test
    fun aClientProbingAKnownSsidKicksThatApsPair() {
        // The AP was only ever seen in beacons (no data exchange with this
        // client during the capture), but the client's directed probe names
        // the network — enough to spoof a credible source.
        val client = device("aa:bb:cc:00:00:02", isAp = false, probed = listOf("HomeNet"))
        val ap = device("00:11:22:33:44:55", isAp = true, ssid = "HomeNet")
        assertEquals(
            MonitorKick.Target(ap = "00:11:22:33:44:55", client = "aa:bb:cc:00:00:02"),
            MonitorKick.target(client, aps = listOf(ap)),
        )
    }

    @Test
    fun anObservedBssidBeatsTheInferredAp() {
        val client = device("aa:bb:cc:00:00:02", isAp = false,
            bssids = setOf("00:11:22:33:44:55"), probed = listOf("HomeNet"))
        val otherAp = device("66:77:88:99:aa:bb", isAp = true, ssid = "HomeNet")
        assertEquals(
            MonitorKick.Target(ap = "00:11:22:33:44:55", client = "aa:bb:cc:00:00:02"),
            MonitorKick.target(client, aps = listOf(otherAp)),
        )
    }

    @Test
    fun aClientProbingAnUnknownSsidStillCannotBeKicked() {
        val client = device("aa:bb:cc:00:00:02", isAp = false, probed = listOf("GhostNet"))
        val ap = device("00:11:22:33:44:55", isAp = true, ssid = "HomeNet")
        assertNull(MonitorKick.target(client, aps = listOf(ap)))
    }
}
