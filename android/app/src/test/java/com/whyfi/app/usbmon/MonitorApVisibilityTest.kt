package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorApVisibilityTest {
    private fun device(mac: String, ssid: String, role: Int = SniffedDevices.ROLE_AP) =
        SniffedDevices.Device(mac, role, 1, 0, 0, 0, -55, listOf(6), ssid,
            emptyList(), false, emptyList(), "", "", "", 1, 2)

    @Test fun namedApHideCoversEveryBssidWithThatSsid() {
        val first = device("00:11:22:33:44:55", "Cafe WiFi")
        val second = device("00:11:22:33:44:66", "Cafe WiFi")
        val other = device("00:11:22:33:44:77", "Cafe Guest")
        val hidden = setOf(MonitorApVisibility.key(first))
        assertEquals("ssid:Cafe WiFi", hidden.single())
        assertTrue(MonitorApVisibility.isHidden(second, hidden))
        assertFalse(MonitorApVisibility.isHidden(other, hidden))
        assertFalse(MonitorApVisibility.isHidden(device(first.mac, "Cafe WiFi", SniffedDevices.ROLE_CLIENT), hidden))
    }

    @Test fun blankSsidAndLegacyMacRemainPerBssid() {
        val unnamed = device("00:11:22:33:44:55", "")
        val other = device("00:11:22:33:44:66", "")
        val hidden = setOf(MonitorApVisibility.key(unnamed))
        assertEquals(unnamed.mac, hidden.single())
        assertTrue(MonitorApVisibility.isHidden(unnamed, hidden))
        assertFalse(MonitorApVisibility.isHidden(other, hidden))
        assertTrue(MonitorApVisibility.isHidden(device(unnamed.mac, "New name"), hidden))
    }

    @Test fun scrubDeviceRemovesHiddenAssociationsKeepsTheRest() {
        // The PDF appendix must not leak agency APs through OTHER devices'
        // rows either (review 2026-12-23): a client's bssids column drops
        // hidden APs, its probed SSIDs drop hidden network names, and
        // everything else survives untouched.
        val agency = device("00:11:22:33:44:55", "Agency Net")
        val normalAp = device("aa:bb:cc:dd:ee:ff", "Cafe WiFi")
        val devices = listOf(agency, normalAp)
        val hiddenMacs = MonitorApVisibility.hiddenMacs(setOf("ssid:Agency Net"), devices)
        val hiddenLabels = MonitorApVisibility.hiddenSsidLabels(setOf("ssid:Agency Net"), devices)
        val client = device("11:22:33:44:55:66", "", SniffedDevices.ROLE_CLIENT)
            .let { it.copy(bssids = listOf(agency.mac, normalAp.mac), probed = listOf("Agency Net", "Cafe WiFi")) }
        val scrubbed = MonitorApVisibility.scrubDevice(client, hiddenMacs, hiddenLabels)
        assertEquals(listOf(normalAp.mac), scrubbed.bssids)
        assertEquals(listOf("Cafe WiFi"), scrubbed.probed)
        assertEquals(client.mac, scrubbed.mac)
    }

    @Test fun hiddenMacsResolvesKeysAgainstTheInventoryAndKeepsOnlyAps() {
        // The mission PDF's exclusion list (user, 2026-12-23): agency APs must
        // not pop up in a report. An ssid: key hides every matching AP, a bare
        // mac hides that BSSID, clients never hide, and an ssid that only
        // surfaced after hiding is still matched (resolve's upgrade).
        val agencyAp = device("00:11:22:33:44:55", "Agency Net")
        val agencySecond = device("00:11:22:33:44:66", "Agency Net")
        val normal = device("00:11:22:33:44:77", "Cafe WiFi")
        val agencyClient = device("00:11:22:33:44:88", "", SniffedDevices.ROLE_CLIENT)
        val devices = listOf(agencyAp, agencySecond, normal, agencyClient)
        assertEquals(
            setOf("00:11:22:33:44:55", "00:11:22:33:44:66"),
            MonitorApVisibility.hiddenMacs(setOf("ssid:Agency Net"), devices))
        // A legacy bare-BSSID key upgraded once the SSID became known: both
        // BSSIDs of the group hide, the client does not.
        assertEquals(
            setOf("00:11:22:33:44:55", "00:11:22:33:44:66"),
            MonitorApVisibility.hiddenMacs(setOf(agencyAp.mac), devices))
        assertEquals(emptySet<String>(), MonitorApVisibility.hiddenMacs(emptySet(), devices))
    }

    @Test fun legacyBssidHideBecomesWholeSsidGroupWhenNameIsKnown() {
        val first = device("00:11:22:33:44:aa", "Campus WiFi")
        val second = device("00:11:22:33:44:bb", "Campus WiFi")
        val other = device("00:11:22:33:44:cc", "Campus Guest")
        val devices = listOf(first, second, other)
        val hidden = MonitorApVisibility.resolve(setOf(first.mac.uppercase()), devices)
        assertEquals(setOf("ssid:Campus WiFi"), hidden)
        assertTrue(MonitorApVisibility.isHidden(first, hidden))
        assertTrue(MonitorApVisibility.isHidden(second, hidden))
        assertFalse(MonitorApVisibility.isHidden(other, hidden))
        val group = MonitorApVisibility.groups(setOf(first.mac), devices).single()
        assertEquals("Campus WiFi", group.label)
        assertEquals(2, group.count)
        assertEquals(hidden.single(), group.key)
    }

    @Test fun unnamedHideExpandsAfterSsidArrivesAndRestoreSurvivesReplay() {
        val unnamed = device("00:11:22:33:44:55", "")
        val initial = setOf(MonitorApVisibility.key(unnamed))
        assertEquals(initial, MonitorApVisibility.resolve(initial, listOf(unnamed)))
        val named = unnamed.copy(ssid = "Campus: WiFi")
        val resolved = MonitorApVisibility.resolve(initial, listOf(named))
        val events = listOf(MonitorMission.ReplayEvent(1, "ap_hidden", "${unnamed.mac}:true"),
            MonitorMission.ReplayEvent(2, "ap_hidden", "${unnamed.mac}:false"),
            MonitorMission.ReplayEvent(3, "ap_hidden", "${resolved.single()}:true"),
            MonitorMission.ReplayEvent(4, "ap_hidden", "${resolved.single()}:false"))
        assertEquals(setOf("ssid:Campus: WiFi"), MonitorMission.hiddenApsAfter(events.take(3)))
        assertTrue(MonitorMission.hiddenApsAfter(events).isEmpty())
        assertTrue(MonitorApVisibility.groups(initial, listOf(unnamed)).single().label.contains("SSID not recorded"))
    }
}
