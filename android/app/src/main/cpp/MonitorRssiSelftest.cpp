#include "MonitorRssi.h"
#include "kestrel/FrameParserKestrel.h"
#include "jaguar1/FrameParser.h"

#include <cstdio>
#include <cstdlib>
#include <memory>
#include <vector>

namespace {
void expect(int actual, int expected, const char *description) {
    if (actual != expected) {
        std::fprintf(stderr, "%s: expected %d, got %d\n", description, expected, actual);
        std::exit(1);
    }
}

std::vector<uint8_t> jaguarFrame(uint8_t rate, bool physt, uint8_t agc) {
    // 24-byte descriptor, 32-byte PHY report, 60-byte frame. The OFDM
    // gain bytes deliberately disagree with the CCK power in byte 5.
    std::vector<uint8_t> bytes(24 + 32 + 60, 0);
    const uint32_t descriptor = 60u | (4u << 16) | (physt ? 1u << 26 : 0u);
    for (int i = 0; i < 4; i++) bytes[i] = static_cast<uint8_t>(descriptor >> (i * 8));
    bytes[12] = rate;
    bytes[24] = 70;
    bytes[25] = 66;
    bytes[29] = agc;
    return bytes;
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
    jaguar.rssi[0] = 60;
    jaguar.rssi[1] = 100;
    expect(frameRssi(jaguar, Format::Jaguar), -50, "Jaguar CCK uses its normalized single power");
    jaguar.rssi[0] = 200;
    expect(frameRssi(jaguar, Format::Jaguar), MISSING, "Jaguar CCK does not mask normalized power as gain bits");
    jaguar.data_rate = 4;
    jaguar.rssi[0] = 198; // gain bits 70, high flag set.
    jaguar.rssi[1] = 60;
    expect(frameRssi(jaguar, Format::Jaguar), -40, "Jaguar OFDM keeps gain-bit decoding");
    jaguar.physt = false;
    expect(frameRssi(jaguar, Format::Jaguar), MISSING, "stale Jaguar gain bytes are ignored");

    // Exercise the real upstream driver parser, not just hand-built
    // attributes. Its CCK normalization must reach the app exactly once.
    FrameParser parser{std::make_shared<Logger>()};
    for (uint8_t rate = 0; rate <= 3; rate++) {
        for (const uint8_t agc : {uint8_t(0xb4), uint8_t(0xff)}) {
            auto bytes = jaguarFrame(rate, true, agc);
            auto frames = parser.recvbuf2recvframe(std::span<uint8_t>{bytes});
            expect(static_cast<int>(frames.size()), 1, "Jaguar parser returns one CCK frame");
            expect(frameRssi(frames[0].RxAtrib, Format::Jaguar), agc == 0xb4 ? -62 : -94,
                "Jaguar parser-to-app CCK power");
        }
    }
    for (const bool physt : {false, true}) {
        auto bytes = jaguarFrame(4, physt, 0xb4);
        auto frames = parser.recvbuf2recvframe(std::span<uint8_t>{bytes});
        expect(static_cast<int>(frames.size()), 1, "Jaguar parser returns one OFDM frame");
        expect(frameRssi(frames[0].RxAtrib, Format::Jaguar), physt ? -40 : MISSING,
            "Jaguar parser-to-app OFDM validity");
    }

    std::puts("Monitor RSSI regression checks passed (Kestrel and Jaguar)");
}
