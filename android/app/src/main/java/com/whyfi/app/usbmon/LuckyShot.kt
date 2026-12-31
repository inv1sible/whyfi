package com.whyfi.app.usbmon

import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 🔑 Lucky shot (docs/superpowers/specs/2026-12-30-handshake-harvest-design.md):
 * wifite2-style offline PSK recovery on the phone. [extractHandshakes] reads
 * the mission PCAP (classic format, LINKTYPE 105 — frames carry the FCS, as
 * whyfiusb.cpp writes them) for crackable 4-way pairs; [crack] tries a
 * candidate list against the M1/M2 (or M2/M3) material:
 * PBKDF2-HMAC-SHA1 x4096 keyed by the SSID -> PMK, PRF-512 -> PTK, first 16
 * bytes = KCK, HMAC-SHA1 over the MIC-zeroed M2 == the captured MIC.
 * Pure JVM (javax.crypto) — unit-testable without JNI.
 *
 * Keep the layout in sync with EapolKey.h (native side pins the same
 * offsets against real frames).
 */
object LuckyShot {

    /** One crackable 4-way capture (client and AP MACs lowercase, colon'd). */
    data class Handshake(
        val client: String,
        val ap: String,
        val anonce: ByteArray,
        val snonce: ByteArray,
        val mic: ByteArray,
        /** The full EAPOL M2 message, MIC at [MIC_OFFSET]. */
        val m2: ByteArray,
        val pmkid: ByteArray?,
    )

    // EAPOL-Key layout (EapolKey.h keeps the native twin in sync).
    private const val EAPOL_HDR = 4           // version, type, length
    private const val MIC_OFFSET = 81
    private const val MIC_LEN = 16
    private const val NONCE_OFFSET = 17
    private const val NONCE_LEN = 32

