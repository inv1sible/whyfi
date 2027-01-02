package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Net ops unified list: multi-select category filters applied to rows. */
class MonitorNetOpsFilterTest {

    private fun device(
        mac: String = "00:11:22:33:44:55",
        roles: Int = SniffedDevices.ROLE_AP,
        probeRequests: Long = 0,
        bssids: List<String> = emptyList(),
    ) = SniffedDevices.Device(
        mac = mac, roles = roles, frames = 10, probeRequests = probeRequests,
        bytesUp = 0, bytesDown = 0, bestRssi = -50, channels = listOf(6),
        ssid = "Home", probed = emptyList(), wildcardProbe = false, bssids = bssids,
        wpsName = "", wpsManufacturer = "", wpsModel = "", firstMs = 0, lastMs = 0,
    )

    private fun guess(kind: SniffedDevices.Kind) = SniffedDevices.Guess(kind, null, emptyList())

    private fun row(
        kind: SniffedDevices.Kind = SniffedDevices.Kind.ACCESS_POINT,
        roles: Int = SniffedDevices.ROLE_AP,
        probeRequests: Long = 0,
        bssids: List<String> = emptyList(),
        mac: String = "00:11:22:33:44:55",
    ) = device(mac, roles, probeRequests, bssids) to guess(kind)

    // ---- categories ----

    @Test
    fun anApIsAnAp() {
        val cats = MonitorNetOpsFilter.categories(row(), emptySet(), emptySet(), emptySet())
        assertEquals(setOf(MonitorNetOpsFilter.Filter.ACCESS_POINTS), cats)
    }

    @Test
    fun unassociatedProbingClientWithoutAp() {
        // Both, like the old tabs: it appeared in Unassociated AND in
        // Other clients (kind CLIENT, isClient).
        val r = row(kind = SniffedDevices.Kind.CLIENT, roles = SniffedDevices.ROLE_CLIENT,
            probeRequests = 3, bssids = emptyList())
        assertEquals(setOf(MonitorNetOpsFilter.Filter.UNASSOCIATED, MonitorNetOpsFilter.Filter.CLIENTS),
            MonitorNetOpsFilter.categories(r, emptySet(), emptySet(), emptySet()))
    }

    @Test
    fun aClientJoinedToAnApIsNotUnassociated() {
        val r = row(kind = SniffedDevices.Kind.CLIENT, roles = SniffedDevices.ROLE_CLIENT,
            probeRequests = 3, bssids = listOf("00:00:00:00:00:01"))
        val cats = MonitorNetOpsFilter.categories(r, emptySet(), emptySet(), emptySet())
        assertTrue(MonitorNetOpsFilter.Filter.UNASSOCIATED !in cats)
        assertTrue(MonitorNetOpsFilter.Filter.CLIENTS in cats)
    }

    @Test
    fun kindCategoriesMirrorTheOldTabs() {
        assertEquals(setOf(MonitorNetOpsFilter.Filter.CAMERAS),
            MonitorNetOpsFilter.categories(row(kind = SniffedDevices.Kind.CAMERA, roles = SniffedDevices.ROLE_CLIENT), emptySet(), emptySet(), emptySet()))
        assertEquals(setOf(MonitorNetOpsFilter.Filter.IOT),
            MonitorNetOpsFilter.categories(row(kind = SniffedDevices.Kind.IOT, roles = SniffedDevices.ROLE_CLIENT), emptySet(), emptySet(), emptySet()))
        assertEquals(setOf(MonitorNetOpsFilter.Filter.PHONES_LAPTOPS),
            MonitorNetOpsFilter.categories(row(kind = SniffedDevices.Kind.PHONE_LAPTOP, roles = SniffedDevices.ROLE_CLIENT), emptySet(), emptySet(), emptySet()))
        assertEquals(setOf(MonitorNetOpsFilter.Filter.CLIENTS),
            MonitorNetOpsFilter.categories(row(kind = SniffedDevices.Kind.CLIENT, roles = SniffedDevices.ROLE_CLIENT), emptySet(), emptySet(), emptySet()))
    }

    @Test
    fun marksAddThreatAndCoTravelCategories() {
        // A threat-sending camera: member of Cameras AND ⚠ Threats, so a
        // threat focus (only ⚠ selected) still shows it.
        val r = row(kind = SniffedDevices.Kind.CAMERA, roles = SniffedDevices.ROLE_CLIENT)
        val cats = MonitorNetOpsFilter.categories(r, threatMacs = setOf("00:11:22:33:44:55"),
            twinMacs = emptySet(), coTravelMacs = emptySet())
        assertEquals(setOf(MonitorNetOpsFilter.Filter.CAMERAS, MonitorNetOpsFilter.Filter.THREATS), cats)
    }

