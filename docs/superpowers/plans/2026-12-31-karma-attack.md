# Karma Attack Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Clients voluntarily hand us crackable WPA2-PSK handshake pairs: the phone answers their probes as an RSN-cloned rogue AP, completes auth/assoc, sends EAPOL M1, captures the client's M2, and feeds the existing 🔑 lucky-shot machinery — targeted (🧲 per AP row) and any-probe modes.

**Architecture:** Mirrors the Pixie-Dust split — pure Kotlin frame builders + a per-client session state machine, native lifetime/TX/drain via a new wildcard-peer JNI set (`karmaArm`/`karmaSend`/`karmaEvents`/`karmaDisarm`) modeled on the wps functions. The one genuinely new native mechanism: `karmaSend` records sent frames into the PCAP and the EAPOL classifier (TX does not loop back over the air — bench-proven against the lykers kick: 456 sent, 0 attributable received).

**Tech Stack:** Kotlin/JVM (Compose UI, javax.crypto for nothing here — no crypto in karma), C++ JNI in `whyfiusb.cpp`, host-compiled selftests (g++), Gradle `testDebugUnitTest` in the `android-builder` container.

**Spec:** `docs/superpowers/specs/2026-12-31-karma-attack-design.md`

## Global Constraints

- Net ops UX conventions (AGENTS.md): all icons always on every row, greyed when N/A; no start dialogs — tap starts, spinner, tap again stops; results open dialogs with copy buttons; ⚠ last/rightmost.
- WPA2-PSK targets only; SAE/PMF-required refuse with the WPA3 hint text (`LuckyShotUi.saeAp` exists — reuse).
- One active radio op: karma replaces/serializes against kick/harvest/wps via the existing `kickLock` + native mutual refusal pattern (whyfiusb.cpp:1312, :1472).
- Android unit tests: `docker compose exec android-builder sh -c 'cd /workspace && gradle :app:testDebugUnitTest --no-daemon --console=plain'`. Native selftests: host `g++ -std=c++20` (the KickFramesSelftest pattern).
- Mission event keys are lowercase snake (`karma_start` etc.); the luckyshot event's `ssid` field and `escapeField` rules apply to karma events carrying SSIDs.
- Every UI-facing string in English; release notes written for the maintainer.
- RadioFormat.kt ↔ serializers.py mirror untouched by this feature.

## Review Focus

1. **Sent M1 exists nowhere** (the loopback finding): every `karmaSend` frame must be written to the PCAP and our M1/M3 must update `g_eapol_pairs` — the Task 4 Step 0 pcap-extraction test pins it end to end.
2. **Client duplicate detection** drops responder frames that repeat sequence numbers: per-client incrementing seq ctl in every builder frame, pinned byte-exact in Task 1.
3. **Hidden-SSID leak**: the fake-BSSID row carries a hidden SSID and must vanish everywhere (Live list + PDF) exactly like the real AP — Task 7's scrub pin.
4. **Interleaved clients** cross-feed each other's sessions (wrong ANonce → uncrackable pair): Task 2's two-client interleave test.
5. **Hop-retune race**: a karmaSend racing the hop thread goes silent — reuse wpsSend's hold-channel gate verbatim (Task 4).

---

### Task 1: KarmaFrames — the responder's frame builders

**Files:**
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/KarmaFrames.kt`
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/KarmaFramesTest.kt`

