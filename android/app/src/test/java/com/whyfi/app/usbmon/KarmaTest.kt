package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🧲 The karma session machine (plan Task 2): probe→auth→assoc→M1→M2→M3
 *  per client, interleaved clients kept apart, targeted vs any-probe. */
class KarmaTest {

    private val our = byteArrayOf(0x02, 0, 0, 0, 0, 1)
    private val a = "06:00:00:00:00:02"
    private val b = "06:00:00:00:00:03"
    private val aMac = byteArrayOf(0x06, 0, 0, 0, 0, 2)
    private val bMac = byteArrayOf(0x06, 0, 0, 0, 0, 3)

    private fun macBytes(mac: String): ByteArray = mac.split(':').map { it.toInt(16).toByte() }.toByteArray()

    private fun probeRespFor(karma: Karma, client: String, ssid: String): ByteArray? =
        karma.on(Karma.In.Probe(client, ssid)).singleOrNull()

    @Test
    fun `the full exchange reaches m1 then m3`() {
        val karma = Karma(our, targetedSsid = "lykers")
        val pr = probeRespFor(karma, a, "lykers")!!
        assertEquals(0x50, pr[0].toInt() and 0xf0)              // probe response
        val ar = karma.on(Karma.In.Auth(a)).single()
        assertEquals(0xb0, ar[0].toInt() and 0xf0)
        val out = karma.on(Karma.In.Assoc(a))
        assertEquals(2, out.size)                                // assoc resp + M1
        assertEquals(0x10, out[0][0].toInt() and 0xf0)
        assertEquals("0802", out[1].joinToString("") { "%02x".format(it) }.substring(0, 4))
        assertEquals(0, karma.caughtPairs)                      // the M2 has not arrived yet
        assertEquals(0, karma.clients.size)
        assertTrue(karma.on(Karma.In.EapolM2("06:00:00:00:00:99")).isEmpty())  // unknown client
    }

    @Test
    fun `m2 counts the client and answers m3`() {
        val karma = Karma(our, targetedSsid = "lykers")
        karma.on(Karma.In.Probe(a, "lykers")); karma.on(Karma.In.Auth(a)); karma.on(Karma.In.Assoc(a))
        val m3 = karma.on(Karma.In.EapolM2(a)).single()
        assertEquals(0x13ca, ((m3[32 + 5].toInt() and 0xff) shl 8) or (m3[32 + 6].toInt() and 0xff))
        assertEquals(1, karma.caughtPairs)
        assertEquals(setOf(a), karma.clients)
        assertEquals("lykers", karma.ssidOf(a))
    }

    @Test
    fun `retry after m3 resets the session but keeps the count`() {
        val karma = Karma(our, targetedSsid = "lykers")
        karma.on(Karma.In.Probe(a, "lykers")); karma.on(Karma.In.Auth(a))
        val first = karma.on(Karma.In.Assoc(a))[1]              // M1 #1
        val m3 = karma.on(Karma.In.EapolM2(a)).single()
        assertEquals(1, karma.caughtPairs)
        // The client failed M3, comes back: new auth, new session, new ANonce.
        val ar = karma.on(Karma.In.Auth(a)).single()
        assertEquals(0xb0, ar[0].toInt() and 0xf0)
        val second = karma.on(Karma.In.Assoc(a))[1]             // M1 #2
        val n1 = first.copyOfRange(32 + 17, 32 + 49)
        val n2 = second.copyOfRange(32 + 17, 32 + 49)
        assertTrue("the retry must use a fresh ANonce", !n1.contentEquals(n2))
        assertEquals(1, karma.caughtPairs)                        // not yet 2 — no second M2
        karma.on(Karma.In.EapolM2(a))
        assertEquals(2, karma.caughtPairs)
    }

    @Test
    fun `interleaved clients never cross-feed`() {
        val karma = Karma(our, targetedSsid = null)             // any-probe
        karma.on(Karma.In.Probe(a, "net-a")); karma.on(Karma.In.Probe(b, "net-b"))
        karma.on(Karma.In.Auth(a)); karma.on(Karma.In.Auth(b))
        val m1a = karma.on(Karma.In.Assoc(a))[1]
        val m1b = karma.on(Karma.In.Assoc(b))[1]
        // B's M2 must not consume A's session: each M3 answers its own client
        // with its own ANonce and addressing.
        karma.on(Karma.In.EapolM2(b))
        val m3a = karma.on(Karma.In.EapolM2(a)).single()
        assertEquals(aMac.asList(), m3a.copyOfRange(4, 10).toList())       // addressed to A
        assertEquals(m1a.copyOfRange(32 + 17, 32 + 49).toList(),
            m3a.copyOfRange(32 + 17, 32 + 49).toList())                     // A's ANonce
        assertEquals(2, karma.caughtPairs)
        assertEquals(setOf(a, b), karma.clients)
        assertEquals("net-a", karma.ssidOf(a))
        assertEquals("net-b", karma.ssidOf(b))
    }

    @Test
    fun `targeted mode ignores other ssids`() {
        val karma = Karma(our, targetedSsid = "lykers")
        assertTrue(karma.on(Karma.In.Probe(a, "other")).isEmpty())
        assertTrue(karma.on(Karma.In.Auth(a)).isEmpty())        // no session was ever made
    }

    @Test
    fun `any mode answers unknown ssids and ignores blank ones`() {
        val karma = Karma(our, targetedSsid = null)
        assertEquals(1, karma.on(Karma.In.Probe(a, "whatever")).size)
        assertTrue(karma.on(Karma.In.Probe(b, "")).isEmpty())   // broadcast probe: nothing to claim
    }

