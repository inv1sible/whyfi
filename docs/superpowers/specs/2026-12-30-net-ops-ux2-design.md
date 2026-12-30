# Net ops UX round 2 (design)

Date: 2026-12-30 · Approved in conversation (question round answered).

## Intent

Make active net ops consistently reachable and legible from both the Scan
(Live) and Net ops views: one confirmation/info dialog per operation, the
device-list refresh control in both bottom bars, favorites pinned, order
options, and found PSKs / handshake hashes copyable from the rows.

## Decisions from the question round

- **Updates Auto/Manual** = the device-list live-refresh toggle (Manual =
  frozen list + refresh button), moved from the top of the Scan view into
  the bottom bar and added to the Net ops bottom bar (all list tabs share
  the bar; the toggle shows for them all).
- **Scan cards** get ⚡ and 🔑 icons. Tap: favorite the device, jump to
  Net ops, open the op dialog — the op STARTS only from the dialog's
  button.
- **Every op start is confirmed in a dialog** (update-dialog style): op
  name, "active operation — authorized engagements only", the duration
  the current settings imply (1x = one burst / continuously, with the
  intensity word), and how to stop. A second click on a running op's icon
  reopens the same dialog as an INFO dialog: status, stop button, and
  the result once finished (no start button).
- **🪄 Pixie-Dust** becomes tappable: the same dialog, with the attack
  explained and a "not yet implemented" line (the attack ships in the
  next round).
- **Sorting:** Net ops pins favorites above everything, always; the order
  menu gains **Latest** (last seen) and **Strongest** (best RSSI).
- **Spinning icon** while the op runs (⚡ already does; 🔑 harvest spins
  while its watcher runs).
- **Hash/key on rows:** tapping the revealed key copies it to the
  clipboard — the found PSK when the lucky shot cracked it, else a
  hashcat-22000 line (`WPA*02*…`) built from the captured handshake for
  external cracking.

## Non-goals (next round, maintainer-listed)

Pixie-Dust attack, karma attack, connect-to-AP-with-a-known-MAC.

## Constraints

- One active kick/harvest ever; dialog respects the replace semantics.
- The EAPOL hash is built from LuckyShot's proven extraction (hostapd
  vector); hc22000 EAPOL field carries the MIC zeroed.
- Found PSKs live in service state (session), not persisted rows.
