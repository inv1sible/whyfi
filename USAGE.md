# Using whyfi

[Overview](README.md) · [Install](INSTALL.md) · [Use cases and gallery](USECASES.md)

## Phone radios

Choose **📱 Phone radios** at the top. **Scan** runs a single pass or a
continuous session across the enabled radios. Recordings stay on the phone
and upload when configured. **Track** shows your position, measurements
and available device estimates. **LAN** discovers hosts and open ports on
the connected network; it sends network traffic.

Leave precise location and Android location services enabled for scanning
and positioned readings. Vendor/type labels are informational matches.

## USB capture

1. Connect the [adapter](INSTALL.md#usb-adapters), select **🔌 USB adapter**
   and grant USB access.
2. In **Scan**, choose channels if needed and set **PCAP on/off** before
   pressing **Start**. Scan lists access points, their clients and
   unassociated devices with observed probe activity.
3. Pin/favorite devices you want to return to. The filter menu beside search
   controls visibility, age and sorting. Noise filters and hidden devices
   affect the view; they do not erase raw capture evidence.
4. Use **Net ops** for the category-filtered inventory and observed threat
   indicators. Passive warnings cover suspicious deauth/disassociation,
   channel-switch activity and possible evil twins. These are observations
   requiring review, not proof of an attack. Active controls transmit traffic
   and require authorization for the selected network and devices.
5. Press **Stop** to save. **Start** continues the same mission; **Reset**
   closes it and clears favorites so the next capture starts a new mission.

### Net ops quick how-to: kick, lure, handshake, lucky shot

Two roads to a handshake — **kick** (push the client off its network so it
reconnects where you can hear) and **lure** (the client comes to you):

1. **Kicking** — with a capture running, tap a device's ⚡. Continuous mode
   deauthenticates until you tap again; the burger menu's Kick section
   switches mode and intensity. Authorized engagements only.
2. **Luring (🧲)** — tap an eligible WPA2 AP's 🧲 in the Scan view. The
   phone answers that network's probe requests as a rogue AP with the same
   name: a client that probes for it associates to *you*, sends its
   handshake, and is captured — nobody is kicked off. It drops off by
   itself (the lure cannot know the real password) and retries; every
   retry is another catch. Tap 🧲 again to stop and see how many pairs
   you caught. **🧲 Any probe** in the Net ops burger lures *every*
   probing client — the loud variant, including hidden-network clients
   whose probes reveal the name. WPA3/SAE networks are greyed out: their
   clients never complete a WPA2 handshake against the lure. A comfortable
   client may not probe for hours — ⚡ the real AP once to loosen it,
   then 🧲.
3. **Harvest a handshake** — a dimmed 🔑 on a client means whyfi heard
   WPA key traffic but not a complete four-way handshake. Tap it: the
   client is kicked and re-associates, and the capture catches the full
   exchange. The 🔑 turns solid when the handshake is crackable.
4. **Attacks start directly** (no confirmation): tap ⚡, a dimmed 🔑 or 🪄
   and it runs — the icon spins while it does; tap it again to stop. All
   attack icons stay visible and are greyed out when they cannot run (no
   capture, no target, or the AP is not eligible).
5. **Lucky shot** — tap the solid 🔑. The phone tries the handshake's
   password offline: the built-in wordlist, your words from
   **Settings → 🔑 Lucky shot**, and guesses derived from the network name.
   A found password shows in a dialog and in the mission PDF's *Lucky
   shots* section. With a server, found passwords also appear in the web
   UI under **USB monitoring**. This works on replays too — the solid 🔑
   of a saved mission cracks against its stored PCAP.
6. **Copy password / hash** — the lucky-shot dialog has *Copy password*
   (when found; a row whose password is already known reveals it without
   re-running) and *Copy hash* (the handshake as a hashcat-22000 line —
   paste into hashcat or an online cracker).
7. **From the Scan view too** — Live cards show every icon in a compact
   two-column grid (map, hunt, kick, handshake, karma on APs,
   hide, favorite): tapping an attack favorites the device and starts it
   right there, spinning on the card. In Net ops, favorites stay pinned
   at the top (the burger's Order menu also offers Latest and Strongest),
   and the **Updates 📜/✋** toggle at the bottom freezes or live-follows
   the list in both views.
8. **🪄** marks APs that advertise unlocked WPS — its dialog explains the
   coming Pixie-Dust attack (the attack itself is next).

A mission retains an event log and, if enabled, a PCAP capped at 200 MB.
**Scan → Missions → Create PDF** generates its report on request.
**Open/Export PDF**, **Export PCAP**, **Export full log** and **Replay** let
you review and share the saved evidence. Existing reports can be refreshed
after more data is collected. The screenshots in the [gallery](USECASES.md)
show these controls in context.

With a server configured, **Settings → Mission upload** controls automatic
upload after Stop: logs on any network, PCAP on Wi-Fi. Local files remain.

## Track and location estimates

Select a device in **Track**. The receiver path and reading points describe
where you measured; the device marker and uncertainty describe an estimate.
Collect signal readings from several distinct positions, preferably with
a good location fix. A single sighting is not a known device position.

The map controls show measurements, path, cones and available estimation
options. Saved missions can be replayed along their timeline.

**No readings?** Check that Scan/Hunt displays real dBm readings, location
services are enabled, and receiver fixes are being saved. A detected AP with
missing RSSI cannot supply positioned signal measurements. Older missions
that saved no RSSI cannot recover it from their plain 802.11 PCAP.

## Hunt

Select a device in **Track**, then switch **Map | Hunt**, or use its compass
action in a device list. The app tunes to a Wi-Fi target's channel.
Bluetooth Hunt uses the phone; Wi-Fi Hunt requires the USB adapter.

- Watch dBm, warmer/colder, peak and signal history. Less-negative dBm means
  a stronger signal. The direction ring needs measurements before it helps.
- Turn slowly, then walk a few metres and compare the signal. Repeat from
  another spot: walls and reflections can produce misleading directions.
- With a directional antenna and an omni on a two-socket adapter, set
  **Aim A/B** to the directional socket. The Aim bar compares the antennas;
  use antennas appropriate for the target band. Without them, use normal Hunt.
- 🔊 enables Geiger sound using media volume. When very close, follow
  changes in signal rather than relying on a direction arrow.

**Saved hunts.** Open **🗂** in Hunt or **Missions → Hunts**. A hunt can be
exported as a PDF. **Walk on map** lets you place Start and End and adjust
turn/step length. This is a step/heading reconstruction and can drift;
it is not a precise surveyed route.

## Server and web app

Pair through **Settings → Scan QR to configure**. When first paired, choose
whether to upload older recordings or keep them on the phone. New data
uploads according to the app settings. Enable **Remote control** on the
phone only when you want the web app to control scanning.

The web app provides radio tables, dashboards, signal history, heatmaps,
floor plans, localization comparisons and mission downloads. A coverage
heatmap describes where signal was heard; a localization estimate predicts
where a transmitter may be. Keep the measurement quality and uncertainty
in view when comparing results.

## Troubleshooting

| Symptom | Check |
|---|---|
| Empty phone results | Permissions and Android location service; allow time for a fresh scan |
| Stick stays in CD mode | Grant USB access, replug, or run Switch & Test in USB Settings |
| Adapter disconnects | Cable, phone power budget or a powered hub |
| No USB frames | Correct chipset/USB identity; optional USB monitor test |
| No estimate or unstable direction | RSSI, receiver fixes, movement, distance and reflections |
| No update offered | Stop capture, then Settings → App update → Check for update |
| Update will not install | Matching signing key and a newer version; export data before uninstalling |

For help, send **Settings → Scan log → Send** to your configured server or
open a [GitHub issue](https://github.com/inv1sible/whyfi/issues). Remove
credentials and personal survey data before sharing logs publicly.