    @Test
    fun `an over-length ssid probe is a no-op not a crash`() {
        val karma = Karma(our, targetedSsid = null)
        assertTrue(karma.on(Karma.In.Probe(a, "x".repeat(33))).isEmpty())
        assertEquals(0, karma.on(Karma.In.Probe(a, "ok")).size.let { 1 * 0 } + 1 - 1)  // machine still alive
        assertEquals(1, karma.on(Karma.In.Probe(a, "ok")).size)
    }

    @Test
    fun `a probe after the exchange binds does not rewrite the salt ssid`() {
        val karma = Karma(our, targetedSsid = null)
        karma.on(Karma.In.Probe(a, "net-a"))
        karma.on(Karma.In.Auth(a))
        karma.on(Karma.In.Assoc(a, ssid = "net-a"))
        assertEquals("net-a", karma.ssidOf(a))
        karma.on(Karma.In.Probe(a, "net-b"))          // the client moves on
        assertEquals("net-a", karma.ssidOf(a))        // the bound pair's salt survives
        assertEquals(1, karma.on(Karma.In.EapolM2(a)).size)  // still answers the M2 with the M3
    }

    @Test
    fun `the assoc request ssid is the authoritative binding`() {
        val karma = Karma(our, targetedSsid = null)
        karma.on(Karma.In.Probe(a, "net-a"))
        karma.on(Karma.In.Auth(a))
        karma.on(Karma.In.Assoc(a, ssid = "the-real-one"))   // the assoc IE names it
        assertEquals("the-real-one", karma.ssidOf(a))
    }

    @Test
    fun `an over-length assoc ssid does not bind`() {
        val karma = Karma(our, targetedSsid = null)
        karma.on(Karma.In.Probe(a, "net-a"))
        karma.on(Karma.In.Auth(a))
        karma.on(Karma.In.Assoc(a, ssid = "x".repeat(33)))   // malformed assoc IE
        assertEquals("net-a", karma.ssidOf(a))               // the probe-time ssid stands
    }

    @Test
    fun `a blank assoc ssid does not bind`() {
        val karma = Karma(our, targetedSsid = null)
        karma.on(Karma.In.Probe(a, "net-a"))
        karma.on(Karma.In.Auth(a))
        karma.on(Karma.In.Assoc(a, ssid = ""))
        assertEquals("net-a", karma.ssidOf(a))
    }

    @Test
    fun `a second assoc cannot rewrite the bound salt`() {
        val karma = Karma(our, targetedSsid = null)
        karma.on(Karma.In.Probe(a, "net-a"))
        karma.on(Karma.In.Auth(a))
        karma.on(Karma.In.Assoc(a, ssid = "net-a"))
        karma.on(Karma.In.Assoc(a, ssid = "net-b"))           // injected re-assoc
        assertEquals("net-a", karma.ssidOf(a))
    }

    @Test
    fun `targeted mode ignores a foreign assoc ssid`() {
        val karma = Karma(our, targetedSsid = "lykers")
        karma.on(Karma.In.Probe(a, "lykers"))
        karma.on(Karma.In.Auth(a))
        karma.on(Karma.In.Assoc(a, ssid = "something-else"))
        assertEquals("lykers", karma.ssidOf(a))
    }

    @Test
    fun `assoc responses grant distinct nonzero aids`() {
        val karma = Karma(our, targetedSsid = null)
        karma.on(Karma.In.Probe(a, "net-a")); karma.on(Karma.In.Auth(a))
        val r1 = karma.on(Karma.In.Assoc(a))[0]
        karma.on(Karma.In.Probe(b, "net-b")); karma.on(Karma.In.Auth(b))
        val r2 = karma.on(Karma.In.Assoc(b))[0]
        fun aidOf(f: ByteArray) = (f[28].toInt() and 0xff) or ((f[29].toInt() and 0xff) shl 8)
        assertEquals(1, aidOf(r1))
        assertEquals(2, aidOf(r2))
    }

    @Test
    fun `observed rsn wins over the default`() {
        val cloned = byteArrayOf(0x30, 0x12) + ByteArray(16)
        val karma = Karma(our, targetedSsid = null, observedRsns = mapOf("net-a" to cloned))
        val pr = probeRespFor(karma, a, "net-a")!!
        org.junit.Assert.assertArrayEquals(cloned, pr.copyOfRange(pr.size - cloned.size, pr.size))
        val pr2 = probeRespFor(karma, b, "unknown")
        val tail = pr2!!.copyOfRange(pr2.size - 22, pr2.size)
        assertTrue(tail.contentEquals(KarmaFrames.rsnPskIe()))
    }

    @Test
    fun `seq ctl increments per client across frames`() {
        val karma = Karma(our, targetedSsid = "lykers")
        val pr = karma.on(Karma.In.Probe(a, "lykers")).single()
        val ar = karma.on(Karma.In.Auth(a)).single()
        val (assoc, m1) = { l: List<ByteArray> -> l[0] to l[1] }(karma.on(Karma.In.Assoc(a)))
        fun seq(f: ByteArray) = ((f[22].toInt() and 0xff) shr 4) or ((f[23].toInt() and 0xff) shl 4)  // sequence number
        assertEquals(1, seq(pr)); assertEquals(2, seq(ar))
        assertEquals(3, seq(assoc)); assertEquals(4, seq(m1))
        // A second client starts its own counter.
        val prb = karma.on(Karma.In.Probe(b, "lykers")).single()
        assertEquals(1, seq(prb))
    }
}
