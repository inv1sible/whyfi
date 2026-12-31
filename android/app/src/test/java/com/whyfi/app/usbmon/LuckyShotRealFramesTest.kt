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

    @Test
    fun `ssidFor reads the SSID from the AP's beacon`() {
        // Real beacon layout (the 2026-12-31 Lyk capture: 1,510 beacons,
        // 0 matched the old filter — the fallback SSID was dead code): a
        // management frame 0x80, transmitter at 10..15, fixed params 12
        // bytes, then the SSID IE at 36. Without it, a lucky shot on a row
        // that lost its SSID cracks with an empty PBKDF2 salt — guaranteed
        // noluck.
        fun beacon(src: ByteArray, ssid: String): ByteArray {
            val f = ByteArray(36)
            f[0] = 0x80.toByte() // version 0, type mgmt, subtype 8 (beacon)
            src.copyInto(f, 10)
            val ie = byteArrayOf(0, ssid.length.toByte()) + ssid.toByteArray()
            return f + ie + ByteArray(4) // + FCS
        }
        fun pcapOf(frames: List<ByteArray>): ByteArray = java.io.ByteArrayOutputStream().let { out ->
            val h = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            h.putInt(0xa1b2c3d4.toInt()); h.putShort(2); h.putShort(4); h.putInt(0); h.putInt(0); h.putInt(65535); h.putInt(105)
            out.write(h.array())
            for (f in frames) {
                val rec = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                rec.putInt(1); rec.putInt(0); rec.putInt(f.size); rec.putInt(f.size)
                out.write(rec.array()); out.write(f)
            }
            out.toByteArray()
        }
        val ap = byteArrayOf(0x04, 0xa2.toByte(), 0x22, 0x68, 0xac.toByte(), 0xc4.toByte())
        val other = byteArrayOf(0x60.toByte(), 0x8d.toByte(), 0x26, 0x1d, 0x20, 0x5e)
        val pcap = pcapOf(listOf(beacon(other, "not-this-one"), beacon(ap, "lykers")))
        assertEquals("lykers", LuckyShot.ssidFor(pcap, "04:a2:22:68:ac:c4"))
        // The first matching beacon wins for each AP.
        assertEquals("not-this-one", LuckyShot.ssidFor(pcap, "60:8d:26:1d:20:5e"))
        // No beacon for this MAC → null, no crash.
        assertNull(LuckyShot.ssidFor(pcap, "cc:d4:2e:39:30:3c"))
    }

    @Test
    fun `cracks the hostapd kernel vector with the real prf`() {
        // The devourer-committed real 4-way (hwsim hostapd <-> wpa_supplicant,
        // passphrase "eapolvectors123"): pins the PRF-512 argument order —
        // label + NUL + seed + counter (final-review finding: LuckyShot's
        // first PRF was counter-first and could never crack a real PSK).
        val m1 = unhex(
            "0203005f02008a0010000000000000000196eecc5b8c602e16e115765ba3bc0394" +
            "11e686d76d271f540ad2a54a92083bf30000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000000000000000000000")
        val m2 = unhex(
            "0103007502010a000000000000000000019d3194745241b8ed255f678f3a871815" +
            "0f8d154681841e9d6e8e50b16874a2230000000000000000000000000000000000" +
            "000000000000000000000000000000972c4d3d9f4010500ceb3833e07209ca0016" +
            "30140100000fac040100000fac040100000fac020000")
        val ap = byteArrayOf(0x02, 0, 0, 0, 0, 0)
        val client = byteArrayOf(0x02, 0, 0, 0, 0x01, 0)
        fun frame(toDs: Boolean, src: ByteArray, dst: ByteArray, eapol: ByteArray): ByteArray {
            val hdr = ByteArray(26)
            hdr[0] = 0x88.toByte()
            hdr[1] = (if (toDs) 0x01 else 0x02).toByte()
            dst.copyInto(hdr, 4); src.copyInto(hdr, 10); dst.copyInto(hdr, 16)
            return hdr + byteArrayOf(0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0, 0x88.toByte(), 0x8e.toByte()) + eapol
        }
        val pcap = java.io.ByteArrayOutputStream().let { out ->
            val h = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            h.putInt(0xa1b2c3d4.toInt()); h.putShort(2); h.putShort(4); h.putInt(0); h.putInt(0); h.putInt(65535); h.putInt(105)
            out.write(h.array())
            for (f in listOf(frame(false, ap, client, m1), frame(true, client, ap, m2))) {
                val rec = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                rec.putInt(1); rec.putInt(0); rec.putInt(f.size + 4); rec.putInt(f.size + 4)
                out.write(rec.array()); out.write(f); out.write(byteArrayOf(0, 0, 0, 0))
            }
            out.toByteArray()
        }
        val hs = LuckyShot.extractHandshakes(pcap)
        assertEquals(1, hs.size)
        assertEquals("eapolvectors123", LuckyShot.crack(hs[0], "eapolvec", sequenceOf("wrong", "eapolvectors123")))
    }

    private fun unhex(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> ((Character.digit(s[2 * i], 16) shl 4) or Character.digit(s[2 * i + 1], 16)).toByte() }
}
