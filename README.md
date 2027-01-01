# whyfi — Wireless Hunting. Your Field Intelligence.

**Ask questions of the wireless world. Understand how it works.**

**Find, track, locate and infiltrate** the radios around you, for authorized
assessments. whyfi turns an Android phone into a field survey tool for Wi-Fi,
Bluetooth, cellular, GNSS and LAN.
Add a supported USB Wi-Fi adapter to see access points, clients and probe
activity, follow a signal with Hunt, kick or lure clients, capture WPA
handshakes and
try their passwords on the phone — and take home mission reports and PCAPs.

The app works on its own. An optional self-hosted server adds shared history,
web maps, heatmaps, localization, mission uploads and app distribution.

The name began with **why?** — a play on Wi-Fi and the idea of asking
questions about wireless signals: what is happening over the air, why does
it happen, and how does it work?

<table>
<tr>
<td align="center">Scan<br><img src="screenshots/android-usb-scan.png" width="230" alt="USB Scan showing access points and signal readings"></td>
<td align="center">Track<br><img src="screenshots/android-usb-track.png" width="230" alt="Track map with receiver measurements and a device estimate"></td>
<td align="center">Hunt<br><img src="screenshots/android-usb-hunt.png" width="230" alt="Hunt signal history and direction ring"></td>
</tr>
</table>

[Install](INSTALL.md) · [Usage](USAGE.md) · [Use cases and gallery](USECASES.md)

## Get started

1. Download the latest APK from [GitHub Releases](https://github.com/inv1sible/whyfi/releases/latest)
   or your team's server. Open it and allow installation from your browser.
2. Grant precise location and the requested radio permissions. Enable the
   phone's location service. Android 9 or newer is required.
3. Use the switch at the top to choose **📱 Phone radios** or **🔌 USB adapter**.

| Workspace | What to do |
|---|---|
| Phone radios | **Scan** for Wi-Fi, Bluetooth, cellular and GNSS; **Track** measurements on the map; use **LAN** for your connected network |
| USB adapter | Connect the adapter, grant USB access, open **Scan** and press **Start**; use **Track** for Map/Hunt and **Net ops** for the filtered device inventory |

## Scan, track, save

**Scan** shows devices and their signal readings. Type/vendor labels are
hints from a signature catalog, not proof of a device's identity.

**Track** shows where readings were collected and, when there is enough
positioned signal data, an estimated device location with uncertainty.
Walk and collect measurements from several positions.

**Hunt** follows one selected device: dBm, warmer/colder, signal history,
a direction ring and optional Geiger sound. Bluetooth uses the phone;
Wi-Fi uses the USB adapter. Directional aiming needs suitable antennas.

**Stop** saves a USB capture. **Scan → Missions** opens saved missions:
create a PDF, export the log or recorded PCAP, and replay the measurements.
**Start** continues the current mission; **Reset** closes it for a new one.

## Net ops: kick, lure, harvest, lucky shot

The USB adapter can also transmit. With a capture running, **Net ops** is
the filtered device inventory with active radio operations. Two ways to get
a client's handshake onto your screen — **kicking** and **luring**:

- **Kicking (⚡)** — *push*: you disconnect a client from its network with
  spoofed deauthentication, continuously or as a single burst; when it
  reconnects, the capture catches the handshake.
- **Luring (🧲)** — *pull*: no one is disconnected. The phone answers a
  WPA2 network's probe requests as a rogue AP carrying the same name, the
  client associates to it voluntarily — and the handshake it sends there
  is captured. It drops off on its own and retries, each retry another
  catch.

- **⚡ Kick** — tap a device's ⚡ to disconnect it from its network with
  spoofed deauthentication, continuously or as a single burst.
- **🔑 Handshakes** — whyfi tracks the WPA four-way handshake for every
  client↔AP pair it hears. A dimmed 🔑 means partial traffic; tap it to
  **harvest**: the client is kicked and the capture catches the full
  handshake. A solid 🔑 means a crackable handshake is in the PCAP.
- **🔑 Lucky shot** — tap a solid 🔑 to try the handshake's password on the
  phone, wifite2-style: a built-in wordlist plus your own words
  (**Settings → 🔑 Lucky shot**) plus guesses derived from the network name.
  Found passwords show in a dialog, in the mission PDF, and — with a
  server — in the web UI's USB monitoring page.
- **🧲 Karma lure** — tap an eligible WPA2 AP's 🧲 (Scan view) to lure
  that network's clients; **🧲 Any probe** in the Net ops burger lures
  every probing client, hidden-network clients included. WPA3/SAE networks
  are greyed out (their clients never complete a WPA2 handshake against
  the lure).
- **🪄 Pixie-Dust** — APs that advertise unlocked WPS carry 🪄: the
  three-exchange WPS attack against the AP.

Authorized engagements only. See [DISCLAIMER.md](DISCLAIMER.md).

For USB, start with the ALFA AWUS036ACH / Type-C (RTL8812AU) or the tested
TP-Link AX1800 identity `35bc:0108` (RTL8852B/8832BU). Buy by chipset and
hardware revision; a similar product name does not guarantee support.
[Adapter details and setup](INSTALL.md#usb-adapters).

## Optional server

Run the Docker stack, then pair each phone through **Settings → Scan QR to
configure** using the setup QR in the web app's **Settings → Sensors**.
The server collects uploaded scans and missions and provides dashboards,
heatmaps, floor plans, localization and remote control. Remote scanning
requires opt-in on the phone. [Server installation](INSTALL.md#self-hosted-server).

## Help and development

Use **Settings → Scan log → Send** when connected to your server, or report
problems through [GitHub issues](https://github.com/inv1sible/whyfi/issues).

Development references: [architecture](docs/architecture.md),
[API](docs/api.md), [Android builds](docs/android-setup.md),
[test checklist](docs/test-checklist.md) and [roadmap](docs/roadmap.md).
The source lives in `android/`, `backend/` and `frontend/`.

Use whyfi only on networks and devices you are authorized to assess.
See [DISCLAIMER.md](DISCLAIMER.md).
