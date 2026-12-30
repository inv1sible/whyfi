# Handshake Harvest + Lucky Shot Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Capture and surface WPA 4-way handshakes in Net ops (complete + partial), harvest them by kicking a client, and run a phone-side "lucky shot" dictionary crack with an extendable built-in wordlist configured in Settings.

**Architecture:** Native capture already writes every good-FCS frame to the PCAP and detects EAPOL-Key frames; this adds per client↔AP message classification (M1..M4, PMKID) to that path and exports it via the existing `devices()` TSV. A pure Kotlin module re-parses the mission PCAP, extracts M1/M2 material, and cracks PSKs (PBKDF2-HMAC-SHA1 ×4096 → PRF-512 → KCK → HMAC-SHA1 MIC check). UI: solid 🔑 (complete), dimmed 🔑 (partial), 🪄 (WPS, Pixie-Dust eligible). Harvest reuses the ⚡ kick machinery. All algorithms are validated end-to-end on the maintainer's real 2026-12-30 capture plus a synthetic known-PSK 4-way (see Task 3).

**Tech Stack:** C++ (whyfiusb.cpp, host selftest pattern of `KickFramesSelftest.cpp`), Kotlin/JVM (javax.crypto PBKDF2/HMAC), JUnit, Compose.

**Spec:** `docs/superpowers/specs/2026-12-30-handshake-harvest-design.md`

## Global Constraints

- Native↔Kotlin TSV sync: new columns are APPENDED at the end of the line; `SniffedDevices.parse` must default them for short (old-format) lines.
- RSN Key Information bit layout (validated against real frames): b3 pairwise, b6 install, b7 Key Ack, b8 Key MIC, b9 Secure, b12 Encrypted Key Data. Key Info is the big-endian 16-bit value at EAPOL offset 5..7.
- EAPOL-Key message layout offsets (in the EAPOL message, after the 802.11+LLC headers): `[0..3]` version/type/length, `[4]` descriptor, `[5..6]` key info, `[7..8]` key length, `[9..16]` replay, `[17..48]` nonce, `[49..64]` IV, `[65..72]` RSC, `[73..80]` reserved, `[81..96]` MIC, `[97..98]` key-data length.
- 802.11 data header length = 24 + (6 if 4-addr) + (2 if QoS, from fc0 bit 7) + (4 if QoS+order, from fc1 bit 7). EAPOL is the 8 bytes after it: LLC/SNAP `aa aa 03 00 00 00 88 8e`.
- Crackable = pair has (M1 and M2) or (M2 and M3). M1..M4 classification: ack&&!mic→1, !ack&&mic&&!sec&&!inst→2, ack&&mic→3, else→4.
- PDF opsec: anything naming an AP in the lucky-shot/harvest reporting routes through `MonitorApVisibility` scrubbing (hidden APs never appear).
- Tests: Kotlin via `gradle testDebugUnitTest` in the `android-builder` container (see AGENTS.md); native pure logic via host `g++` selftest like `KickFramesSelftest.cpp` (NOT in CMakeLists).
- Android tests do not touch JNI/libusb — only pure classes.
- `LuckyShot` never writes the wordlist or found PSKs to the server; found PSKs go to the local mission log/PDF only.
- Commit after every task. End git messages with the attribution line used in this repo.

## Review Focus

- **M1 retransmissions** (same replay counter, retry bit set): must not regress a pair's mask or double-count — pinned in Task 2's test with the two real M1s.
- **Group-key M3/M4 (no pairwise bit)** arriving after a 4-way: must not flip a complete pair to partial or reset the mask — Task 2 test.
- **Old-format TSV lines** (no new columns, e.g. replayed missions from before this change): parse must not crash and yields no handshakes — Task 3 test.
- **WPA3/SAE handshakes**: same EAPOL shape but the MIC will not verify — crack returns "no luck", must not crash or hang — Task 5 test uses an unmatchable MIC.
- **PCAP truncated mid-frame** (the capture was cut at MAX_PCAP_BYTES): the PCAP reader must stop cleanly at a short final record instead of throwing — Task 5 test.
- **Empty user wordlist / blank lines/duplicates** in Settings: deduped, blank lines skipped, no crash — Task 6 test.

