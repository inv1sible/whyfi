package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MonitorKickTest {

    private fun device(
        mac: String,
        isAp: Boolean,
        bssids: Set<String> = emptySet(),
    ): Pair<SniffedDevices.Device, SniffedDevices.Guess> =
        SniffedDevices.parse(
            listOf(mac, if (isAp) 1 else 2, 40, 0, 0, 0, "-60", "6", "", "", "0",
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
        // BSSID there is nothing credible to spoof.
        assertNull(MonitorKick.target(device("aa:bb:cc:00:00:02", isAp = false)))
    }
}
