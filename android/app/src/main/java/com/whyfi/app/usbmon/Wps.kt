package com.whyfi.app.usbmon

/**
 * 🪄 WPS enrollee protocol (Pixie-Dust round,
 * docs/superpowers/specs/2026-12-31-pixie-dust-design.md): EAPOL-EAP and
 * EAP framing, the WSC (Wi-Fi Simple Config) M1..M8 TLV messages, and the
 * WPS PIN rule. Pure JVM — the crypto lives beside it, the enrollee state
 * machine above it, all unit-testable without JNI.
 *
 * The TLV ids are the WSC spec's; the M3-M8 SNonce/Hash ids settle at the
 * Magenta-AP bench (plan Task 9) — everything here round-trips against
 * itself until then, and the enrollee only trusts ids it sent or parsed.
 */
object Wps {

    // ---- EAPOL-EAP / EAP ------------------------------------------------
    private const val EAPOL_EAP = 0

    /** EAP codes. */
    const val EAP_REQUEST = 1
    const val EAP_RESPONSE = 2

    /** EAP types. */
    const val EAP_IDENTITY = 1
    const val EAP_EXPANDED = 254

    // ---- WSC (inside EAP-Expanded, vendor 00:37:2A, type 1) ------------
    const val WSC_START = 0x04
    const val WSC_MSG = 0x02
    const val WSC_DONE = 0x05
    const val WSC_NACK = 0x07

    // ---- WSC message types (TLV 0x1022) ---------------------------------
    const val MSG_TYPE_M1 = 0x04
    const val MSG_TYPE_M2 = 0x05
    const val MSG_TYPE_M3 = 0x07
    const val MSG_TYPE_M4 = 0x08
    const val MSG_TYPE_M5 = 0x09
    const val MSG_TYPE_M6 = 0x0A
    const val MSG_TYPE_M7 = 0x0B
    const val MSG_TYPE_M8 = 0x0C
    const val MSG_TYPE_WSC_NACK = 0x0E
    const val MSG_TYPE_WSC_DONE = 0x0F

    // ---- TLV ids ---------------------------------------------------------
    const val TLV_VERSION = 0x104A
    const val TLV_E_SNONCE1 = 0x1034
    const val TLV_E_SNONCE2 = 0x1046
    const val TLV_R_SNONCE1 = 0x103D
    const val TLV_R_SNONCE2 = 0x103E
    const val TLV_NETWORK_KEY = 0x1027
    const val TLV_MSG_TYPE = 0x1022
    const val TLV_ENROLLEE_NONCE = 0x101A
    const val TLV_REGISTRAR_NONCE = 0x1039
    const val TLV_PUBLIC_KEY = 0x1032
    const val TLV_MAC = 0x1020
    const val TLV_UUID_E = 0x1047
    const val TLV_UUID_R = 0x1048
    const val TLV_AUTHENTICATOR = 0x100E
    const val TLV_E_HASH1 = 0x1014
    const val TLV_E_HASH2 = 0x1015
    const val TLV_R_HASH1 = 0x1016
    const val TLV_R_HASH2 = 0x1017
    const val TLV_KEY_WRAP_AUTH = 0x101E
    const val TLV_ENC_SETTINGS = 0x1018
    // Auth type / encryption type flags (the M1 declarations).
    const val TLV_AUTH_FLAGS = 0x1008
    const val TLV_ENCR_FLAGS = 0x100F

    /** The standard WPS identity string for an enrollee. */
    const val ENROLLEE_IDENTITY = "WFA-SimpleConfig-Enrollee-1-0"

    // ---- EAPOL-EAP -------------------------------------------------------

    /** An EAPOL frame (version 2) carrying [eap]. */
    fun eapolEap(eap: ByteArray): ByteArray {
        val body = eap.size
        return byteArrayOf(2, EAPOL_EAP.toByte(),
            ((body shr 8) and 0xff).toByte(), (body and 0xff).toByte()) + eap
    }

    /** (code, id, type, data) of the EAP inside an EAPOL-EAP frame, or null
     *  for anything truncated or self-inconsistent (review round: a hostile
     *  frame must not crash or fail open). */
    fun parseEapolEap(frame: ByteArray): EapFrame? {
        if (frame.size < 5 || frame[1].toInt() != EAPOL_EAP) return null
        val body = ((frame[2].toInt() and 0xff) shl 8) or (frame[3].toInt() and 0xff)
        if (body < 5 || 4 + body > frame.size) return null
        val eap = frame.sliceArray(4 until 4 + body)
        // The inner EAP Length (code+id+len+type+payload) must equal the
        // declared EAPOL body — a mismatch is not our frame.
        val innerLen = ((eap[3].toInt() and 0xff) shl 8) or (eap[4].toInt() and 0xff)
        if (innerLen != body) return null
        return EapFrame(
            code = eap[0].toInt() and 0xff,
            id = eap[1].toInt() and 0xff,
            type = eap[2].toInt() and 0xff,
            data = eap.copyOfRange(5, eap.size),
        )
    }

    data class EapFrame(val code: Int, val id: Int, val type: Int, val data: ByteArray)

