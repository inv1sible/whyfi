package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Handshake-harvest TSV columns and the Device completeness helpers
 *  (docs/superpowers/specs/2026-12-30-handshake-harvest-design.md). */
class SniffedDevicesHandshakeTest {

    private val ap = "10:3c:59:c3:d3:48"

    /** Old columns (incl. annCh at 31), then the new pairs/pmkids columns. */
    private fun line(pairs: String = "", pmkids: String = ""): String =
        (listOf("fe:ab:1c:4e:cc:e1", 2, 40, 0, 0, 0, "-60", "6", "", "", "0", ap,
            "", "", "", 10, 100) + List(14) { "" } + "0" + listOf(pairs, pmkids))
            .joinToString("\t")

    @Test
    fun `partial mask maps to ap and reports partial`() {
        // M1|M3 only (what the Cafe Hahn capture looked like before M2/M3
        // were classified) — EAPOL seen, nothing crackable.
        val d = SniffedDevices.parse(line(pairs = "$ap:5")).single()
        assertEquals(mapOf(ap to 0x05), d.handshakes)
        assertTrue(d.hasPartialHandshake)
        assertFalse(d.hasCompleteHandshake)
    }

    @Test
    fun `m1 and m2 mask is complete`() {
        val d = SniffedDevices.parse(line(pairs = "$ap:3")).single()
        assertTrue(d.hasCompleteHandshake)
        assertFalse(d.hasPartialHandshake)
    }

    @Test
    fun `m2 and m3 mask is complete without m1`() {
        val d = SniffedDevices.parse(line(pairs = "$ap:${SniffedDevices.HS_M2 or SniffedDevices.HS_M3}")).single()
        assertTrue(d.hasCompleteHandshake)
    }

    @Test
    fun `pmkid column maps to ap`() {
        val d = SniffedDevices.parse(line(pairs = "$ap:1", pmkids = "$ap:11223344556677889900aabbccddeeff")).single()
        assertEquals("11223344556677889900aabbccddeeff", d.pmkids[ap])
    }

    @Test
    fun `old format without the new columns parses with no handshakes`() {
        val old = listOf("fe:ab:1c:4e:cc:e1", 2, 40, 0, 0, 0, "-60", "6", "", "", "0", ap,
            "", "", "", 10, 100).joinToString("\t")
        val d = SniffedDevices.parse(old).single()
        assertTrue(d.handshakes.isEmpty())
        assertTrue(d.pmkids.isEmpty())
        assertFalse(d.hasPartialHandshake)
        assertFalse(d.hasCompleteHandshake)
    }

    @Test
    fun `two aps track separately and one complete pair wins`() {
        val other = "96:2a:6f:e6:91:1d"
        val d = SniffedDevices.parse(line(pairs = "$ap:2,$other:3")).single()
        assertEquals(mapOf(ap to SniffedDevices.HS_M2, other to 0x03), d.handshakes)
        assertTrue(d.hasCompleteHandshake)
    }

    @Test
    fun `group-key frames never entered the mask`() {
        // The classifier (EapolKey.h) returns 0 for group-key messages, so a
        // mask only ever carries pairwise bits; 0x02 here means M2 alone.
        val d = SniffedDevices.parse(line(pairs = "$ap:2")).single()
        assertFalse(d.hasCompleteHandshake)
        assertTrue(d.hasPartialHandshake)
    }
}