    fun extractHandshakes(pcap: ByteArray): List<Handshake> {
        if (pcap.size < 24) return emptyList()
        val hdr = ByteBuffer.wrap(pcap, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
        val magic = hdr.int
        val little = magic == 0xa1b2c3d4.toInt() || magic == 0xa1b23c4d.toInt()
        if (!little && magic != Integer.reverseBytes(0xa1b2c3d4.toInt()) &&
            magic != Integer.reverseBytes(0xa1b23c4d.toInt())) return emptyList()
        // Same-run pairing (the bench no-find report): the M1 that
        // immediately PRECEDES an M2 is its run's M1 — a later M1 from a
        // retry must not steal the slot. Multiple handshakes in one capture
        // pair correctly now.
        var pendingM1: MutableMap<Pair<String, String>, ByteArray>? = null
        var m2: MutableMap<Pair<String, String>, Handshake>? = null
        var m3: MutableMap<Pair<String, String>, ByteArray>? = null // ANonce fallback via M3
        var off = 24
        while (off + 16 <= pcap.size) {
            // ts_sec(0) ts_usec(4) incl_len(8) orig_len(12), little-endian.
            fun u32(i: Int): Int =
                (pcap[i].toInt() and 0xff) or ((pcap[i + 1].toInt() and 0xff) shl 8) or
                    ((pcap[i + 2].toInt() and 0xff) shl 16) or ((pcap[i + 3].toInt() and 0xff) shl 24)
            val incl = u32(off + 8)
            val len = u32(off + 12)
            off += 16
            if (incl != len || incl <= 0 || off + incl > pcap.size) break // truncated tail
            // Copy the record out: a wrapped (offset, length) buffer's
            // ABSOLUTE gets index the whole array, not the subarray.
            val frame = ByteBuffer.wrap(pcap.copyOfRange(off, off + incl))
            off += incl
            val parsed = parseEapol(frame) ?: continue
            val (pair, msg, eapol, client, ap) = parsed
            when (msg) {
                1 -> (pendingM1 ?: mutableMapOf<Pair<String, String>, ByteArray>().also { pendingM1 = it })[pair] = eapol
                2 -> {
                    val p1 = pendingM1?.remove(pair)
                    if (p1 != null) {
                        (m2 ?: mutableMapOf<Pair<String, String>, Handshake>().also { m2 = it })[pair] =
                            Handshake(client, ap, p1.sliceArray(NONCE_OFFSET until NONCE_OFFSET + NONCE_LEN),
                                eapol.sliceArray(NONCE_OFFSET until NONCE_OFFSET + NONCE_LEN),
                                eapol.sliceArray(MIC_OFFSET until MIC_OFFSET + MIC_LEN), eapol, null)
                    }
                }
                3 -> (m3 ?: mutableMapOf<Pair<String, String>, ByteArray>().also { m3 = it })[pair] = eapol
            }
        }
        // m2 entries are same-run M1+M2 pairs (the anonce already in).
        return m2?.values?.toList() ?: emptyList()
    }

    /** A pairwise EAPOL-Key frame, or null. Returns (client-ap pair, msg,
     *  EAPOL bytes, client, ap). */
    private fun parseEapol(frame: ByteBuffer): Five? {
        if (frame.remaining() < 24 + 8 + 9) return null
        val fc0 = frame.get(0).toInt() and 0xff
        val fc1 = frame.get(1).toInt() and 0xff
        if (fc0 and 0x0c != 0x08) return null // not a data frame
        if (fc1 and 0x40 != 0) return null     // protected (never EAPOL)
        val qos = fc0 and 0x80 != 0
        val hdrLen = 24 + (if (fc1 and 0x03 == 0x03) 6 else 0) + (if (qos) 2 else 0) +
            (if (qos && fc1 and 0x80 != 0) 4 else 0)
        val n = frame.remaining() - 4 // strip the FCS
        if (n < hdrLen + 8 + 9) return null
        var i = hdrLen
        var ok = true
        for (b in intArrayOf(0xaa, 0xaa, 0x03, 0x00, 0x00, 0x00, 0x88, 0x8e)) {
            if (frame.get(i).toInt() and 0xff != b) { ok = false; break }
            i++
        }
        if (!ok) return null
        val eapolLen = 4 + (((frame.get(hdrLen + 10).toInt() and 0xff) shl 8) or
            (frame.get(hdrLen + 11).toInt() and 0xff))
        // A classifiable message must still carry nonce AND MIC — anything
        // shorter is skipped, so no later slice can run off the end
        // (short-but-classifiable frames are real in truncated captures).
        if (hdrLen + 8 + eapolLen > n || eapolLen < MIC_OFFSET + MIC_LEN) return null
        val eapol = ByteArray(eapolLen)
        frame.position(hdrLen + 8)
        frame.get(eapol)
        if (eapol[1].toInt() != 3) return null // not EAPOL-Key
        val ki = ((eapol[5].toInt() and 0xff) shl 8) or (eapol[6].toInt() and 0xff)
        if (ki and 0x0008 == 0) return null     // group-key message
        val ack = ki and 0x0080 != 0
        val mic = ki and 0x0100 != 0
        val install = ki and 0x0040 != 0
        val secure = ki and 0x0200 != 0
        val msg = when {
            ack && !mic -> 1
            !ack && mic && !secure && !install -> 2
            ack && mic -> 3
            else -> 4
        }
        if (msg == 4) return null
        val ds = fc1 and 0x03
        if (ds == 0x03) return null // WDS: pair unclear
        fun macAt(pos: Int): String {
            val sb = StringBuilder(17)
            for (j in 0 until 6) {
                if (j > 0) sb.append(':')
                sb.append(String.format("%02x", frame.get(pos + j)))
            }
            return sb.toString()
        }
        val client = if (ds == 0x01) macAt(10) else macAt(4)
        val ap = if (ds == 0x01) macAt(4) else macAt(10)
        return Five(client to ap, msg, eapol, client, ap)
    }

    private data class Five(val pair: Pair<String, String>, val msg: Int, val eapol: ByteArray,
                           val client: String, val ap: String)

    /** The handshake as a hashcat-22000 line (`WPA*02*…`): paste into
     *  hashcat (mode 22000) or any online cracker for external attacks the
     *  phone's wordlist can't cover. MACs lowercase without separators, the
     *  SSID hex-coded, and the exported M2 carries a zeroed MIC (the field
     *  position hashcat reconstructs it from). */
    fun hc22000(h: Handshake, ssid: String): String {
        val hex = { b: ByteArray -> b.joinToString("") { "%02x".format(it) } }
        val m2z = h.m2.copyOf().also { for (i in MIC_OFFSET until MIC_OFFSET + MIC_LEN) it[i] = 0 }
        return "WPA*02**" + h.ap.replace(":", "").lowercase() +
            "*" + h.client.replace(":", "").lowercase() +
            "*" + hex(ssid.toByteArray()) +
            "*" + hex(h.mic) +
            "*" + hex(h.anonce) +
            "*" + hex(h.snonce) +
            "*" + hex(m2z)
    }

    /** A session-cached PSK counts only if it still verifies against THIS
     *  handshake and SSID (one MIC check, ~ms) — a wrong or stale entry
     *  (e.g. the same MACs seen on a different network) is dropped. */
    fun verifiedPsk(h: Handshake, ssid: String, cached: String?): String? =
        cached?.takeIf { crack(h, ssid, sequenceOf(it)) != null }

    /** The AP's SSID from its beacons in the PCAP — the crack's salt,
     *  independent of any device list state (the bench: a correct password
     *  did not verify with an empty salt). */
    fun ssidFor(pcap: ByteArray, apMac: String): String? {
        if (pcap.size < 24) return null
        val be = ByteBuffer.wrap(pcap, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
        if (be.int != 0xa1b2c3d4.toInt() && be.int != 0xa1b23c4d.toInt()) return null
        var off = 24
        var ssid: String? = null
        val target = apMac.lowercase()
        while (off + 16 <= pcap.size && ssid == null) {
            val incl = u32(pcap, off + 8)
            if (incl <= 0 || off + 16 + incl > pcap.size) break
            val f = pcap.copyOfRange(off + 16, off + 16 + incl)
            // version+type must be 0 (management) — mask 0x0f, NOT 0xff: the
            // whole byte `shr 2` never matched a real beacon (0x80), and the
            // fallback SSID was dead code (the 2026-12-31 Lyk capture: 1,510
            // beacons, 0 matches).
            if (f.size > 38 && ((f[0].toInt() and 0x0f) shr 2) == 0 && ((f[0].toInt() and 0xf0) shr 4) == 8) {
                var mac = ""
                for (i in 10..15) mac += "%02x:".format(f[i]).let { if (i == 15) it.dropLast(1) else it }
                if (mac == target) {
                    // SSID IE at 36 (fixed params) then IEs.
                    var i = 36
                    while (i + 2 <= f.size) {
                        val eid = f[i].toInt() and 0xff
                        val len = f[i + 1].toInt() and 0xff
                        if (i + 2 + len > f.size) break
                        if (eid == 0 && len > 0) {
                            ssid = String(f, i + 2, len, Charsets.UTF_8)
                            break
                        }
                        i += 2 + len
                    }
                }
            }
            off += 16 + incl
        }
        return ssid
    }

    private fun u32(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) or
            ((b[i + 2].toInt() and 0xff) shl 16) or ((b[i + 3].toInt() and 0xff) shl 24)

    /** Tries each candidate; returns the PSK whose MIC verifies, or null. */
    fun crack(h: Handshake, ssid: String, candidates: Sequence<String>,
              onProgress: ((Int) -> Unit)? = null): String? {
        var tried = 0
        val macs = listOf(h.ap, h.client).map { m ->
            m.split(':').map { it.toInt(16).toByte() }.toByteArray()
        }
        val a = minOf(macs[0], macs[1], cmp)
        val c = maxOf(macs[0], macs[1], cmp)
        val n1 = minOf(h.anonce, h.snonce, cmp)
        val n2 = maxOf(h.anonce, h.snonce, cmp)
        val prfSeed = a + c + n1 + n2
        val m2z = h.m2.copyOf().also {
            for (i in MIC_OFFSET until MIC_OFFSET + MIC_LEN) it[i] = 0
        }
        for (pw in candidates) {
            tried++
            onProgress?.invoke(tried)
            if (pw.isEmpty() || pw.length > 63) continue
            val pmk = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
                .generateSecret(PBEKeySpec(pw.toCharArray(), ssid.toByteArray(), 4096, 256))
                .encoded
            var ptk = ByteArray(0)
            var i = 0
            while (ptk.size < 64) {
                // 802.11i PRF-512: label + NUL terminator + seed + counter
                // (the devourer station core's prf_sha1 form — pinned against
                // the real hostapd four-way by LuckyShotRealFramesTest).
                ptk += hmacSha1(pmk, "Pairwise key expansion".toByteArray() +
                    byteArrayOf(0) + prfSeed + byteArrayOf(i.toByte()))
                i++
            }
            if (hmacSha1(ptk.copyOf(16), m2z).copyOf(MIC_LEN).contentEquals(h.mic)) return pw
        }
        return null
    }

    private val cmp = Comparator<ByteArray> { x, y ->
        for (i in 0 until minOf(x.size, y.size)) {
            val a = x[i].toInt() and 0xff
            val b = y[i].toInt() and 0xff
            if (a != b) return@Comparator a - b
        }
        x.size - y.size
    }

    private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }.doFinal(data)
}
