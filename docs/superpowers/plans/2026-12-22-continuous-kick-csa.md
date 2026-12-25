# Continuous kick + CSA kick mode Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make ⚡ a start/stop continuous kick that holds the target AP's channel, with selectable deauth / CSA / both modes (CSA = spoofed Channel-Switch-Announcement beacons, the AngryOxide PMF-bypass).

**Architecture:** A pure host-testable header (`KickFrames.h`) builds CSAs and picks adjacent channels; `whyfiusb.cpp` gains a native kick thread that retunes-and-holds the AP's channel and sends paced frames until stopped; `ScanForegroundService` wraps start/stop, logs `kick_start`/`kick_stop` mission events and exposes active-kick state; `MonitorScreen` owns the mode chip (like the ◎ Estimate chip), the row toggle, and hunt↔kick arbitration.

**Tech Stack:** C++20 (NDK, devourer sta core), Kotlin/Compose, JUnit; host `g++` for the pure-header selftest; `gradle testDebugUnitTest` runs in the `android-builder` container (workdir `/workspace`).

**Spec:** `docs/superpowers/specs/2026-12-22-continuous-kick-csa-design.md` — read it first; it carries the user decisions (single active kick, live mode switch, unknown-channel behavior).

## Global Constraints

- Authorized engagements only (DISCLAIMER.md governs; this is the owner's legit-measures tool).
- Kick modes: 0 = deauth, 1 = CSA, 2 = both, on both sides of the JNI boundary.
- One active kick ever: starting while one runs stops the old one first (native `kickStart` does stop-then-start itself).
- A running kick's hop lock is `g_kick_channel`; the hop loop in `runProbe` holds it like `g_hunt_channel`.
- CSA refuses when the AP's `annCh` is 0; deauth runs unheld (hopping continues) with a warning toast.
- No confirmation gates, no arm mode (user decision 2026-12-22).
- Native one-shot `kick()` JNI stays exported (harmless; the UI no longer calls it).
- Devourer's shared sources are untouched — `KickFrames.h` sits in the app's cpp dir and includes only `devourer/src/sta/Dot11.h` (header-only builders: `mgmt_hdr`, `append_ie`, `append_ssid`, `assign_seq`, `put_le16`).
- Tests: `docker compose exec android-builder gradle testDebugUnitTest`; native selftest via host `g++`.

## Review Focus

Pinned in tasks where automatable; the rest are the phone checklist in Task 6:

1. **Beacon bytes are what a client parses** — SSID, DS-param channel, and CSA IE (mode 1, adjacent channel, count 5→1) survive a build→parse round-trip. → Task 1 selftest.
2. **Adjacent-channel clamp edge cases** (ch 1/11/14 on 2.4 GHz; 36/48/165 on 5 GHz groups) never announce the same channel or one outside the band group. → Task 1 selftest.
3. **Unknown channel**: CSA refused (-2) and the radio left hopping; deauth runs with channel 0 (no lock). → Task 3 return-code contract, Task 5 toast.
4. **Capture end while kicking**: the kick thread is joined before the radio teardown releases it (no use-after-free), `kick_stop frames=N reason=capture-end` is logged. → Task 3 teardown order; Task 6 phone checklist.
5. **Hunt↔kick**: kick ends a hunt and closes the hunt UI; starting a hunt during a kick is refused with a toast, never two locks. → Task 5; Task 6 phone checklist.
6. **Mode chip cycling mid-kick** restarts the same target in the new mode. → Task 5; Task 6 phone checklist.

---

### Task 1: `KickFrames.h` — CSA beacon builder, adjacent-channel picker, IE parser

**Files:**
- Create: `android/app/src/main/cpp/KickFrames.h`
- Create: `android/app/src/main/cpp/KickFramesSelftest.cpp` (host-only; NOT added to CMakeLists.txt)

**Interfaces:**
- Produces (all `inline`, `namespace whyfi`):
  - `std::vector<uint8_t> buildCsaBeacon(const uint8_t bssid[6], const std::string& ssid, int currentCh, int newCh, int count)` — beacon = `devourer::sta::mgmt_hdr(kFcBeacon, broadcast, bssid, bssid)` + 8-byte zero timestamp + beacon interval 100 TU (le16) + capability 0x0001 (ESS) + SSID IE (via `append_ssid`) + DS Parameter Set IE (id 3, body `[currentCh]`) + CSA IE (id 37, body `[mode=1, newCh, count]`, via `append_ie`).
  - `int csaAdjacentChannel(int ch)` — 2.4 GHz (1–14): `ch + 1` while that stays ≤ 11, else `ch - 1` (so 11→10, 12→11, 13→12, 14→13 — never the same channel, never a region-restricted +1 past 11); 5 GHz groups {36..64}, {100..144}, {149..165}: `ch + 4` if `ch + 4` stays in the same group else `ch - 4`; anything else (0, invalid): return 0.
  - `bool parseCsaIe(const uint8_t* ies, size_t len, int& mode, int& newCh, int& count)` — walk element-id/length pairs; first element 37 fills the three outputs; false if absent or body < 3.
- Consumes: `devourer::sta` builders from `devourer/src/sta/Dot11.h` (header-only).

- [ ] **Step 1: Write the failing selftest**

`KickFramesSelftest.cpp` with `main()`: build beacons for `("aa:bb:cc:dd:ee:ff", "ea4", 6, 7, 5)` and `("aa:bb:cc:dd:ee:ff", "ea4", 36, 40, 3)`; parse each frame's IEs (body starts at offset 24 + 12 fixed fields) with `parseCsaIe`; assert mode 1, the new channel, and the count; assert the SSID round-trips via `parse_beacon`'s IE walk or a direct element-0 search; assert `csaAdjacentChannel` on {1, 6, 11, 14, 36, 48, 64, 100, 144, 149, 165, 0, 13} returns {2, 7, 10, 10, 40, 52, 60, 104, 140, 153, 161, 12, 0} respectively (per the rule above; `main` returns non-zero on any mismatch).

- [ ] **Step 2: Run it to verify it fails**

Run from `android/app/src/main/cpp`: `g++ -std=c++20 -I devourer/src -I . KickFramesSelftest.cpp -o /tmp/kickselftest && /tmp/kickselftest`
Expected: compile error — `KickFrames.h` does not exist.

- [ ] **Step 3: Implement `KickFrames.h`**

Header-only per the Interfaces block; no JNI, no libusb, no whyfiusb.cpp globals.

- [ ] **Step 4: Run the selftest to verify it passes**

Same command; expected: exit 0.

- [ ] **Step 5: Commit**

```bash
git add android/app/src/main/cpp/KickFrames.h android/app/src/main/cpp/KickFramesSelftest.cpp
git commit -m "Kick frames: host-testable CSA beacon builder + adjacent-channel picker"
```

---

### Task 2: Kotlin `KickMode` enum

**Files:**
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorKickMode.kt`
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/MonitorKickModeTest.kt`

**Interfaces:**
- Produces: `enum class MonitorKickMode(val label: String, val native: Int) { DEAUTH("deauth", 0), CSA("CSA", 1), BOTH("both", 2) }` with `fun next(): MonitorKickMode` (cycle order DEAUTH → CSA → BOTH → DEAUTH) and `companion object { fun fromNative(n: Int): MonitorKickMode }`.

- [ ] **Step 1: Write the failing test**

`MonitorKickModeTest.kt`: `next()` cycles all three and wraps; `native` ids are 0/1/2 matching the global constraint; `fromNative` round-trips every value and falls back to `DEAUTH` for unknown ints.

- [ ] **Step 2: Run it to verify it fails**

`docker compose exec android-builder gradle testDebugUnitTest --tests '*MonitorKickModeTest*'`
Expected: FAIL (class not found).

- [ ] **Step 3: Implement the enum**

- [ ] **Step 4: Run the test to verify it passes**

- [ ] **Step 5: Commit** — `git commit -m "Kick modes: deauth / CSA / both enum for the ⚡ chip"`

---

### Task 3: Native continuous kick (`whyfiusb.cpp` + JNI declarations)

**Files:**
- Modify: `android/app/src/main/cpp/whyfiusb.cpp` (kick area ~1054–1106, runProbe hop loop ~847–876, teardown ~893–900, `UsbMonitorNative.kt`)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/UsbMonitorNative.kt` (~line 38)

**Interfaces:**
- Produces:
  - JNI `Java_..._kickStart(JNIEnv*, jobject, jstring apStr, jstring clientStr, jint mode): jint` — returns the locked channel (≥1), 0 when running unheld (unknown `annCh`, deauth only), or negative on refusal: -1 capture not running / TX not armed / bad MAC, -2 CSA mode with `annCh` 0.
  - JNI `Java_..._kickStop(): jint` — returns total frames sent by the loop (in addition to the existing `KICK_FRAMES` stat), 0 if none was running.
  - Kotlin: `external fun kickStart(apMac: String, clientMac: String, mode: Int): Int`, `external fun kickStop(): Int` on `UsbMonitorNative`.
- Consumes: Task 1's `buildCsaBeacon`/`csaAdjacentChannel` (`#include "KickFrames.h"` — same dir, quoted include); the existing `g_devices` map (`whyfiusb.cpp:222`, guarded by `g_sets_mu`) for `annCh` + `ssid` of the AP MAC; the existing `g_kick_mu` handshake and `g_rt_24`/`g_rt_5` radiotap headers.

- [ ] **Step 1: Add the JNI declarations**

`UsbMonitorNative.kt`: the two `external fun`s with doc comments mirroring the return contract above.

- [ ] **Step 2: Implement `kickStart`/`kickStop` in `whyfiusb.cpp`**

Design points the code must honor (bodies are the implementer's):
- Globals: `std::atomic<int> g_kick_channel{0}`, `std::atomic<bool> g_kick_active{false}`, `std::atomic<int> g_kick_loop_frames{0}`, `std::thread g_kick_thread`.
- `kickStart`: parse MACs (the six-specifier `sscanf` form — see the v177 comment); refuse per the return contract; **stop any running loop first** (same procedure as `kickStop`); look up the AP (`g_devices`, under `g_sets_mu`) for `annCh`/`ssid`; set `g_kick_channel` = `annCh` (CSA refuses on 0 first); spawn the thread.
- Loop thread: while `g_kick_active && !g_stop && g_running`: every 250 ms, under `g_kick_mu` per tick (NOT held across ticks — teardown must not wait a whole kick), send mode-deauth (4 deauth frames, existing builder, reason 7) and/or mode-CSA (5-beacon train, `buildCsaBeacon(..., csaAdjacentChannel(annCh), count)` with count 5→1 across the train; `assign_seq` per beacon); count frames into `g_kick_loop_frames`.
- Hop loop (`runProbe`): after the hunt block, a kick block with the same shape — when `g_kick_channel > 0`, retune once if `g_stats[CURRENT_CHANNEL]` differs, then dwell in 50 ms steps while `g_kick_active`.
- Teardown (`runProbe`, before the existing `g_kick_mu` section): `g_kick_active = false`, `join` if joinable, `g_kick_channel = 0`, `trace("kick aborted: N frames")`.
- `kickStop`: same stop procedure; return `g_kick_loop_frames` (exchange 0).

- [ ] **Step 3: Verify it compiles and nothing regressed**

`docker compose exec android-builder gradle :app:assembleDebug --no-daemon` (compiles the NDK library through the app build) then `gradle testDebugUnitTest`.
Expected: BUILD SUCCESSFUL, tests pass.

- [ ] **Step 4: Commit** — `git commit -m "Kick: continuous start/stop with channel hold and CSA frames"`

---

### Task 4: Service state, mission events, PDF timeline

**Files:**
- Modify: `android/app/src/main/java/com/whyfi/app/scan/ScanForegroundService.kt` (kick wrapper ~1180, `MonitorUiState` ~72, companion constants ~1488)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorReportContent.kt` (`TIMELINE_EVENTS` ~34)
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/MonitorReportContentTest.kt`

**Interfaces:**
- Produces:
  - `MonitorUiState.kick: KickState?` where `data class KickState(val ap: String, val client: String, val modeLabel: String)` (`client` empty = whole BSS; `modeLabel` is the enum's `label`).
  - Service methods: `fun kickStart(target: MonitorKick.Target, mode: MonitorKickMode): Int` (returns the native `kickStart` code; on > -1 also logs `logMonitorEvent(KICK_START_EVENT, "ap=… client=all|<mac> mode=<label>")` and sets state), `fun kickStop()` (logs `kick_stop frames=N reason=user`; clears state).
  - Constants `KICK_START_EVENT = "kick_start"`, `KICK_STOP_EVENT = "kick_stop"`.
  - Capture end: where the service already handles monitor stop, if a kick was active call `UsbMonitorNative.kickStop()` **before** the capture teardown and log `kick_stop frames=N reason=capture-end`.
- Consumes: Task 2's enum, Task 3's JNI, existing `logMonitorEvent`, `MonitorKick.Target`.

- [ ] **Step 1: Write the failing test**

`MonitorReportContentTest`: add a case that feeds a mission event list containing one `kick_start` and one `kick_stop` event and asserts both appear in the rendered timeline (mirrors how the existing `"kick"` case asserts).

- [ ] **Step 2: Run it to verify it fails**

`docker compose exec android-builder gradle testDebugUnitTest --tests '*MonitorReportContentTest*'`
Expected: FAIL — the new names aren't in `TIMELINE_EVENTS`.

- [ ] **Step 3: Implement**

Add the two names to `TIMELINE_EVENTS`; then the service changes per the Interfaces block.

- [ ] **Step 4: Run the test to verify it passes**

- [ ] **Step 5: Commit** — `git commit -m "Kick: kick_start/kick_stop mission events and live kick state"`

---

### Task 5: UI — mode chip, row toggle, hunt arbitration

**Files:**
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorScreen.kt` (hunt actions ~585–622, Net ops wiring ~922–959, search line ~960, `NetOpsTable` ~1517–1620)
- Modify: `UsbMonitorNative` usage only via the service.

**Interfaces:**
- Consumes: Task 2's `MonitorKickMode`, Task 4's `MonitorUiState.kick` / service methods; existing `MapLayerChip`, `MonitorKick.target`, `hunt.stop()`, `hunt.state`.
- Produces: no new public interfaces — UI-local state and handlers.

- [ ] **Step 1: Mode state + chip**

`var kickMode by rememberSaveable { mutableStateOf(MonitorKickMode.DEAUTH.name) }`; a `MapLayerChip("⚡ Kick: ${mode.label}", true) { kickMode = mode.next().name ... }` at the right end of the Net ops search line Row (MonitorScreen ~960). Chip click while `state.kick != null`: restart the active target in the new mode (`service.kickStop(); service.kickStart(activeTarget, newMode)`), matching the "live mode change" user decision. Toast on refusal (-2): "CSA needs the AP's channel — deauth still works" (and don't change the chip).

- [ ] **Step 2: Row toggle**

`onKick` becomes a toggle: if this row is the active kick → `service.kickStop()`, toast "⚡ Kick stopped (N frames)"; else compute `MonitorKick.target(row, kickAps)`, call `service.kickStart(target, mode)`; toast per the return code: ≥1 `"⚡ Kicking <mac> — <mode>, ch <n>"`, 0 `"⚡ Kicking <mac> — <mode>, AP channel unknown — hopping"`, -1 keeps today's failure text, -2 the CSA refusal text.
- `NetOpsTable` gains `kicking: KickState?` (Task 4's data class, passed as `state.kick`) and appends `"⚡ kicking (<modeLabel>)"` to the Activity cell (the `annotations` join, MonitorScreen ~1609) of rows whose mac matches the KickState's ap or client; the ⚡ `LeadingIcon`'s description reads "Kick — continuous <mode>…" instead of the one-shot text.

- [ ] **Step 3: Hunt arbitration (MonitorScreen owns it)**

`huntDevice` and the `MapHuntToggle` "on" path: if `state.kick != null`, toast "A kick is running — stop it before hunting" and return. `onKick` when a hunt is showing: `hunt.stop()` (closes the hunt UI via the existing path) before starting the kick.

- [ ] **Step 4: Verify**

`docker compose exec android-builder gradle :app:assembleDebug testDebugUnitTest` — build + all tests green.

- [ ] **Step 5: Commit** — `git commit -m "Kick: ⚡ toggle, mode chip, hunt arbitration"`

---

### Task 6: Docs, APK delivery, phone checklist

**Files:**
- Modify: `docs/net-ops-threats.md`, `README.md` (net-ops paragraph)

- [ ] **Step 1: Docs**

`net-ops-threats.md`: continuous-kick section (mode chip, channel hold, unknown-channel behavior, hunt interaction) and a CSA section with the AngryOxide reference and the PMF rationale (beacons carry no MME). README: one line under the net-ops paragraph.

- [ ] **Step 2: Publish the test APK**

Trigger the normal distribution build (PWA Build button / `POST /android-build/trigger/`), sync build status from `distribution.services`, then verify the artifact contains the new code: `unzip -o <apk> 'classes*.dex' && grep -a MonitorKickMode classes*.dex`. Write the "What's new" notes for the maintainer (mention: ⚡ is now a start/stop toggle; new ⚡ chip picks deauth/CSA/both; CSA targets PMF networks).

- [ ] **Step 3: Phone checklist (maintainer; the Review Focus items that need air)****

Report these as pending bench results, not done: kick during hunt; hunt during kick refusal; channel hold (frames only on the AP's channel); mode chip live switch; CSA on the ea4 AP with PMF on (does it actually drop clients now?); capture-end auto-stop logged in the PDF timeline.

- [ ] **Step 4: Commit + push** — `git commit -m "Kick docs: continuous kick + CSA"` and push to origin per AGENTS.md delivery authority.
