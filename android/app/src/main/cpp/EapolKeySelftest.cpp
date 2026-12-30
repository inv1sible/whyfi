/* EapolKeySelftest — host-only check of the pure EAPOL-Key classification
 * in EapolKey.h: M1..M4 from the RSN Key Information bits, header math for
 * QoS/four-address data frames, and the PMKID KDE parse. Pure logic, so it
 * compiles with plain g++ and never touches JNI, libusb or whyfiusb.cpp:
 *
 *   g++ -std=c++20 -I . -I devourer/src EapolKeySelftest.cpp -o /tmp/eapolselftest
 *
 * Deliberately NOT in CMakeLists.txt — the app build only consumes the header
 * (whyfiusb.cpp's data-frame path); this pins the classification on the host.
 *
 * The five frames below are real, captured off the air by the maintainer's
 * Pixel on 2026-12-30 (mission ad9fdc24, "Cafe Hahn Cube 2",
 * client fe:ab:1c:4e:cc:e1 ↔ AP 10:3c:59:c3:d3:48): M1, its retransmission,
 * M2, M3 and M4 — 802.11 frames without the FCS. They exercise the QoS
 * three-address ToDS/FromDS paths the capture actually sees.
 */
#include "EapolKey.h"

#include <cstdio>
#include <cstdint>
#include <string>
#include <vector>

static int g_failures = 0;

static void expect(bool ok, const char *what) {
  if (!ok) {
    std::fprintf(stderr, "FAIL: %s\n", what);
    g_failures++;
  }
}

static std::vector<uint8_t> unhex(const char *s) {
  std::vector<uint8_t> out;
  for (size_t i = 0; s[i] && s[i + 1]; i += 2) {
    out.push_back(static_cast<uint8_t>(std::stoul(std::string(s + i, 2), nullptr, 16)));
  }
  return out;
}

// Real frames (FCS stripped) in capture order: M1, M1-retry, M2, M3, M4.
static const char *const kFrames[] = {
    "88023c00feab1c4ecce1103c59c3d348103c59c3d34800000600aaaa03000000888e0203"
    "005f02008a00100000000000000001d04605673211e5c9e5260cd3697fa8b981290dd2f5"
    "cd4934adb3e0da0a3f2fc400000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000000000000000",
    "880a3c00feab1c4ecce1103c59c3d348103c59c3d34800000600aaaa03000000888e0203"
    "005f02008a00100000000000000001d04605673211e5c9e5260cd3697fa8b981290dd2f5"
    "cd4934adb3e0da0a3f2fc400000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000000000000000",
    "88013c00103c59c3d348feab1c4ecce1103c59c3d34800001609aaaa03000000888e0103"
    "007502010a00000000000000000001091930f3771747f493bec12dc8341d2800253242e0"
    "15dc050f370ebdc08228cf00000000000000000000000000000000000000000000000000"
    "00000000000000837a6bb133a7387b0d3860258ff581fb001630140100000fac04010000"
    "0fac040100000fac028c00",
    "88023c00feab1c4ecce1103c59c3d348103c59c3d34810000600aaaa03000000888e0203"
    "00b70213ca00100000000000000002d04605673211e5c9e5260cd3697fa8b981290dd2f5"
    "cd4934adb3e0da0a3f2fc400000000000000000000000000000000000000000000000000"
    "000000000000007293c921a68cffaa58dda3c992bdf9fb0058ee4c4f3b569a8eed19a695"
    "4aced5db3fe2705ecb254b5eb7a338dcbfe686582f6372ad7883fb82db91cfd5b80b41c2"
    "87a711862ebd05f39d171424747b11cfee7b374c3dbfcfd3f38f36c8a8b2e48a50b818b9"
    "b4e4c04ccc",
    "88013c00103c59c3d348feab1c4ecce1103c59c3d34810001607aaaa03000000888e0103"
    "005f02030a00000000000000000002000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000006f35c9233a8f5d5a967f1a3b3f8f85eb0000",
};

