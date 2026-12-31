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
}
