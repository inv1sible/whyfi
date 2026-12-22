# Net ops: threats detection and the kick

Status:
- **⚠ Threats (passive detection)** — Phase 1 shipped in test APK v154:
  native deauth/disassoc parsing + `threatEvents()` drain, `MonitorThreats`
  fold, the ⚠ Threats table in Net ops, mission logging. Phase 2 shipped:
  notifications (one-shot per subject, gated by the 🔔 chip, silenced by ⊘),
  CSA detection (IE 37 in beacons/probe responses and CSA action frames,
  threshold 30/5 s so a legitimate DFS countdown is not flagged), evil-twin
  topology rules (`MonitorEvilTwin`: same SSID on ≥ 2 BSSIDs or one BSSID
  on two *announced* channels, sustained > 10 s; the announced channel comes
  from the AP's own DS/HT IE, which — unlike the heard channel — does not
  bleed onto adjacent channels), and the mission PDF timeline now lists
  `threat` and `kick` events. Phase 3 (jamming heuristic,
  sequence-number spoof check) follows.
- **⚡ Kick (active)** — shipped the same day: spoofed deauth/disassoc from
  an observed AP to its BSS or one client, a per-row ⚡ icon in the Net ops
  list (no arm mode), logged to the mission. The continuous kick (2026-12-22)
  followed: ⚡ is a start/stop toggle with a deauth/CSA/both mode chip, a
  channel hold on the target AP, and CSA as the PMF bypass — bench round on
  the phone still pending. The MAC-connect path stays parked (see below).

## Context

Net ops asked three things on 2026-12-22:

1. **Connect to a Wi-Fi via the USB adapter with a chosen MAC.** The
   adapter is a raw monitor/injection radio claimed over libusb with an
   app-owned fd — the kernel Wi-Fi stack never sees it. But devourer (the
   radio layer) already ships a device-free station core: frame builders,
   BSS table, WPA2-PSK supplicant (4-way handshake) and CCMP, proven by its
   `sta_client` harness. What is missing on the phone is the data plane:
   DHCP + IP over the association (Android has no usable TAP without root).
   Parked until a concrete use case names whether the goal is carrying
   traffic or presenting an identity / testing a MAC allow-list.
2. **Knock specific clients off the air (deauth injection, AngryOxide
   style).** **Implemented** — the ⚡ Kick below. An active technique
   within an authorized engagement, with its own explicit controls (see
   [`DISCLAIMER.md`](../DISCLAIMER.md)).
3. **Stealth for the ops team.** The capture path transmits nothing by
   default; passive OpSec hardening is tracked separately. The kick is the
   one deliberate exception, per explicit row tap.

This document covers both sides of #2: **detecting** attacks on the air
around the team (⚠ Threats), and the **kick** as the active measure.

## Principle

Detection is **receive-only**: it reads frames already captured in monitor
mode. The kick is the only thing that transmits, and only on an explicit
row tap during a running capture — every use lands in the mission log, so the
mission PDF answers "what did this phone do on the air" (kicks it sent)
and "what happened around it" (threats it observed).

## The kick (⚡)

