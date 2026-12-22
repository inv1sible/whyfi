/* KickFramesSelftest — host-only round-trip for the CSA beacon builder,
 * adjacent-channel picker and CSA IE parser in KickFrames.h. Pure logic, so
 * it compiles with plain g++ and never touches JNI, libusb or whyfiusb.cpp:
 *
 *   g++ -std=c++20 -I devourer/src -I . KickFramesSelftest.cpp -o /tmp/kickselftest
 *
 * Deliberately NOT in CMakeLists.txt — the app build only consumes the header
 * (whyfiusb.cpp's kick loop); this pins the frame bytes on the host.
 *
 * The adjacent-channel table below is the rule from the task brief read
 * literally: 2.4 GHz steps up while +1 stays within 1..11, otherwise one
 * down (so 11..14 announce 10..13); 5 GHz steps ±4 inside the same band
 * group; anything else is 0. The brief's printed list has two slips against
 * its own rule — it orders the trailing pair as 0→12, 13→0 where the rule
 * makes 0 return 0, and gives 14→10 where the else-branch is ch − 1 = 13 —
 * so the expectations here follow the rule, with 13→12 and 0→0.
 */
#include "KickFrames.h"

#include <cstdio>
#include <string>
#include <vector>

#include "sta/Dot11.h"

static int g_failures = 0;

static void expect(bool ok, const char* what) {
  if (!ok) {
    std::fprintf(stderr, "FAIL: %s\n", what);
    ++g_failures;
  }
}

int main() {
  const uint8_t bssid[6] = {0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff};
  const std::string ssid = "ea4";
  const int kFixed = 24 + 12; /* mgmt header + timestamp/interval/capability */

  /* Build→parse round-trip, one 2.4 GHz and one 5 GHz case. newCh values
   * are what csaAdjacentChannel picks for currentCh. */
  const struct {
    int cur, newch, count;
  } cases[] = {{6, 7, 5}, {36, 40, 3}};

  for (const auto& c : cases) {
    const std::vector<uint8_t> b =
        whyfi::buildCsaBeacon(bssid, ssid, c.cur, c.newch, c.count);
    expect(b.size() > (size_t)kFixed, "beacon carries header + fixed fields");

    int mode = 0, newCh = 0, count = 0;
    expect(whyfi::parseCsaIe(b.data() + kFixed, b.size() - kFixed, mode, newCh,
                            count),
           "parseCsaIe finds the CSA element");
    expect(mode == 1, "CSA switch mode is 1 (no TX until the switch)");
    expect(newCh == c.newch, "CSA new channel round-trips");
    expect(count == c.count, "CSA count round-trips");

    /* The SSID and the DS Parameter Set must survive devourer's own beacon
     * parser — a client-side stack has to read this frame as the AP. */
    devourer::sta::BssInfo info;
    expect(devourer::sta::parse_beacon(b.data(), b.size(), &info),
           "parse_beacon accepts the built frame");
    expect(info.ssid == ssid, "SSID round-trips");
    expect(info.channel == c.cur, "DS Parameter Set carries the current channel");
    expect(devourer::sta::bss_is_infrastructure(info), "capability is ESS");
    expect(info.beacon_interval_tu == 100, "beacon interval is 100 TU");
  }

  /* An SSID past the 32-octet 802.11 limit is a caller bug: append_ssid
   * refuses it, so the builder returns nothing rather than a corrupt frame. */
  expect(whyfi::buildCsaBeacon(bssid, std::string(33, 'x'), 6, 7, 5).empty(),
         "over-long SSID is refused");

  /* parseCsaIe refusals: absent element, and a CSA body under 3 bytes. */
  static const uint8_t only_ds[] = {3, 1, 6};
  int mode = 0, newCh = 0, count = 0;
  expect(!whyfi::parseCsaIe(only_ds, sizeof only_ds, mode, newCh, count),
         "no CSA element is false");
  static const uint8_t short_csa[] = {37, 2, 1, 7};
  expect(!whyfi::parseCsaIe(short_csa, sizeof short_csa, mode, newCh, count),
         "CSA body under 3 bytes is false");

  /* The adjacent-channel picker, edge channels of every group. */
  const int in[] = {1, 6, 11, 14, 36, 48, 64, 100, 144, 149, 165, 0, 13};
  const int want[] = {2, 7, 10, 13, 40, 52, 60, 104, 140, 153, 161, 0, 12};
  for (size_t i = 0; i < sizeof in / sizeof in[0]; ++i) {
    const int got = whyfi::csaAdjacentChannel(in[i]);
    if (got != want[i]) {
      std::fprintf(stderr, "FAIL: csaAdjacentChannel(%d) = %d, want %d\n",
                   in[i], got, want[i]);
      ++g_failures;
    }
  }

  if (g_failures) {
    std::fprintf(stderr, "kick selftest: %d failure(s)\n", g_failures);
    return 1;
  }
  std::printf("kick selftest: OK\n");
  return 0;
}
