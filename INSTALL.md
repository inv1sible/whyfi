# Install whyfi

[Overview](README.md) · [Usage](USAGE.md) · [Gallery](USECASES.md)

## Android app

1. On an **Android 9 or newer** phone, download the APK from
   [GitHub Releases](https://github.com/inv1sible/whyfi/releases/latest) or
   your team's whyfi server **Download** page.
2. Open it and allow installs from that browser or file manager.
3. Grant precise location, nearby-device/Bluetooth, phone-state and
   notification permissions when requested. Camera access is used for setup QR scanning.
4. Enable Android's location service. Choose your workspace and start scanning.

Updates are offered on app start. You can also use **Settings → App update →
Check for update**. Stop captures before installing an update.

<img src="screenshots/android-app-update.png" width="300" alt="App update prompt with anonymized background map labels">

Example update prompt; the version numbers shown are from the captured release.

Android requires the same signing key for in-place updates. A self-built
app may use a different key from the GitHub app: export/upload your files
before uninstalling to change signing keys. Uninstalling removes local data.

## USB adapters

Monitor mode runs through the app's userspace driver; no root or Android
kernel driver is required. Connect with a USB-C/OTG cable or adapter and grant
USB access when prompted. If the stick disconnects or resets, try a short
cable or powered hub.

| Adapter/chip | Current coverage |
|---|---|
| ALFA AWUS036ACH / Type-C, RTL8812AU | Used in development and field tests; two removable antenna sockets for Aim |
| TP-Link AX1800 / TX20U Nano, tested USB ID `35bc:0108`, RTL8852B/8832BU | Monitor capture and RSSI; Aim is not established for this chip |
| RTL8811AU / RTL8821AU | Driver included; individual models still need phone validation |
| RTL8814AU, e.g. ALFA AWUS1900 | Driver included, in testing; full four-antenna signal/Aim support is not established |

Other ALFA models do not automatically work. AWUS036ACM (MT7612U),
AWUS036ACHM (MT7610U) and AWUS036AXML (MT7921AUN) are not supported by the
current APK. See the [technical adapter reference](docs/usb-adapters.md)
for the complete build and validation details.

Known Realtek installer-CD sticks (`0bda:1a2b`) are automatically prepared
for Wi-Fi. Allow the Android USB prompts; the Wi-Fi identity may need a
second grant. If it stays in CD mode, replug it or use **Settings → USB
monitor test → Switch & Test**. The test is optional for normal capture.
Automatic preparation still needs validation on each phone/adapter combination.

<img src="screenshots/android-usb-settings.png" width="300" alt="Optional USB monitor diagnostic showing adapter information and test controls">

The diagnostic is optional. For scanning, tracking and report examples, see the
[anonymized screenshot gallery](USECASES.md).

## Self-hosted server

You need Git, Docker with Compose, and a machine reachable by the phones.
Allow roughly 10 GB of disk and 4 GB of RAM for app builds; requirements
vary with retained scans and captures.

```bash
git clone --recurse-submodules https://github.com/inv1sible/whyfi.git
cd whyfi
cp .env.example .env
```

Edit `.env` before starting:

| Setting | What to use |
|---|---|
| `DJANGO_SECRET_KEY` | A long random secret |
| `DJANGO_SUPERUSER_PASSWORD`, `POSTGRES_PASSWORD` | Your own strong passwords |
| `DJANGO_DEBUG` | `false` |
| `DJANGO_ALLOWED_HOSTS` | The server hostname/IP, rather than `*` |
| `WHYFI_PUBLIC_URL` | The URL reachable by phones; HTTPS for access over untrusted networks |
| `DJANGO_CSRF_TRUSTED_ORIGINS` | Your HTTPS origin when using a reverse proxy |
| `LOAD_DEMO_DATA` | `false` for a real deployment |
| `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` | Values matching your signing key, if building APKs |

```bash
docker compose up -d
```

Open `http://<server>:8000/` and log in with the admin account from `.env`.
Postgres, migrations and the initial admin account are set up on first start.
Keep port 8000 on your trusted network or behind your TLS reverse proxy.
For mission uploads, configure that proxy to accept request bodies larger
than the 200 MB PCAP limit.

### Build your own APK

Create a signing key once, before the first build. Keep it and its passwords
backed up; do not overwrite an existing deployment's key or commit it.

```bash
mkdir -p android/keystore
docker run --rm -it -v "$PWD/android/keystore:/k" eclipse-temurin:17-jdk \
  keytool -genkeypair -keystore /k/release.keystore -alias whyfi \
  -keyalg RSA -keysize 4096 -validity 10000
```

Enter passwords matching `.env`. On the web **Download** page choose
**Build Android App**. Wait for success, then install the downloadable APK.
The first build downloads the SDK and dependencies and can take considerably
longer than subsequent builds. See [Android build notes](docs/android-setup.md)
for troubleshooting.

### Pair phones and update

Web **Settings → Sensors → Create sensor** creates one phone's token and
setup QR. In the app, choose **Settings → Scan QR to configure** or
**Or paste setup code**. Keep the token and QR private. The web login is
separate from phone tokens; the server currently has one operator account.

To update the server:

```bash
git pull
git submodule update --init
docker compose up -d --build
```

Back up the database, stored media, `.env` and signing key before upgrading.
Migrations run at startup. Existing phones still need an app update to use
new Android features.
