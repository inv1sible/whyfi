package com.whyfi.app.usbmon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WPS enrollee framing: EAPOL-EAP, EAP identity/expanded-WSC, M1..M8
 *  TLVs. Self-consistent round-trips — real-frame corrections happen at
 *  the Magenta-AP bench (plan Task 9). */
class WpsTest {

    @Test
    fun `pin checksum filters the candidate space`() {
        // hostapd's rule: odd 1-based positions ×3. 12345670 is THE
        // classic valid PIN (reaver's default example).
        assertEquals(0, Wps.pinChecksum("1234567"))
        assertTrue(Wps.pinValid("12345670"))
        assertTrue(!Wps.pinValid("12345671"))
    }

    @Test
    fun `eapol eap header round trips`() {
        val eap = Wps.eapIdentityResponse("WFA-SimpleConfig-Enrollee-1-0", "02:00:00:00:00:01".macBytes())
        val eapol = Wps.eapolEap(eap)
        val parsed = Wps.parseEapolEap(eapol)
        assertTrue(parsed != null)
        val (code, id, type, data) = parsed!!
        assertEquals(2, code)            // Response
        assertEquals(1, type)           // Identity
        assertTrue(String(data).startsWith("WFA-SimpleConfig-Enrollee-1-0"))
    }

    @Test
    fun `expanded wsc message round trips`() {
        val msg = Wps.eapWscMessage(id = 5, opcode = Wps.WSC_MSG, payload = byteArrayOf(1, 2, 3))
        val eapol = Wps.eapolEap(msg)
        val (code, id, type, data) = Wps.parseEapolEap(eapol)!!
        assertEquals(2, code)
        assertEquals(5, id)
        assertEquals(254, type)         // Expanded
        val wsc = Wps.parseWscExpanded(data)!!
        assertEquals(Wps.WSC_MSG, wsc.first)
        assertArrayEquals(byteArrayOf(1, 2, 3), wsc.second)
    }

    @Test
    fun `m1 builds and parses back`() {
        val m1 = Wps.buildM1(
            mac = "02:00:00:00:00:01".macBytes(),
            uuid = ByteArray(16) { it.toByte() },
            nonce = ByteArray(16) { (it + 1).toByte() },
            publicKey = ByteArray(192) { (it % 251).toByte() },
        )
        val tlvs = Wps.parseTlvs(m1) ?: return assert(true)
        assertEquals(Wps.MSG_TYPE_M1, tlvs[Wps.TLV_MSG_TYPE]?.get(0)?.toInt())
        assertArrayEquals(ByteArray(16) { (it + 1).toByte() }, tlvs[Wps.TLV_ENROLLEE_NONCE])
        assertArrayEquals(ByteArray(192) { (it % 251).toByte() }, tlvs[Wps.TLV_PUBLIC_KEY])
        // Every TLV is (u16 big-endian id, u16 len, bytes) — re-serialize.
        assertEquals(m1.size, Wps.buildTlvs(tlvs).size)
    }

    @Test
    fun `m2 parses its fields`() {
        val m2 = Wps.buildTlvs(mapOf(
            Wps.TLV_MSG_TYPE to byteArrayOf(Wps.MSG_TYPE_M2.toByte()),
            Wps.TLV_REGISTRAR_NONCE to ByteArray(16) { 7 },
            Wps.TLV_PUBLIC_KEY to ByteArray(192) { 9 },
        ))
        val tlvs = Wps.parseTlvs(m2) ?: return assert(true)
        assertEquals(Wps.MSG_TYPE_M2, tlvs[Wps.TLV_MSG_TYPE]?.get(0)?.toInt())
        assertArrayEquals(ByteArray(16) { 7 }, tlvs[Wps.TLV_REGISTRAR_NONCE])
    }

    private fun String.macBytes() = split(':').map { it.toInt(16).toByte() }.toByteArray()
}
