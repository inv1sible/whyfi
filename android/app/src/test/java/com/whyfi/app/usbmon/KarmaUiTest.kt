package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🧲 Karma row marks + result text (plan Task 6). */
class KarmaUiTest {

    /** cols 0..16 fixed, 17..24 empty, 25 wpsLocked, 26..30 security
     *  fields, 31 annCh, 32 pairs — the LuckyShotUiTest layout. */
    private fun device(
        isAp: Boolean, ssid: String, security: String = "", akms: String = "",
        annCh: Int = 0,
    ): SniffedDevices.Device =
        SniffedDevices.parse(
            (listOf(if (isAp) "02:00:00:00:00:01" else "06:00:00:00:00:02", if (isAp) 1 else 2, 40, 0, 0, 0,
                "-60", "6", ssid, "", "0", if (isAp) "" else "02:00:00:00:00:01", "", "", "", 10, 100) +
                List(8) { "" } + "no" + listOf(security, akms, "", "", "") + annCh.toString() + "")
                .joinToString("\t"),
        ).single()

    @Test
    fun `targeted needs ssid channel and no sae`() {
        assertTrue(KarmaUi.eligible(device(isAp = true, ssid = "lykers", security = "RSN", akms = "PSK", annCh = 11), targeted = true))
        assertFalse(KarmaUi.eligible(device(isAp = true, ssid = "", annCh = 11), targeted = true))                     // no SSID to lure as
        assertFalse(KarmaUi.eligible(device(isAp = true, ssid = "lykers", annCh = 0), targeted = true))               // nowhere to hold
        assertFalse(KarmaUi.eligible(device(isAp = true, ssid = "UF-HME", security = "RSN", akms = "SAE", annCh = 48), targeted = true))
        assertFalse(KarmaUi.eligible(device(isAp = true, ssid = "UF-HME", security = "RSN SAE", annCh = 48), targeted = true))
    }

    @Test
    fun `any mode needs only a row`() {
        // Any-probe mode carries its own SSID — the row's facts matter less.
        assertTrue(KarmaUi.eligible(device(isAp = true, ssid = "lykers"), targeted = false))
        assertFalse(KarmaUi.eligible(device(isAp = true, ssid = "UF-HME", akms = "SAE"), targeted = false))
    }

    @Test
    fun `client rows are never the lure`() {
        assertFalse(KarmaUi.eligible(device(isAp = false, ssid = "lykers", annCh = 11), targeted = true))
        assertFalse(KarmaUi.eligible(device(isAp = false, ssid = "lykers"), targeted = false))
    }

    @Test
    fun `result text reports the catch`() {
        assertEquals(
            "Caught 3 pairs from 2 clients — tap 🔑 on the row to crack them.",
            KarmaUi.resultText(com.whyfi.app.scan.KarmaState(ssid = "lykers", channel = 11, pairs = 3, clients = 2)),
        )
        assertEquals(
            "No client bit yet.",
            KarmaUi.resultText(com.whyfi.app.scan.KarmaState(ssid = "lykers", channel = 11)),
        )
    }
}
