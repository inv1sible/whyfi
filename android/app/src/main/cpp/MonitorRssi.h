#pragma once

#include "RxPacket.h"

namespace MonitorRssi {

constexpr int MISSING = -1000;
enum class Format { Jaguar, Kestrel };

inline bool isCck(const rx_pkt_attrib &a) { return a.data_rate <= 3; }

// Upstream Jaguar FrameParser converts CCK AGC to one dBm+110 power in A.
// The other paths are not CCK measurements; ppdu_type is not an AGC report.
inline int cckRssi(const rx_pkt_attrib &a) {
    if (!a.physt || a.rssi[0] == 0) return MISSING;
    const int dbm = static_cast<int>(a.rssi[0]) - 110;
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
