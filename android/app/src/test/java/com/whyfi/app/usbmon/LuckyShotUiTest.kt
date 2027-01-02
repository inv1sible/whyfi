package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Net ops row marks: 🔑 completeness and the 🪄 Pixie-Dust eligibility. */
class LuckyShotUiTest {

    private fun device(
        isAp: Boolean = false,
        handshakes: Map<String, Int> = emptyMap(),
        wpsName: String = "",
        wpsLocked: String = "",
    ): SniffedDevices.Device {
        val ap = "10:3c:59:c3:d3:48"
        // cols 0..16 fixed, 17..24 empty, 25 = wpsLocked, 26..30 empty,
        // 31 annCh, 32 pairs.
        return SniffedDevices.parse(
            (listOf("fe:ab:1c:4e:cc:e1", if (isAp) 1 else 2, 40, 0, 0, 0, "-60", "6", "", "", "0",
                if (isAp) "" else ap, wpsName, "", "", 10, 100) +
                List(8) { "" } + (if (wpsLocked.isBlank()) "no" else wpsLocked) + List(5) { "" } + "0" +
                handshakes.entries.joinToString(",") { "${it.key}:${it.value}" })
                .joinToString("\t"),
        ).single()
    }

    @Test
    fun `no handshakes is none`() {
        assertEquals(LuckyShotUi.KeyState.NONE, LuckyShotUi.keyState(device()))
    }

    @Test
    fun `partial mask is partial`() {
        assertEquals(
            LuckyShotUi.KeyState.PARTIAL,
            LuckyShotUi.keyState(device(handshakes = mapOf("10:3c:59:c3:d3:48" to SniffedDevices.HS_M1))),
        )
    }

    @Test
    fun `m1 m2 is complete`() {
        assertEquals(
            LuckyShotUi.KeyState.COMPLETE,
            LuckyShotUi.keyState(
                device(handshakes = mapOf("10:3c:59:c3:d3:48" to (SniffedDevices.HS_M1 or SniffedDevices.HS_M2))),
            ),
        )
    }

    @Test
    fun `pixie dust needs an ap with wps`() {
        assertTrue(LuckyShotUi.pixieDustEligible(device(isAp = true, wpsName = "ZEUS")))
    }

    @Test
    fun `pixie dust off when setup locked`() {
        assertFalse(LuckyShotUi.pixieDustEligible(device(isAp = true, wpsName = "ZEUS", wpsLocked = "yes")))
    }

    @Test
    fun `pixie dust off without wps`() {
        assertFalse(LuckyShotUi.pixieDustEligible(device(isAp = true)))
    }

    @Test
    fun `pixie dust off for clients`() {
        assertFalse(LuckyShotUi.pixieDustEligible(device(isAp = false, wpsName = "ZEUS")))
    }

    /** A device with the security columns (26 = security, 27 = AKM) set —
     * for the WPA3/SAE upfront-hint lookup. */
    private fun secDevice(isAp: Boolean, security: String, akms: String, mac: String = "10:3c:59:c3:d3:48"): SniffedDevices.Device {
        val cols = (listOf(mac, if (isAp) 1 else 2, 40, 0, 0, 0, "-60", "6", "", "", "0",
            if (isAp) "" else "10:3c:59:c3:d3:48", "", "", "", 10, 100) +
            List(8) { "" } + "no" + listOf(security, akms, "", "", "") + "0")
        return SniffedDevices.parse(cols.joinToString("\t")).single()
    }

    @Test
    fun `saeAp finds the WPA3 AP by akm`() {
        val sae = secDevice(isAp = true, security = "RSN", akms = "SAE")
        assertEquals(sae.mac, LuckyShotUi.saeAp(listOf(sae), listOf(sae.mac))?.mac)
    }

    @Test
    fun `saeAp finds the WPA3 AP by security field`() {
        val sae = secDevice(isAp = true, security = "RSN SAE", akms = "")
        assertEquals(sae.mac, LuckyShotUi.saeAp(listOf(sae), listOf(sae.mac))?.mac)
    }

    @Test
    fun `saeAp ignores WPA2-PSK rows`() {
        val psk = secDevice(isAp = true, security = "RSN", akms = "PSK")
        assertEquals(null, LuckyShotUi.saeAp(listOf(psk), listOf(psk.mac)))
    }

    @Test
    fun `saeAp only for the asked macs`() {
        val sae = secDevice(isAp = true, security = "RSN", akms = "SAE")
        assertEquals(null, LuckyShotUi.saeAp(listOf(sae), listOf("60:8d:26:1d:20:5e")))
    }

