# whyfi

**Find, track, locate and infiltrate** the radios around you, for authorized
assessments. whyfi is an Android app that sees Wi-Fi, Bluetooth, cellular,
GNSS and your local LAN, puts every device on a map, and walks you to it with
a signal-strength **Hunt** view. With a supported USB Wi-Fi adapter it also
captures 802.11 frames in monitor mode: access points, clients, probe
requests, handshakes, as evidence you can take home as PDF, log and PCAP.

The app works on its own. An optional self-hosted server (Docker) collects
scans from several phones, shows dashboards, heatmaps and AP localization in
a web app (PWA, also on iOS), and builds and distributes the app for your
team.

Use it only on networks and devices you are authorized to assess: see
[`DISCLAIMER.md`](DISCLAIMER.md).

## Screenshots

> 🚧 **TODO (screenshots):** all screenshots date from 2026-08-03 and predate
> Monitor, Track map and Hunt. Planned set for this table: app Track map,
> app Hunt, app Monitor Nearby, web dashboard. Shot list:
> [`docs/dev/docs-plan.md`](docs/dev/docs-plan.md#screenshots).

<table>
<tr>
<td align="center" valign="top">Mobile PWA<br/><img src="screenshots/01-mobile_dashboard.png" width="200"/></td>
<td align="center" valign="top">Android app<br/><img src="screenshots/21-app_dashboard.png" width="200"/></td>
</tr>
</table>

<table>
<tr>
<td align="center" valign="top">WiFi<br/><img src="screenshots/20260803054951-desktop_wifi.png" width="400"/></td>
<td align="center" valign="top">Heatmap<br/><img src="screenshots/20260803055214-desktop_heatmap.png" width="400"/></td>
</tr>
</table>

More in [`docs/screenshots.md`](docs/screenshots.md).

## Choose your setup

| | **A · App only** | **B · App + your own server** |
|---|---|---|
| You need | An Android phone (Android 9 or newer) | The phone, plus a machine with Docker |
| Install time | About 5 minutes | About 30–60 minutes (first build downloads the Android SDK) |
| You get | Scanning, map, Hunt, USB monitor mode, recordings and missions on the phone | All of A, plus multi-phone collection, web dashboards, heatmaps, AP localization, mission upload, remote control, your own app builds |
| Guide | [App guide](docs/app-guide.md) | [Server setup](docs/server-setup.md), then the [app guide](docs/app-guide.md) |

**A · App only.** Download the newest `whyfi-<version>.apk` from
[GitHub Releases](https://github.com/inv1sible/whyfi/releases/latest), allow
your browser to install apps, open it, grant location and Bluetooth. That's
it: details in the [app guide](docs/app-guide.md).

> 🚧 **TODO (release):** the newest GitHub release is v119 (2026-11-11). A
> fresh release is planned before the install party.

**B · App + your own server.**

```bash
git clone --recurse-submodules https://github.com/inv1sible/whyfi.git
cd whyfi
cp .env.example .env      # change the passwords
docker compose up -d
```

Open `http://localhost:8000`, log in with the admin account from `.env`, then
follow [server setup](docs/server-setup.md): create a signing key, build the
app on the **Download** page, and pair each phone by scanning its sensor's
setup QR code.

> ⚠️ **One key per install.** Android installs an update only if it is signed
> with the same key. An app from GitHub Releases and an app built by your own
> server have different keys: switching between them means uninstalling first
> (your phone's recordings are lost unless uploaded). Pick one source per
> phone.

## What you can do

> 🚧 **TODO (feature tour):** one line and one small screenshot per feature
> once the new screenshots exist.

- **Scan:** Wi-Fi, Bluetooth LE, cellular cells, GNSS, labeled by device type
  (routers, drones, trackers, hacking gadgets, …).
- **Track map:** where each device was heard, its estimated position with
  uncertainty, and the route you walked.
- **Hunt:** pick a device and follow the signal: a meter, warmer/colder, a
  compass ring pointing toward it, and a Geiger sound. Bluetooth with the
  phone itself, Wi-Fi with the USB adapter.
- **USB monitor mode:** see APs, clients, probe requests and EAPOL handshakes
  with an external adapter; record missions as PDF report, event log and
  PCAP. See [supported adapters](docs/usb-adapters.md).
- **LAN:** discover devices and open ports on the network you are connected
  to.
- **Server (optional):** dashboards, signal history, heatmaps, floor plans,
  AP localization with four estimators, mission downloads, app distribution.

## Documentation

| For | Read |
|---|---|
| Using the app | [App guide](docs/app-guide.md) |
| Hunting a Wi-Fi device | [Hunting guide](docs/hunting.md) (aim, reflections, walk check) |
| Running a server | [Server setup](docs/server-setup.md) |
| USB adapters | [Supported adapters](docs/usb-adapters.md) |
| What is done and what is next | [Roadmap](docs/roadmap.md) |
| Developers | [Architecture](docs/architecture.md), [API](docs/api.md), [Android build](docs/android-setup.md), [test checklist](docs/test-checklist.md) |

## Repository layout

- `android/`: the Kotlin app, including the native USB monitor-mode library
  (built from the `devourer` and `libusb` submodules under
  `android/app/src/main/cpp/`; clone with `--recurse-submodules` or run
  `git submodule update --init`).
- `backend/`: Django + DRF + Postgres API; serves the PWA and hosts APK
  downloads.
- `frontend/`: React + Vite PWA, built into the backend image.
- `mockloc/`: dev-only Android app that fakes GPS walks for emulator
  testing ([`mockloc/README.md`](mockloc/README.md)).
- `docs/`: user and developer documentation; design notes and plans live in
  `docs/dev/`.

## Status

whyfi listens, records and locates — and Net ops can go active: **⚡ Kick**
sends spoofed deauthentication/disassociation frames at an AP's BSS or a
single client during a capture, a per-row ⚡ icon in the Net ops device
list (no arm mode; a deliberate tap). Every kick is written to the mission
log. Use it only within your authorization (see
[`DISCLAIMER.md`](DISCLAIMER.md)); other active Wi-Fi tests are on the
[roadmap](docs/roadmap.md).

⚡ is a start/stop toggle for a continuous kick, and the `⚡ Kick:` chip on
the Net ops search line picks deauth, CSA (a forged channel-switch that
also works on PMF networks) or both.

Passively, ⚠ **Threats** (Net ops) watches the capture for attacks around
the team: deauth/disassoc floods, channel-switch (CSA) abuse and evil
twins, each one-shot per subject with a notification while capturing and a
line in the mission log and PDF (see
[`docs/net-ops-threats.md`](docs/net-ops-threats.md)).
