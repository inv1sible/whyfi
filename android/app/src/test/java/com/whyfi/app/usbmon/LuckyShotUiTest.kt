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
}
