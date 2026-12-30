package com.whyfi.app.usbmon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The 802.11 side of the WPS exchange: association request builders and
 *  response parsers, plus the EAPOL data wrapper. Pure bytes — bench-truth
 *  items (IE contents, capability words) are corrected against the Magenta
 *  AP like the WSC TLV details. */
class WpsFramesTest {

    private val our = "02:11:22:33:44:55".mac()
    private val ap = "10:3c:59:c3:d3:48".mac()
    private fun String.mac() = split(':').map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `auth request builds a subtype-11 open-system frame`() {
        val f = WpsFrames.authReq(our, ap)
        assertEquals(0x0b, (f[0].toInt() and 0xf0) shr 4)  // auth subtype
        assertEquals(0, f[24].toInt() and 0xff)              // algo open, low byte
        assertEquals(1, f[26].toInt() and 0xff)              // seq 1, low byte
        assertEquals(0, f[28].toInt() and 0xff)              // status 0, low byte
        assertArrayEquals(ap, f.sliceArray(4 until 10))
        assertArrayEquals(our, f.sliceArray(10 until 16))
    }

    @Test
    fun `auth response status parses`() {
        assertEquals(0, WpsFrames.authStatus(WpsFrames.authReq(our, ap).let {
            // The AP's reply mirrors our frame with its own addr fields and a
            // status of 0 (success); a refusal carries 1.
            it.copyOf().also { r -> r[10] = ap[0]; r[11] = ap[1]; r[12] = ap[2]; r[28] = 0 }
        }))
        val refused = WpsFrames.authReq(our, ap).copyOf().also { it[28] = 1 }
        assertEquals(1, WpsFrames.authStatus(refused))
        assertNull(WpsFrames.authStatus(ByteArray(10)))  // too short
    }

    @Test
    fun `assoc request carries ssid and a wps ie`() {
        val f = WpsFrames.assocReq(our, ap, "Magenta-AP", ByteArray(16) { 7 })
        assertEquals(0x00, (f[0].toInt() and 0xf0) shr 4)  // assoc req subtype
        val ies = f.sliceArray(24 + 4 until f.size)
        val ssid = Wps.parseTlvs(ies.joinIes())  // not TLVs; walk IEs directly:
        // IE 0 = SSID.
        var i = 0
        var foundSsid = false
        var foundWps = false
        while (i + 2 <= ies.size) {
            val eid = ies[i].toInt() and 0xff
            val len = ies[i + 1].toInt() and 0xff
            if (i + 2 + len > ies.size) break
            if (eid == 0) {
                assertEquals("Magenta-AP", String(ies.sliceArray(i + 2 until i + 2 + len)))
                foundSsid = true
            }
            if (eid == 221 && ies[i + 2] == 0.toByte() && ies[i + 3] == 0x37.toByte() && ies[i + 4] == 0x2a.toByte())
                foundWps = true
            i += 2 + len
        }
        assert(foundSsid)
        assert(foundWps)
    }

    @Test
    fun `assoc response status parses`() {
        val resp = WpsFrames.assocResp(our, ap)
        assertEquals(0x01, (resp[0].toInt() and 0xf0) shr 4)
        assertEquals(0, WpsFrames.assocStatus(resp))
    }

    @Test
    fun `eapol wrapper round trips`() {
        val payload = Wps.eapolEap(Wps.eapWsc(3, Wps.WSC_MSG, byteArrayOf(1, 2), Wps.EAP_RESPONSE))
        val frame = WpsFrames.eapolToAp(payload, our, ap)
        assertEquals(2, (frame[0].toInt() and 0x0c) shr 2)  // data frame
        assertEquals(1, frame[1].toInt() and 0x03)            // ToDS
        assertArrayEquals(ap, frame.sliceArray(4 until 10))     // BSSID
        assertArrayEquals(payload, WpsFrames.eapolPayload(frame))
        assertNull(WpsFrames.eapolPayload(ByteArray(20)))
    }

    private fun ByteArray.joinIes() = this // unused helper kept minimal
}
