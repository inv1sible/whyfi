/* EapolKey.h — pure WPA EAPOL-Key classification for the handshake
 * harvest (docs/superpowers/specs/2026-12-30-handshake-harvest-design.md).
 * Consumed by whyfiusb.cpp's data-frame path and pinned on the host by
 * EapolKeySelftest.cpp (real frames from the 2026-12-30 capture).
 *
 * Layout facts (validated against those frames — keep in sync with
 * LuckyShot.kt on the Kotlin side and the spec's Global Constraints):
 *  - 802.11 data header: 24 + (4-addr ? 6 : 0) + (QoS ? 2 : 0) +
 *    (QoS && order ? 4 : 0); EAPOL follows the LLC/SNAP aa aa 03 00 00 00 88 8e.
 *  - EAPOL-Key message: [0..3] ver/type/len, [4] descriptor, [5..6] Key
 *    Information (big-endian), [7..8] key length, [9..16] replay counter,
 *    [17..48] nonce, [49..64] IV, [65..72] RSC, [73..80] reserved,
 *    [81..96] MIC, [97..98] key data length, [99..] key data.
 *  - Key Information bits: b3 pairwise, b6 install, b7 Key Ack,
 *    b8 Key MIC, b9 Secure, b12 encrypted key data.
 */
#pragma once

#include <cstddef>
#include <cstdint>

/** Offset of the MIC inside the EAPOL-Key message (see header comment). */
constexpr size_t EAPOL_MIC_OFFSET = 81;
/** Offset of the key-data length inside the EAPOL-Key message. */
constexpr size_t EAPOL_KEY_DATA_LEN_OFFSET = 97;
/** Offset where the key data itself starts. */
constexpr size_t EAPOL_KEY_DATA_OFFSET = 99;

/** 4-way handshake message number for a Key Information value, or 0 for a
 *  group-key message (pairwise bit clear) — callers ignore those. */
inline int eapolKeyMsg(uint16_t ki) {
    const bool pairwise = (ki & 0x0008) != 0;
    const bool install = (ki & 0x0040) != 0;
    const bool ack = (ki & 0x0080) != 0;
    const bool mic = (ki & 0x0100) != 0;
    const bool secure = (ki & 0x0200) != 0;
    if (!pairwise) return 0;
    if (ack && !mic) return 1;
    if (!ack && mic && !secure && !install) return 2;
    if (ack && mic) return 3;
    return 4;
}

struct EapolView {
    const uint8_t *msg = nullptr;  // EAPOL message start (at the version byte)
    size_t len = 0;                // EAPOL message length
    uint16_t keyInfo = 0;
};

/** Locate the cleartext EAPOL message inside an 802.11 data frame.
 *  d points at the frame control, n is the frame length WITHOUT the FCS.
 *  Returns msg == nullptr for anything that is not a cleartext EAPOL-Key
 *  data frame (protected data, short frames, other LLC traffic). */
inline EapolView eapolOfFrame(const uint8_t *d, size_t n) {
    EapolView out;
    if (n < 24 + 8 + 4 + 5) return out;
    if ((d[0] & 0x0c) != 0x08 || (d[1] & 0x40)) return out;  // not data / protected
    const bool qos = (d[0] & 0x80) != 0;
    const size_t header = 24 + ((d[1] & 0x03) == 0x03 ? 6 : 0) +
        (qos ? 2 : 0) + (qos && (d[1] & 0x80) ? 4 : 0);
    if (n < header + 8 + 4 + 5) return out;
    const uint8_t *llc = d + header;
    static const uint8_t kSnapEapol[] = {0xaa, 0xaa, 0x03, 0x00, 0x00, 0x00, 0x88, 0x8e};
    for (size_t i = 0; i < 8; i++)
        if (llc[i] != kSnapEapol[i]) return out;
    const uint8_t *e = llc + 8;
    const size_t eLen = 4 + (static_cast<size_t>(e[2]) << 8 | e[3]);
    if (eLen < 5 || header + 8 + eLen > n) return out;
    if (e[1] != 3) return out;  // not EAPOL-Key
    out.msg = e;
    out.len = eLen;
    out.keyInfo = static_cast<uint16_t>((e[5] << 8) | e[6]);
    return out;
}

/** Extract the PMKID from an M1's key data (KDE 0xdd, OUI 00:0f:ac, type 4,
 *  16 bytes). Fills out[16] and returns true when present. */
inline bool eapolPmkidFromM1(const uint8_t *eapol, size_t n, uint8_t out[16]) {
    if (n < EAPOL_KEY_DATA_OFFSET + 2) return false;
    const size_t kdl = (static_cast<size_t>(eapol[EAPOL_KEY_DATA_LEN_OFFSET]) << 8) |
        eapol[EAPOL_KEY_DATA_LEN_OFFSET + 1];
    if (kdl < 22 || EAPOL_KEY_DATA_OFFSET + kdl > n) return false;
    const uint8_t *kd = eapol + EAPOL_KEY_DATA_OFFSET;
    const uint8_t *end = kd + kdl;
    // Key data is a sequence of IEs (unencrypted in an M1).
    while (kd + 2 <= end) {
        const uint8_t eid = kd[0];
        const size_t len = kd[1];
        if (kd + 2 + len > end) return false;
        if (eid == 0xdd && len == 20 && kd[2] == 0x00 && kd[3] == 0x0f &&
            kd[4] == 0xac && kd[5] == 0x04) {
            for (size_t i = 0; i < 16; i++) out[i] = kd[6 + i];
            return true;
        }
        kd += 2 + len;
    }
    return false;
}
