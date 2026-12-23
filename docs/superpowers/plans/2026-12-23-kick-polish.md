# Kick polish — menu, intensity, spinner, hidden APs Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Move the ⚡ Kick chip into the burger menu with a new intensity cycle (1x / continuous / aggressive), turn the active row's ⚡ into a spinner while kicking, and exclude hidden APs from the mission PDF.

**Architecture:** Intensity is a pacing parameter on v178's unchanged kick machinery — a fourth `kickStart` JNI parameter; one-shot runs one tick then self-stops natively, with the service scheduling the delayed stop-bookkeeping. The spinner is a new `LeadingIcon` mode. The PDF filter resolves the hidden-AP keys against the mission inventory at write time.

**Tech Stack:** Kotlin/Compose, C++ (whyfiusb.cpp), JUnit; `gradle testDebugUnitTest` in the android-builder container; host `g++` untouched (KickFrames.h unchanged).

**Spec:** `docs/superpowers/specs/2026-12-23-kick-polish-design.md`

## Global Constraints

- v178 contracts unchanged: one active kick, refusal preservation (-2 gates before stop), hunt arbitration, channel hold, `kickReplaced` audit, counter zeroed only by kickStop/kickStart-restart.
- Intensity crosses the JNI boundary as ints: 0 = one-shot (1x), 1 = continuous, 2 = aggressive — matching Kotlin `MonitorKickIntensity` exactly.
- Intensity pacing: one-shot = ONE tick of 16 deauths (mode 0/2) and/or one 5-beacon CSA train (mode 1/2) then self-stop; continuous = 250 ms / 4 deauths / 5-beacon train (today); aggressive = 100 ms / 8 deauths / 10-beacon train (count 10→1).
- Both settings are session state (`rememberSaveable`), never persisted; both live in a new "Kick" section of the Net ops burger menu.
- Hidden-AP exclusion reaches the PDF only (JSONL, PCAP, backend upload unchanged, user decision 2026-12-23).
- Authorized engagements only (DISCLAIMER.md).

## Review Focus

1. **One-shot's delayed stop must not kill a newer kick** — the service cancels/re-checks before logging `reason=oneshot`. → Task 2 test + code.
2. **Intensity ids 0/1/2 agree on both sides of the JNI boundary** — pinned by a Kotlin unit test mirroring `MonitorKickModeTest`'s native-id test. → Task 1.
3. **Refused CSA restart keeps BOTH chips put** (mode and intensity follow only a live start). → Task 3 + `MonitorKickUi` test.
4. **Spinner shows on every active row** (ap end and client end), reverts on stop/capture-end. → Task 3 (phone checklist).
5. **Hidden filter matches `ssid:` keys even when the SSID surfaced after hiding** (`MonitorApVisibility.resolve` semantics) — pinned by extending `MonitorApVisibilityTest`. → Task 4.

---

### Task 1: `MonitorKickIntensity` enum + `KickState.intensityLabel` (pure Kotlin, TDD)

**Files:**
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorKickIntensity.kt`
- Modify: `android/app/src/main/java/com/whyfi/app/scan/ScanForegroundService.kt` (`KickState`)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorKickUi.kt` (add `activityNote`)
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/MonitorKickIntensityTest.kt`, extend `MonitorKickUiTest`

**Interfaces:**
- Produces: `enum class MonitorKickIntensity(val label: String, val native: Int) { ONE_SHOT("1x", 0), CONTINUOUS("continuous", 1), AGGRESSIVE("aggressive", 2) }` with `next()` cycling and `companion object { fun fromNative(n: Int): MonitorKickIntensity }` (fallback CONTINUOUS).
- Produces: `KickState(ap: String, client: String, modeLabel: String, intensityLabel: String)`.
- Produces: `MonitorKickUi.activityNote(ap: String?, client: String?, modeLabel: String, intensityLabel: String): String?` — `"⚡ kicking (<mode>, <intensity>)"` when ap != null, else null.

- [ ] Step 1: Failing tests — `MonitorKickIntensityTest` (cycle+wrap, native ids 0/1/2, fromNative round-trip + fallback to CONTINUOUS) and `MonitorKickUiTest.activityNote` (both-ends matching null-vs-value, mode+intensity in the string).
- [ ] Step 2: RED run: `docker compose exec android-builder gradle testDebugUnitTest --tests '*MonitorKickIntensityTest*' --tests '*MonitorKickUiTest*'` (the always-on builder watches this checkout now — plain `docker compose exec` works again; for the worktree-only case use the one-shot `-v` container form from the v178 plan).
- [ ] Step 3: Implement the enum, `KickState` field (update the service's construction site), `activityNote`.
- [ ] Step 4: GREEN run.
- [ ] Step 5: Commit.

### Task 2: Native intensity + one-shot self-stop + service bookkeeping

**Files:**
- Modify: `android/app/src/main/cpp/whyfiusb.cpp` (kickStart ~1255-1340, kickLoop ~784-832)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/UsbMonitorNative.kt`
- Modify: `android/app/src/main/java/com/whyfi/app/scan/ScanForegroundService.kt` (kickStart ~1212, kickStop ~1236)

