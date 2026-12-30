package com.whyfi.app.usbmon

/**
 * The 802.11 half of the WPS exchange (Pixie-Dust round, Task 6):
 * association request builders, response status parsers, and the EAPOL
 * data wrapper between the pure enrollee and the native TX/RX plumbing.
 * Bench-truth: IE contents and capability words are corrected against the
 * Magenta AP together with the WSC TLV details.
 */
object WpsFrames {

    private fun header(fc0: Int, fc1: Int, addr1: ByteArray, addr2: ByteArray, addr3: ByteArray): ByteArray {
        val h = ByteArray(24)
        h[0] = fc0.toByte()
        h[1] = fc1.toByte()
        addr1.copyInto(h, 4)
        addr2.copyInto(h, 10)
        addr3.copyInto(h, 16)
        // seq ctl 0 — the AP does not care on a monitor-injected frame.
        return h
    }

    /** Open-system authentication request (mgmt subtype 11). */
    fun authReq(our: ByteArray, ap: ByteArray): ByteArray =
        header(0xb0.toByte().toInt(), 0x00, ap, our, ap) +
            byteArrayOf(0, 0, 1, 0, 0, 0)  // algo open, seq 1 (LE), status 0

    /** The auth response's status code, or null if the frame is too short. */
    fun authStatus(frame: ByteArray): Int? {
        if (frame.size < 30 || ((frame[0].toInt() and 0xf0) shr 4) != 11) return null
        return (frame[28].toInt() and 0xff) or ((frame[29].toInt() and 0xff) shl 8)
    }

    /** Association request carrying the SSID and a WPS IE (our enrollee
     *  identity). Capability/listen are the conservative defaults. */
    fun assocReq(our: ByteArray, ap: ByteArray, ssid: String, uuid: ByteArray): ByteArray {
        val ssidBytes = ssid.toByteArray()
        val wps = buildWpsIe(uuid)
        val body = byteArrayOf(0x01, 0, 0x0a, 0) +           // ESS, listen 10
            byteArrayOf(0, ssidBytes.size.toByte()) + ssidBytes + // SSID IE
            byteArrayOf(1, 8, 0x82.toByte(), 0x84.toByte(), 0x8b.toByte(), 0x96.toByte(),
                0x0c, 0x12, 0x18, 0x24) +                 // rates
            wps
        return header(0x00, 0x00, ap, our, ap) + body
    }

    /** The association response's status code, or null. */
    fun assocStatus(frame: ByteArray): Int? {
        if (frame.size < 30 || ((frame[0].toInt() and 0xf0) shr 4) != 1) return null
        return (frame[28].toInt() and 0xff) or ((frame[29].toInt() and 0xff) shl 8)
    }

    /** An association response frame (the fake side — tests only). */
    fun assocResp(our: ByteArray, ap: ByteArray): ByteArray =
        header(0x10, 0x00, our, ap, ap) + byteArrayOf(0x01, 0, 0x0a, 0) +
            byteArrayOf(0, 0) + byteArrayOf(1, 8, 0x82.toByte(), 0x84.toByte(), 0x8b.toByte(), 0x96.toByte(), 0x0c, 0x12, 0x18, 0x24)

    /** A ToDS data frame carrying the EAPOL-EAP payload to the AP. */
    fun eapolToAp(payload: ByteArray, our: ByteArray, ap: ByteArray): ByteArray =
        header(0x08, 0x01, ap, our, ap) +
            byteArrayOf(0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0, 0x88.toByte(), 0x8e.toByte()) +
            payload

    /** The EAPOL-EAP payload inside a data frame, or null. */
    fun eapolPayload(frame: ByteArray): ByteArray? {
        if (frame.size < 32 || (frame[0].toInt() and 0x0c) != 0x08) return null
        val qos = (frame[0].toInt() and 0x80) != 0
        val hdr = 24 + (if ((frame[1].toInt() and 0x03) == 0x03) 6 else 0) + (if (qos) 2 else 0) +
            (if (qos && (frame[1].toInt() and 0x80) != 0) 4 else 0)
        if (frame.size < hdr + 8) return null
        if (frame[hdr] != 0xaa.toByte() || frame[hdr + 1] != 0xaa.toByte() || frame[hdr + 2] != 0x03.toByte() ||
            frame[hdr + 6] != 0x88.toByte() || frame[hdr + 7] != 0x8e.toByte()) return null
        return frame.copyOfRange(hdr + 8, frame.size)
    }

    /** The WPS IE: vendor 00:37:2A, version, UUID-E, auth/encr flags,
     *  config methods (the registrar PIN-capable display). */
    private fun buildWpsIe(uuid: ByteArray): ByteArray {
        val inner = Wps.buildTlvs(mapOf(
            Wps.TLV_VERSION to byteArrayOf(0x10),
            Wps.TLV_UUID_E to uuid,
            Wps.TLV_AUTH_FLAGS to byteArrayOf(0x00, 0x20),   // WPA2
            Wps.TLV_ENCR_FLAGS to byteArrayOf(0x00, 0x04),    // AES
            0x1008 to byteArrayOf(0x00, 0x04),                 // config methods: display (PIN)
        ))
        return byteArrayOf(0xdd.toByte(), (inner.size + 3).toByte(), 0x00, 0x37, 0x2a.toByte()) + inner
    }
}
