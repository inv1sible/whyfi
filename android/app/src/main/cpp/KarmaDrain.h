/* KarmaDrain — the RX gate for the karma (🧲) rogue-AP round (plan Task 3,
 * docs/superpowers/specs/2026-12-31-karma-attack-design.md). Pure logic, no
 * JNI/libusb, host-testable by KarmaDrainSelftest.cpp. whyfiusb.cpp's RX
 * handler calls karmaKind() on every frame; matching frames are drained to
 * Kotlin via karmaEvents() — the mgmt drain the wps path never had (the
 * Magenta Pixie timeout: the Kotlin driver waits for auth/assoc events that
 * nothing pushed).
 *
 *   0 none — the frame is not a karma event
 *   1 probe  — directed probe request (mgmt subtype 4) to broadcast or us
 *   2 auth   — open-system auth request (subtype 11, alg 0, seq 1) to us
 *   3 assoc  — (re)association request (subtype 0 or 2) to us
 *   4 eapol  — unprotected EAPOL data frame to us (the client's M2)
 *
 * We are the RESPONDER: the peer set is a wildcard (any client), unlike the
 * wps arm's fixed (ap, our) pair. SSID-IE and auth/assoc body parsing stay
 * in Kotlin — the gate only decides what drains.
 */
#pragma once

#include <cstddef>
#include <cstdint>

namespace whyfi {

enum KarmaKind {
  KARMA_NONE = 0,
  KARMA_PROBE = 1,
  KARMA_AUTH = 2,
  KARMA_ASSOC = 3,
  KARMA_EAPOL = 4,
};

static bool macEq(const uint8_t *a, const uint8_t *b) {
  for (int i = 0; i < 6; i++)
    if (a[i] != b[i]) return false;
  return true;
}

static bool isBroadcast(const uint8_t *a) {
  for (int i = 0; i < 6; i++)
    if (a[i] != 0xff) return false;
  return true;
}

inline int karmaKind(const uint8_t *d, size_t n, const uint8_t *our) {
  if (n < 24 || !d) return KARMA_NONE;
  const int type = (d[0] & 0x0c) >> 2;
  const int subtype = (d[0] & 0xf0) >> 4;
  const uint8_t *addr1 = d + 4;  /* the receiver — us, or broadcast for probes */
  const bool toUs = macEq(addr1, our);

  if (type == 0) {  /* management */
    if (subtype == 4 && (toUs || isBroadcast(addr1)) && n >= 24)
      return KARMA_PROBE;
    if (subtype == 11 && toUs && n >= 30) {
      /* Open-system (alg 0), first of the exchange (seq 1). SAE (alg 3)
       * clients cannot complete against a PSK clone — do not drain them. */
      const int alg = d[24] | (d[25] << 8);
      const int seq = d[26] | (d[27] << 8);
      if (alg == 0 && seq == 1) return KARMA_AUTH;
      return KARMA_NONE;
    }
    if ((subtype == 0 || subtype == 2) && toUs && n >= 26)
      return KARMA_ASSOC;
    return KARMA_NONE;
  }

  if (type == 2 && toUs) {  /* data addressed to us */
    if (d[1] & 0x40) return KARMA_NONE;                    /* protected — never EAPOL */
    if ((d[1] & 0x03) == 0x03) return KARMA_NONE;           /* WDS — pair unclear */
    const bool qos = (d[0] & 0x80) != 0;
    const size_t hdr = 24 + (qos ? 2 : 0) + (qos && (d[1] & 0x80) ? 4 : 0);
    if (n < hdr + 8) return KARMA_NONE;
    if (d[hdr] == 0xaa && d[hdr + 1] == 0xaa && d[hdr + 2] == 0x03 &&
        d[hdr + 6] == 0x88 && d[hdr + 7] == 0x8e)
      return KARMA_EAPOL;
  }
  return KARMA_NONE;
}

}  // namespace whyfi
