# Android app: build notes

## Building (no Android Studio, no terminal required)

The normal path is the PWA's Download page → **Build Android App** button
(see `docs/server-setup.md`) — `docker compose up` already starts
`android-builder` as an always-on watcher, so this works out of the box.

Under the hood: the backend writes a build request to the shared
`build_output` volume; `android-builder`'s poll loop (`android/docker-build.sh`)
picks it up, runs a headless Gradle build (`gradle assembleRelease`) with
the Android SDK cmdline-tools and licenses pre-accepted, and writes the
resulting (signed, if a keystore is present) APK plus a state file back to
that same volume. The backend picks up "SUCCESS" on the next status poll
and registers the release automatically. No Docker socket is involved
anywhere in this — see `MEMORY.md` for why that was deliberately avoided.

If you want to trigger this from a script instead of the UI:
`POST /api/v1/android-build/trigger/` (session-authenticated, needs the
`X-CSRFToken` header — see `docs/api.md`), then poll
`GET /api/v1/android-build/status/`.

If you want to iterate with Android Studio locally instead, you can still
open `/android` as a normal Gradle project — the Docker path is just the one
this repo guarantees works with nothing but Docker installed.

The Dockerfile pins a specific Android cmdline-tools build number
(`ANDROID_CMDLINE_TOOLS_VERSION` build arg, currently `14742923`). Google
periodically removes old builds from its download server; if the build
fails on the `curl` step with a 404, look up the current build number at
https://developer.android.com/tools/releases/cmdline-tools and pass
`--build-arg ANDROID_CMDLINE_TOOLS_VERSION=<new-number>`.

## Why a physical device is required for testing

The build container only *compiles* — it does not emulate any radio hardware.
An emulator's virtual WiFi/cellular/BLE/GNSS do not produce real
`ScanResult`/`CellInfo`/BLE-advertisement/`GnssStatus` data, so none of this
app's actual functionality can be verified without a real device.

## Testing on a physical device

The build container only compiles. The manual release checks live in
[`test-checklist.md`](test-checklist.md).

## Permissions this app requests

| Permission | Used for |
|---|---|
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | Wi-Fi/BLE results (Android requires location), geotagging |
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | Wi-Fi scans, RTT ranging |
| `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT` (API 31+); `BLUETOOTH`, `BLUETOOTH_ADMIN` (API ≤ 30) | BLE scanning, Hunt |
| `READ_PHONE_STATE` | Cellular cell information |
| `CAMERA` | Scanning the server's setup QR code |
| `UWB_RANGING` | Only if a "locate this device" UWB action is used |
| `INTERNET`, `ACCESS_NETWORK_STATE` | Server uploads, LAN scanner (plain TCP sockets), map tiles |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Scanning and USB capture while the screen is off |
| `POST_NOTIFICATIONS` | The visible notification during scans/captures |
| `REQUEST_INSTALL_PACKAGES` | Installing app updates from the server or GitHub |
| feature `android.hardware.usb.host` | USB monitor-mode adapters |

On Android 9–11 (API 28–30) Bluetooth is gated by the install-time
`BLUETOOTH` and `BLUETOOTH_ADMIN` permissions, declared with
`maxSdkVersion="30"`. Without them even reading `BluetoothAdapter.isEnabled`
throws `SecurityException`, which crashed the Scan tab on those versions until
PR #1. Don't drop them while `minSdk` is below 31.
