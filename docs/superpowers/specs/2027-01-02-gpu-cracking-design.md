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
