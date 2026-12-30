package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins LuckyShot against real captured frames — the five Cafe Hahn Cube 2
 *  messages (M1, M1-retry, M2, M3, M4) the maintainer's Pixel recorded on
 *  2026-12-30, committed as a test resource. The synthetic suite proves the
 *  algorithm; these pin the real-world layout: QoS headers, retry bit,
 *  key data after the MIC, and the MIC offsets exactly where the capture
 *  put them. The real PSK is unknown — crack must return null cleanly. */
class LuckyShotRealFramesTest {

    private fun realPcap(): ByteArray {
        val frames = java.io.File(
            System.getProperty("user.dir") ?: ".",
        ).resolve("src/test/resources/eapol-real-frames.txt")
        val hex = frames.readLines().filter { it.isNotBlank() }
        assertEquals(5, hex.size)
        val out = java.io.ByteArrayOutputStream()
        val h = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.putInt(0xa1b2c3d4.toInt()); h.putShort(2); h.putShort(4); h.putInt(0)
        h.putInt(0); h.putInt(65535); h.putInt(105)
        out.write(h.array())
        for (line in hex) {
            val f = ByteArray(line.length / 2) { i ->
                ((Character.digit(line[2 * i], 16) shl 4) or Character.digit(line[2 * i + 1], 16)).toByte()
            }
            val rec = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            rec.putInt(1); rec.putInt(0); rec.putInt(f.size + 4); rec.putInt(f.size + 4)
            out.write(rec.array())
            out.write(f)
            out.write(byteArrayOf(0, 0, 0, 0)) // FCS (whyfiusb writes frames incl. FCS)
        }
        return out.toByteArray()
    }

    @Test
    fun `real capture yields exactly the cafe hahn pair`() {
        val hs = LuckyShot.extractHandshakes(realPcap())
        assertEquals(1, hs.size)
        assertEquals("fe:ab:1c:4e:cc:e1", hs[0].client)
        assertEquals("10:3c:59:c3:d3:48", hs[0].ap)
        // ANonce/SNonce/MIC straight from the capture (validated on the host
        // against the same frames): any offset slip fails these.
        assertEquals(
            "d04605673211e5c9e5260cd3697fa8b981290dd2f5cd4934adb3e0da0a3f2fc4",
            hs[0].anonce.joinToString("") { "%02x".format(it) },
        )
        assertEquals(
            "091930f3771747f493bec12dc8341d2800253242e015dc050f370ebdc08228cf",
            hs[0].snonce.joinToString("") { "%02x".format(it) },
        )
        assertEquals(
            "837a6bb133a7387b0d3860258ff581fb",
            hs[0].mic.joinToString("") { "%02x".format(it) },
        )
        assertNull(hs[0].pmkid)
    }

    @Test
    fun `unknown psk cracks to null without crashing`() {
        val h = LuckyShot.extractHandshakes(realPcap()).single()
        assertNull(LuckyShot.crack(h, "Cafe Hahn Cube 2", sequenceOf("definitely-not-it")))
        // And the MIC math runs: a candidate that does not verify is simply
        // skipped — SAE/unmatchable MICs land here too.
        assertTrue(h.m2.size > 99)
    }
}
