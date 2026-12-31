# Handshake harvest + lucky-shot (design)

Date: 2026-12-30 · Approved in conversation (approach A, phone-first cracking,
extendable built-in wordlist in Settings, dimmed key for partial handshakes,
Pixie-Dust mark for WPS-advertising APs).

## Intent

wifite2-style PSK recovery, on the phone: capture WPA 4-way handshakes
passively or by kicking a client, surface them in Net ops, and run a
"lucky shot" dictionary attack on the phone against a built-in wordlist
that the maintainer can extend in Settings.

Why: the maintainer's stated goal is a lucky-shot system against password
hashes. Verified against the latest Pixel 10a mission (2026-12-30, 99k
frames): a client of "Cafe Hahn Cube 2" did a handshake but only M1+M4
were captured — the exact gap this feature closes. All 8 APs in that
capture are WPA2-PSK-CCMP (no WPA3/802.1X), i.e. offline-crackable once the
handshake is complete.

## Goals

1. Per client↔AP EAPOL tracking with message classification (M1..M4,
   PMKID from M1 KDE) in the native capture path.
2. Net ops shows handshakes: solid 🔑 for a complete 4-way (M1+M2 at
   least, or M2+M3), **dimmed/grayed 🔑 for partial** captures (any
   EAPOL-Key traffic without a crackable pair). Details show which
   messages were seen.
3. Harvest action on a client row (and an AP row for one of its
   clients): kick via the existing deauth TX, watch, self-stop when a
   complete handshake appears (or timeout). Reuses ⚡'s arbitration and
   channel-hold machinery.
4. Lucky-shot cracker on the phone: PBKDF2-HMAC-SHA1 (4096 iters,
   SSID salt) per candidate, MIC verification against the captured
   frames; wordlist = built-in bundle (top passwords + SSID-derived
   variants, wifite2-style rules) plus user-added words managed in
   Settings. Result (found PSK or "no luck") shown per handshake; a
   found PSK lands in the mission log/PDF.
5. APs advertising WPS get a Pixie-Dust mark (🪄) in Net ops — the
   attack itself is phase 2, the mark shows where it applies
   (WPS present and not setup-locked; both fields already tracked).

## Non-goals (for this phase)

- Karma / evil-twin AP emulation (approach B) — later, builds on this.
- 802.1X/MSCHAPv2 loot (approach C) — only if an enterprise target comes.
- The Pixie-Dust attack itself — icon/mark only.
- Backend/server-side cracking with big lists — later (PCAPs already
  upload on Wi-Fi).
- WPA3/SAE handshakes: not offline-crackable; no special handling, they
  simply won't MIC-verify.
- ~~Storing found PSKs on the server — local only for now.~~ SUPERSEDED
  (maintainer 2026-12-30, same day): found PSKs DO upload with the
  mission log and land in `MonitorMission.lucky_shots` for the web UI.

## Constraints

