/* KarmaDrainSelftest — host-only round-trip for the karma RX gate
 * (KarmaDrain.h). Pure logic; compiles with plain g++:
 *
 *   g++ -std=c++20 -I . KarmaDrainSelftest.cpp -o /tmp/karmaselftest
 *
 * Deliberately NOT in CMakeLists.txt — the app build consumes the header
 * from whyfiusb.cpp's RX handler; this pins the gate on the host.
 */
#include "KarmaDrain.h"

#include <cstdio>
#include <cstring>
#include <vector>

static int g_failures = 0;

static void expect(int got, int want, const char *what) {
  if (got != want) {
    std::fprintf(stderr, "FAIL: %s — got %d, want %d\n", what, got, want);
    ++g_failures;
  }
}

static std::vector<uint8_t> mgmt(uint8_t fc0, const uint8_t *to, const uint8_t *from,
                                 const std::vector<uint8_t> &body) {
  std::vector<uint8_t> f(24);
  f[0] = fc0;
  f[1] = 0;
  std::memcpy(&f[4], to, 6);
  std::memcpy(&f[10], from, 6);
  std::memcpy(&f[16], to, 6);
  f.insert(f.end(), body.begin(), body.end());
  return f;
}

int main() {
  const uint8_t our[6] = {0x02, 0, 0, 0, 0, 1};
  const uint8_t other[6] = {0x10, 0x22, 0x33, 0x44, 0x55, 0x66};
  const uint8_t client[6] = {0x06, 0, 0, 0, 0, 2};
  const uint8_t bcast[6] = {0xff, 0xff, 0xff, 0xff, 0xff, 0xff};

  /* Probes: directed (broadcast DA carries the SSID IE) or straight to us. */
  expect(whyfi::karmaKind(mgmt(0x40, bcast, client, {0x00, 0x06, 'l', 'y', 'k', 'e', 'r', 's'}).data(), 30, our),
         whyfi::KARMA_PROBE, "directed probe to broadcast");
  expect(whyfi::karmaKind(mgmt(0x40, our, client, {0x00, 0x06, 'l', 'y', 'k', 'e', 'r', 's'}).data(), 30, our),
         whyfi::KARMA_PROBE, "probe to us");
  expect(whyfi::karmaKind(mgmt(0x40, bcast, client, {0x00, 0x00}).data(), 26, our),
         whyfi::KARMA_PROBE, "blank-ssid probe still drains");
  expect(whyfi::karmaKind(mgmt(0x40, other, client, {0x00, 0x02, 'o', 'k'}).data(), 28, our),
         whyfi::KARMA_NONE, "probe to another AP is not ours");

  /* Auth: open alg 0 seq 1 to us drains; SAE (alg 3) does not. */
  expect(whyfi::karmaKind(mgmt(0xb0, our, client, {0, 0, 1, 0, 0, 0}).data(), 30, our),
         whyfi::KARMA_AUTH, "open auth seq 1");
  expect(whyfi::karmaKind(mgmt(0xb0, our, client, {3, 0, 1, 0, 0, 0}).data(), 30, our),
         whyfi::KARMA_NONE, "SAE auth does not drain");
  expect(whyfi::karmaKind(mgmt(0xb0, other, client, {0, 0, 1, 0, 0, 0}).data(), 30, our),
         whyfi::KARMA_NONE, "auth to another AP");

  /* Assoc / reassoc to us. */
  expect(whyfi::karmaKind(mgmt(0x00, our, client, {0x01, 0, 0x0a, 0, 0, 2, 'o', 'k'}).data(), 32, our),
         whyfi::KARMA_ASSOC, "assoc request");
  expect(whyfi::karmaKind(mgmt(0x20, our, client, {0x01, 0, 0x0a, 0, 0, 2, 'o', 'k'}).data(), 32, our),
         whyfi::KARMA_ASSOC, "reassoc request");
  expect(whyfi::karmaKind(mgmt(0x00, other, client, {0x01, 0, 0x0a, 0}).data(), 28, our),
         whyfi::KARMA_NONE, "assoc to another AP");

  /* EAPOL: plain ToDS data to us with the LLC/SNAP; protection, WDS and
   * foreign addressing stay out. */
  std::vector<uint8_t> eapol(24 + 8 + 4);
  eapol[0] = 0x08; eapol[1] = 0x01;  /* data, ToDS */
  std::memcpy(&eapol[4], our, 6);
  std::memcpy(&eapol[10], client, 6);
  const uint8_t llc[8] = {0xaa, 0xaa, 0x03, 0, 0, 0, 0x88, 0x8e};
  std::memcpy(&eapol[24], llc, 8);
  expect(whyfi::karmaKind(eapol.data(), eapol.size(), our), whyfi::KARMA_EAPOL, "client eapol to us");

  std::vector<uint8_t> qos = eapol;
  qos.insert(qos.begin() + 24, {0x00, 0x00});  /* plain QoS (fc0 bit 7 set) */
  qos[0] = 0x88;
  expect(whyfi::karmaKind(qos.data(), qos.size(), our), whyfi::KARMA_EAPOL, "qos eapol to us");

  std::vector<uint8_t> prot = eapol;
  prot[1] = 0x41;  /* protected */
  expect(whyfi::karmaKind(prot.data(), prot.size(), our), whyfi::KARMA_NONE, "protected data");

  std::vector<uint8_t> wds = eapol;
  wds[1] = 0x03;
  expect(whyfi::karmaKind(wds.data(), wds.size(), our), whyfi::KARMA_NONE, "wds data");

  std::vector<uint8_t> elsewhere = eapol;
  std::memcpy(&elsewhere[4], other, 6);
  expect(whyfi::karmaKind(elsewhere.data(), elsewhere.size(), our), whyfi::KARMA_NONE, "eapol to another AP");

  /* Beacons and deauths are never karma events. */
  std::vector<uint8_t> beacon = mgmt(0x80, bcast, our, std::vector<uint8_t>(12, 0));
  expect(whyfi::karmaKind(beacon.data(), beacon.size(), our), whyfi::KARMA_NONE, "beacon");
  std::vector<uint8_t> deauth = mgmt(0xc0, client, our, {7, 0});
  expect(whyfi::karmaKind(deauth.data(), deauth.size(), our), whyfi::KARMA_NONE, "deauth");

  if (g_failures == 0) std::printf("karma drain selftest: OK\n");
  return g_failures;
}
