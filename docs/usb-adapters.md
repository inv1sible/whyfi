# USB Wi-Fi adapters

whyfi's monitor mode drives the adapter itself from the app (userspace
driver [devourer](https://github.com/OpenIPC/devourer) over libusb): no root,
no kernel driver. Only the chip families built into the app work.

**Buy by chip, not by name.** Manufacturers change the chip between hardware
revisions, and look-alike names hide other chips (the Alfa AWUS036ACH**M** is
a MediaTek MT7610U, not the AWUS036ACH's RTL8812AU). For aiming with a
directional antenna you need **two removable antenna sockets** (RP-SMA).

## Supported today

| Chip | Example adapters | Antennas | Status |
|---|---|---|---|
| RTL8812AU | Alfa AWUS036ACH, CHANEVE CHW50L | 2, removable | ✅ Used for development; Hunt and aim |
| RTL8811AU | various 1-antenna sticks | 1 | ⚪ Should work (same driver path), untested |
| RTL8821AU | TP-Link Archer T2U Plus | 1 | ⚪ Should work, untested; no aim (one antenna) |

## In testing

| Chip | Example adapters | Antennas | Status |
|---|---|---|---|
| RTL8814AU | Alfa AWUS1900, COMFAST CF-958AC / CF-917AC, D-Link DWA-192, ASUS USB-AC68 | 4 | 🧪 Built into test APK v140/v141 (branch `devourer-update`) |
| RTL8852BU / RTL8832BU (Wi-Fi 6) | TP-Link Archer TX20U / TX20U Nano, ASUS USB-AX55 Nano, COMFAST CF-943AX / 8832BU / 8852BU, D-Link AX18U, EDIMAX EW-7822UMX, MSI AX1800 (Nano) | 2 | ✅ First whyfi capture 2026-12-22 (v171, Pixel 10a, `35bc:0108`): 3078 frames / 65 s survey, both bands, kick TX armed, 5 s bring-up. No aim (per-antenna 2.4 GHz unmeasured on the 8852B die) |

> 🚧 **TODO (adapters):** update after the v140/v141 tests and the
> maintainer's other adapters (models and USB IDs to be added).

## Possible later

devourer also supports these; whyfi would need their driver families built
in and a test adapter for each:

| Family | Chips | Example adapters |
|---|---|---|
| Jaguar2 | RTL8812BU, RTL8822BU, RTL8811CU, RTL8821CU | TP-Link Archer T3U / T3U Plus, COMFAST CF-811AC |
| Jaguar3 | RTL8812CU, RTL8822CU, RTL8812EU | LB-LINK WDN1300H, BL-M8812EU2 |
| MediaTek | MT7610U (receive-only) | Alfa AWUS036ACHM |
| Wi-Fi 6E | RTL8852CU, RTL8832CU (6 GHz) | TP-Link Archer TX50UH |

Full chip list: [devourer README](https://github.com/OpenIPC/devourer#supported-hardware).

## ALFA models: current whyfi coverage

ALFA branding alone does not establish support. The APK includes specific
driver families; compiling a family and checking synthetic RSSI reports is
separate from verifying a physical adapter on a phone.

| Model | Chip | Current whyfi status |
|---|---|---|
| AWUS036ACH / Type-C version | RTL8812AU | Used in whyfi development and field tests; CCK/OFDM parser-to-app RSSI regression checks |
| AWUS036AC | RTL8812AU | Same included driver family; no separate model-specific phone validation recorded |
| AWUS036ACS | RTL8811AU | Driver included; one antenna; RSSI phone validation still pending |
| AWUS1900 | RTL8814AU | Driver included, in testing; app RSSI currently considers A/B, so full four-chain and Aim coverage is not established |
| AWUS036ACM | MT7612U | Backend not compiled into the current APK |
| AWUS036ACHM | MT7610U | Backend not compiled into the current APK |
| AWUS036AXML | MT7921AUN | Unsupported in the current driver/build |

Chip references: [ALFA's model/chip table](https://docs.alfa.com.tw/Support/Compat/)
and [AWUS036AXML specifications](https://www.alfa.com.tw/products/awus036axml).
The whyfi column above describes this repository's build and available test
evidence, rather than the manufacturer's Linux-driver support.

## Connecting

- A USB-C (or micro-USB) **OTG** adapter or cable.
- These adapters draw up to ≈ 500 mA or more; if the adapter disconnects or
  the test fails at random, try a powered USB hub or a short, good cable.
- Run the **USB monitor test** first (🔌 USB adapter → Settings). It shows
  the adapter's USB ID and whether frames arrive.

### Sticks that show up as a CD-ROM ("ZeroCD")

Some Realtek sticks enumerate first as a virtual installer CD
(USB ID `0bda:1a2b`, product name "Realtek DISK") and only re-enumerate as
the Wi-Fi adapter once the CD is ejected. On a PC that is usb_modeswitch's
job; whyfi now prepares that known CD-mode identity automatically when it
is attached or when the app opens with it connected. Allow Android to open
whyfi for this device and grant USB access when prompted. The device list
refreshes when the stick reappears as Wi-Fi (including TP-Link's
`35bc:0108` identity); switching does not start a capture or diagnostic test.
Android may ask for USB access again for the Wi-Fi identity when it is used.
If permission is denied or preparation fails, the app reports the result
without repeatedly prompting; replug the adapter or use **Switch & Test**
in USB Settings for a manual attempt. A capture started against the CD entry
fails with `NetDevOpen` and is refused up front with a hint instead
(bench report 2026-12-22, Pixel 10a).

Automatic preparation still needs a physical-phone check: plug in with whyfi
closed and with it already open, grant USB access, and confirm the Wi-Fi
identity replaces the CD entry without Refresh. Also deny access once and
confirm there is no repeated prompt; replugging should allow a new attempt.

### Not supported

- **AIC8800-family sticks** (`a69c:5725`, "Aic MSC") — devourer has no AIC
  driver; the test refuses with "no driver for this chip". A Realtek- or
  MediaTek-chip stick is needed (see the tables above).

> 🚧 **TODO (verify):** the power figures and which phones needed a hub.

## Signal readings and location estimates

Finding APs and clients does not by itself provide a location estimate. The
mission needs a measured RSSI with its radio timestamp and a matching phone
location fix. Missing signal values must remain missing.

RTL8852BU/8832BU adapters deliver RSSI through a separate, paired PPDU status
report. whyfi decodes that format separately from the RTL8812AU family's
in-frame PHY report. Native regression tests cover both formats, and a
subsequent TP-Link capture confirmed saved RSSI paired with receiver fixes.
Each new driver revision still needs a physical-phone check. Older missions that saved no RSSI
cannot recover those measurements from the plain 802.11 PCAP.

## RSSI build guard and driver updates

Every Android `preBuild` runs `testNativeRssi`, including APK assembly and
unit-test builds. A failed native RSSI check fails Gradle, so the normal
builder watcher does not publish an APK. Run it separately with
`gradle :app:testNativeRssi` in the Android builder, or
`sh android/check-native-rssi.sh` with a host C++20 compiler.

The guard exercises Kestrel's PHY parser and the same upstream Jaguar parser
compiled into the APK, checking CCK/OFDM/HE readings and missing-status rules.
It does not replace physical checks on each adapter/chip and band.

The driver is pinned to `f7d939a` (2026-12-25), replacing `fd9bdaf`. Upstream's
[CCK fix #629](https://github.com/OpenIPC/devourer/pull/629), merged on
2026-12-23, fixes the older Jaguar/ALFA CCK issue. whyfi now reads that
normalized single-power value directly; the former local AGC/PWDB parser
patch has been removed. The parser-to-app guard covers the new contract.
The TP-Link/Kestrel fix from build 182 is retained for its separate PHY-status
contract. The EepromManager USB-ID workaround remains necessary.

For the AWUS036ACH family, the upgrade also includes upstream's power-off and
reset corrections (#627). Upstream USB 2-to-3 switching and BlockAck changes
for RTL8852C do not target the retained TP-Link RTL8852B adapter. whyfi does
not invoke those optional USB-speed switches; they are separate from its
existing CD-to-Wi-Fi preparation. No additional adapter family is enabled.
