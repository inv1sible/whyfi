# Pixie-Dust round (design)

Date: 2026-12-31 · Approved in conversation (Q1 both PIN+PSK; Q2 monitor-mode
exchange, capture stays live; Q3 bench = Magenta APs at home; Q4 export
fallback; backend may run the full attack on uploaded exchanges).

## Intent

Turn the 🪄 mark into the real attack: associate to a WPS-advertising,
unlocked AP from monitor mode, run the WPS enrollee exchange, recover the
8-digit PIN offline on the phone (pixie dust), and — with the PIN —
complete the full exchange (M1–M8) to obtain the WPA PSK. Authorized
engagements only (DISCLAIMER.md), same as ⚡/🔑.

## How it works (design decisions)

- **Monitor-mode association (no managed mode, no capture pause).** The
  adapter stays in monitor mode; the target AP's channel is held (the ⚡
  kick-hold pattern); auth/assoc/EAPOL frames are injected via the kick TX
  path and the AP's replies are read from the live capture. Like reaver on
  a monitor interface. A running kick/harvest stops first (one active radio
  op); the capture itself keeps running.
- **Kotlin-first, TDD-able.** `Wps.kt` (pure): EAPOL-EAP framing, EAP
  identity/expanded WSC messages, M1..M8 TLV build/parse, WPS KDF
  (HMAC-SHA256), DH (WPS group 5, via javax.crypto), PSK1/PSK2, E-Hash,
  Authenticator, AES-CBC Encrypted Settings (M8 credentials). All JVM
  crypto — unit-testable without JNI, the LuckyShot pattern.
- **`WpsPixie.kt` (pure):** the weak-PRNG attack classes on M2's public
  key/nonce (time-seeded, MAC-seeded, trivial families first), structured
  extendable like the wordlist. No weakness found → the dialog offers
  copy-the-exchange (M1/M2 hex) for external pixiewps; the exchange also
  uploads with the mission so the backend can run the full attack later.
- **`WpsEnrollee.kt` + service:** the state machine driving the exchange
  (auth → assoc → EAP identity → M1 → M2 → [attack] → M3..M8/Done), the
  ⚡-style native plumbing (`wpsSend`, channel hold, RX surfacing of
  EAPOL-EAP frames via a `wpsEvents()`-style drain), and `MonitorUiState.
  wps`. One AP at a time from its 🪄 dialog; auto-retry once on timeout;
  the whole try is bounded (~2 minutes).
- **UI:** the 🪄 dialog gains Start/Stop (the op-dialog pattern already
  shipped); result shows PIN and, if the full run succeeded, the PSK —
  copy buttons like the lucky shot. Found PINs/PSKs go to mission events
  (`wps` kind), the PDF Lucky shots section grows a PIN/PSK column, and the
  backend parses them like lucky shots.
- **Bench:** the Magenta (Telekom) APs at the maintainer's home; the
  phone bench validates on-air and corrects any TLV-detail drift against
  real M2 frames.

## Non-goals

- PBC (push button) mode — PIN mode only.
- On-phone full pixiewps parity (all ~10 families) — common classes first,
  backend/export for the rest.
- Karma attack, connect-with-known-MAC (next rounds).

## Constraints

- One active radio op: WPS try replaces kick/harvest and vice versa.
- The KDF/DH/AES vectors are self-pinned by unit tests; real-frame TLV
  details are corrected at the bench (the design accepts a bench-fix pass
  like kick's PMF round needed).
- WPS timeouts: APs are slow — M2 within 30 s, full M8 within 2 min,
  one auto-retry.
