# GPU cracking server (design)

Date: 2027-01-02 · Maintainer ask: "a second run with more passwords on
more decent hardware than a mobile phone."

## Intent

The phone's lucky shot is a convenience crack: one pair, the built-in
~4.4k wordlist + user words + SSID mutations, ~80 s. A GPU box does
the serious runs: full dictionaries (rockyou, the German lists),
rule attacks, mask attacks — against every pair the phone captured,
without occupying the phone.

## Architecture

The backend is the broker; the GPU box is a worker that polls it.

1. **Export (exists)**: the lucky-shot dialog already produces the
   hashcat-22000 line per pair (`LuckyShot.hc22000`). New: the phone
   (or the PWA) posts caught pairs to the backend — the natural place
   is alongside the mission upload: parse complete M1/M2 pairs from the
   PCAP server-side (the same extraction logic already verified there)
   and store them as a `CrackJob`.
2. **Queue**: a `CrackJob` model on the backend — mission FK, the
   22000 line, status (queued/running/done/failed), wordlist and rule
   params, found PSK. The PWA lists jobs and their results.
3. **Worker**: a small agent on the GPU server (any box with hashcat
   + OpenCL/CUDA): authenticates like a sensor (token), long-polls
   `GET /crack-jobs/next/`, downloads the 22000 line, runs
   `hashcat -m 22000`, posts the result (`POST /crack-jobs/<id>/result/`,
   found PSK or exhausted). One worker per GPU; no push needed — the
   phone-sensor pattern (desired/reported reconciliation) in miniature.
4. **Found PSKs** flow back to the mission (the lucky_shots display
   already renders found PSKs — GPU-found ones join the same table).

## Security

Token-authenticated like sensors; the worker never receives more than
handshake hashes (which are only useful with the capture anyway); the
GPU box sits in the maintainer's own network. Wordlists live on the GPU
box (they are large; the queue references them by name, not bytes).

## Open points (decide at build time)

- Job trigger: automatic on upload (every complete pair) vs. explicit
  "send to GPU" button in the PWA — recommend explicit first.
- Worker implementation language (Python + requests, systemd unit) —
  nothing about it needs to be Android-side.
- Scheduling priority if one GPU serves several missions — FIFO is
  enough to start.

## Wordlist and attack strategy (researched 2027-01-03)

The GPU worker should run a LADDER of attacks, cheapest-probability
first — never one giant unsorted dump:

1. **Targeted first**: SSID-derived candidates (the phone's mutation
   logic already proves the concept), org/locale words, season+year
   shapes (`Spring2026!`), phone numbers — `cewl` + `crunch` patterns,
   filtered to WPA's 8-character minimum (`awk 'length($0) >= 8'`).
2. **Curated frequency-ordered lists** (weakpass, hashmob founds,
   hashes.org) beat raw giant dumps; most-likely words FIRST, never
   alphabetically sorted.
3. **Rules over masks**: `best66.rule` recovered 9.6% of a 1M
   password set vs 5.7% for the best digit mask — escalate
   `best64.rule` → `OneRuleToRuleThemAll` → `dive.rule` (heavy rules
   are ruinous on WPA's slow PBKDF2, so stop early).
4. **Masks where they pay**: `ptt`-style mask profiling of known-found
   passwords (our lucky_shots history!) to filter candidates to the
   top ~5k real-world masks; two-digit (`?d?d`) hybrid suffixes
   (three+ digits balloon cost ×10 per digit); hashcat's bundled
   `.hcmask` policy files (e.g. `8char-1l-1u-1d-1s-compliant`) cover
   complexity shapes at a fraction of `?a?a…` cost; a short year list
   (1950–2029) instead of `?d?d?d?d`.
5. **Deduplicate between lists** (`rli.bin`) — coverage vs duplicate
   PBKDF2 work is a real trade on this slow hash.

## hashcat version notes (v8.1.0, 2026-11-30; researched 2027-01-03)

Relevant to us: proper 802.11r FT handshake cracking (key version 2
HMAC-SHA1 vs AES-CMAC MICs), long-EAPOL-frame fixes, PMKID lines from
AKM 6 (PSK-SHA256) nets, `--eapol-message-pair` filters — the worker
should track v8.x. **Salt reordering** (candidates run against ALL
uncracked salts before advancing) means one job can carry every
mission's 22000 lines and still crack early — our queue can batch
liberally. **128-bit keyspaces** and the token-mask attack mode (-a 13)
arrive with 64-bit hosts. On the horizon for **v8.2.0**: native
WPA3-SAE modes (49800 Hunting-and-Pecking PWE; 51200
Hash-to-Element PT against weak MediaTek AP PRNGs, ~227 MH/s on an
RTX 5090 laptop) — when released, WPA3 catches become crackable
server-side; keep the SAE catches' PCAPs.

## Hashtopolis vs direct hashcat (maintainer question, 2027-01-03)

Verdict: **direct hashcat first; Hashtopolis is the scale-up path, not
the starting one.** The backend's CrackJob queue already IS the task
queue for a single GPU agent — Hashtopolis's wins (agent management,
chunking, retries, file distribution, pausing) duplicate what our
broker does for one agent, while costing a PHP/MySQL server, agent
provisioning, and known limits pushing multi-GB wordlists through it.
When (if) a second GPU or cloud node joins (Vast.ai/Salad-style), two
options: N agents long-poll our broker (the design supports it — one
worker per GPU, FIFO), or graduate to Hashtopolis wholesale and demote
our broker to submitting hashlists. Decide at that point, not before.

## Found-PSK visibility and notification (maintainer ask, 2027-01-03)

GPU-found PSKs join `MonitorMission.lucky_shots`, so they render
wherever those do today — the PWA's USB monitoring page, AND the
phone: the Missions list's found line (added 2027-01-03) and the
mission re-upload path already show plain-text results; replay and
mission-continue see them identically (the log's luckyshot events plus
the server row). **Retrieval notification**: the phone learns of new
server-side finds through its existing app/latest poll — the response
gains a `found_psks: N` badge; when N > 0 the app posts a system
notification ("🔑 password retrieved — see Missions") and the Missions
list marks the affected missions. No push infra needed; the poll
pattern is the project's established control-plane idiom.
