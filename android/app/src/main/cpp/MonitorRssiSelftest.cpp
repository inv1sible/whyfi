#include "MonitorRssi.h"
#include "kestrel/FrameParserKestrel.h"

#include <cstdio>
#include <cstdlib>

namespace {
void expect(int actual, int expected, const char *description) {
    if (actual != expected) {
        std::fprintf(stderr, "%s: expected %d, got %d\n", description, expected, actual);
        std::exit(1);
    }
}
}

int main() {
    using MonitorRssi::Format;
    using MonitorRssi::MISSING;
    using MonitorRssi::frameRssi;

    // Same path as the TP-Link driver: the separate PHY report is parsed
    // into dBm+110, while the legacy per-frame physt bit stays false.
    const uint8_t physts[] = {0x80, 1, 0, 140, 140, 120, 0, 0};
    kestrel::KestrelPhySts status;
    if (!kestrel::parse_physts_8852(physts, sizeof physts, false, status)) return 1;
    rx_pkt_attrib paired{};
    for (int i = 0; i < 4; i++) paired.rssi[i] = status.rssi[i];
    for (const uint16_t rate : {uint16_t(0), uint16_t(4), uint16_t(0x180)}) {
        paired.data_rate = rate;
        paired.ppdu_type = rate == 0 ? 1 : 7;
        expect(frameRssi(paired, Format::Kestrel), -40, "paired Kestrel CCK/OFDM/HE RSSI");
        expect(frameRssi(paired, Format::Jaguar), MISSING, "Jaguar still requires its own PHY report");
    }

    rx_pkt_attrib absent{};
    expect(frameRssi(absent, Format::Kestrel), MISSING, "unpaired Kestrel frame has no invented signal");
    absent.rssi[0] = 9;
    absent.rssi[1] = 106;
    expect(frameRssi(absent, Format::Kestrel), MISSING, "out-of-range powers stay missing");
    absent.rssi[0] = 198;
    absent.rssi[1] = 0;
    expect(frameRssi(absent, Format::Kestrel), MISSING, "Kestrel values are not Jaguar gain bits");
    absent.rssi[0] = 10;
    expect(frameRssi(absent, Format::Kestrel), -100, "weak accepted boundary");
    absent.rssi[0] = 105;
    expect(frameRssi(absent, Format::Kestrel), -5, "strong accepted boundary");

    rx_pkt_attrib jaguar{};
    jaguar.physt = true;
    jaguar.data_rate = 0;
    jaguar.ppdu_type = 0x5e; // LNA 2, VGA 30: -50 dBm.
    expect(frameRssi(jaguar, Format::Jaguar), -50, "Jaguar CCK keeps the AGC formula");
    jaguar.data_rate = 4;
    jaguar.rssi[0] = 198; // gain bits 70, high flag set.
    jaguar.rssi[1] = 60;
    expect(frameRssi(jaguar, Format::Jaguar), -40, "Jaguar OFDM keeps gain-bit decoding");
    jaguar.physt = false;
    expect(frameRssi(jaguar, Format::Jaguar), MISSING, "stale Jaguar gain bytes are ignored");

    std::puts("Monitor RSSI regression checks passed (Kestrel and Jaguar)");
}