- **Native** (`whyfiusb.cpp`): the capture brings the adapter up through
  `InitWrite` + `StartRxLoop` (TX and RX share the claimed handle, the
  pattern devourer's `sta_client` proves on air). `kick(ap, client, count,
  disassoc)` builds deauth/disassoc frames "from" the AP (`mgmt_hdr` +
  reason 7 + `assign_seq`), prefixes a NOACK radiotap (1M CCK on 2.4 GHz
  for the link budget, 6M OFDM elsewhere — this radio is not addr2, so
  nobody ACKs anyway) and sends them on the current channel. Refused while
  no capture runs or TX never armed.
- **Kotlin**: `MonitorKick.target()` decides who a row kicks — an AP row
  kicks its whole BSS (broadcast), a client row with a known AP (observed
  exchange or association) kicks that pair, and a client whose directed
  probe names a beaconed SSID is kickable via that AP (inference; a wrong
  guess is harmless — the client ignores deauths from a BSSID it isn't
  with). A client with neither cannot be kicked. In Net ops, every row
  carries a ⚡ icon (no arm mode, user decision 2026-12-22); tapping it
  toggles the continuous kick below. The 🗺 map-card icon opens the map.
  The one-shot `kick()` stays as the native primitive (the loop's deauth
  burst reuses its builder); disassoc is its milder variant.
- **Audit**: every kick appends a `kick` mission event (AP, client or all,
  frame count) — it shows in the mission log and PDF like any other event.

## The continuous kick (⚡ toggle)

The one-shot kick asked for a tap per burst; a running attack needs a
sustained one. ⚡ on a Net ops row is now a **start/stop toggle**
(user decision 2026-12-22): a native thread (`kickStart`/`kickLoop` in
`whyfiusb.cpp`) sends every 250 ms — a deauth burst (4 frames, reason 7)
and/or a 5-beacon CSA train (below) — until stopped. The kick lives only
within a running capture: the teardown joins the thread before the radio
dies, so it cannot outlive the adapter handle.

- **Single active kick, ever.** One kick at a time phone-wide: starting on
  another row stops the running one and starts the new one (stop + start
  under one hold of the lifecycle mutex, so a concurrent stop cannot land
  between the two). ⚡ on either end of the running kick's row (its AP or
  its client) toggles it off; the Activity cell shows `⚡ kicking (mode)`
  while it runs. Target switching is just this rule — no queue, the newest
  tap wins.
- **Mode chip.** The `⚡ Kick: deauth` chip on the Net ops search line
  cycles deauth → CSA → both; nothing is persisted (user decision).
  Changing it while a kick runs restarts the kick **live** in the new mode.
  The chip follows only a restart that went live: a refused one (CSA with
  no usable channel, below) leaves the *old* kick running and the chip on
  the current mode (`MonitorKickUi.modeAfterRestart`) — the chip never lies
  about what is on the air.
- **Channel hold.** While a kick runs, the hop loop holds the target AP's
  *announced* channel (DS Parameter Set / HT Operation from its own
  beacons — not the heard channel, which bleeds onto neighbours at 1 Mbps).
  A tick sends only once the radio is on the held channel; the survey hop
  pattern is otherwise untouched, so the device table keeps updating.
- **Unknown channel.** When the AP's channel is unknown (or not one the
  picker regards as holdable), the deauth kick still runs **unheld**: the
  radio keeps hopping and the kick sends wherever the hopper is — the
  sustained version of the one-shot kick. The start toast says so
  ("AP channel unknown or not holdable — hopping") so nobody is surprised by a slow kill.
  CSA cannot run this way — it must announce *from* the real channel — and
  refuses instead (toast hint: "CSA needs the AP's channel — deauth still
  works"), as does an SSID past the 32-octet 802.11 limit (the beacon
  builder would refuse every tick; the gate turns a silent no-op into a
  visible refusal).
- **Hunt interaction.** 🧭 gives way to ⚡: both want the radio's channel.
  Starting a kick stops a showing hunt; starting a hunt while a kick runs
  is refused with a toast ("A kick is running — stop it before hunting").
- **Audit.** `kick_start` (AP, client or all, mode) when a kick goes live;
  `kick_stop` (frames sent, `reason=user` for the ⚡ toggle,
  `reason=capture-end` when the capture's teardown stops it,
  `reason=replaced` when a new kickStart supersedes the running one) — both render
  in the mission log and the PDF timeline, alongside the one-shot `kick`
  events.

## CSA kick — the PMF bypass (AngryOxide)

802.11w (Protected Management Frames) is the direct counter to the deauth
kick: it MACs deauth/disassoc with an MME, so a client silently drops our
spoofed ones. But **beacons are broadcast and carry no MME** — a client
cannot tell a forged beacon from its AP's own. That is the CSA kick:
forge beacons "from" the AP carrying a Channel-Switch Announcement (IE 37)
that moves the BSS to an adjacent channel; the clients follow, and the AP
is not there. The same technique AngryOxide uses
([attack summaries](https://github.com/Ragnt/AngryOxide/wiki/2.-Attack-Summaries)).

Our version: where a deauth kick sends 4 frames per 250 ms tick, a CSA
kick sends a 5-beacon train with the switch count stepping 5→1, announcing
the adjacent channel (`csaAdjacentChannel`), with sequence numbers assigned
in order — a countdown a client's driver accepts as its AP herding it.
The forged beacons copy the AP's SSID and announced channel from our own
beacon record, so they look like the real ones. "Both" runs the burst and
the train each tick — the mode for a target whose PMF state is unknown.

The gate (above) keeps it honest: an unknown channel, no valid adjacent
channel or an over-long SSID refuse the start before anything is stopped,
so a CSA attempt can never silently do nothing. And the detection
symmetry is intentional: our own kick is exactly what the ⚠ Threats CSA
rule (IE 37, > 30 frames / 5 s) flags on another whyfi phone in range —
we emit the attack we know how to catch.

## Where it hooks into what exists

The pipeline today:

```
whyfiusb.cpp  (parses 802.11, counts per subtype)
   → UsbMonitorNative (JNI: stats(), devices(), huntReadings() drain)
   → ScanForegroundService poll loop (~line 976, every ~1s)
   → MonitorState  → MonitorScreen (Net ops category tabs)
   + MonitorMission.append() / MonitorEvidence  (so it replays)
   + co-travel alert pattern (notification while capturing)
