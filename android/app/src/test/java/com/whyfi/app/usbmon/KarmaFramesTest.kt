package com.whyfi.app.usbmon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** 🧲 Karma responder frames (plan Task 1): probe response, open-auth
 *  response, association response, and the AP side of the 4-way (M1 and
 *  the garbage M3 that makes the client retry). Byte-exact pins — these
 *  are the frames a real client must accept. */
class KarmaFramesTest {

    private val our = byteArrayOf(0x02, 0, 0, 0, 0, 1)   // 02:00:00:00:00:01
    private val client = byteArrayOf(0x06, 0, 0, 0, 0, 2) // 06:00:00:00:00:02
    private val anonce = ByteArray(32) { (it * 7 and 0xff).toByte() }
    private val hex = { b: ByteArray -> b.joinToString("") { "%02x".format(it) } }

    @Test
    fun `rsn ie is the wpa2-psk ccmp suite`() {
        // Element 48, len 18: version 1, group CCMP, 1x pairwise CCMP,
        // 1x AKM PSK, capabilities 0 (no PMF bit — SAE clients stay away).
        assertEquals(
            "30140100000fac040100000fac040100000fac020000",
            hex(KarmaFrames.rsnPskIe()),
        )
    }

    @Test
    fun `probe response addresses the client and carries ssid plus rsn`() {
        val f = KarmaFrames.probeResp(our, client, "lykers", KarmaFrames.rsnPskIe(), seq = 5)
        assertEquals("5000", hex(f.copyOfRange(0, 2)))
        assertArrayEquals(client, f.copyOfRange(4, 10))   // addr1
        assertArrayEquals(our, f.copyOfRange(10, 16))     // addr2
        assertArrayEquals(our, f.copyOfRange(16, 22))     // addr3 (BSSID)
        assertEquals("5000", hex(f.copyOfRange(22, 24)))  // seq 5: 5<<4
        // Fixed params at 24: TSF 8, beacon interval 100 LE, capability ESS+privacy.
        assertArrayEquals(ByteArray(8), f.copyOfRange(24, 32))
        assertEquals("6400", hex(f.copyOfRange(32, 34)))
        assertEquals("1100", hex(f.copyOfRange(34, 36)))
        // SSID IE right after the fixed params, then rates, then the RSN IE verbatim.
        assertEquals(0, f[36].toInt())
        assertEquals(6, f[37].toInt())
        assertArrayEquals("lykers".toByteArray(), f.copyOfRange(38, 44))
        assertArrayEquals(KarmaFrames.rsnPskIe(), f.copyOfRange(f.size - 22, f.size))
    }

    @Test
    fun `auth response is open alg seq 2 status 0`() {
        val f = KarmaFrames.authResp(our, client, seq = 1)
        assertEquals("b000", hex(f.copyOfRange(0, 2)))
        assertArrayEquals(client, f.copyOfRange(4, 10))
        assertArrayEquals(our, f.copyOfRange(10, 16))
        assertEquals("000002000000", hex(f.copyOfRange(24, 30)))
    }

    @Test
    fun `assoc response grants status 0 and the aid`() {
        val f = KarmaFrames.assocResp(our, client, aid = 3, seq = 2)
        assertEquals("1000", hex(f.copyOfRange(0, 2)))
        assertEquals("1100", hex(f.copyOfRange(24, 26)))  // ESS + privacy
        assertEquals("0000", hex(f.copyOfRange(26, 28)))  // status 0
        assertEquals("0300", hex(f.copyOfRange(28, 30)))   // AID 3 LE
        assertEquals(1, f[30].toInt())                     // supported rates IE
    }

