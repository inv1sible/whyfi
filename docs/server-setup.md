# Server setup

Run your own whyfi server: it collects scans and missions from your phones,
shows them in a web app (PWA), and builds and distributes the Android app
for your team. The app also works without it: see the
[app guide](app-guide.md).

> 🚧 **TODO (dry run):** run this page from scratch in a clean directory
> before the install party, measure the times and disk use, and fill in the
> numbers marked "≈".

## 1. What you need

- A Linux machine (or macOS / Windows with Docker Desktop) with **Docker**
  and the **Compose** plugin.
- ≈ 10 GB free disk (Android SDK, Gradle cache, Postgres) and ≈ 4 GB RAM for
  app builds.
- Git, to clone with the USB driver submodules.
- Optional: a reverse proxy with TLS (e.g. Nginx Proxy Manager) if phones
  connect from outside your LAN. The stack ships no proxy on purpose.

## 2. Start it

```bash
git clone --recurse-submodules https://github.com/inv1sible/whyfi.git
cd whyfi
cp .env.example .env
```

Edit `.env` before the first start, at least:

| Variable | Set to |
|---|---|
| `DJANGO_SECRET_KEY` | a long random string |
| `DJANGO_SUPERUSER_PASSWORD` | your admin password (login for web app and `/admin/`) |
| `POSTGRES_PASSWORD` | a random password |
| `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_PASSWORD` | passwords for the signing key (§3) |
| `WHYFI_PUBLIC_URL` | the URL phones use to reach the server, e.g. `http://192.168.1.50:8000`; baked into your app builds as the default |
| `DJANGO_CSRF_TRUSTED_ORIGINS` | the same URL when you serve over HTTPS |
| `LOAD_DEMO_DATA` | `false` if you don't want demo scans |

```bash
docker compose up -d
```

This starts `postgres`, `backend` and `android-builder` (idles until you
build). On first boot the backend waits for Postgres, runs migrations,
creates the admin user from `.env` and, if `LOAD_DEMO_DATA=true`, loads demo
data. Open `http://<host>:8000/` and log in.

Forgot `--recurse-submodules`? Run `git submodule update --init`; without
the submodules the app build fails.

## 3. Create the signing key (once)

Android installs an update only if it is signed with the same key, so create
one key and keep it forever (back it up; never commit it):

```bash
mkdir -p android/keystore
docker run --rm -it -v "$PWD/android/keystore:/k" eclipse-temurin:17-jdk \
  keytool -genkeypair -keystore /k/release.keystore -alias whyfi \
  -keyalg RSA -keysize 4096 -validity 10000
```

Use the passwords and alias from `.env` (`ANDROID_KEYSTORE_PASSWORD`,
`ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`).

> 🚧 **TODO (verify):** the command above in the dry run (image, password
> prompts, file permissions for the builder), and what happens without a key
> (the docs used to say "unsigned builds", which phones refuse to install).

> ⚠️ Your key differs from the one behind the GitHub releases. Phones that
> installed the GitHub app must uninstall it before installing yours.

## 4. Build the app

Web app → **Download** → **Build Android App**. The build runs in the
`android-builder` container (Gradle + Android SDK, no Android Studio) and
shows its log live. The first build takes ≈ 15–30 minutes, later ones a few
minutes. When it finishes, the page shows a download link and a QR code for
phones. Version codes count up by themselves, so phones offer each new build
as an update.

Scripted: `POST /api/v1/android-build/trigger/`, then poll
`GET /api/v1/android-build/status/` (see [`api.md`](api.md)). An APK built
elsewhere can be registered with
`manage.py import_apk <path> --version-code=N --version-name=X`.

How it works and how to fix a failing SDK download:
[`android-setup.md`](android-setup.md).

## 5. Pair phones

Web app → **Settings → Sensors** → enter a name → **Create sensor**. The page
shows the sensor's token and a **setup QR code**. In the app: **Settings →
Scan QR to configure**. One sensor per phone. **Regenerate token** replaces a
lost token (the old one stops working at once). `/admin/` → Sensors works
too.

Sensor tokens only authorize a phone's uploads; the web app login is the
admin account from `.env`. There is one operator account, no multi-user
support.

## 6. Mission uploads

Phones upload USB monitor missions (PDF, log, PCAP up to 200 MB). Behind a
reverse proxy, allow request bodies above 200 MB, or uploads of large
captures fail.

## 7. Updating the server

```bash
git pull
git submodule update --init
docker compose up -d --build
```

Migrations run on start. Keep `.env` and `android/keystore/`.

> 🚧 **TODO (verify):** confirm the update sequence in the dry run.

## Environment variables

`.env.example` lists all of them with working defaults and comments.