**Interfaces:**
- Produces (byte arrays are full 802.11 frames, no FCS — karmaSend appends it natively):
  - `KarmaFrames.probeResp(our: ByteArray, client: ByteArray, ssid: String, rsnIe: ByteArray, seq: Int): ByteArray`
  - `KarmaFrames.authResp(our: ByteArray, client: ByteArray, seq: Int): ByteArray` — open auth, seq 2, status 0
  - `KarmaFrames.assocResp(our: ByteArray, client: ByteArray, aid: Int, seq: Int): ByteArray` — status 0, AID, supported rates
  - `KarmaFrames.m1(our: ByteArray, client: ByteArray, anonce: ByteArray, replayCounter: Long, seq: Int): ByteArray` — EAPOL-Key FromDS, keyInfo 0x008a (pairwise+ack), descriptor v2
  - `KarmaFrames.m3(our: ByteArray, client: ByteArray, anonce: ByteArray, replayCounter: Long, seq: Int): ByteArray` — keyInfo 0x13ca (pairwise+ack+mic+secure+encKeyData), zeroed MIC (the garbage that makes the client retry)
  - `KarmaFrames.rsnPskIe(): ByteArray` — the RSN IE contents (no element header): version 1, group CCMP, 1×pairwise CCMP, 1×AKM PSK, caps 0 — `48 12 01 00 00 0f ac 04 01 00 00 0f ac 04 01 00 00 0f ac 02 00 00` with element header `dd 1a` prepended by the caller? No — return the full IE `dd 1a 30 12 …`? Decide: return the complete IE starting with element id 0xdd. Pin exactly.

- [ ] **Step 1: Write the failing tests** — `KarmaFramesTest.kt`, WpsFramesTest style: hand-built expected vectors for all six functions, asserting full bytes (hex strings), covering: addr1=client/addr2=our/addr3=our addressing, the seq ctl at bytes 22–23 big-endian, EAPOL header (aa aa 03 00 00 00 88 8e), EAPOL-Key nonce at offset 17 within the EAPOL payload, MIC at 81, replay counter at 9, the M3 MIC all-zero.
- [ ] **Step 2: Run to verify they fail** — `gradle :app:testDebugUnitTest --tests "com.whyfi.app.usbmon.KarmaFramesTest"` (in the android-builder container). Expected: compile error, KarmaFrames unresolved.
- [ ] **Step 3: Implement `KarmaFrames`** — one `object`; a private `header(fc0, fc1, addr1, addr2, addr3, seq)` like WpsFrames; EAPOL-Key layout follows `EapolKey.h`/`LuckyShot` offsets (version 2, type 2, keyInfo at 5–6, keyDataLen 22–23, nonce 17, MIC 81).
- [ ] **Step 4: Run to verify they pass.**
- [ ] **Step 5: Commit** — `feat: karma responder frames (probe/auth/assoc/M1/M3 + RSN-PSK IE)`

### Task 2: Karma — the per-client session state machine

**Files:**
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/Karma.kt`
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/KarmaTest.kt`

**Interfaces:**
- Consumes: `KarmaFrames` (Task 1).
- Produces:
  - `class Karma(ourMac: ByteArray, mode: Mode)` with `enum Mode { TARGETED(ssid: String), ANY }` — express as `Karma(ourMac, targetedSsid: String?)` (null = any-probe).
  - `sealed class In { Probe(client: String, ssid: String); Auth(client: String, seq: Int); Assoc(client: String); EapolM2(client: String) }`
  - `fun on(event: In): List<ByteArray>` — the frames to send (empty = ignore); allocates the per-client session (own ANonce, seq counter starting 1, replay counter), tracks `caughtPairs: Int`, `clients: Set<String>`, `ssidOf(client): String?`
  - Internal `Session` holds ANonce/seq/replay/state; sessions keyed by client MAC; an M2 bumps `caughtPairs` and logs the pair; a re-auth (retry) resets that client's session but keeps the count.
  - Targeted mode ignores probes whose SSID ≠ the target; ANY answers everything. `rsnFor(ssid)` picks the cloned IE (caller-provided map) or `KarmaFrames.rsnPskIe()` — pass the map in the constructor: `Karma(ourMac, targetedSsid, observedRsns: Map<String, ByteArray> = emptyMap())`.

- [ ] **Step 1: Write the failing tests** — `KarmaTest.kt`: full exchange (Probe→probeResp, Auth→authResp, Assoc→assocResp+m1, EapolM2→m3+count 1), retry (second Auth after M3 → new session, count 2), **two clients interleaved** (A's M2 must not consume B's session — B's m1 uses B's ANonce), targeted refusal (probe for other SSID → no output), any-mode answers unknown SSID with the default IE, per-client seq increments across frames.
- [ ] **Step 2: Verify red.**
- [ ] **Step 3: Implement `Karma`** — pure Kotlin, `SecureRandom` for ANonce; no JNI.
- [ ] **Step 4: Verify green; full suite.**
- [ ] **Step 5: Commit** — `feat: karma per-client session machine`

