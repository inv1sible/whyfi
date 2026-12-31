# Karma attack (design)

Date: 2026-12-31 · Approved in conversation (approach A with B included —
"Build A directly with Option B"; goal: hashes for the lucky shot).

## Intent

Clients give us crackable WPA2-PSK handshake pairs **voluntarily**: the
phone answers their probe requests as a rogue AP carrying the probed (or a
chosen) SSID, completes 802.11 open auth + association, sends EAPOL M1,
and captures the client's M2 — whose MIC the client computed with the
real PSK (the SSID matches, so the PMK matches). We answer M2 with
garbage M3, the client drops off and retries, each retry another pair.
The pairs land in the mission PCAP; the existing 🔑 evidence export and
the lucky shot crack them unchanged. Karma replaces the harvest's kick
with lure: nobody is forced off their network — the client comes to us.

Why now: the maintainer's next-round list (2026-12-30) named karma
after Pixie-Dust; the win condition is hash harvesting for lucky
shooting, not client connectivity.

## Goals

- A targeted mode: 🧲 on a Net ops AP row answers probes for that AP's
  SSID with its RSN-PSK suite, on its announced channel.
- An any-probe mode (classic karma): an armed chip that answers every
  directed probe heard, SSID taken from the probe. Hidden-AP clients'
  directed probes reveal their SSIDs — for them this is the only way to
  get a pair without the AP disclosing the name.
- Full integration with the existing evidence path: M1(ours)+M2(theirs)
  appears as the AP row's 🔑 evidence and cracks via the lucky shot,
  live and in mission replay.
- Mission log + PDF timeline events (karma_start/karma_stop, and a
  karma event per client M2 — the catch).

## Non-goals

- No data plane: no DHCP/IP, no captive portal, clients stay only seconds.
  (The parked MAC-connect feature owns that.)
- No SAE/PMF-required targets: those clients run Dragonfly against us and
  the pair never verifies a WPA2 password — same class the lucky shot
  already refuses. 🧲 refuses with the WPA3/SAE hint text.
- No deauthing during karma (peaceful lure; combining ⚡ on the real AP
  remains allowed — one active radio op each, karma replaces/serialized
  like kick/wps).
- No beacon flood; probe responses carry the exchange (beacons optional,
  one spoofed beacon at arm time à la CSA train if bench shows clients
  need it to associate).

## How it works

Mirrors Pixie-Dust's split: Kotlin state machine + frame builders,
native lifetime/hold/TX via a **new karma JNI set** (`karmaArm`/
`karmaSend`/`karmaEvents`) modeled on the wps plumbing but with a
**wildcard peer** (clients are unknown ahead of time; `wpsArm`'s fixed
(ap, our) pair cannot express that) and an **RX drain that reports
directed probe requests, auth/assoc requests and client EAPOL** — none
of which the wps drain emits today (it only pushes EAPOL; the mgmt
drain karma needs is new, not an extension). The WPS path itself is NOT
touched — un-parking the Magenta Pixie timeout stays its own correction
pass.