    @Test
    fun `m1 is a fromds eapol-key with our anonce and no mic`() {
        val replay = 0x1122334455667788L
        val f = KarmaFrames.m1(our, client, anonce, replay, seq = 7)
        assertEquals("0802", hex(f.copyOfRange(0, 2)))     // data, FromDS
        assertArrayEquals(client, f.copyOfRange(4, 10))
        assertArrayEquals(our, f.copyOfRange(10, 16))
        assertEquals("7000", hex(f.copyOfRange(22, 24)))   // seq 7: 7<<4
        assertEquals("aaaa03000000888e", hex(f.copyOfRange(24, 32)))
        val e = f.copyOfRange(32, f.size)
        assertEquals(2, e[0].toInt())                       // EAPOL version 2
        assertEquals(3, e[1].toInt())                       // EAPOL-Key
        val bodyLen = ((e[2].toInt() and 0xff) shl 8) or (e[3].toInt() and 0xff)
        assertEquals(e.size - 4, bodyLen)
        assertEquals(2, e[4].toInt())                       // descriptor: RSN
        assertEquals("008a", hex(e.copyOfRange(5, 7)))     // pairwise + ack
        assertEquals("0010", hex(e.copyOfRange(7, 9)))      // key len 16 (CCMP)
        assertEquals("1122334455667788", hex(e.copyOfRange(9, 17)))  // replay
        assertArrayEquals(anonce, e.copyOfRange(17, 49))   // ANonce
        assertArrayEquals(ByteArray(32), e.copyOfRange(49, 81))      // IV+RSC+KeyID
        assertArrayEquals(ByteArray(16), e.copyOfRange(81, 97))      // MIC empty
        assertEquals("0000", hex(e.copyOfRange(97, 99)))   // key data len 0
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an ssid over 32 bytes is refused`() {
        KarmaFrames.probeResp(our, client, "x".repeat(33), KarmaFrames.rsnPskIe(), seq = 1)
    }

    @Test
    fun `m3 carries a zero mic so the client fails and retries`() {
        val f = KarmaFrames.m3(our, client, anonce, 2L, seq = 8)
        val e = f.copyOfRange(32, f.size)
        assertEquals("13ca", hex(e.copyOfRange(5, 7)))     // pairwise+ack+mic+secure+enc
        assertArrayEquals(anonce, e.copyOfRange(17, 49))
        assertArrayEquals(ByteArray(16), e.copyOfRange(81, 97))      // garbage MIC
        assertEquals("0000", hex(e.copyOfRange(97, 99)))
    }

    /** The load-bearing pin (plan Task 4 Step 0): our recorded M1 (with the
     *  4 zero FCS bytes karmaSend appends) plus the client's over-the-air
     *  M2 must extract as a crackable pair through LuckyShot itself — TX
     *  does not loop back over the air (the lykers kick bench), so the
     *  recorded frame IS our half of the pair. */
    @Test
    fun `a recorded m1 plus an over-the-air m2 extracts as a pair`() {
        val anonce = ByteArray(32) { (it * 3 and 0xff).toByte() }
        val snonce = ByteArray(32) { (it * 5 + 1 and 0xff).toByte() }
        val mic = ByteArray(16) { (it + 9).toByte() }
        val m1 = KarmaFrames.m1(our, client, anonce, 1L, seq = 4) + ByteArray(4)  // + FCS
        // The client's M2: a ToDS data frame carrying EAPOL-Key 0x010a.
        val e = ByteArray(99)
        e[0] = 2; e[1] = 3
        e[2] = 0; e[3] = 95
        e[4] = 2
        e[5] = 0x01; e[6] = 0x0a
        e[7] = 0; e[8] = 0x10
        snonce.copyInto(e, 17)
        mic.copyInto(e, 81)
        val m2 = ByteArray(24) + byteArrayOf(0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0, 0x88.toByte(), 0x8e.toByte()) + e + ByteArray(4)
        m2[0] = 0x08; m2[1] = 0x01  // data, ToDS
        client.copyInto(m2, 10); our.copyInto(m2, 4); our.copyInto(m2, 16)
        // Classic-LE pcap, DLT 105, like whyfiusb writes.
        val out = java.io.ByteArrayOutputStream()
        val h = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.putInt(0xa1b2c3d4.toInt()); h.putShort(2); h.putShort(4); h.putInt(0); h.putInt(0); h.putInt(65535); h.putInt(105)
        out.write(h.array())
        for (f in listOf(m1, m2)) {
            val rec = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            rec.putInt(1); rec.putInt(0); rec.putInt(f.size); rec.putInt(f.size)
            out.write(rec.array()); out.write(f)
        }
        val hs = LuckyShot.extractHandshakes(out.toByteArray())
        assertEquals(1, hs.size)
        assertEquals("06:00:00:00:00:02", hs[0].client)
        assertEquals("02:00:00:00:00:01", hs[0].ap)
        assertArrayEquals(anonce, hs[0].anonce)
        assertArrayEquals(snonce, hs[0].snonce)
        assertArrayEquals(mic, hs[0].mic)
    }

    /** The drain-side parsers (plan Task 5): frames come back from
     *  karmaEvents() as "kind<TAB>hex" — these turn them into Karma.In
     *  events. Round-trips against the builders where one exists. */
    @Test
    fun `transmitter is addr2 colon formatted`() {
        // The builders' frames are OURS (transmitter = our MAC); the drain
        // feeds these parsers the CLIENT's frames, whose addr2 is the client.
        assertEquals("02:00:00:00:00:01", KarmaFrames.transmitter(KarmaFrames.m1(our, client, anonce, 1L, seq = 1)))
        assertEquals("02:00:00:00:00:01", KarmaFrames.transmitter(KarmaFrames.authResp(our, client, seq = 1)))
    }

    @Test
    fun `probe ssid parses from the ie after the mgmt header`() {
        val f = ByteArray(24) + byteArrayOf(0, 6) + "lykers".toByteArray() + byteArrayOf(1, 8, 0x82.toByte())
        f[0] = 0x40
        client.copyInto(f, 10)
        assertEquals("lykers", KarmaFrames.probeSsid(f))
    }

    @Test
    fun `blank probe ssid parses to empty`() {
        val f = ByteArray(24) + byteArrayOf(0, 0) + byteArrayOf(1, 8, 0x82.toByte())
        assertEquals("", KarmaFrames.probeSsid(f))
    }

    @Test
    fun `assoc ssid parses after the fixed capability and listen fields`() {
        val f = ByteArray(24) + byteArrayOf(0x01, 0, 0x0a, 0) +  // cap + listen
            byteArrayOf(0, 6) + "lykers".toByteArray()
        f[0] = 0x00
        client.copyInto(f, 10)
        assertEquals("lykers", KarmaFrames.assocSsid(f))
    }

    @Test
    fun `reassoc ssid parses after its longer fixed part`() {
        val f = ByteArray(24) + ByteArray(10) +  // cap + listen + current AP (6)
            byteArrayOf(0, 6) + "lykers".toByteArray()
        f[0] = 0x20
        client.copyInto(f, 10)
        assertEquals("lykers", KarmaFrames.assocSsid(f))
    }

    @Test
    fun `m2 detection handles the qos header like the native gate`() {
        // A QoS data frame carries 2 extra header bytes before the LLC/SNAP —
        // the C++ gate computes the offset, the Kotlin parser must too
        // (security review: gate-vs-consumer differential).
        val e = ByteArray(99)
        e[0] = 2; e[1] = 3; e[2] = 0; e[3] = 95; e[4] = 2
        e[5] = 0x01; e[6] = 0x0a
        val f = ByteArray(24 + 2 + 8 + 99)
        f[0] = 0x88.toByte(); f[1] = 0x01   // QoS data, ToDS
        client.copyInto(f, 10); our.copyInto(f, 4); our.copyInto(f, 16)
        val llc = byteArrayOf(0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0, 0x88.toByte(), 0x8e.toByte())
        llc.copyInto(f, 26)
        e.copyInto(f, 34)
        org.junit.Assert.assertTrue(KarmaFrames.isEapolM2(f))
    }

    @Test
    fun `a non-utf8 ssid fails closed`() {
        // Bytes that are not valid UTF-8 cannot round-trip: answering with
        // a re-encoded String would lure the client to a DIFFERENT SSID and
        // salt the crack wrongly — blank (ignored) instead.
        val f = ByteArray(24) + byteArrayOf(0, 4, 'l'.toByte(), 'y'.toByte(), 0xff.toByte().toInt().toByte(), 0xfe.toByte().toInt().toByte())
        f[0] = 0x40
        client.copyInto(f, 10)
        assertEquals("", KarmaFrames.probeSsid(f))
    }

    @Test
    fun `m2 detection by key info`() {
        // Our own M1 (ack, no MIC) is not an M2; a mic-carrying client frame is.
        org.junit.Assert.assertFalse(KarmaFrames.isEapolM2(KarmaFrames.m1(our, client, anonce, 1L, seq = 1)))
        org.junit.Assert.assertFalse(KarmaFrames.isEapolM2(KarmaFrames.m3(our, client, anonce, 2L, seq = 2)))
        val e = ByteArray(99)
        e[0] = 2; e[1] = 3; e[2] = 0; e[3] = 95; e[4] = 2
        e[5] = 0x01; e[6] = 0x0a
        val m2 = ByteArray(24) + byteArrayOf(0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0, 0x88.toByte(), 0x8e.toByte()) + e
        m2[0] = 0x08; m2[1] = 0x01
        client.copyInto(m2, 10); our.copyInto(m2, 4)
        org.junit.Assert.assertTrue(KarmaFrames.isEapolM2(m2))
    }
}
