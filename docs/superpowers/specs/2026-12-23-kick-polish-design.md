# Kick chip in menu, intensity, spinner, hidden APs off the PDF — design

Date: 2026-12-23 · Status: proposed (small change, post-v178 polish; the
v178 GitHub release waits for this)

## Intent

First real client drop confirmed on the phone. Before pushing the release
to GitHub, four UX improvements and one opsec fix:

1. The `⚡ Kick` chip moves from the Net ops search line into the burger
   menu (`NetOpsFilterMenu`), as its own small-caps section ("Kick"),
   matching the existing sectioned layout (Filter/Time/Order/With me).
2. The mode cycle stays: deauth → CSA → both.
3. A second, independent setting in the same section: **intensity**,
   cycling 1x → continuous → aggressive (user-confirmed 2026-12-23):
   - **1x** — one burst per tap and the kick auto-stops: 16 deauth
     frames (the v177 one-shot register) or one 5-beacon CSA train
     (count 5→1). The spinner runs only ~1 s.
   - **continuous** — today's behavior: 250 ms ticks, 4 deauths and/or
     one 5-beacon train, until stopped.
   - **aggressive** — 100 ms ticks, 8 deauths, one 10-beacon CSA train
     (count 10→1). Both dimensions doubled.
4. While a kick is active, the ⚡ leading icon on the active row(s)
   (the AP row and/or client row of the `KickState`) is replaced by a
   small spinning wheel (Compose `CircularProgressIndicator`, ~icon-size)
   until the kick stops.
5. **Hidden APs never appear in the mission PDF report** (user: they
   belong to agencies). PDF only — the local JSONL, PCAP, and the
   backend upload keep them (user-confirmed scope).

## Constraints

- One active kick, refusal semantics, hunt arbitration, channel hold,
  events/audit — all v178 contracts unchanged; intensity is only a
  pacing/shape parameter on the same machinery.
- Intensity crosses the JNI boundary: `kickStart(ap, client, mode,
  intensity)` (0 = 1x, 1 = continuous, 2 = aggressive) — extend the
  existing signature on both sides; `kickStop`/`kickReplaced`
  unchanged.
- 1x auto-stop is native-side: the loop runs exactly one tick, then
  exits and clears `g_kick_active`/`g_kick_channel` (so the hop
  releases) — the service still logs `kick_stop reason=oneshot` (new
  reason string) with the true frame count via the existing path.
- The burger menu already takes parameters + callbacks from MonitorScreen;
  the two new settings are session state (`rememberSaveable`) beside the
  mode.
- Hidden-AP filtering: the report generator receives the hidden-AP key
  set (already in `settingsRepository.hiddenApKeys`) and drops those
  devices from the PDF's device inventory; nothing else in the report
  pipeline changes.
- Tests: extend `MonitorKickUiTest`/`MonitorKickModeTest` style units for
  the new enum + toast/label mapping; the report filter gets a
  `MonitorReportContentTest` case with a hidden AP excluded.

## Approaches considered

- Intensity via a separate native `setKickIntensity()` call — rejected:
  a start-time parameter is atomic with the kick's identity, no
  mid-flight reconfig races.
- Spinner as a text glyph — rejected: a real progress indicator is the
  point.

## Left to the builder

- Exact spinner size/placement inside the leading-icon slot.
- Whether `MonitorKickUi` grows the intensity label mapping (yes, in
  the same object + tests).