**Interfaces:**
- `external fun kickStart(apMac: String, clientMac: String, mode: Int, intensity: Int): Int` — same return contract (≥1 channel / 0 unheld / -1 / -2).
- Service `fun kickStart(target: MonitorKick.Target, mode: MonitorKickMode, intensity: MonitorKickIntensity): Int`; `kickStop()` unchanged signature.

- [ ] Step 1: JNI signature both sides; native loop takes `intensity` in the capture (like mode): tick params from a small table `{oneshot: single tick, 16, 5}, {250 ms, 4, 5}, {100 ms, 8, 10}`; CSA train count = train size → 1. One-shot: after the single tick, `g_kick_active = false; g_kick_channel = 0` inside the loop's own exit path (hop releases; counter NOT zeroed — the delayed kickStop reads it).
- [ ] Step 2: Service kickStart passes intensity, logs `kick_start` with `mode=<label> intensity=<label>`; for ONE_SHOT and code ≥ 0: cancel any pending oneshot job, then schedule `oneshotJob = scope.launch { delay(600 ms); stopIfSame(kick) }` where `stopIfSame` re-checks the state (same ap+client+mode) before calling kickStop + logging `kick_stop frames=N reason=oneshot`. kickStart (any intensity) and kickStop cancel `oneshotJob` first.
- [ ] Step 3: `:app:assembleDebug testDebugUnitTest` green.
- [ ] Step 4: Commit.

### Task 3: Menu section, chip removal, spinner

**Files:**
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorScreen.kt` (chip ~1036, menu ~998 + ~1699, NetOpsTable annotations ~1641, ⚡ LeadingIcon ~1660)
- Modify: `android/app/src/main/java/com/whyfi/app/ui/components/DataTable.kt` (`LeadingIcon` ~52 + its render site)

**Interfaces:**
- `LeadingIcon` gains `val spinner: Boolean = false` — the render site draws a ~16 dp `CircularProgressIndicator` in the leading-icon slot instead of the glyph, keeping `onClick`/`description` semantics.
- `NetOpsFilterMenu` gains `kickMode: MonitorKickMode, onKickMode: () -> Unit, kickIntensity: MonitorKickIntensity, onKickIntensity: () -> Unit`.

- [ ] Step 1: Remove the search-line `MapLayerChip`; add the "Kick" section to the burger menu after "With me" (divider + `MenuSection("Kick")`): `MenuChip(false, onKickMode, "⚡ Kick: ${kickMode.label}")` and `MenuChip(false, onKickIntensity, "⚡ Intensity: ${kickIntensity.label}")`. Cycling either while a kick runs restarts it live (same single-kickStart mechanism as v178; both chips follow only a code ≥ 0 restart — reuse `modeAfterRestart` shape for intensity).
- [ ] Step 2: `LeadingIcon.spinner` + render; NetOpsTable's ⚡ icon sets `spinner = MonitorKickUi.rowIsActive(...)` (both ends); Activity cell uses `MonitorKickUi.activityNote`.
- [ ] Step 3: `:app:assembleDebug testDebugUnitTest` green.
- [ ] Step 4: Commit.

### Task 4: Hidden APs off the PDF

**Files:**
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorApVisibility.kt` (add `hiddenMacs`)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorMission.kt` (`writeReport` ~420-453)
- Test: extend `MonitorApVisibilityTest`

**Interfaces:**
- Produces: `MonitorApVisibility.hiddenMacs(keys: Set<String>, devices: List<SniffedDevices.Device>): Set<String>` — `resolve(keys, devices)` then the macs of matching APs.

- [ ] Step 1: Failing test: `hiddenMacs` matches an `ssid:` key to an AP whose SSID is now known, a bare-mac key, and ignores clients + non-hidden APs.
- [ ] Step 2: RED; implement `hiddenMacs`; GREEN.
- [ ] Step 3: `writeReport`: after `allDevices` is built, `val hidden = MonitorApVisibility.hiddenMacs(SettingsRepository(context).monitorHiddenApMacs, allDevices)`; drop them from `allDevices`/`reportDevices`/`targetMacs`/counts/estimates/markers (positions of hidden APs are agency locations). The timeline (Appendix C) keeps events verbatim — it is the audit trail of the operator's own actions (ruling; surfaced to the user).
- [ ] Step 4: Full suite green; commit.

### Task 5: Review, build, publish

- [ ] Step 1: One fresh capable reviewer over the whole diff (main base), fix wave if needed.
- [ ] Step 2: `:app:assembleRelease` via the distribution trigger; dex-verify (`MonitorKickIntensity` in classes dex; `libwhyfiusb.so` still carries kick symbols); GitHub release `whyfi <version_name> (<version_code>)` with the APK, same keystore.
- [ ] Step 3: Push; memory update; report with the rulings list.