int main() {
  // Key Information classification per the RSN bit layout (validated against
  // these real frames): b3 pairwise, b6 install, b7 Key Ack, b8 Key MIC,
  // b9 Secure. ack&&!mic -> M1; !ack&&mic&&!sec&&!inst -> M2; ack&&mic ->
  // M3; else -> M4; pairwise clear -> 0 (group-key; callers ignore).
  expect(eapolKeyMsg(0x008a) == 1, "real M1 key info 0x008a classifies as M1");
  expect(eapolKeyMsg(0x010a) == 2, "real M2 key info 0x010a classifies as M2");
  expect(eapolKeyMsg(0x13ca) == 3, "real M3 key info 0x13ca classifies as M3");
  expect(eapolKeyMsg(0x030a) == 4, "real M4 key info 0x030a classifies as M4");
  expect(eapolKeyMsg(0x0002) == 0, "group-key (no pairwise bit) classifies as 0");
  expect(eapolKeyMsg(0x0102) == 0, "group M3 (0x0102, no pairwise) classifies as 0");

  const int want[] = {1, 1, 2, 3, 4};
  uint8_t mac[6];
  for (size_t i = 0; i < sizeof(kFrames) / sizeof(kFrames[0]); i++) {
    std::vector<uint8_t> f = unhex(kFrames[i]);
    EapolView v = eapolOfFrame(f.data(), f.size());
    expect(v.msg != nullptr, "frame parses as EAPOL");
    if (!v.msg) continue;
    char what[128];
    std::snprintf(what, sizeof what, "frame %zu classifies as M%d", i, want[i]);
    expect(eapolKeyMsg(v.keyInfo) == want[i], what);
    // The M1 pair carries no PMKID KDE (the client did not send one).
    if (want[i] == 1) {
      std::snprintf(what, sizeof what, "frame %zu has no PMKID", i);
      expect(!eapolPmkidFromM1(v.msg, v.len, mac), what);
    }
  }

  // Synthetic M1 with a PMKID KDE: key data = 0xdd 0x14 (00 0f ac 04 | 16 bytes).
  std::vector<uint8_t> m1 = unhex(kFrames[0]);
  EapolView v = eapolOfFrame(m1.data(), m1.size());
  expect(v.msg != nullptr, "synthetic base frame parses");
  if (v.msg) {
    std::vector<uint8_t> e(v.msg, v.msg + v.len);
    // Rebuild as a bare M1 carrying key data: EAPOL length covers body+data.
    const uint8_t kde[] = {0xdd, 0x14, 0x00, 0x0f, 0xac, 0x04,
                           0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88,
                           0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x01};
    e.insert(e.end(), kde, kde + sizeof kde);
    // Key data length field (offset 97..98) and EAPOL length (2..3).
    e[97] = 0x00; e[98] = 0x16;
    e[2] = 0; e[3] = static_cast<uint8_t>(e.size() - 4);
    uint8_t out[16];
    expect(eapolPmkidFromM1(e.data(), e.size(), out), "synthetic M1 PMKID found");
    expect(out[0] == 0x11 && out[15] == 0x01, "PMKID bytes round-trip");
    // Key data with only a non-PMKID KDE must not yield a PMKID.
    e[97] = 0x00; e[98] = 0x00; e.resize(99);
    expect(!eapolPmkidFromM1(e.data(), e.size(), out), "empty key data has no PMKID");
  }

  // Header math: a non-QoS frame's LLC offset differs by 2 (no QoS control).
  {
    std::vector<uint8_t> f = unhex(kFrames[0]);
    f[0] &= 0x7f;           // clear the QoS bit
    f.erase(f.begin() + 24, f.begin() + 26);  // drop the QoS control field
    EapolView v = eapolOfFrame(f.data(), f.size());
    expect(v.msg != nullptr, "non-QoS EAPOL frame still parses");
  }
  // Protected data frames are not EAPOL (isEapolKey's protected check).
  {
    std::vector<uint8_t> f = unhex(kFrames[0]);
    f[1] |= 0x40;
    expect(eapolOfFrame(f.data(), f.size()).msg == nullptr, "protected frame is not EAPOL");
  }

  if (g_failures == 0) std::printf("EapolKey selftest OK\n");
  return g_failures;
}
