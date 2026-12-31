package com.whyfi.app.usbmon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import java.io.ByteArrayOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Test

/** LuckyShot core: EAPOL extraction from a classic PCAP + offline PSK crack.
 *  The synthetic 4-way mirrors the host-validated algorithm
 *  (PBKDF2-HMAC-SHA1 x4096 -> PRF-512 -> KCK -> HMAC-SHA1 over the MIC-zeroed
 *  M2). Layout offsets are pinned again against real frames in Task 4. */
class LuckyShotTest {

    private val ssid = "TestNet"
    private val psk = "correct horse battery staple"
    private val ap = byteArrayOf(0x02, 0, 0, 0, 0, 1)
    private val client = byteArrayOf(0x06, 0, 0, 0, 0, 2)
    private val anonce = ByteArray(32) { it.toByte() }
    private val snonce = ByteArray(32) { (it + 32).toByte() }

    // ---- synthetic 4-way builder (test utility) ----

    private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }
            .doFinal(data)

    private fun cmpB(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val x = a[i].toInt() and 0xff
            val y = b[i].toInt() and 0xff
            if (x != y) return x - y
        }
        return a.size - b.size
    }

    private fun minB(a: ByteArray, b: ByteArray) = if (cmpB(a, b) < 0) a else b
    private fun maxB(a: ByteArray, b: ByteArray) = if (cmpB(a, b) < 0) b else a

    private fun kck(): ByteArray {
        // PBKDF2 is not needed to BUILD the frames: derive PMK via PBKDF2
        // so the whole chain is the real one.
        val pmk = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
            .generateSecret(javax.crypto.spec.PBEKeySpec(psk.toCharArray(), ssid.toByteArray(), 4096, 256))
            .encoded
        val a = minB(ap, client)
        val c = maxB(ap, client)
        val n1 = minB(anonce, snonce)
        val n2 = maxB(anonce, snonce)
        var r = ByteArray(0)
        var i = 0
        while (r.size < 64) {
            // Same 802.11i order as production: label + NUL + seed + counter.
            r += hmacSha1(pmk, "Pairwise key expansion".toByteArray() + byteArrayOf(0) + a + c + n1 + n2 + byteArrayOf(i.toByte()))
            i++
        }
        return r.copyOf(16)
    }

    private fun eapolKey(keyInfo: Int, nonce: ByteArray, mic: ByteArray): ByteArray {
        val body = ByteArray(95)
        body[0] = 2                                   // descriptor
        body[1] = ((keyInfo shr 8) and 0xff).toByte() // key info (big-endian)
        body[2] = (keyInfo and 0xff).toByte()
        body[3] = 0                                   // key length
        // replay counter [3..10] stays zero; the body starts after the 4-byte
        // EAPOL header, so msg offset X sits at body[X - 4].
        nonce.copyInto(body, 17 - 4)                 // nonce  msg[17..48]
        // IV 49..64, RSC 65..72, reserved 73..80 stay zero
        mic.copyInto(body, 81 - 4)                   // MIC    msg[81..96]
        body[93] = 0                                  // key data length
        body[94] = 0
        return byteArrayOf(2, 3) + byteArrayOf(((95 shr 8) and 0xff).toByte(), (95 and 0xff).toByte()) + body
    }

    private fun qosDataFrame(toDs: Boolean, src: ByteArray, dst: ByteArray, payload: ByteArray): ByteArray {
        val fc0 = 0x88.toByte()
        val fc1 = (if (toDs) 0x01 else 0x02).toByte()
        val hdr = ByteArray(26)
        hdr[0] = fc0; hdr[1] = fc1
        dst.copyInto(hdr, 4)
        src.copyInto(hdr, 10)
        dst.copyInto(hdr, 16) // addr3 mirrors the AP
        return hdr + byteArrayOf(
            0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0, 0x88.toByte(), 0x8e.toByte(),
        ) + payload
    }

    private fun pcap(vararg frames: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val h = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.putInt(0xa1b2c3d4.toInt()); h.putShort(2); h.putShort(4); h.putInt(0)
        h.putInt(0); h.putInt(65535); h.putInt(105)
        out.write(h.array())
        for (f in frames) {
            val rec = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            rec.putInt(1); rec.putInt(0); rec.putInt(f.size + 4); rec.putInt(f.size + 4)
            out.write(rec.array())
            out.write(f)
            out.write(byteArrayOf(0, 0, 0, 0)) // FCS
        }
        return out.toByteArray()
    }

    private fun synthetic4Way(): Pair<ByteArray, ByteArray> {
        val m1 = qosDataFrame(toDs = false, src = ap, dst = client, payload = eapolKey(0x008a, anonce, ByteArray(16)))
        val m2Body = eapolKey(0x010a, snonce, ByteArray(16))
        val mic = hmacSha1(kck(), m2Body).copyOf(16)
        val m2BodyMic = eapolKey(0x010a, snonce, mic)
        return m1 to qosDataFrame(toDs = true, src = client, dst = ap, payload = m2BodyMic)
    }

    @Test
    fun `extracts the pair and cracks the known psk`() {
        val (m1, m2) = synthetic4Way()
        val hs = LuckyShot.extractHandshakes(pcap(m1, m2))
        assertEquals(1, hs.size)
        assertEquals("06:00:00:00:00:02", hs[0].client)
        assertEquals("02:00:00:00:00:01", hs[0].ap)
        assertArrayEquals(anonce, hs[0].anonce)
        assertArrayEquals(snonce, hs[0].snonce)
        assertEquals(psk, LuckyShot.crack(hs[0], ssid, sequenceOf("wrong", "also wrong", psk)))
    }

    @Test
    fun `onProgress reports the running count per candidate`() {
        // The intermediate status toast (user 2026-12-31): the crack's
        // progress hook must fire once per candidate with the running
        // count, in order, so "1,000/4,389 tried" is truthful.
        val (m1, m2) = synthetic4Way()
        val h = LuckyShot.extractHandshakes(pcap(m1, m2)).single()
        val seen = mutableListOf<Int>()
        val found = LuckyShot.crack(h, ssid, sequenceOf("", psk, "after"), onProgress = { seen.add(it) })
        assertEquals(psk, found)
        // The empty candidate counts as tried (it is only skipped after the
        // hook fires), and the crack STOPS at the hit — "after" is never
        // reached, so progress never over-reports.
        assertEquals(listOf(1, 2), seen)
    }

    @Test
    fun `wrong candidates yield null`() {
        val (m1, m2) = synthetic4Way()
        val hs = LuckyShot.extractHandshakes(pcap(m1, m2))
        var tried = 0
        val counted = sequenceOf("wrong", "nope").map { tried++; it }
        assertNull(LuckyShot.crack(hs[0], ssid, counted))
        assertEquals(2, tried)
    }

    @Test
    fun `truncated pcap returns earlier pairs without throwing`() {
        val p1 = synthetic4Way()
        val secondClient = byteArrayOf(0x06, 0, 0, 0, 0, 0x42)
        val m3 = qosDataFrame(toDs = false, src = ap, dst = secondClient, payload = eapolKey(0x008a, anonce, ByteArray(16)))
        val full = pcap(p1.first, p1.second, m3)
        // The last record is 16 + frame + 4 bytes; cut 10 into its frame body.
        val cut = full.copyOf(full.size - 14)
        val hs = LuckyShot.extractHandshakes(cut)
        assertEquals(1, hs.size)
        assertEquals("06:00:00:00:00:02", hs[0].client)
    }

    @Test
    fun `m2 without a preceding m1 is not extracted`() {
        // Same-run pairing: a lone M2 has no ANonce — extracting it would
        // pair a wrong (zeroed) ANonce and never verify a correct password.
        val (m1, m2) = synthetic4Way()
        val hs = LuckyShot.extractHandshakes(pcap(m2))
        assertEquals(0, hs.size)
        // With its M1 first, it extracts and cracks.
        val ok = LuckyShot.extractHandshakes(pcap(m1, m2))
        assertEquals(1, ok.size)
        assertEquals(psk, LuckyShot.crack(ok[0], ssid, sequenceOf(psk)))
    }

    @Test
    fun `short eapol frames are skipped not crashed on`() {
        // A truncated-but-classifiable M2 (key info set, but the frame ends
        // before the MIC) must not throw when the nonce/MIC are sliced.
        val body = ByteArray(40) // ends inside the nonce field
        body[0] = 2; body[1] = 0x01; body[2] = 0x0a
        val eapol = byteArrayOf(2, 3, 0, 40) + body
        val hdr = ByteArray(26)
        hdr[0] = 0x88.toByte(); hdr[1] = 0x01.toByte()
        ap.copyInto(hdr, 4); client.copyInto(hdr, 10); ap.copyInto(hdr, 16)
        val frame = hdr + byteArrayOf(
            0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0, 0x88.toByte(), 0x8e.toByte(),
        ) + eapol
        val full = pcap(frame)
        val hs = LuckyShot.extractHandshakes(full)
        assertEquals(0, hs.size)
    }

    @Test
    fun `hc22000 line is well formed and mic zeroed`() {
        val (m1, m2) = synthetic4Way()
        val hs = LuckyShot.extractHandshakes(pcap(m1, m2)).single()
        val line = LuckyShot.hc22000(hs, ssid)
        val f = line.split("*")
        assertEquals("WPA", f[0])
        assertEquals("02", f[1])          // EAPOL (handshake, not PMKID)
        assertEquals("", f[2])            // no PMKID
        assertEquals("020000000001", f[3]) // AP MAC, no colons, lowercase
        assertEquals("060000000002", f[4]) // client MAC
        assertEquals(ssid, String(f[5].chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
        // MIC then nonces then the MIC-zeroed M2; the M2's own MIC field must
        // read as zeros in the export.
        val mic = f[6]
        val m2Hex = f[9]
        assertTrue(mic.isNotEmpty())
        assertEquals(m2Hex.length, hs.m2.size * 2)
        val zeroedMic = m2Hex.substring(81 * 2, 81 * 2 + 32)
        assertEquals("0".repeat(32), zeroedMic)
    }

    @Test
    fun `verifiedPsk only accepts a cached password that still verifies`() {
        val (m1, m2) = synthetic4Way()
        val h = LuckyShot.extractHandshakes(pcap(m1, m2)).single()
        assertEquals(psk, LuckyShot.verifiedPsk(h, ssid, psk))
        assertNull(LuckyShot.verifiedPsk(h, ssid, psk + "x"))
        assertNull(LuckyShot.verifiedPsk(h, ssid, null))
        // Different SSID (PBKDF2 salt) invalidates the cached value.
        assertNull(LuckyShot.verifiedPsk(h, "OtherNet", psk))
    }
}
