# Pixie-Dust Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** WPS PIN recovery (pixie dust) and PIN→PSK full run, from monitor mode, on the phone — plus exchange export/upload.

**Architecture:** Pure Kotlin `Wps.kt` (EAPOL/EAP/WSC framing, TLVs, KDF, DH, hashes, M8 decrypt) + `WpsPixie.kt` (weak-PRNG PIN attack) + `WpsEnrollee.kt` (state machine) + native plumbing in `whyfiusb.cpp` (`wpsSend`, channel hold, EAPOL-EAP RX drain) + service `wpsStart/wpsStop` + the 🪄 dialog Start/Stop/result + mission/PDF/upload.

**Spec:** `docs/superpowers/specs/2026-12-31-pixie-dust-design.md`

## Global Constraints

- Pure JVM crypto only in `Wps.kt`/`WpsPixie.kt` (javax.crypto/java.security) — unit-testable, the LuckyShot pattern.
- One active radio op: WPS replaces kick/harvest; kick/harvest replace WPS (the kickLock discipline).
- Every user-visible duration follows the op-dialog pattern (care line, duration, stop note).
- The bench (Magenta APs at home) is the TLV-truth pass: self-consistent tests first, real-frame corrections at the bench.

## Review Focus

- M2 from a DIFFERENT AP mid-exchange (channel bleed) — the enrollee must match the AP's MAC before accepting.
- PIN checksum digit — brute-forced candidates must be filtered by the WPS checksum rule (last digit).
- Retransmitted EAP-Request (same id) must not advance the state machine twice.
- The 1536-bit DH with a 192-bit private exponent (WPS spec) — javax default must be constrained.
- Full-run M8 with a WRONG PIN must fail closed (no PSK shown) after the AP's NACK.

---

### Task 1: Wps.kt core — framing + TLVs (TDD)
- EAPOL-EAP header, EAP Request/Response (Identity, Expanded WSC 00:37:2A), WSC Start/Msg/Done/NACK opcodes; M1..M8 TLV constants + build/parse. Self-consistent round-trip tests; PIN checksum test (`Wps.pinChecksum`).

### Task 2: Wps.kt crypto — KDF, DH, hashes (TDD)
- `kdf(key, label, bytes)`, AuthKey/KeyWrapKey/EMSK derivation, PSK1/PSK2, E-Hash1/2, R-Hash verify, Authenticator HMAC, AES-CBC (M8 Encrypted Settings unwrap → Network Key = PSK). Round-trip: act as both enrollee and registrar in-test; the registrar side pins the enrollee's crypto.

### Task 3: WpsPixie.kt — PIN attack (TDD)
- Weak-PRNG families (time-seeded, MAC-seeded, zero-nonce first), PIN candidate space with checksum rule; synthetic weak registrar → PIN recovered; robust registrar → null.

### Task 4: WpsEnrollee.kt — state machine (TDD)
- Pure transitions over (sent, received) frame events; injected-frame builders; retransmission handling; timeout bounds; wrong-PIN NACK → fail closed. Fake-AP in-test drives it end-to-end to PIN and PSK.

### Task 5: Native plumbing
- `whyfiusb.cpp`: `wpsSend(bytes) -> Int` (kick's TX path), EAPOL-EAP/EAP frame drain (`wpsEvents()` TSV: dir, kind, bytes-hex), channel hold reuse; reset with capture.

### Task 6: Service + state
- `ScanForegroundService.wpsStart(ap, bssid, ourMac)/wpsStop`, `MonitorUiState.wps` (WpsState: ap, phase, result), kickLock discipline (mutual replace with kick/harvest), mission events (`wps_start/wps_stop/wps_result`).

### Task 7: UI — 🪄 dialog goes live
- Start/Stop in the op dialog (pixie content gains the run state), progress phase, result (PIN + PSK) with copy buttons (PIN, PSK, exchange hex), toast on completion; the legend's 🪄 entry updates.

### Task 8: Mission/PDF/upload
- `wps` events in the PDF (Lucky shots section grows PIN/PSK), upload log carries them (backend parses like lucky shots — `MonitorMission.wps_results` or reuse lucky_shots with a kind field).

### Task 9: Ship + bench
- Full suites, build, dex check, publish, push. Bench at the Magenta APs: on-air exchange, TLV corrections if the AP disagrees with our frames, PIN recovered, full-run PSK verified against the AP's real password.
