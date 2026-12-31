package com.whyfi.app.usbmon

import com.whyfi.app.report.CellKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorReportContentTest {

    private fun device(
        mac: String, ssid: String = "", lastMs: Long = 1, role: Int = SniffedDevices.ROLE_AP,
        probed: List<String> = emptyList(), bssids: List<String> = emptyList(), security: String = "",
    ) = SniffedDevices.Device(mac, role, 1234, 3, 0, 0, -55, listOf(11, 1), ssid,
        probed, false, bssids, "", "", "", 1, lastMs, security = security)

    private val guess = SniffedDevices.Guess(SniffedDevices.Kind.ACCESS_POINT, "Acme", listOf("beacons"))

    private fun estimate(lat: Double, lng: Double, provisional: Boolean = false) =
        MonitorEstimate(lat, lng, 12.4, 4, 80.0, lat, lng, "good", provisional, emptyList(), emptyList())

    @Test
    fun positionsAreNumberedLikeTheMapMarkers() {
        val estimates = mapOf("aa" to estimate(52.5, 13.4), "bb" to null, "cc" to estimate(52.6, 13.5, provisional = true))
        val names = mapOf("aa" to "Office AP")
        val table = MonitorReportContent.positionsTable(listOf("aa", "bb", "cc"), estimates, names)
        assertEquals(listOf("1", "Office AP", "aa", "52.500000", "13.400000", "≥12 m", "4", "estimate", "–"), table.rows[0])
        assertEquals("no location fix", table.rows[1][7])
        assertEquals("provisional", table.rows[2][7])
        assertEquals(table.columns.size, table.rows[0].size)
        val markers = MonitorReportContent.markers(listOf("aa", "bb", "cc"), estimates, names)
        assertEquals(listOf(1, 3), markers.map { it.number })
        assertEquals("Office AP", markers[0].label)
    }

    @Test
    fun devicesAreNewestFirstWithFormattedNumbers() {
        val table = MonitorReportContent.devicesTable(listOf(
            device("00:00:00:00:00:01", "Old", lastMs = 1) to guess,
            device("00:00:00:00:00:02", "New", lastMs = 9) to guess,
        ))
        assertEquals(listOf("00:00:00:00:00:02", "New", "Access point", "–", "–", "-55 dBm", "1, 11", "1,234", "3"), table.rows[0])
    }

    @Test
    fun devicesShowWallClockSeenAndSortByIt() {
        // A continued mission: capture-relative lastMs no longer orders devices.
        val seen = mapOf(
            "00:00:00:00:00:01" to MonitorSeenClock.Span(100, 5_000),
            "00:00:00:00:00:02" to MonitorSeenClock.Span(200, 900),
        )
        val table = MonitorReportContent.devicesTable(listOf(
            device("00:00:00:00:00:01", "Old", lastMs = 1) to guess,
            device("00:00:00:00:00:02", "New", lastMs = 9) to guess,
        ), seen) { "t$it" }
        assertEquals(listOf("00:00:00:00:00:01", "t100", "t5000"), table.rows[0].let { listOf(it[0], it[3], it[4]) })
        assertEquals(table.columns.size, table.rows[0].size)
    }

    @Test
    fun channelShareBarsSumToOne() {
        val table = MonitorReportContent.channelsTable(mapOf(6 to 300L, 1 to 100L))
        assertEquals(listOf("1", "100", "0.2500"), table.rows[0])
        assertEquals(listOf("6", "300", "0.7500"), table.rows[1])
        assertEquals(CellKind.BAR, table.columns[2].kind)
    }

    @Test
    fun appendixKeepsOnlyDevicesWithDetails() {
        val table = MonitorReportContent.deviceDetailsTable(listOf(
            device("00:00:00:00:00:01", probed = listOf("Home", "Cafe")) to guess.copy(reasons = emptyList()),
            device("00:00:00:00:00:02") to guess.copy(reasons = emptyList()),
            device("00:00:00:00:00:03", security = "WPA2") to guess,
        ))
        assertEquals(listOf("00:00:00:00:00:01", "00:00:00:00:00:03"), table.rows.map { it[0] })
        assertEquals("Home, Cafe", table.rows[0][2])
        assertEquals("–", table.rows[0][1])
        assertEquals("WPA2", table.rows[1][3])
    }

    @Test
    fun timelineFiltersNoiseAndCaps() {
        val events = List(200) { MonitorMission.ReplayEvent(it.toLong(), "monitor_started", "") } +
            MonitorMission.ReplayEvent(5, "ui_action", "tap")
        val table = MonitorReportContent.timelineTable(events) { "t$it" }
        assertEquals(MonitorReportContent.MAX_TIMELINE_ROWS, table.rows.size)
        assertEquals(listOf("t0", "monitor started", "–"), table.rows[0])
        assertTrue(table.note!!.contains("of 200"))
    }

    @Test
    fun timelineShowsKickStartAndKickStop() {
        val events = listOf(
            MonitorMission.ReplayEvent(10, "kick_start", "ap=aa:bb:cc:dd:ee:ff client=all mode=deauth"),
            MonitorMission.ReplayEvent(20, "kick_stop", "frames=12 reason=user"),
            MonitorMission.ReplayEvent(30, "ui_action", "tap"),
        )
        val table = MonitorReportContent.timelineTable(events) { "t$it" }
        assertEquals(listOf("t10", "kick start", "ap=aa:bb:cc:dd:ee:ff client=all mode=deauth"), table.rows[0])
        assertEquals(listOf("t20", "kick stop", "frames=12 reason=user"), table.rows[1])
        assertEquals(2, table.rows.size)
    }

    @Test
    fun boundsCoverRouteAndMarkersAndThinningKeepsTheEnd() {
        assertNull(MonitorReportContent.bounds(emptyList(), emptyList()))
        val route = List(5000) { 52.0 + it * 1e-6 to 13.0 }
        val marker = MonitorReportContent.MapMarker(1, "x", 52.01, 13.01, 10.0)
        val b = MonitorReportContent.bounds(route, listOf(marker))!!
        assertEquals(52.01, b.maxLat, 1e-9)
        assertEquals(13.01, b.maxLng, 1e-9)
        assertTrue(b.spanM in 1_000.0..1_200.0)
        val thin = MonitorReportContent.thinRoute(route)
        assertTrue(thin.size <= 1501)
        assertEquals(route.last(), thin.last())
    }

    @Test
    fun emptyTablesExplainThemselves() {
        assertTrue(MonitorReportContent.positionsTable(emptyList(), emptyMap(), emptyMap()).empty.contains("Star a device"))
        assertTrue(MonitorReportContent.channelsTable(emptyMap()).rows.isEmpty())
    }

    @Test
    fun targetsVisibleDropsHiddenApsAndKeepsPinnedOnes() {
        // The direction is the contract (a review shipped it inverted once):
        // hidden macs out, every other pinned target in, order kept.
        val targets = listOf("00:11:22:33:44:55", "aa:bb:cc:dd:ee:ff", "11:22:33:44:55:66")
        assertEquals(listOf("aa:bb:cc:dd:ee:ff", "11:22:33:44:55:66"),
            MonitorReportContent.targetsVisible(targets, setOf("00:11:22:33:44:55")))
        assertEquals(targets, MonitorReportContent.targetsVisible(targets, emptySet()))
    }

    @Test
    fun eventsWithoutHiddenDropsAnyEventNamingAHiddenMac() {
        // Agency opsec (user, 2026-12-23): the PDF must not name hidden APs
        // anywhere — a kicked agency AP must not survive in the timeline.
        val events = listOf(
            MonitorMission.ReplayEvent(1, "kick_start", "ap=00:11:22:33:44:55 client=all mode=CSA intensity=1x"),
            MonitorMission.ReplayEvent(2, "kick_stop", "frames=5 reason=oneshot"),
            MonitorMission.ReplayEvent(3, "monitor_finished", "frames=100"),
            MonitorMission.ReplayEvent(4, "ap_hidden", "00:11:22:33:44:55:true"),
            MonitorMission.ReplayEvent(5, "kick_start", "ap=aa:bb:cc:dd:ee:ff client=all mode=deauth intensity=aggressive"),
            // A twin event names the SSID and no MAC (push review 2026-12-23):
            // the gate must match hidden network names too.
            MonitorMission.ReplayEvent(6, "threat", "evil_twin same_ssid Agency Net · two BSSIDs"),
        )
        val visible = MonitorReportContent.eventsWithoutHidden(events, setOf("00:11:22:33:44:55"), setOf("Agency Net"))
        assertEquals(listOf(2L, 3L, 5L), visible.map { it.atMs })
        assertEquals(events, MonitorReportContent.eventsWithoutHidden(events, emptySet(), emptySet()))
    }

    @Test
    fun timelineShowsHarvestAndLuckyShot() {
        val events = listOf(
            MonitorMission.ReplayEvent(10, "harvest_start", "ap=aa:bb:cc:dd:ee:ff client=fe:ab:1c:4e:cc:e1 timeout=30000"),
            MonitorMission.ReplayEvent(20, "harvest_stop", "reason=complete"),
            MonitorMission.ReplayEvent(30, "luckyshot", "ap=aa:bb:cc:dd:ee:ff client=fe:ab:1c:4e:cc:e1 ssid=Cafe Hahn result=found psk=hahnislecker"),
        )
        val table = MonitorReportContent.timelineTable(events) { "t$it" }
        assertEquals(3, table.rows.size)
        assertEquals("harvest start", table.rows[0][1])
        assertEquals("luckyshot", table.rows[2][1])
    }

    @Test
    fun luckyShotsTableListsResults() {
        val events = listOf(
            MonitorMission.ReplayEvent(30, "luckyshot", "ap=aa:bb:cc:dd:ee:ff client=fe:ab:1c:4e:cc:e1 ssid=Cafe Hahn Cube 2 result=found psk=hahnislecker"),
            MonitorMission.ReplayEvent(40, "luckyshot", "ap=96:2a:6f:e6:91:1d client=02:00:00:00:00:42 ssid=UMR-ZEUS result=noluck"),
        )
        val table = MonitorReportContent.luckyShotsTable(events)
        assertEquals(2, table.rows.size)
        assertTrue(table.rows[0].any { it.contains("Cafe Hahn Cube 2") })
        assertTrue(table.rows[0].any { it.contains("hahnislecker") })
        assertTrue(table.rows[1].any { it.contains("no luck") })
    }

    @Test
    fun luckyShotsHiddenApIsScrubbedIncludingPsk() {
        val events = listOf(
            MonitorMission.ReplayEvent(30, "luckyshot", "ap=aa:bb:cc:dd:ee:ff client=fe:ab:1c:4e:cc:e1 ssid=Agency result=found psk=topsecret123"),
            MonitorMission.ReplayEvent(40, "luckyshot", "ap=96:2a:6f:e6:91:1d client=02:00:00:00:00:42 ssid=Public result=noluck"),
        )
        val scrubbed = MonitorReportContent.eventsWithoutHidden(events, setOf("aa:bb:cc:dd:ee:ff"), setOf("Agency"))
        val table = MonitorReportContent.luckyShotsTable(scrubbed)
        assertEquals(1, table.rows.size)
        assertTrue(table.rows.none { it.any { c -> c.contains("topsecret123") || c.contains("Agency") } })
    }

    @Test
    fun luckyShotsTableKeepsSpacesInPsk() {
        val events = listOf(
            MonitorMission.ReplayEvent(30, "luckyshot", "ap=aa:bb:cc:dd:ee:ff client=fe:ab:1c:4e:cc:e1 ssid=Home result=found psk=correct horse battery staple"),
        )
        val table = MonitorReportContent.luckyShotsTable(events)
        assertTrue(table.rows[0].any { it.contains("correct horse battery staple") })
    }

    @Test
    fun escapedSsidCannotInjectTokens() {
        // Review round 4's case: a FAILED try whose SSID contains the whole
        // pin/psk sequence — with the producer now escaping, nothing but the
        // reason shows.
        val events = listOf(
            MonitorMission.ReplayEvent(30, "wps_result",
                "ap=aa:bb:cc:dd:ee:ff ssid=Evil%20pin=12345670%20psk=hunter2 reason=timeout"),
        )
        val table = MonitorReportContent.luckyShotsTable(events)
        assertEquals("Evil pin=12345670 psk=hunter2", table.rows[0][1])
        assertTrue(table.rows[0][3].contains("timeout"))
        assertTrue(!table.rows[0][3].contains("12345670"))
        assertTrue(!table.rows[0][3].contains("hunter2"))
    }

    @Test
    fun fieldEscapeRoundTrips() {
        val evil = "Evil %20 pin=12345670 psk=hunter2 result=found"
        assertEquals(evil, MonitorMission.unescapeField(MonitorMission.escapeField(evil)))
        // Legacy values without % decode unchanged.
        assertEquals("Plain-SSID", MonitorMission.unescapeField("Plain-SSID"))
    }

    @Test
    fun wpsPskAbsentWhenOnlyTheSsidHasOne() {
        val events = listOf(
            MonitorMission.ReplayEvent(30, "wps_result", "ap=aa:bb:cc:dd:ee:ff ssid=Evil psk=spoofed pin=12345670 reason=timeout"),
        )
        val table = MonitorReportContent.luckyShotsTable(events)
        assertTrue(table.rows[0][3].contains("12345670"))
        assertTrue(!table.rows[0][3].contains("spoofed"))
        assertTrue(!table.rows[0][3].contains("password"))
    }

    @Test
    fun ssidCannotForgeEvenWithFullKeySequence() {
        val events = listOf(
            MonitorMission.ReplayEvent(30, "wps_result", "ap=aa:bb:cc:dd:ee:ff ssid=Evil pin=11111111 psk=spoofed pin=12345670 psk=real-psk"),
            MonitorMission.ReplayEvent(40, "luckyshot", "ap=aa:bb:cc:dd:ee:ff client=fe:ab:1c:4e:cc:e1 ssid=Evil result=found psk=spoofed result=found psk=real-psk"),
        )
        val table = MonitorReportContent.luckyShotsTable(events)
        assertEquals("12345670", Regex("\\d{8}").find(table.rows[0][3])?.value)
        assertTrue(table.rows[0][3].contains("real-psk"))
        assertTrue(!table.rows[0][3].contains("spoofed"))
        assertTrue(table.rows[1][3].contains("real-psk"))
        assertTrue(!table.rows[1][3].contains("spoofed"))
    }

    @Test
    fun ssidCannotForgePinOrPsk() {
        val events = listOf(
            MonitorMission.ReplayEvent(30, "wps_result", "ap=aa:bb:cc:dd:ee:ff ssid=Evil pin=11111111 psk=fake pin=12345670 psk=real-psk"),
            MonitorMission.ReplayEvent(40, "luckyshot", "ap=aa:bb:cc:dd:ee:ff client=fe:ab:1c:4e:cc:e1 ssid=Evil psk=fake result=found psk=real-psk"),
        )
        val table = MonitorReportContent.luckyShotsTable(events)
        // The OUTCOME column carries only the real credentials; the SSID
        // column may of course show the adversarial SSID verbatim.
        assertTrue(table.rows[0][3].contains("12345670") && table.rows[0][3].contains("real-psk"))
        assertTrue(table.rows[1][3].contains("real-psk"))
        assertTrue(!table.rows[1][3].contains("fake"))
    }

    @Test
    fun wpsResultsListPinAndPsk() {
        val events = listOf(
            MonitorMission.ReplayEvent(30, "wps_result", "ap=aa:bb:cc:dd:ee:ff ssid=Magenta pin=12345670 psk=the-wpa-psk"),
            MonitorMission.ReplayEvent(40, "wps_result", "ap=aa:bb:cc:dd:ee:ff ssid=Magenta reason=timeout"),
        )
        val table = MonitorReportContent.luckyShotsTable(events)
        assertEquals(2, table.rows.size)
        assertTrue(table.rows[0].any { it.contains("12345670") && it.contains("the-wpa-psk") })
        assertTrue(table.rows[1].any { it.contains("timeout") })
    }

    @Test
    fun uploadReportOmitsPsksWhenAsked() {
        val events = listOf(
            MonitorMission.ReplayEvent(30, "luckyshot", "ap=aa:bb:cc:dd:ee:ff client=fe:ab:1c:4e:cc:e1 ssid=Cafe Hahn result=found psk=hahnislecker"),
        )
        val table = MonitorReportContent.luckyShotsTable(events, includePsks = false)
        assertTrue(table.rows[0].any { it == "\uD83D\uDD11 found" })
        assertFalse(table.rows[0].any { it.contains("hahnislecker") })
        // And the timeline's details lose the psk for the upload variant too.
        val details = MonitorReportContent.timelineDetailsWithoutPsks(events[0].details)
        assertFalse(details.contains("hahnislecker"))
        assertTrue(details.contains("result=found"))
    }

    /** 🧲 Karma events: timeline rows, and the hidden-AP scrub covers the
     *  lure's catches (a hidden SSID's karma_client line names it). */
    @Test
    fun karmaEventsTimelineAndHiddenScrub() {
        val events = listOf(
            MonitorMission.ReplayEvent(1, "karma_start", "ssid=AgencyNet channel=6 our=02:11:22:33:44:55"),
            MonitorMission.ReplayEvent(2, "karma_client", "mac=06:00:00:00:00:02 ssid=AgencyNet pair=1"),
            MonitorMission.ReplayEvent(3, "karma_stop", "reason=user pairs=1 clients=1"),
        )
        val rows = MonitorReportContent.timelineTable(events) { "t" }
        assertEquals(listOf("t", "karma start", "ssid=AgencyNet channel=6 our=02:11:22:33:44:55"), rows.rows[0])
        assertEquals(3, rows.rows.size)
        // The hidden agency SSID never reaches the report.
        assertEquals(
            listOf(events[2]),
            MonitorReportContent.eventsWithoutHidden(events, emptySet(), setOf("AgencyNet")),
        )
        // A hidden SSID WITH A SPACE: the karma events carry it escaped
        // (escapeField), so the raw label alone would miss and leak.
        val spaced = listOf(
            MonitorMission.ReplayEvent(1, "karma_start", "ssid=Agency%20Net channel=6 our=02:11:22:33:44:55"),
            MonitorMission.ReplayEvent(2, "karma_client", "mac=06:00:00:00:00:02 ssid=Agency%20Net pair=1"),
        )
        assertEquals(
            emptyList<MonitorMission.ReplayEvent>(),
            MonitorReportContent.eventsWithoutHidden(spaced, emptySet(), setOf("Agency Net")),
        )
    }
}