    @Test
    fun aDeviceWithNoCategoryFallsIntoClientsSoItStaysHideable() {
        // Probing-only device, no AP role: nothing would classify it today;
        // it must not become an always-visible row.
        val r = row(kind = SniffedDevices.Kind.CLIENT, roles = 0, probeRequests = 0)
        assertEquals(setOf(MonitorNetOpsFilter.Filter.CLIENTS),
            MonitorNetOpsFilter.categories(r, emptySet(), emptySet(), emptySet()))
    }

    // ---- filtering (union of selected categories) ----

    @Test
    fun allSelectedShowsEverything() {
        val rows = listOf(
            row(kind = SniffedDevices.Kind.CAMERA, roles = SniffedDevices.ROLE_CLIENT),
            row(kind = SniffedDevices.Kind.IOT, roles = SniffedDevices.ROLE_CLIENT),
        )
        assertEquals(2, MonitorNetOpsFilter.keep(rows, MonitorNetOpsFilter.ALL, emptySet(), emptySet(), emptySet()).size)
    }

    @Test
    fun selectingCamerasAndIotFocusesTheUnion() {
        val rows = listOf(
            row(mac = "a", kind = SniffedDevices.Kind.CAMERA, roles = SniffedDevices.ROLE_CLIENT),
            row(mac = "b", kind = SniffedDevices.Kind.IOT, roles = SniffedDevices.ROLE_CLIENT),
            row(mac = "c", kind = SniffedDevices.Kind.PHONE_LAPTOP, roles = SniffedDevices.ROLE_CLIENT),
        )
        val kept = MonitorNetOpsFilter.keep(rows, setOf(MonitorNetOpsFilter.Filter.CAMERAS, MonitorNetOpsFilter.Filter.IOT),
            emptySet(), emptySet(), emptySet())
        assertEquals(listOf("a", "b"), kept.map { it.first.mac })
    }

    @Test
    fun threatFocusShowsOnlyMarkedRows() {
        val rows = listOf(
            row(mac = "ap", kind = SniffedDevices.Kind.ACCESS_POINT, roles = SniffedDevices.ROLE_AP),
            row(mac = "cam", kind = SniffedDevices.Kind.CAMERA, roles = SniffedDevices.ROLE_CLIENT),
        )
        val kept = MonitorNetOpsFilter.keep(rows, setOf(MonitorNetOpsFilter.Filter.THREATS),
            threatMacs = setOf("cam"), twinMacs = emptySet(), coTravelMacs = emptySet())
        assertEquals(listOf("cam"), kept.map { it.first.mac })
    }

    @Test
    fun nothingSelectedShowsNothing() {
        val rows = listOf(row())
        assertTrue(MonitorNetOpsFilter.keep(rows, emptySet(), emptySet(), emptySet(), emptySet()).isEmpty())
    }

    // ---- default order (final review: the old monitorRows sorted, the first
    // unified-list render didn't — newest devices landed at the bottom) ----

    @Test
    fun defaultOrderIsNewestThenStrongest() {
        fun at(lastMs: Long, rssi: Int?, mac: String) = SniffedDevices.Device(
            mac = mac, roles = SniffedDevices.ROLE_AP, frames = 1, probeRequests = 0,
            bytesUp = 0, bytesDown = 0, bestRssi = rssi, channels = listOf(6),
            ssid = "", probed = emptyList(), wildcardProbe = false, bssids = emptyList(),
            wpsName = "", wpsManufacturer = "", wpsModel = "", firstMs = lastMs, lastMs = lastMs,
        ) to guess(SniffedDevices.Kind.ACCESS_POINT)
        assertEquals(
            listOf("new", "loud", "quiet", "stale"),
            MonitorNetOpsFilter.defaultOrder(listOf(
                at(lastMs = 100, rssi = -80, mac = "stale"),
                at(lastMs = 900, rssi = -40, mac = "new"),
                at(lastMs = 500, rssi = -70, mac = "loud"),
                at(lastMs = 500, rssi = -85, mac = "quiet"),
            )).map { it.first.mac },
        )
    }

    /** Net ops sort (UX round 2): favorites pinned, Latest + Strongest. */
    private fun dev(mac: String, lastMs: Long, rssi: Int?) =
        device(mac).copy(lastMs = lastMs, bestRssi = rssi)

    @org.junit.Test
    fun `favorites pin above everything regardless of order`() {
        val rows = listOf(
            dev("aa:aa:aa:aa:aa:01", lastMs = 9_999, rssi = -40),
            dev("bb:bb:bb:bb:bb:02", lastMs = 1, rssi = -90),
        ).map { it to guess(SniffedDevices.Kind.ACCESS_POINT) }
        val favs = setOf("bb:bb:bb:bb:bb:02")
        for (sort in MonitorNetOpsFilter.Sort.entries) {
            val ordered = MonitorNetOpsFilter.ordered(rows, sort, favs)
            assertEquals("favorite on top for $sort", "bb:bb:bb:bb:bb:02", ordered.first().first.mac)
        }
    }