### Task 3: Native drain — KarmaDrain gate + karmaArm/karmaEvents/karmaDisarm

**Files:**
- Create: `android/app/src/main/cpp/KarmaDrain.h`
- Create: `android/app/src/main/cpp/KarmaDrainSelftest.cpp`
- Modify: `android/app/src/main/cpp/whyfiusb.cpp` (RX handler mgmt/data branches; new globals `g_karma_mu`, `g_karma_our`, `g_karma_channel`, `g_karma_buf` mirroring the wps set at :266–269; JNI functions beside the wps ones at :1308–1390)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/UsbMonitorNative.kt` — `external fun karmaArm(ourMac: String, channel: Int): Int`, `external fun karmaDisarm()`, `external fun karmaEvents(): String`

**Interfaces:**
- Produces (native): `karmaArm` returns 0 armed / -1 (no capture, TX not armed, kick active, bad MAC/channel) — same refusal set as `wpsArm` (:1312); `karmaEvents()` drains `"kind<TAB>hex"` lines, kinds `probe|auth|assoc|eapol`; `karmaDisarm()` clears (buffer left for a final read, like wpsDisarm).
- Pure gate (host-testable): `KarmaDrain.h` — `int karmaKind(const uint8_t *d, size_t n, const uint8_t *our)` → 0 none, 1 probe (mgmt subtype 4, DA broadcast or our, carries an SSID IE), 2 auth (subtype 11, DA our, alg 0 seq 1), 3 assoc/reassoc (subtype 0 or 2, DA our), 4 eapol (data frame, DA our, LLC 888e, NOT protected).
- Wire the RX handler: mgmt branch calls `karmaKind` (push `probe`/`auth`/`assoc` with the frame); data branch calls it (push `eapol`). `karmaArm` also refuses while `g_wps_ap` non-empty (mutual refusal, both directions — one line each side).

- [ ] **Step 1: Write the failing selftest** — `KarmaDrainSelftest.cpp` (KickFramesSelftest style): hand-built probe/auth/assoc/EAPOL frames, each kind detected; broadcast probe with our DA; a probe with empty SSID IE (hidden probe — still drained, the SSID IE parse is Kotlin's); frames NOT to us → 0; WDS data → 0; protected data → 0.
- [ ] **Step 2: Run** — `g++ -std=c++20 -I devourer/src -I . KarmaDrainSelftest.cpp -o /tmp/karmaselftest && /tmp/karmaselftest` (in the android-builder container; fall back to the host). Expected: fail (KarmaDrain.h missing).
- [ ] **Step 3: Implement `KarmaDrain.h` + wire into `whyfiusb.cpp` + the three JNI functions + Kotlin externals.** The arm's channel hold follows `g_wps_channel`'s pattern; the hop loop reads it like `wpsCh` (:1075).
- [ ] **Step 4: Selftest green; `gradle :app:testDebugUnitTest` still green (externals compile).**
- [ ] **Step 5: Commit** — `feat: native karma drain + wildcard arm`

### Task 4: Native karmaSend — TX that also records

**Files:**
- Modify: `android/app/src/main/cpp/whyfiusb.cpp` (karmaSend JNI beside wpsSend :1348; extract the pair-mask update at :741–743 into `void noteEapol(const uint8_t *d, size_t n)` shared by RX and karmaSend)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/UsbMonitorNative.kt` — `external fun karmaSend(frame: ByteArray): Int`

