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
| RTL8852BU / RTL8832BU (Wi-Fi 6) | TP-Link Archer TX20U / TX20U Nano, ASUS USB-AX55 Nano, COMFAST CF-943AX / 8832BU / 8852BU, D-Link AX18U, EDIMAX EW-7822UMX, MSI AX1800 (Nano) | 2 | 🧪 Kestrel backend compiled in from v171 (bench report 2026-12-22: a ZeroCD stick switched to `35bc:0108`); monitor RX + TX injection on-air validated in devourer on PC; whyfi-on-phone untested |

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
job; whyfi does it in the app: the USB monitor test offers a **"Switch to
Wi-Fi mode"** button on such a stick — after it, refresh the device list
and pick the new (Wi-Fi) entry. A capture started against the CD entry
fails with `NetDevOpen` and is refused up front with a hint instead
(bench report 2026-12-22, Pixel 10a).

### Not supported

- **AIC8800-family sticks** (`a69c:5725`, "Aic MSC") — devourer has no AIC
  driver; the test refuses with "no driver for this chip". A Realtek- or
  MediaTek-chip stick is needed (see the tables above).

> 🚧 **TODO (verify):** the power figures and which phones needed a hub.