    /** 🧲 The karma salt chain (plan Task 7): a caught pair's AP is our
     *  FAKE BSSID — no device row, no beacon — so the client-keyed catch
     *  map is the only salt source that works. */
    @Test
    fun `keySsid names the network a handshake belongs to`() {
        // A caught client: the lured network, from the catch map.
        assertEquals(
            "net-b",
            LuckyShotUi.keySsid(device(handshakes = mapOf("02:11:22:33:44:55" to (SniffedDevices.HS_M1 or SniffedDevices.HS_M2))),
                apSsids = emptyMap(),
                karmaSsids = mapOf("fe:ab:1c:4e:cc:e1" to "net-b")),
        )
        // A normal client: the AP row's SSID for the pair's AP.
        assertEquals(
            "lykers",
            LuckyShotUi.keySsid(device(handshakes = mapOf("04:a2:22:68:ac:c4" to (SniffedDevices.HS_M1 or SniffedDevices.HS_M2))),
                apSsids = mapOf("04:a2:22:68:ac:c4" to "lykers"),
                karmaSsids = emptyMap()),
        )
        // No idea: empty.
        assertEquals(
            "",
            LuckyShotUi.keySsid(device(handshakes = emptyMap()), apSsids = emptyMap(), karmaSsids = emptyMap()),
        )
    }

    @Test
    fun `karmaSalt prefers the caught client's ssid`() {
        assertEquals(
            "net-b",
            LuckyShotUi.karmaSalt("06:00:00:00:00:02",
                mapOf("06:00:00:00:00:02" to "net-b"), rowSsid = ""),
        )
        // No catch record -> the row's SSID as before.
        assertEquals("lykers", LuckyShotUi.karmaSalt("06:00:00:00:00:02", emptyMap(), rowSsid = "lykers"))
        // A catch record for a different client does not leak in.
        assertEquals("lykers", LuckyShotUi.karmaSalt("06:00:00:00:00:03",
            mapOf("06:00:00:00:00:02" to "net-b"), rowSsid = "lykers"))
    }

    @Test
    fun `a real-ap pair never takes the karma salt`() {
        // The same client has both a karma catch (fake BSSID) and a complete
        // pair with the REAL AP: the real pair must salt with the resolved
        // SSID — from the row OR from its beacons (no row at all).
        assertEquals(
            "lykers",
            LuckyShotUi.karmaSalt("06:00:00:00:00:02",
                mapOf("06:00:00:00:00:02" to "net-b"), rowSsid = "lykers"),
        )
        // The fake-BSSID pair of the same client still takes the catch.
        assertEquals(
            "net-b",
            LuckyShotUi.karmaSalt("06:00:00:00:00:02",
                mapOf("06:00:00:00:00:02" to "net-b"), rowSsid = ""),
        )
    }

    @Test
    fun `replay karma ssids parse and unescape from the log lines`() {
        val lines = listOf(
            """{"at_ms":1,"event":"karma_start","details":"ssid=Agency%20Net channel=6 our=02:11:22:33:44:55"}""",
            """{"at_ms":2,"event":"karma_client","details":"mac=06:00:00:00:00:02 ssid=Agency%20Net pair=1"}""",
            """{"at_ms":3,"event":"karma_stop","details":"reason=user pairs=1 clients=1"}""",
            """{"at_ms":4,"event":"luckyshot","details":"ap=02:11:22:33:44:55 ssid=other result=noluck"}""",
        )
        assertEquals(mapOf("06:00:00:00:00:02" to "Agency Net"), LuckyShotUi.replayKarmaSsids(lines))
    }

    @Test
    fun `json string field decodes control escapes and survives corrupt hex`() {
        assertEquals("a\tb", LuckyShotUi.jsonStringField("""{"d":"a	b"}""", "d"))
        assertEquals("a\nb", LuckyShotUi.jsonStringField("""{"d":"a
b"}""", "d"))
        assertEquals("NET=5G", LuckyShotUi.jsonStringField("""{"d":"NET\u003d5G"}""", "d"))
        // A truncated \u sequence is a corrupt line, not a crash.
        assertEquals(null, LuckyShotUi.jsonStringField("""{"d":"NET\u00"}""", "d"))
    }

    @Test
    fun `replay karma ssids parse the REAL uploaded mission lines`() {
        // Verbatim from the maintainer's karma ride (mission 8bd10686,
        // 2027-01-02 upload) — the \u003d escaping is Gson's, the
        // user's own data pins the whole chain (user 2027-01-02: "have
        // them stated explicitly from the uploaded data").
        val lines = java.io.File(
            System.getProperty("user.dir") ?: ".",
        ).resolve("src/test/resources/karma-real-lines.txt").readLines().filter { it.isNotBlank() }
        assertEquals(3, lines.size)
        assertEquals(
            mapOf("26:fd:34:0f:57:b4" to "WLAN-584065"),
            LuckyShotUi.replayKarmaSsids(lines),
        )
    }

    @Test
    fun `replay karma ssids decode gson json escapes`() {
        // Gson writes '=' inside string values as \u003d (AGENTS.md: decode
        // JSON lines, never regex raw log bytes) — the SSID "NET=5G" must
        // survive, and the trailing quote hack must not either.
        val lines = listOf(
            """{"at_ms":2,"event":"karma_client","details":"mac=06:00:00:00:00:02 ssid=NET\u003d5G pair=1"}""",
        )
        assertEquals(mapOf("06:00:00:00:00:02" to "NET=5G"), LuckyShotUi.replayKarmaSsids(lines))
    }
}