    @org.junit.Test
    fun `latest sorts by last seen`() {
        val rows = listOf(
            dev("aa:aa:aa:aa:aa:01", lastMs = 5, rssi = -30),
            dev("bb:bb:bb:bb:bb:02", lastMs = 50, rssi = -90),
            dev("cc:cc:cc:cc:cc:03", lastMs = 10, rssi = -40),
        ).map { it to guess(SniffedDevices.Kind.ACCESS_POINT) }
        assertEquals(
            listOf("bb:bb:bb:bb:bb:02", "cc:cc:cc:cc:cc:03", "aa:aa:aa:aa:aa:01"),
            MonitorNetOpsFilter.ordered(rows, MonitorNetOpsFilter.Sort.LATEST, emptySet()).map { it.first.mac },
        )
    }

    @org.junit.Test
    fun `strongest sorts by rssi with nulls last`() {
        val rows = listOf(
            dev("aa:aa:aa:aa:aa:01", lastMs = 0, rssi = -30),
            dev("bb:bb:bb:bb:bb:02", lastMs = 0, rssi = null),
            dev("cc:cc:cc:cc:cc:03", lastMs = 0, rssi = -60),
        ).map { it to guess(SniffedDevices.Kind.ACCESS_POINT) }
        assertEquals(
            listOf("aa:aa:aa:aa:aa:01", "cc:cc:cc:cc:cc:03", "bb:bb:bb:bb:bb:02"),
            MonitorNetOpsFilter.ordered(rows, MonitorNetOpsFilter.Sort.STRONGEST, emptySet()).map { it.first.mac },
        )
    }

    @org.junit.Test
    fun `favorites pin within matches-first too`() {
        val rows = listOf(
            dev("aa:aa:aa:aa:aa:01", lastMs = 9, rssi = -30),
            dev("bb:bb:bb:bb:bb:02", lastMs = 1, rssi = -90),
        ).map { it to guess(SniffedDevices.Kind.ACCESS_POINT) }
        val sorted = MonitorNetOpsFilter.pinFavorites(
            MonitorNetOpsFilter.defaultOrder(rows), setOf("bb:bb:bb:bb:bb:02"))
        assertEquals("bb:bb:bb:bb:bb:02", sorted.first().first.mac)
    }

    /** 🧲 Caught and 🔑 Handshakes (user 2027-01-02): the lure's catchers
     *  and any row with crackable evidence become filterable categories. */
    @Test
    fun caughtAndHandshakeFilters() {
        fun client(mac: String) = row(kind = SniffedDevices.Kind.CLIENT, roles = SniffedDevices.ROLE_CLIENT,
            probeRequests = 3, bssids = listOf("02:00:00:00:00:01"), mac = mac)
        val catcher = client("06:00:00:00:00:02")  // a client the lure caught
        val complete = client("06:00:00:00:00:03")  // a client with a full 4-way
        val plain = client("06:00:00:00:00:04")
        val caughtMacs = setOf("06:00:00:00:00:02")
        val keyMacs = setOf("06:00:00:00:00:02", "06:00:00:00:00:03")
        val cats = MonitorNetOpsFilter.categories(catcher, emptySet(), emptySet(), emptySet(), caughtMacs, keyMacs)
        org.junit.Assert.assertTrue(MonitorNetOpsFilter.Filter.KARMA_CAUGHT in cats)
        org.junit.Assert.assertTrue(MonitorNetOpsFilter.Filter.HANDSHAKES in cats)
        val cats2 = MonitorNetOpsFilter.categories(complete, emptySet(), emptySet(), emptySet(), caughtMacs, keyMacs)
        org.junit.Assert.assertTrue(MonitorNetOpsFilter.Filter.HANDSHAKES in cats2)
        org.junit.Assert.assertTrue(MonitorNetOpsFilter.Filter.KARMA_CAUGHT !in cats2)
        val cats3 = MonitorNetOpsFilter.categories(plain, emptySet(), emptySet(), emptySet(), caughtMacs, keyMacs)
        org.junit.Assert.assertTrue(MonitorNetOpsFilter.Filter.HANDSHAKES !in cats3)
        // Union semantics: the catcher stays in other focuses (union of categories).
        val kept = MonitorNetOpsFilter.keep(listOf(catcher, plain), setOf(MonitorNetOpsFilter.Filter.KARMA_CAUGHT),
            emptySet(), emptySet(), emptySet(), caughtMacs, keyMacs)
        assertEquals(listOf(catcher), kept)
    }
}