---

### Task 1: Native EAPOL pair tracking (whyfiusb.cpp + host selftest)

**Files:**
- Create: `android/app/src/main/cpp/EapolKey.h` (pure helpers: `eapolKeyMsg(ki: uint16) -> int`, `eapolMicOffset() constexpr = 81` reuse for parse, `pmkidFromM1(frame) -> optional bytes`)
- Create: `android/app/src/main/cpp/EapolKeySelftest.cpp`
- Modify: `android/app/src/main/cpp/whyfiusb.cpp` (Device struct + onFrame + devices() TSV)

**Interfaces:**
- Produces (TSV, appended): column 31 `apMAC:mask[,apMAC:mask]` (mask = OR of bits 1..4), column 32 `apMAC:pmkidhex[,apMAC:pmkidhex]`. Both empty string when no EAPOL seen.
- Consumes: existing `isEapolKey()` (whyfiusb.cpp:479).

- [ ] **Step 1: Write the failing host selftest** — `EapolKeySelftest.cpp` reads `../app/src/test/resources/eapol-real-frames.txt` is NOT available to g++ portably; instead embed the 5 real frame hexes as string constants (copy them from `android/app/src/test/resources/eapol-real-frames.txt`, generated from the maintainer's capture; expected M1, M1-retry, M2, M3, M4). Assert `eapolKeyMsg` per frame = 1,1,2,3,4 and that the M1's PMKID is absent (no KDE). Expect-then-run pattern from `KickFramesSelftest.cpp` (`expect(ok, what)`, exit code = failures).
- [ ] **Step 2: Run it (fails: header missing)**

Run: `g++ -std=c++20 -I android/app/src/main/cpp -I android/app/src/main/cpp/devourer/src android/app/src/main/cpp/EapolKeySelftest.cpp -o /tmp/eapolselftest && /tmp/eapolselftest`
Expected: compile error (EapolKey.h does not exist).

- [ ] **Step 3: Implement `EapolKey.h`** — pure, header-only, no JNI includes. `eapolKeyMsg` takes the 16-bit big-endian Key Info and returns 1..4 per the Global Constraints table.
- [ ] **Step 4: Run selftest** — expected: 0 failures.
- [ ] **Step 5: Implement tracking in `whyfiusb.cpp`** — in the data-frame branch (`type == 2`, where `isEapolKey` is counted): parse header length per constraints, get EAPOL key info, skip group frames (`b3` clear) — a group M3/M4 must not touch the pairwise mask; maintain `std::map<std::string, std::map<std::string, uint8_t>> g_eapol_pairs` (client mac → ap mac → mask) and `g_eapol_pmkids` (client → ap → 16-byte hex) guarded by `g_sets_mu`, from PMKID KDE (0xdd, OUI `00:0f:ac`, type 4) in M1 key data when present. Reset both in the same place `g_devices.clear()` happens (whyfiusb.cpp:715). Append the two TSV columns in `devices()` (whyfiusb.cpp:1140) via the existing `join` lambda, on the CLIENT row only.
- [ ] **Step 6: Build** — `docker compose exec android-builder true` up; trigger a debug APK build via the normal request.txt protocol OR compile check: the watcher builds on demand; simplest: `POST /android-build/trigger/` from the backend container. Expected: SUCCESS (no native compile error). (Full behavior verification is Task 8's phone bench.)
- [ ] **Step 7: Commit** — `feat: track WPA handshake pairs natively (M1-M4, PMKID)`

### Task 2: Kotlin model + TSV parse

**Files:**
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/SniffedDevices.kt`
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/SniffedDevicesHandshakeTest.kt`

**Interfaces:**
- Produces: `Device.handshakes: Map<String, Int>` (ap mac → mask), `Device.pmkids: Map<String, String>`; `Device.hasCompleteHandshake: Boolean` (any pair with ((m1&m2) or (m2&m3)) bits set), `Device.hasPartialHandshake: Boolean` (any mask, none complete).

- [ ] **Step 1: Write failing test** — round-trip: build a TSV line with 32 columns where column 31 = `10:3c:59:c3:d348:0b` (mask 0b = M1|M3), column 32 empty; parse; assert `handshakes == mapOf("10:3c:59:c3:d348" to 0x0b)`, `hasCompleteHandshake == false`, `hasPartialHandshake == true`. Second line with mask `0x07` → complete. A line with only the old 30 columns parses with empty maps. Group-key regression: mask built from M1+M2+groupM3 must classify complete.
- [ ] **Step 2: Run** — `docker compose exec android-builder gradle testDebugUnitTest --tests 'com.whyfi.app.usbmon.SniffedDevicesHandshakeTest'` (in `/workspace`). Expected: FAIL (no fields).
- [ ] **Step 3: Implement** — add the two fields with defaults, parse columns 30/31 (0-based) when present, helpers as above. Mask bit helpers: `const val HS_M1 = 1; HS_M2 = 2; HS_M3 = 4; HS_M4 = 8`.
- [ ] **Step 4: Run test** — PASS.
- [ ] **Step 5: Commit** — `feat: parse handshake TSV columns in the device model`

### Task 3: LuckyShot core — PCAP extract + crack

**Files:**
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/LuckyShot.kt`
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/LuckyShotTest.kt`

**Interfaces:**
- Produces:
  - `data class Handshake(val client: String, val ap: String, val anonce: ByteArray, val snonce: ByteArray, val mic: ByteArray, val m2: ByteArray, val pmkid: ByteArray?)`
  - `fun extractHandshakes(pcap: ByteArray): List<Handshake>` (first M1+M2 per pair; M2+M3 fallback)
  - `fun crack(h: Handshake, ssid: String, candidates: Sequence<String>, onProgress: ((Int) -> Unit)? = null): String?`
- Consumes: nothing from other tasks.

- [ ] **Step 1: Write failing test** — build a synthetic classic-PCAP (magic `a1b2c3d4`, linktype 105) containing a synthetic 4-way generated in-test with known PSK `"correct horse battery staple"` (algorithm as in the validated spike: PBKDF2 → PRF-512 → KCK → MIC at offset 81, zeroed for verification; frames are QoS 3-addr ToDS/FromDS). Assert: `extractHandshakes` returns 1 handshake with correct client/ap; `crack(h, "TestNet", sequenceOf("wrong", PSK))` returns the PSK; `crack` with only wrong candidates returns null. Also: PCAP truncated 10 bytes into the last record → extract still returns the earlier pairs without throwing.
- [ ] **Step 2: Run** — expected FAIL (no LuckyShot).
- [ ] **Step 3: Implement** — `javax.crypto` only (`SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")`, `Mac.getInstance("HmacSHA1")`). PRF-512 loop as in the spike. PCAP reader: classic header 24 bytes, then records; stop cleanly on short reads. Use the Global Constraints header math; reuse nothing from JNI.
- [ ] **Step 4: Run test** — PASS.
- [ ] **Step 5: Commit** — `feat: LuckyShot — EAPOL extraction from PCAP and offline PSK crack`

### Task 4: Real-frame integration test (vectors committed)

**Files:**
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/LuckyShotRealFramesTest.kt`
- Resource (already committed with Task 1, regenerate if missing): `android/app/src/test/resources/eapol-real-frames.txt`

**Interfaces:**
- Consumes: Task 3's `extractHandshakes`/`crack`.

- [ ] **Step 1: Write the test** — load the 5 real frames (hex lines, from the maintainer's Cafe Hahn Cube 2 capture), wrap them in a synthetic PCAP record structure, extract; assert exactly one pair `fe:ab:1c:4e:cc:e1` ↔ `10:3c:59:c3:d3:48`, classification complete (M1..M4), PMKID null. `crack` against `sequenceOf("definitely-not-it")` returns null without exception (the real PSK is unknown — this pins the M2/MIC offsets against real-world frames; a wrong offset fails the synthetic test but real frames catch QoS/retry variants).
- [ ] **Step 2: Run** — PASS (fix offsets in LuckyShot if the real frames disagree with the synthetic layout).
- [ ] **Step 3: Commit** — `test: pin LuckyShot against real captured frames`

### Task 5: Harvest logic (kick + watch)

**Files:**
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorHarvest.kt`
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/MonitorHarvestTest.kt`

**Interfaces:**
- Produces: `object MonitorHarvest { fun decide(target: MonitorKick.Target, mask: Int?, elapsedMs: Long, timeoutMs: Long = 30_000): HarvestDecision }` with `enum HarvestDecision { WAIT, COMPLETE, TIMEOUT }` — WAIT while the pair's combined mask lacks a crackable pair and elapsed < timeout; COMPLETE the moment it is crackable; TIMEOUT after the deadline.
- Consumes: `MonitorKick.Target` (existing).

- [ ] **Step 1: Write failing test** — mask null → WAIT; 0x0b (M1|M3) → WAIT; 0x03 (M1|M2) → COMPLETE; 0x06 (M2|M3) → COMPLETE; null at elapsed 31s → TIMEOUT; mask flips to crackable exactly at 29s → COMPLETE.
- [ ] **Step 2: Run** — FAIL.
- [ ] **Step 3: Implement** (pure, no Android imports).
- [ ] **Step 4: Run** — PASS.
- [ ] **Step 5: Commit** — `feat: harvest decision logic (kick until handshake crackable)`

### Task 6: Wordlist + Settings

**Files:**
- Create: `android/app/src/main/assets/luckyshot_wordlist.txt` (~3–5k lines, curated: top EN + DE passwords, numeric patterns, SSID-derived come at runtime)
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/LuckyShotWordlist.kt`
- Modify: `android/app/src/main/java/com/whyfi/app/data/SettingsRepository.kt` (user words: `String` pref `luckyshot_user_words`, newline-joined)
- Modify: `android/app/src/main/java/com/whyfi/app/ui/SettingsScreen.kt` (new "Lucky shot" section)
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/LuckyShotWordlistTest.kt`

**Interfaces:**
- Produces: `object LuckyShotWordlist { fun candidates(builtin: List<String>, userWords: String, ssid: String): Sequence<String> }` — deduped, blank-skipped, builtin + user + ssidMutations(ssid): lowercase/no-space/lower-no-space/capitalized + each + 2-digit + year suffixes 2000..2027 (mirror the spike's mutation set).

- [ ] **Step 1: Write failing test** — user words with blanks/duplicates merge without dupes; `candidates(listOf("12345678"), "abc\n\n12345678", "Cafe Hahn Cube 2")` contains `12345678`, `abc`, `cafehahncube2`, `CafeHahnCube2`, `cafehahncube22024` and contains no blank/null entries; every candidate ≤ 63 chars (WPA PSK limit).
- [ ] **Step 2: Run** — FAIL.
- [ ] **Step 3: Implement** — asset file + pure object + Settings pref (plain SharedPreferences pattern already in the repository, no new deps). Settings UI: a section with the user-words multiline editor and a line "Built-in wordlist: N entries" loaded from the asset.
- [ ] **Step 4: Run** — PASS.
- [ ] **Step 5: Commit** — `feat: lucky-shot wordlist (built-in + user words in Settings)`

### Task 7: Net ops UI — 🔑 / dimmed 🔑 / 🪄, harvest + run actions

**Files:**
- Create: `android/app/src/main/java/com/whyfi/app/usbmon/LuckyShotUi.kt`
- Modify: `android/app/src/main/java/com/whyfi/app/scan/ScanForegroundService.kt` (harvest orchestration)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorScreen.kt` (row marks, action entry)
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/LuckyShotUiTest.kt`

**Interfaces:**
- Produces: `object LuckyShotUi { fun keyState(d: SniffedDevices.Device): KeyState (NONE/PARTIAL/COMPLETE); fun pixieDustEligible(d: SniffedDevices.Device): Boolean (isAp && wpsName/model/manufacturer present && wpsLocked != "yes") }`; service: `fun harvestStart(target: MonitorKick.Target)` / `fun harvestStop()`.

- [ ] **Step 1: Write failing test** — keyState from handshakes maps; pixieDust: WPS-present + unlocked → true; locked (`wpsLocked == "yes"`) or no WPS → false; client rows → false.
- [ ] **Step 2: Run** — FAIL.
- [ ] **Step 3: Implement** — pure object first; then service orchestration: `harvestStart` = `kickStart(target, DEAUTH, CONTINUOUS)` + a coroutine polling `monitorState` devices for the target pair's mask, `MonitorHarvest.decide` per poll, `kickStop()` + toast + mission event on COMPLETE/TIMEOUT (single active harvest; a second start replaces, like kick). UI: client rows show 🔑 (dimmed gray when PARTIAL — reuse the row's dimmed/annotation pattern used for ⊘-ignored threats); AP rows with WPS show 🪄; tapping a row's 🔑 offers "Harvest (kick + capture)" and "Lucky shot" actions where applicable (sheet/dialog follows the existing row-tap detail pattern in MonitorScreen).
- [ ] **Step 4: Run test + full unit suite** — PASS.
- [ ] **Step 5: Commit** — `feat: Net ops handshake marks, harvest and lucky-shot actions`

### Task 8: Mission events + PDF (opsec-scrubbed)

**Files:**
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorMission.kt` (events: `harvest` start/stop reason; `luckyshot` result incl. found PSK)
- Modify: `android/app/src/main/java/com/whyfi/app/usbmon/MonitorReportContent.kt` (PDF: "Lucky shots" table)
- Test: `android/app/src/test/java/com/whyfi/app/usbmon/MonitorReportContentTest.kt` (extend)

**Interfaces:**
- Consumes: Task 7 service events; `MonitorApVisibility.scrubDevice` (existing).

- [ ] **Step 1: Write failing tests** — mission events serialize as TSV lines with kind `harvest`/`luckyshot`; PDF content builder emits a "Lucky shots" section listing AP ssid + client + outcome, and a hidden AP's rows are scrubbed (feed `hiddenApKeys` containing the AP; assert neither SSID nor PSK-for-that-AP appears).
- [ ] **Step 2: Run** — FAIL.
- [ ] **Step 3: Implement** — follow the existing events/PDF patterns (`kick_start`/`kick_stop` precedent at MonitorMission; `eventsWithoutHidden`/`scrubDevice` for opsec).
- [ ] **Step 4: Run** — PASS.
- [ ] **Step 5: Commit** — `feat: harvest/luckyshot mission events and scrubbed PDF section`

### Task 9: Ship

- [ ] **Step 1: Full suite** — `docker compose exec android-builder gradle testDebugUnitTest` green.
- [ ] **Step 2: Backend suite** — unaffected (no backend change); skip unless touched.
- [ ] **Step 3: Build + publish test APK** via the normal trigger (`distribution/services.py` protocol; remember to `sync_build_status` after triggering). Notes for "What's new" (shown on the phone): 🔑 handshakes in Net ops, harvest by kick, lucky-shot password try, wordlist in Settings.
- [ ] **Step 4: Verify the APK carries the code** — `unzip -o <build>.apk 'classes*.dex' && grep -a LuckyShot classes*.dex`.
- [ ] **Step 5: Commit any remaining bits, push.** Report version + Download-page availability.
- [ ] **Step 6: Phone bench (maintainer)** — at a location with a known-PSK AP: kick own client, confirm 🔑 turns solid, run lucky shot with the PSK in Settings user words → must find it. Then optionally re-run against the Cafe Hahn capture in the mission replay if the PSK becomes known.

## Self-Review

- Spec coverage: native tracking (T1), TSV/model (T2), extract+crack (T3/T4), harvest (T5), wordlist+Settings (T6), UI marks + actions (T7), events/PDF/scrub (T8), ship (T9). Pixie-Dust attack itself is a spec non-goal — only the 🪄 mark (T7). PMKID: captured (T1) and exposed (T2), not cracked (non-goal — cracker uses M1/M2). ✓
- Review Focus items each pinned: M1-retrans (T1 vectors, T2 group test), group-key (T2), old TSV (T2), SAE/no-luck (T3 wrong-candidate test; SAE specifically = unmatchable MIC), truncated PCAP (T3), blank/dup user words (T6). ✓
- Type consistency: mask bit constants defined in T2 and used in T5/T7 tests via named constants; `MonitorKick.Target` consumed by T5/T7 as existing. `LuckyShotUi.KeyState` enum named consistently. ✓
- Proportion: plan stays at signature/test level; no function bodies transcribed except the validated algorithm references. ✓