**TX frames do NOT loop back into the capture (bench-proven
2026-12-31):** the 456-frame lykers kick left zero attributable frames in
the uploaded capture — the 57 deauths from the kicked AP carry reason 15
(the AP's own 4-way-timeout deauths, a knock-on effect), never our
reason 7; a half-duplex radio cannot RX while it TXes. Therefore
`karmaSend` must BOTH transmit AND record the sent frame into the PCAP
and the EAPOL classification — otherwise our M1 half of the pair exists
nowhere and 🧲 silently catches nothing. This native TX-into-capture
path is the one genuinely new native mechanism karma adds.

1. **Arm**: pick a per-run locally-administered MAC (like Pixie's
   `our=02:…`). Targeted: the AP row's SSID + parsed RSN fields
   (security/akms/pairwise/group) rebuilt into an RSN-PSK CCMP IE, hold
   its announced channel (kick's annCh rules). Any-mode: hold the
   strongest heard AP's channel; RSN = the observed suite of an AP with
   that probed SSID, else a default WPA2-PSK/CCMP IE.
2. **Lure**: on a directed probe whose SSID matches (targeted) or any
   (any-mode), send a probe response: the SSID, our BSSID, minimal IEs
   (supported rates, RSN).
3. **Catch**: open-auth response (seq 2, status 0) → assoc/reassoc
   response (AID, status 0) → EAPOL M1 (our ANonce, ack bit, key info
   pair) → the client's M2 is captured → garbage M3 (bad MIC) → client
   drops, retries, repeat.
4. **Evidence**: our sent frames (probe/auth/assoc responses, M1, M3)
   are recorded into the PCAP and EAPOL classifier by `karmaSend` (see
   above); the client's M2 arrives over the air as usual → the pair
   forms → the client row shows 🔑 against our fake BSSID → lucky shot
   as usual.
5. **Per-client sessions**: any-probe mode attracts several clients at
   once — the Kotlin state machine holds a per-client session table
   (per-client ANonce, 802.11 sequence counter, retry count), so the
   stop dialog's "caught N pairs, M clients" is real. One arm, many
   concurrent sessions.
6. **802.11 sequence numbers**: as the responder, seq-0-on-every-frame
   risks the client's duplicate detection dropping us after the first
   frame (Pixie's seq-0 was safe as the requester — "the AP does not
   care"). Each client session carries an incrementing seq ctl.
7. **SSID salt + hidden-SSID opsec**: the SSID lives in the karma
   session (probe answer or targeted AP row); every karma mission event
   carries it (like the luckyshot event). The lucky shot's salt chain:
   session karma SSID for the fake BSSID → device row → `ssidFor`
   beacons. A hidden-SSID catch therefore never depends on the row. The
   fake-BSSID row inherits the real SSID's hidden trail — the existing
   SSID-keyed PDF scrub and Live hiding cover it, pinned by a test.

## UI (per the Net ops conventions)

- **🧲 on AP rows** (all rows show it, greyed when not applicable — the
  AP must have an SSID + announced channel + non-SAE). Tap = start,
  the 🧲 spins, tap again = stop + result dialog (caught N pairs, M
  clients). No start dialog.
- **Any-probe mode**: an "any" toggle in the burger's attacks section
  (near the kick settings); when on, the arm answers any directed
  probe. One active karma — switching target replaces (kick's replace
  semantics, reason=replaced).
- One active radio op overall: karmaStart replaces/serializes against
  kick/harvest/wps exactly like wpsStart does (the service's kickLock
  arbitration).
- 🙈/hidden-AP opsec: the fake AP's SSID appears in the mission log;
  the PDF scrub (hidden everywhere) applies to karma events as to kick.

## Constraints and calls

- **One active radio op** — 🧲 replaces/serializes against ⚡/harvest/🪄
  exactly like the existing native mutual refusal; there is no
  simultaneous ⚡+🧲. The workflow is sequential: kick the real AP,
  then start 🧲 when the clients probe during reconnect (a client that
  is comfortable never probes).
- WPA2-PSK only; SAE/PMF-required APs refuse with the WPA3 hint.
- The RSN IE is **rebuilt from the parsed row fields**, not raw bytes
  (the row does not keep the original IE). For WPA2-PSK nets the
  client only needs a consistent RSN to proceed to the 4-way — its M2
  MIC depends on PSK+SSID, not on our IE bytes. (Bench-truth item:
  verify a real client completes auth with a rebuilt IE.)
- Channel hold throughout the exchange (client must find us again for
  each retry; the hop loop's kick-block pattern extended to karma).
- SetStationIdentity not ported on Kestrel — the driver's 1.5 s
  retransmit covers our responses (as it does for Pixie); a client that
  gives up before that is a bench observation.
- Timing: M1 must follow the assoc response promptly. (No prior exchange
  in this project has actually completed with a live AP — the Magenta
  Pixie bench timed out — so cadence tolerances are bench-truth items,
  not settled facts.)

## Approaches considered

- **A. Targeted karma (🧲 per row)** — quiet, engagement-shaped, the row
  knows SSID/RSN/channel. Needs the client to probe that SSID (workflow:
  ⚡ the real AP first, then 🧲 when the clients probe during reconnect).
  Chosen, extended by:
- **B. Classic any-probe karma** — catches everything probing, including
  hidden-AP clients; louder, RSN a guess for unseen SSIDs. Included per
  the maintainer ("Build A directly with Option B").
- Rejected: full soft-AP with data plane (userspace-supplicant-sized,
  that is the parked MAC-connect feature); MANA-style auto-allowlist
  (collapses into B once the inventory feeds it — later refinement).

## Bench-truth items (correction pass budgeted, as Pixie)

- Does a real client (Android first — the maintainer's devices) complete
  auth+assoc+M2 against the rebuilt RSN IE and per-run MAC?
- Retry cadence after garbage M3: how many pairs per client?
- Any-mode channel choice: does holding the strongest AP's channel catch
  enough probes, or does the arm need to follow probe density?

## Tests

- `KarmaFrames` host selftest (native-style, plain g++) + Kotlin
  unit tests: probe response/auth/assoc/M1/M3 bytes pinned against
  hand-built vectors (the KickFrames/WpsFrames pattern), including the
  per-client seq ctl.
- Native: `karmaSend` records the sent frame into the PCAP and the
  EAPOL classifier (a sent M1 + an over-the-air M2 must classify as a
  pair — the loopback finding makes this the load-bearing test).
- `Karma` state machine: per-client sessions interleaved (two clients'
  frames alternating), probe→auth→assoc→M1→M2→M3 transitions,
  garbage-M3 retry counting, refusal paths (SAE, no SSID, no channel).
- UI logic: 🧲 eligibility (has SSID, annCh, non-SAE), spinner state.
- Salt chain: a fake-BSSID pair cracks with the session karma SSID even
  when the row has none; the hidden-SSID scrub covers the fake row.
- The lucky shot's extraction already covers the downstream end to end.