```

Deauth (subtype 12) and disassoc (subtype 10) currently fall through the
`type==0` block in `whyfiusb.cpp` (we handle 8/5/4/0/2/13/14 only). So
frame-level detection needs a small native addition; topology detection can
live entirely in Kotlin off the device table we already build.

## Detection catalogue

Split by where it is cheapest to detect.

**Native (`whyfiusb.cpp`) — needs per-frame subtype parsing we don't do yet**

- **Deauth/disassoc flood** — count subtype 10/12; capture
  sender(addr2)→target(addr1), reason code (body offset 24, 2 bytes LE),
  channel, rssi.
- **Broadcast deauth** — target `ff:ff:ff:ff:ff:ff` (whole-BSS kick, the
  classic attack).
- **CSA abuse** — Channel-Switch Announcement IE in beacons/action frames
  herding clients off.

**Kotlin — from the existing device/beacon table, no native change**

- **Evil twin** — same SSID, different BSSID; or one BSSID seen on two
  channels.
- **Spoofed-AP tell** — deauths "from" a known AP whose beacon
  cadence/sequence doesn't match (needs the native sender data above + our
  beacon record).
- **Probe responder / karma** — one device answering many distinct probed
  SSIDs (we already track `probed` per device).
- **Band goes deaf** — beacons we were tracking stop across a channel
  (possible jamming) — derivable from `perChannel()` + device last-seen.

## Native changes (`whyfiusb.cpp` + `UsbMonitorNative.kt`)

1. Add to the `Stat` enum (keep both sides in sync): `DEAUTH`, `DISASSOC`,
   `DEAUTH_BROADCAST`, `CSA`.
2. In the `type==0` handler, add `subtype==10/12` and CSA-IE cases → bump
   stats + push one record into a mutex-guarded ring buffer, exactly like
   `g_hunt_buf`.
3. New JNI drain `threatEvents(): String` — TSV, one event per line
   (`bootMs\tkind\tsender\ttarget\treason\tch\trssi`), drained each poll
   like `devices()`. TSV keeps MACs readable (a flat `long[]` is awkward
   for addresses).
4. Cap the buffer and drop oldest (same guard style as `HUNT_BUF_MAX`).

~120–160 lines of C++, low risk — additive, parallels existing cases.
Rebuilds via the devourer/NDK path already in the builder.

## Kotlin changes

- **`MonitorThreats.kt`** (new, pure logic → unit-testable): fold drained
  events + the device table into
  `Threat(kind, subject, target, count, firstMs, lastMs, channel)` with
  rate windows and the topology rules. No Android types, like
  `MonitorCoTravel`/`MonitorAgeFilter`.
- **`MonitorState`**: add `threats: List<Threat>`; populate in the poll
  loop (~976) next to `coTravel`.
- **UI** (2026-12-22 rework): Net ops is one unified device list. The
  category tabs became a multi-select filter menu (burger) beside the single
  search line below the table; ⚠ senders, evil-twin members and 👣
  co-travellers are leading icons (map card / ⚡ / ⚠ / 👣) on their rows
  with a compact annotation in the Activity cell, and ⊘ on a marked row
  ignores that sender.
- **Notification**: reuse the co-travel alert path (`coTravelAlerted` set +
  `NotificationCompat`) for "deauth burst near you", one-shot per subject,
  with a 🔕 chip to silence.
- **Logging/replay**: `MonitorMission.append("threat", …)` so threats show
  in replay and the mission PDF — same as `co_travel` events.

## Thresholds (tunable, start conservative to avoid crying wolf)

- Deauth/disassoc: alert at **> ~20 frames / 5 s** from one sender, or any
  broadcast deauth burst.
- CSA: **> 30 frames / 5 s** from one sender — a legitimate switch counts
  down at ~beacon rate for a couple of seconds; herding tools spam far more.
- Evil twin: same SSID + ≥2 BSSIDs *or* one BSSID on two channels,
  sustained > ~10 s. Freshness covers the survey hop cycle (36 ch × 400 ms
  ≈ 14.5 s), so each AP's once-per-cycle feed keeps it current; the accepted
  cost is that a legitimate channel switch shows as a two-channels twin for
  the last few seconds of the window — one notification, one mission line,
  then it drops. A mesh legitimately shares an SSID — that is what ⊘ is
  for.
- All thresholds in one place in `MonitorThreats`/`MonitorEvilTwin` so they
  are easy to tune on real captures.

## Phasing

- **Phase 1 (MVP):** native deauth/disassoc + broadcast flag,
  `threatEvents()` drain, `MonitorThreats` fold, the ⚠ table, mission
  logging. *No notification yet.* — ~1 focused day. ✓ shipped (v154).
- **Phase 2:** notification + 🔕, CSA, evil-twin topology rules,
  replay/PDF. — ~1 day. ✓ shipped (see Status; ⊘ doubles as 🔕).
- **Phase 3 (later):** "band went deaf"/jamming heuristic,
  sequence-number spoof check. — after the install party.

## Testing

- `MonitorThreats` is pure → real unit tests (flood windows, broadcast,
  evil-twin, ignore list), like `MonitorAgeFilterTest`.
- Native parsing and the end-to-end alert can't be verified in the builder
  (no radio). Needs a bench test: a second device sending deauths at a
  throwaway AP we own — that second device is the attacker, not whyfi. It
  would be driven with existing tooling on separate hardware; whyfi only
  listens.

## Honest risks / open questions

- **False positives:** some APs legitimately send disassoc on
  load-balancing/roaming; conservative thresholds + the ignore list handle
  most.
- **RTL8812AU** drops frames while hopping; a short dwell can undercount a
  burst. The `CLIENTS_24` long-dwell mode helps if you want to sit on a
  channel.
- **Scope creep:** this is a genuinely new feature. The hunt/track work
  still owes its on-phone test round, and features are meant to freeze
  after it. Recommendation: land **Phase 1 only after** the test round, so
  untested UI doesn't stack up the week before the install party
  (**2027-01-08**).