    fun eapIdentityResponse(identity: String, mac: ByteArray): ByteArray =
        eap(EAP_RESPONSE, 0, EAP_IDENTITY, identity.toByteArray() + byteArrayOf(0) + mac)

    /** code, id, type, payload. The EAP Length counts the whole message:
     *  code(1) + identifier(1) + length(2) + type(1) + payload. */
    private fun eap(code: Int, id: Int, type: Int, payload: ByteArray): ByteArray {
        val len = 5 + payload.size
        return byteArrayOf(code.toByte(), id.toByte(), type.toByte(),
            ((len shr 8) and 0xff).toByte(), (len and 0xff).toByte()) + payload
    }

    /** An EAP-Response/Expanded WSC message (vendor 00:37:2A, type 1). */
    fun eapWscMessage(id: Int, opcode: Int, payload: ByteArray): ByteArray =
        eapWsc(id, opcode, payload, EAP_RESPONSE)

    /** An EAP-Expanded WSC message, either direction. */
    fun eapWsc(id: Int, opcode: Int, payload: ByteArray, code: Int): ByteArray = eap(
        code, id, EAP_EXPANDED,
        byteArrayOf(0x00, 0x37, 0x2a, 0, 0, 0, 1) + byteArrayOf(opcode.toByte(), 0) + payload,
    )

    /** (opcode, payload) of the WSC message inside EAP-Expanded data, or
     *  null for another vendor, a wrong vendor type, or a fragmented WSC
     *  message (MF set — we do not reassemble; WSC messages we care about
     *  fit one fragment). */
    fun parseWscExpanded(data: ByteArray): Pair<Int, ByteArray>? {
        if (data.size < 9) return null
        if (!data.sliceArray(0 until 3).contentEquals(byteArrayOf(0, 0x37, 0x2a))) return null
        // Vendor type must be 0x00000001 (WSC).
        if (data[3] != 0.toByte() || data[4] != 0.toByte() || data[5] != 0.toByte() || data[6] != 1.toByte()) return null
        val flags = data[8].toInt() and 0xff
        if (flags and 0x80 != 0) return null           // More fragments follow
        val payloadAt = 9 + if (flags and 0x40 != 0) 2 else 0  // L: total length
        if (payloadAt > data.size) return null
        return (data[7].toInt() and 0xff) to data.copyOfRange(payloadAt, data.size)
    }

    // ---- WSC TLVs --------------------------------------------------------

    fun buildTlvs(tlvs: Map<Int, ByteArray>): ByteArray {
        var out = ByteArray(0)
        for ((id, v) in tlvs) {
            out += byteArrayOf(((id shr 8) and 0xff).toByte(), (id and 0xff).toByte(),
                ((v.size shr 8) and 0xff).toByte(), (v.size and 0xff).toByte()) + v
        }
        return out
    }

    /** TLV stream → map, or null when a TLV overruns the buffer (a hostile
     *  or truncated stream is not a usable message). Duplicate ids keep the
     *  FIRST occurrence — a replay inside one message must not win. */
    fun parseTlvs(bytes: ByteArray): Map<Int, ByteArray>? {
        val out = HashMap<Int, ByteArray>()
        var i = 0
        while (i + 4 <= bytes.size) {
            val id = ((bytes[i].toInt() and 0xff) shl 8) or (bytes[i + 1].toInt() and 0xff)
            val len = ((bytes[i + 2].toInt() and 0xff) shl 8) or (bytes[i + 3].toInt() and 0xff)
            if (i + 4 + len > bytes.size) return null
            if (!out.containsKey(id)) out[id] = bytes.copyOfRange(i + 4, i + 4 + len)
            i += 4 + len
        }
        return out
    }

    /** M1: version, msg type, UUID-E, MAC, auth/encr flags, pubkey, nonce. */
    fun buildM1(mac: ByteArray, uuid: ByteArray, nonce: ByteArray, publicKey: ByteArray): ByteArray =
        buildTlvs(
            linkedMapOf(
                TLV_VERSION to byteArrayOf(0x10),
                TLV_MSG_TYPE to byteArrayOf(MSG_TYPE_M1.toByte()),
                TLV_UUID_E to uuid,
                TLV_MAC to mac,
                TLV_AUTH_FLAGS to byteArrayOf(0x00, 0x2c), // open + WPA2
                TLV_ENCR_FLAGS to byteArrayOf(0x00, 0x04),  // AES
                TLV_PUBLIC_KEY to publicKey,
                TLV_ENROLLEE_NONCE to nonce,
            ),
        )

    // ---- PIN -------------------------------------------------------------

    /** The WPS checksum digit (hostapd's rule): 1-based odd positions ×3,
     *  even ×1 — the weighted sum's complement to a multiple of ten. The
     *  classic valid PIN is 12345670. */
    fun pinChecksum(seven: String): Int {
        var acc = 0
        seven.forEachIndexed { i, c ->
            val d = c - '0'
            acc += if (i % 2 == 0) d * 3 else d
        }
        return (10 - acc % 10) % 10
    }

    fun pinValid(pin: String): Boolean =
        pin.length == 8 && pin.all { it.isDigit() } &&
            pinChecksum(pin.substring(0, 7)) == pin[7] - '0'
}
