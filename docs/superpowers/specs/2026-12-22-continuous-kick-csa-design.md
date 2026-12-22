# Continuous kick + CSA kick mode — design

Date: 2026-12-22 · Status: approved (approach B — mode chip, like the
Track map's ◎ Estimate chip; builder-check questions resolved 2026-12-22)

## Intent and why

The first on-air kick round (v177, phone + own AP) sent frames but caused no
observable disruption. Three causes, all addressed here:

1. `kick()` transmits on the adapter's **current hop channel**, not the target
   AP's channel — most bursts go out into empty air.
2. A single 16-frame burst lasts milliseconds; sleeping or moving clients miss
   it, and re-association is instant.
3. On **PMF (802.11w) networks** clients cryptographically verify deauth and
   disassoc frames and silently drop forgeries.

The fix is the AngryOxide model: **sustained** frames under an explicit
start/stop, and a **CSA mode** — spoofed beacons carrying a Channel-Switch
Announcement IE (element 37) that force clients to an adjacent channel.
Beacons are broadcast and carry no MME, so PMF cannot filter them
(AngryOxide wiki, "Attack Summaries"; access_deny_esp32 PR #3).

Authorized engagements only — DISCLAIMER.md governs; the app is a
legitimate cyber-measures tool used by its owner on their own kit.

## Goals

- ⚡ on a device row becomes a **toggle**: tap = continuous kick, tap again
  (or stop the capture) = stop. No arm mode, no confirmation gate (matches
  the user's earlier rejection of kick confirmation).
- A **mode chip** (`⚡ Kick: deauth / CSA / both`), cycled like the Track
  map's ◎ Estimate chip; the choice is session state (`rememberSaveable`),
  not persisted.
- Every frame leaves the radio **on the target AP's channel** (retune + hold
  while the kick runs), not the hop channel.
- Mission log records `kick_start` / `kick_stop` events (mode, target,
  frame totals); the PDF timeline folds them in as kick events.

## Non-goals / anti-goals

- No automatic PMF-based mode selection (explicitly rejected — the user wants
  to see which frame type is on the air).
- No disassoc mode in the UI (the native `disassoc` param stays, unused).
- No new native capture machinery beyond the kick loop; no supplicant work
  (MAC-connect stays parked).
- Don't disturb hunt semantics beyond the documented interaction below.

## Constraints

- One adapter does RX (hop) and TX (kick) — while a kick holds the
  channel, hopping pauses, exactly like a hunt lock. Accepted.
- The kick loop must own `g_kick_mu` discipline: no kick in flight when
  runProbe tears the radio down (existing lifetime handshake).
- Beacons need the AP's SSID and announced channel: native already tracks
  `annCh` per device (`whyfiusb.cpp` device map, TSV field after `pmf`).
  CSA mode is **unavailable** when the AP's channel is unknown (0).

## How it gets built

### Native (`whyfiusb.cpp`)

- `kick(apMac, clientMac, count, disassoc)` stays for a one-shot burst
  (used nowhere after this change, but kept as the degenerate case).
- New `kickStart(apMac, clientMac, mode)` / `kickStop()`:
  - `mode`: 0 = deauth, 1 = CSA, 2 = both.
  - Looks up the target AP in the native device map: `annCh` for the
    channel, `ssid` for the beacon body. Client-targeted kicks use the
    AP's channel too (clients of a BSS are on the AP's channel).
  - Spawns a `std::thread` that, every 250 ms tick while `g_kick_active`:
    - **deauth**: 4 frames (reason 7, NOACK radiotap, existing builder);
    - **CSA**: one spoofed beacon train — 5 beacons, count field 5→1,
      announcing an **adjacent channel** (2.4 GHz: `ch + 1` while that stays
      ≤ 11, else `ch − 1` — never the same channel; 5 GHz: next 20 MHz
      channel, `annCh ± 4`, clamped inside the same band group). Beacon = `mgmt_hdr(kFcBeacon, bcast, ap, ap)` +
      timestamp + interval (100 TU) + capabilities + SSID IE + DS Param IE
      (current channel) + CSA IE (37: mode 1, new channel, count);
      sequence numbers via `assign_seq` (beacons are the seq-numbered case).
    - **both**: the deauth burst, then the beacon train.
  - Channel correctness: `kickStart` sets `g_kick_channel = annCh` (0 =
    no lock; CSA mode refuses if 0 — see "Builder-check decisions").
    The runProbe hop loop holds `g_kick_channel` the same way it holds
    `g_hunt_channel` — retune once, then dwell. **A hunt and a kick
    can't both hold**: the mutual exclusion is owned by the **service**
    (the single choke point both `setHunt` and `kickStart` pass through).
    Starting a kick ends the active hunt through the existing hunt-stop
    path (so the map's hunt session UI closes too); starting a hunt while
    a kick runs is refused with a toast. One-shot rule, no queue.
  - `kickStop()` sets the stop flag, joins the thread, clears the lock,
    returns the frame count sent. On capture end, runProbe's teardown
    also clears `g_kick_channel` and joins (extends the existing
    `g_kick_mu` handshake), then traces a `kick aborted: N frames` line;
    the service, seeing the capture stop while a kick was active, logs
    `kick_stop frames=N reason=capture-end` from that trace/last-known
    `KICK_FRAMES` delta (no post-capture JNI call).
- Frame rate ceiling: 4 deauths + 5 beacons per 250 ms tick ≈ 36 frames/s
  — far under the adapters' TX capacity, and a real sustained lock.

### Service (`ScanForegroundService`)

- `kickStart(target: MonitorKick.Target, mode: Int)` / `kickStop()` next to
  the existing `kick()`; hold the active target + mode for the UI.
- Log `kick_start` (`ap=… client=… mode=…`) and `kick_stop`
  (`frames=N reason=user|capture-end`); auto-stop when the capture stops.
  The PDF timeline adds both names to `MonitorReportContent.
  TIMELINE_EVENTS` as point events (no span rendering — the existing
  timeline is point-based and that's enough).
- Expose active-kick state so the UI can render it (existing binder
  pattern, like `state.running`).

### UI (`MonitorScreen` + `NetOpsTable`)

- Mode chip `⚡ Kick: ${label}` (labels: `deauth`, `CSA`, `both`), placed on
  the Net ops search line, cycling `KickMode` entries — same shape as the
  ◎ Estimate chip (`MapLayerChip`, `rememberSaveable` name key).
- Row ⚡: tap toggles the kick for that row's `MonitorKick.target`. Active
  row is marked in the Activity cell (`⚡ kicking (mode)`) — the leading
  icon column stays as-is.
- Toasts: start (`⚡ Kicking <mac> — <mode>, on ch <n>`), stop (frames sent).
  Failures keep today's wording, plus "CSA needs the AP's channel" when
  refused for a channel-unknown AP (falls back to nothing, not to deauth —
  the user picked the mode deliberately).

### Tests

- C++ selftest: CSA beacon builder round-trip — build the beacon in
  `whyfiusb.cpp`, then parse it back with **the app's own IE walker**
  (it already extracts `csaMode`/`csaChannel`/`csaCount` from incoming
  frames, `whyfiusb.cpp:359`). Devourer's shared `parse_beacon`/`BssInfo`
  core is deliberately untouched — it doesn't parse IE 37 today and
  extending it would drag `BssTable`/`StationSm` consumers along.
- Kotlin: pure `KickMode` object — label cycle and the mode→(deauth?
  csa?) decomposition. The adjacent-channel clamp lives in C++ (it runs
  inside the beacon builder, next to `annCh`), so it is tested in the C++
  round-trip, not mirrored in Kotlin. `MonitorKickTest` unchanged (target
  logic untouched).

## User decisions (2026-12-22)

- **One active kick, switching is immediate**: tapping ⚡ on another row
  stops the current kick and starts the new target; cycling the mode chip
  restarts a running kick in the new mode (so deauth vs CSA can be
  compared live on the same target). No queue, no refusal.
- **Unknown channel (annCh = 0)**: a deauth kick still runs, while the
  radio keeps hopping (today's behavior, now sustained) — the start toast
  warns "AP channel unknown — hopping". CSA refuses (it can't pick a
  valid adjacent channel without knowing the current one).

## Builder-check decisions (my calls)

- **CSA target channel is computed in C++** inside the beacon builder —
  the JNI boundary stays MAC+mode; no Kotlin mirror of the clamp.
- **Hunt↔kick mutual exclusion is owned by `MonitorScreen`** — plan
  recon found the hunt does *not* route through the service
  (`HuntSources` calls `UsbMonitorNative.setHunt` directly), but every
  user-facing entry point (`huntDevice`, `MapHuntToggle`, the ⚡ row
  action) lives in `MonitorScreen`; both hunts and kicks are ended or
  refused there, and the hunt UI closes via the existing `hunt.stop()`
  path.
- **Capture-end totals** come from the runProbe teardown trace + last
  `KICK_FRAMES` delta; `kick_start`/`kick_stop` render as timeline
  points, not spans.
- **CSA IE verification** uses a standalone `parseCsaIe` beside the
  builder in `KickFrames.h` (the app's incoming-frame walker lives inside
  the JNI-laden `whyfiusb.cpp` and isn't host-compilable; devourer's
  `parse_beacon` stays untouched — it doesn't parse IE 37).

### Docs

- `docs/net-ops-threats.md`: continuous kick + CSA sections, the channel
  rule, hunt interaction, PMF rationale (with the AngryOxide reference).
- README net-ops paragraph: one line on the toggle + modes.

## Approaches considered

- **A. One tap, automatic PMF-based choice** — rejected by the user: not
  explicit, and PMF-*capable* (not required) networks would force a guess.
- **B. Mode chip (chosen)** — explicit, comparable on the bench (watch
  which frame type the target obeys), matches the ◎ Estimate precedent.
- **Native-less CSA (Kotlin-only loop calling one-shot kick)** — rejected:
  no channel hold without native help, so it inherits the wrong-channel bug.

## Decisions left to the builder

- Exact toast wording, Activity-cell annotation format, chip label text.
- The 4-deauth/250 ms and 5-beacon train numbers (constants, easy to tune
  on the bench).
- Whether `kick()` one-shot remains exported to Kotlin after the toggle lands
  (harmless either way; keep unless it complicates the binder).
