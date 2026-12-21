# App guide

How to install whyfi on an Android phone and use it, with or without a
server.

> 🚧 **TODO (screenshots):** one screenshot per section (marked 📷 below).
> Shot list in [`dev/docs-plan.md`](dev/docs-plan.md#screenshots).

## 1. Install

1. On the phone, open the newest release on
   [GitHub Releases](https://github.com/inv1sible/whyfi/releases/latest), or
   your team's server **Download** page, and download
   `whyfi-<version>.apk`.
2. Open the file. Android asks to allow installs from your browser or file
   manager: allow it once.
3. Updates: the app checks for newer builds by itself and offers them on
   start (GitHub Releases, and your server once one is set up).

Requirements: Android 9 (API 28) or newer. A USB adapter is optional (see
[§6](#6-usb-adapter-monitor-mode)).

> ⚠️ Apps from GitHub and from your own server are signed with different
> keys. To switch source, uninstall first; upload or export what you want to
> keep, because uninstalling deletes the phone's recordings and missions.

## 2. First start and permissions

| Permission | Why |
|---|---|
| Location (precise) | Android returns Wi-Fi and Bluetooth results only with location on; also places scans on the map |
| Nearby devices / Bluetooth | Bluetooth LE scanning and Hunt |
| Phone state | Cellular cell information |
| Notifications | The visible notification while scanning or capturing |
| Camera | Only to scan a server's setup QR code |

Turn on the phone's location service as well, otherwise Wi-Fi and Bluetooth
lists stay empty or stale.

> 🚧 **TODO (verify):** battery-optimisation exemption: when it is needed
> for long captures (Settings → "Exempt whyfi from battery optimisation").

## 3. The two workspaces

The bar at the top switches between:

- **📱 Phone radios:** tabs **Scan**, **Mission**, **LAN**, **Settings**:
  what the phone itself can see.
- **🔌 USB adapter:** monitor mode with an external Wi-Fi adapter: tabs
  **Live**, **Map**, **Missions**, device categories (APs, IoT, Cameras,
  Phones / laptops, …) and **Settings**.

## 4. Scan, record, map (📱 Phone radios)

📷 *Scan tab*

- **Scan** runs one pass over Wi-Fi, Bluetooth, cellular and GNSS, or keeps
  scanning between Start and Stop. Each pass is stored as a recording on the
  phone.
- Devices are labeled by type from a signature catalog (router vendors,
  drones, trackers, hacking gadgets, …). Labels are pattern matches, not
  proof.
- **Mission** shows the map: your position, where devices were heard, and an
  estimated position with an uncertainty circle once you have measured from
  several spots. Map and estimates update only while **Start** is pressed.
- **LAN** sweeps the network you are connected to for devices and open
  ports. This sends traffic: only on networks you may test.

📷 *Mission map*

## 5. Hunt: walk to a device

📷 *Hunt view*

Pick one device above the map, then switch **Map | Hunt**.

- **Bluetooth devices:** with the phone itself (Mission tab).
- **Wi-Fi devices:** with the USB adapter (USB adapter → Map). The adapter
  finds and stays on the device's channel by itself.

What you see: the signal in dBm with warmer/colder, a meter with your peak,
a minute of history, and a compass ring. Hold the phone against your chest
and turn slowly once around: your body blocks the signal from behind, so the
weakest direction points away from the device and the arrow points toward
it. 🔊 turns on a Geiger counter sound (media volume). **Reset** starts over
at a new spot.

**Aim with two antennas** (USB adapter with two antenna sockets): put a
directional antenna on one socket and a rod antenna on the other, and tap
**Aim A/B** to say which socket has the directional one. The aim bar then
shows how much more the directional antenna hears: point it around, the
device is where aim is highest.

> 🚧 **TODO (aim):** in field test (test APK v141). Confirm it works on
> 2.4 GHz, then add the antenna recommendation and a photo of the setup.

## 6. USB adapter (monitor mode)

📷 *USB adapter → Live*

1. Connect a [supported adapter](usb-adapters.md) with a USB-C/OTG adapter
   cable. Adapters draw a lot of power: a phone with a weak port may need a
   powered hub.
2. Switch to **🔌 USB adapter** → **Settings** and run the **USB monitor
   test**. After a successful test the other tabs work.
3. **Start** captures on all channels (or the channels you choose). **Live**
   shows access points with their clients, unassociated devices with the
   networks they probe for, and categories such as cameras and IoT.
4. A capture is a **mission**: a PDF report, an event log and (optional,
   **PCAP on/off**) a packet capture up to 200 MB, stored on the phone. Stop
   and Start continue the same mission; **Reset** begins a new one.
5. **Missions** lists them: open the PDF, export the PCAP (e.g. for
   Wireshark), replay a mission on the map, or upload it to your server.

> 🚧 **TODO (verify):** the noise filter (Settings → Monitor noise filter),
> favorites, hidden APs and replay deserve a short paragraph each; today
> they are only described in [`test-checklist.md`](test-checklist.md).

## 7. Connect to a server (optional)

On the server's web app, **Settings → Sensors → Create sensor** shows a setup
QR code. In the app, **Settings → Scan QR to configure** and point the camera
at it (or **Or paste setup code**). That's all: backend URL and token are set.

Once connected the app offers to upload recordings and missions made before
(**Upload all**, choose, or **Keep on phone**), uploads new scans
automatically, and shows **Remote control** in Settings so scans can be
started from the web app (only after you switch it on).

## 8. Getting help

**Settings → Scan log → Send** sends the app's log to your server (only when
connected). Bugs and questions:
[GitHub issues](https://github.com/inv1sible/whyfi/issues).

> 🚧 **TODO (install party):** a one-page cheat sheet (QR to the release,
> 5 steps, who to ask) derived from §1–§3.