- One monitor adapter: capture and TX already share the handle (InitWrite +
  StartRxLoop, ⚡'s pattern); harvest must use the same kick path and
  respect the existing Hunt↔kick arbitration.
- Native↔Kotlin device exchange is the `devices()` TSV (30 columns today)
  — new fields are appended columns; keep native and
  `SniffedDevices.parse` in sync (same discipline as RadioFormat).
- PDF opsec: hidden APs are scrubbed everywhere in mission PDFs
  (MonitorApVisibility); any new handshake/PSK reporting must route
  through the same scrubbing.
- Phone CPU: ~4096 PBKDF2 iters per guess ≈ ms each; a 5k list is
  seconds. Run on a background coroutine, report progress, cancelable.
- Wordlist lives in app storage (bundled asset + user words via
  SettingsRepository); no wordlist upload to the server.

## Approach (as chosen in conversation)

**A. Kick → capture → crack (wifite2 classic)** — chosen. Reuses ⚡ kick
and the always-on PCAP capture; the new native work is per-pair EAPOL
classification, the rest is plumbing and a small Kotlin cracker.

Alternatives deferred: **B. Karma** (become the AP — needs an AP-side
authenticator, devourer has only the client station core), **C. evil twin
for 802.1X** (real hash loot, biggest lift).

## Design details

- **Native (`whyfiusb.cpp`)**: in the data-frame path, for each EAPOL-Key
  frame classify the message from the Key Info bits (KeyACK/MIC/Install/
  Secure → M1..M4; group-key M3/M4 ignored for PSK cracking) and record
  per (client MAC, AP MAC) pair: a 4-bit message mask + PMKID when an M1
  carries one. Exported via two new appended TSV columns on the *client*
  row: `pairs` = `apMAC:mask[,apMAC:mask]`, `pmkids` = `apMAC:hex[,...]`.
- **Kotlin model** (`SniffedDevices.Device`): `handshakePairs: Map<String,
  Int>` (mask), `pmkids: Map<String, String>`; completeness helpers
  (`hasCompleteHandshake`, `partial`).
- **Net ops UI**: client rows get 🔑 (solid when complete, dimmed/grayed
  when partial); AP rows get 🪄 when `wps == true && wpsLocked == "no"`
  (fields exist). Tap on 🔑 shows messages seen + harvest/crack actions.
- **Harvest**: reuses kick machinery (channel hold on the AP's annCh,
  one-active-kick arbitration, kick_start/kick_stop mission events);
  watches the pair's mask until crackable or a timeout (default ~30 s),
  then stops the kick and toasts the outcome.
- **Cracker** (new `usbmon/LuckyShot.kt`): input = PCAP? No — the raw
  M1/M2 (or M2/M3) frames. Simplest reliable source: re-read the mission
  PCAP on the phone when running live; for completed missions, the local
  PCAP file. Extract ANonce/SNonce/MIC/BSSID/SSID, then try candidates:
  built-in asset wordlist + user words + SSID-derived mutations. Verify
  MIC (HMAC-SHA1 over the EAPOL frame with the derived KCK). Report
  per-handshake; found PSK written to the mission log + PDF.
- **Settings**: new "Lucky shot" section (USB monitor settings): shows
  built-in wordlist size, an editor for user-added words (one per line),
  enable/disable auto-run on new complete handshakes (default: manual).
- **Tests**: native classification unit-tested via the existing host
  selftest pattern (KickFramesSelftest style vectors — real EAPOL-Key
  frames from the analyzed capture); Kotlin: LuckyShot against known
  PSK/frame vectors (record a synthetic 4-way), TSV parse round-trip,
  icon/partial logic, PDF scrub of hidden-AP handshakes.

## Open items left to the builder

- Exact bundled wordlist contents (aim ~5k entries, German + English).
- Whether the 🔑 tap target is the row or a dedicated chip (follow Net ops
  row patterns).
- Harvest timeout default.

## Bench results (2026-12-31, Lyk)

Verified server-side against the uploaded `lykers` capture (mission
2b98dfdb): extraction, same-run M1/M2 pairing, beacon SSID salt and the
PBKDF2→PRF-512→MIC math all reproduce exactly; the `noluck` was
genuine (the PSK is simply not in the wordlist). Kick → reconnect →
full M1–M4 pairs worked on the lykers mesh (6 complete pairs in one
mission). A known-PSK pass/fail on a WPA2-PSK net is still pending.

### WPA3/SAE behavior (the UF-HME bench)

A WPA2-style offline crack can never verify on SAE — the PMK comes from
the Dragonfly exchange, not PBKDF2(PSK, SSID). UF-HME is
`RSN · SAE · PMF required`. The UI says so twice:

- **Upfront** (2026-12-31, maintainer ask "why don't I get a hint on
  WPA3 beforehand"): the 🔑 tap's running toast immediately says a
  WPA2-style password won't verify (`LuckyShotUi.saeAp` — the AP row
  itself, or a client row's known APs, by AKM or security line).
- **Post-crack**: the no-luck dialog explains it and still offers the
  hashcat-22000 line for external attacks.

### Fixes from this bench round

- The result toast ran on the `Dispatchers.Default` worker (no
  `Looper`): Toast threw, the catch toasted again, the second throw was
  uncaught — the whole app closed the instant a crack finished. Both
  toasts hop to Main now (`MonitorScreen.startLuckyShot`).
- `LuckyShot.ssidFor`'s beacon filter masked with `0xff` instead of
  `0x0f` — 0 of 1,510 real beacons matched, so the SSID-from-PCAP salt
  fallback always returned null (empty salt ⇒ guaranteed noluck).
  Pinned by a real-layout beacon test.
- The crack runs ONE pair only; a full wordlist pass is ~80 s on the
  Pixel 10a. Progress/cancel UI is still open (see plans ledger).
