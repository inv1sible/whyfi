#pragma once

#include "RxPacket.h"

namespace MonitorRssi {

constexpr int MISSING = -1000;
enum class Format { Jaguar, Kestrel };

inline bool isCck(const rx_pkt_attrib &a) { return a.data_rate <= 3; }

// Jaguar's CCK AGC report is carried in ppdu_type by the patched parser.
inline int cckRssi(const rx_pkt_attrib &a) {
    if (!a.physt) return MISSING;
    const int agc = a.ppdu_type, lna = (agc & 0xE0) >> 5, vga = agc & 0x1F;
    int dbm;
    switch (lna) {
        case 7: dbm = vga <= 27 ? -94 + 2 * (27 - vga) : -94; break;
        case 6: dbm = -42 + 2 * (2 - vga); break;
        case 5: dbm = -36 + 2 * (7 - vga); break;
        case 4: dbm = -30 + 2 * (7 - vga); break;
        case 3: dbm = -18 + 2 * (7 - vga); break;
        case 2: dbm = 2 * (5 - vga); break;
        case 1: dbm = 14 - 2 * vga; break;
        default: dbm = 20 - 2 * vga; break;
    }
    return dbm >= -100 && dbm <= -5 ? dbm : MISSING;
}

inline int pwdbRssi(const rx_pkt_attrib &a) {
    if (!a.physt) return MISSING;
    const int dbm = ((static_cast<uint8_t>(a.evm[2]) >> 1) & 0x7F) - 110;
    return dbm >= -100 && dbm <= -5 ? dbm : MISSING;
}

inline int ofdmRssi(const rx_pkt_attrib &a) {
    if (!a.physt) return MISSING;
    int best = MISSING;
    for (int i = 0; i < 2; i++) {
        if (a.rssi[i] == 0) continue;
        const int dbm = (a.rssi[i] & 0x7F) - 110;
        if (dbm >= -100 && dbm <= -5 && dbm > best) best = dbm;
    }
    return best;
}

// Kestrel pairs a separate PPDU status with these frames. Its driver clears
// every RSSI path when no matching status arrives and already converts the
// hardware's half-dB values to dBm+110. physt stays false by design: it is
// the legacy descriptor's in-frame PHY-status bit, not a generic validity flag.
inline int kestrelRssi(const rx_pkt_attrib &a) {
    int best = MISSING;
    for (int i = 0; i < 2; i++) {
        if (a.rssi[i] == 0) continue;
        const int dbm = static_cast<int>(a.rssi[i]) - 110;
        if (dbm >= -100 && dbm <= -5 && dbm > best) best = dbm;
    }
    return best;
}

inline int frameRssi(const rx_pkt_attrib &a, Format format) {
    if (format == Format::Kestrel) return kestrelRssi(a);
    return isCck(a) ? cckRssi(a) : ofdmRssi(a);
}

} // namespace MonitorRssi