**Interfaces:**
- Produces: `karmaSend(bytes)` returns 1 sent-and-recorded, 0 (no capture/TX/channel gate — wpsSend's hold check verbatim), -1 radio refused. On success: `send_packet` → append 4 zero FCS bytes → `writePcap(Packet)` → `noteEapol(d, n)` (the classifier sees our M1/M3; probe/auth/assoc responses are recorded but classify as nothing).
- `noteEapol` is exercised host-side by extending `KarmaDrainSelftest.cpp`? No — `noteEapol` touches globals; instead pin the shared logic by keeping `noteEapol` a thin wrapper around the existing RX block (review-verified identical). The load-bearing test is Task 7's end-to-end extraction.

- [ ] **Step 0: The load-bearing Kotlin pin** — in `KarmaFramesTest.kt`: build `KarmaFrames.m1(...)`, append 4 zero FCS bytes (what karmaSend records), wrap it and a synthetic client M2 (the `LuckyShotTest.synthetic4Way` pattern) in a classic-LE pcap, and assert `LuckyShot.extractHandshakes` returns exactly that pair (client MAC, our MAC, our ANonce). This pins both the M1 layout and the recorded-frame format against the cracker's own extractor — the feature's whole win condition.
- [ ] **Step 1: Extract `noteEapol`** from the RX handler (pure refactor, no behavior change); full unit suite green; commit `refactor: shared EAPOL pair-mask update for RX and TX`.
- [ ] **Step 2: Implement `karmaSend`** — wpsSend's locking/gate/radiotap pattern + the record path; Kotlin external.
- [ ] **Step 3: Review-verify** (no host harness for radio): the send→writePcap→noteEapol order, the FCS append, and that a truncated-PCAP condition (writePcap's MAX guard) cannot break the send.
- [ ] **Step 4: Commit** — `feat: karmaSend transmits and records (pcap + pair classifier)`

### Task 5: Service — karmaStart/karmaStop driver + mission events

**Files:**
- Modify: `android/app/src/main/java/com/whyfi/app/scan/ScanForegroundService.kt` (beside the wps block :1387+; new `KarmaState(ap: String?, ssid: String?, mode: String, pairs: Int, clients: Int)` in the monitor state, event constants `KARMA_START_EVENT = "karma_start"`, `KARMA_STOP_EVENT = "karma_stop"`, `KARMA_CLIENT_EVENT = "karma_client"` beside :1885+)

**Interfaces:**
- Consumes: `Karma`, `KarmaFrames`, `UsbMonitorNative.karmaArm/karmaSend/karmaEvents/karmaDisarm`.
- Produces:
  - `fun karmaStart(target: KarmaTarget): Int` where `data class KarmaTarget(val ap: String, val ssid: String, val channel: Int, val rsnIe: ByteArray)` (targeted) and `fun karmaStartAny(channel: Int)` (any-probe; rsn = `KarmaFrames.rsnPskIe()`); both return 0 started / -1 refused, `synchronized(kickLock)`, replace semantics exactly like `wpsStart` (:1396): stop harvest, cancel wpsJob (its generation guard disarms nothing), generation counter, IO-scope driver job.
  - `fun karmaStop(reason: String)` — mirrors `wpsStop`.
  - `fun karmaSsidFor(fakeApMac: String): String?` — the session's SSID map for the salt chain (Task 7). Exposed via a `@Volatile var karmaSessions: Map<String, String>` (fake BSSID→SSID) or in the state flow — state flow field `karmaSsids: Map<String, String>` on the monitor state.
  - Driver: 250 ms tick — drain `karmaEvents()`, map to `Karma.In` (parse frames: probe SSID IE, auth, assoc, eapol — `KarmaFrames` gets small `parseSsid(frame)`, `parseAuthSeq`, `isAssoc`, `isEapolM2` companions), feed `on`, `karmaSend` each output; log `karma_client` (`mac=$client ssid=$ssid pair=$n`) on each caught pair; the SSID map updated on first catch; sticky result state until next start.
- Events in the log are scrub-safe (carry SSIDs like the luckyshot event — `escapeField`).

- [ ] **Step 1: Write the failing tests** for the pure mapping helpers (frame→`Karma.In`) in `KarmaFramesTest.kt` (parse side of Task 1's builders — round-trip: build then parse).
- [ ] **Step 2: Red.**
- [ ] **Step 3: Implement** the service block, mirroring `wpsStart`/`wpsStop`/`wpsOurMac` (own `karmaOurMac()`, same locally-administered pattern).
- [ ] **Step 4: Full suite green; commit** — `feat: karma service driver (targeted + any-probe)`

### Task 6: UI — 🧲 rows, any-probe toggle, result dialog

**Files:**
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/KarmaUi.kt`
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/KarmaUiTest.kt`
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorScreen.kt` (row icons — Live cards row 2 + Net ops rows, the burger's attacks section, the result dialog, `recordAction` wiring)

**Interfaces:**
- Consumes: service `karmaStart/karmaStartAny/karmaStop`, `LuckyShotUi.saeAp`, `KarmaState`.
- Produces: `KarmaUi.eligible(device: SniffedDevices.Device, targeted: Boolean): Boolean` — AP row: `ssid.isNotBlank() && !isSae` (targeted also needs `announcedChannel > 0`); client rows: false (greyed, all-icons convention).
- UI behavior: tap 🧲 (eligible) starts — the icon spins; tap again stops and shows the result dialog ("Caught N pairs from M clients" + the 🔑 pointer); a `KarmaUi.resultText(state)` pure helper feeds it. Any-probe: a burger MenuChip in the attacks area ("🧲 Any probe") that arms the any-mode (spins in the status line, stops on retap). First active op toast (authorized engagements) rides the existing one.
- Result dialog carries copy-… nothing to copy here (no PSK yet) — plain Close + "Crack them: tap 🔑 on the row".

- [ ] **Step 1: Failing tests** — `KarmaUiTest.kt`: eligibility (ssid blank, SAE via akms/security, annCh, client row), `resultText` formatting, any-mode label.
- [ ] **Step 2: Red.** **Step 3: Implement** (LuckyShotUiTest's `device()` fixture pattern for SniffedDevices.parse rows). **Step 4: Suite green.**
- [ ] **Step 5: Commit** — `feat: 🧲 karma UI (rows, any-probe toggle, result dialog)`

### Task 7: Salt chain, hidden-SSID opsec, PDF timeline

**Files:**
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorScreen.kt` (`startLuckyShot` — salt chain: `service`'s `karmaSsids[apMac]` first, then the row, then `ssidFor` beacons)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorReportContent.kt` (timeline list :37 — add `karma_start`, `karma_stop`, `karma_client`)
- Test: extend `LuckyShotUiTest.kt` or new `KarmaSaltTest.kt`

**Interfaces:**
- Produces: the salt resolution as a pure function `LuckyShotUi.karmaSalt(fakeApMac: String, karmaSsids: Map<String, String>, rowSsid: String): String` (karma map → row → ""), wired into `startLuckyShot`; replay: `MonitorEvidence` already reads the log — parse `karma_client` events' ssid into the same map shape during replay.
- Hidden scrub: the fake row's SSID equals the real (hidden) SSID string — existing SSID-keyed hiding covers it; pin with a test in `MonitorApVisibility`'s existing test file (fake-BSSID device with the hidden SSID is scrubbed when that SSID is in the hidden set).

- [ ] **Step 1: Failing tests** — salt chain (karma map wins over blank/row ssid), the hidden-scrub pin.
- [ ] **Step 2: Red.** **Step 3: Implement** (MonitorScreen's `ssid` lookup + replay path; report timeline kinds). **Step 4: Suite green.**
- [ ] **Step 5: Commit** — `feat: karma salt chain + hidden scrub + timeline`

### Task 8: Verify end-to-end on the bench and publish

- [ ] **Step 1: Full unit suite + a fresh review pass** (receiving-code-review discipline) over the whole branch.
- [ ] **Step 2: Trigger the build** (version `2027.01.01-karma`), notes for the maintainer; wait for SUCCESS; `grep -a KarmaFrames classes*.dex` (and `karmaArm` via `strings`/`nm` on `libwhyfiusb.so` inside the APK — `unzip` + `grep -ac karmaSend`).
- [ ] **Step 3: Bench instructions to the maintainer** (known-PSK WPA2 net): PSK into Settings → 🔑 user words; ⚡ the real AP once to loosen the clients; 🧲 on the AP row; wait for the spin → result (pairs, clients); tap 🔑 → the lucky shot must find the PSK. This is simultaneously the karma pass AND the still-pending known-PSK lucky-shot bench.
- [ ] **Step 4: Docs + memory** — design doc bench-results section, MEMORY.md updates, push.
