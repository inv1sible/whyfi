# Project memory — whyfi

A committed decision log, distinct from any AI tool's personal memory system.
This is for humans and agents working *in this repo*, across any tool.
Update it when a non-obvious decision is made or reversed — don't let this go
stale, and don't duplicate what's already obvious from code/tests.

## Architecture decisions

- **No PWA/browser WiFi/cellular/Bluetooth scanning exists on iOS or Android.**
  This is a hard platform limitation, not a choice. iOS also blocks it for
  native apps. Consequence: the Android app is the only scanner; the PWA is
  always a viewer, and on iOS it can only ever view data an Android device
  collected. Don't try to "fix" this by looking for a web API — there isn't
  one.

- **No nginx or Caddy container.** The maintainer runs Nginx Proxy Manager in
  front of all their projects already, so TLS termination and vhost routing
  are handled externally. Adding an internal reverse proxy would just be a
  second layer doing nothing NPM doesn't already do. The backend serves
  everything (API, WhiteNoise-served SPA static assets, Django-media-served
  APK downloads) on one plain HTTP port. If you're tempted to add nginx
  "for production," don't — ask first, this was a deliberate simplification.

- **WiFi security is parsed from the *key management* token, not the protocol
  prefix.** Android builds `ScanResult.capabilities` as
  `[<protocol>-<key mgmt>-<cipher>]` and calls the protocol `RSN` — never
  `WPA3` — for everything SAE/OWE/Suite-B based. So a WPA3 network reads
  `[RSN-SAE-CCMP][ESS][MFPR][MFPC]` and contains the string "WPA3" nowhere at
  all. The original parser matched protocol names, which meant *every* WPA3,
  WPA2/WPA3-transition and OWE network was stored as `UNKNOWN`: grey "Unknown"
  badge in the PWA, and `?security=WPA3` matching nothing, ever. Same class of
  bug had the OPEN check as an exact `== "[ESS]"`, so the very common
  `[ESS][WPS]` was UNKNOWN too. Now keyed on SAE / PSK+SAE / EAP_SUITE_B_192 /
  OWE / PSK, with `RSN` treated as a WPA2 spelling. `OWE` is its own
  `SecurityType` value — Enhanced Open is encrypted but takes no credential,
  so folding it into OPEN (flagged red as "unencrypted") or WPA2 (implies a
  password) would both be wrong. `SecurityParsingTests` pins the exact strings;
  don't "simplify" this back to substring-matching scheme names.

- **Ingest atomicity is a decorator, and it's load-bearing.** `@transaction.atomic`
  on `ScanSessionIngestSerializer.create` — there is no `ATOMIC_REQUESTS` and
  the read endpoints don't need one. This was missing originally while three
  places (the serializer comment, AGENTS.md, docs/api.md) claimed the endpoint
  was atomic. It matters *because* ingest is idempotent: a session committed
  with only some of its observations makes the device's retry a no-op — it
  matches on `client_scan_id`, gets a 201, deletes the payload from its outbox
  — so the missing observations are never written by anyone, silently and
  permanently. Tested by failing the satellite loop specifically (after WiFi,
  cell and BLE have already inserted) and asserting nothing survives.

- **`agent_online` is judged against the device's *actual* poll cadence.**
  A device that's armed but not scanning backs off to
  `min(heartbeat_interval * 4, 60s)` (`RemoteControlAgent.IDLE_BACKOFF` /
  `IDLE_MAX_MS`) — there's nothing to be responsive to and it's a phone on
  battery. The staleness window was originally `heartbeat_interval * 3 + 15`,
  computed from the configured interval rather than the real one: at the
  default 10s that's a 40s idle poll against a 45s window (5s of margin, so
  ordinary jitter reads as offline), and at `heartbeat_interval_seconds=15` the
  60s window and the capped 60s idle poll coincided *exactly*, so a healthy
  armed device flapped online/offline indefinitely. Now
  `expected_heartbeat_interval_seconds * 2 + 15`, where the expected interval
  mirrors the client's backoff — and keys on desired **and** reported scanning
  state agreeing, so enabling scanning doesn't tighten the window during the
  one poll before the device can possibly have picked it up. The constants in
  `sensors/models.py` and `RemoteControlAgent`'s companion object have to move
  together.

- **`/media/` (APK downloads) is login-gated, not a bare `static_serve`.**
  It was wired directly to `django.views.static.serve` with no auth, which
  contradicted the "only `/health/` and `/auth/*` are public" rule below — the
  APK was fetchable by anyone with the URL, and the names are predictable
  (`whyfi-<version_name>.apk`, version_name defaulting to a timestamp). Now
  `config/views.protected_media`, which takes either a logged-in session or a
  short-lived signed `?t=` token naming that one path
  (`distribution/download_tokens.py`).
  **The token is not optional convenience** — without it this change silently
  breaks the Download page's QR code, which exists precisely so you scan it
  with the phone you're about to sideload, and that browser has no whyfi
  session. That's also why the token can't be dropped in favour of "just log
  in on the phone too": the QR is the flow. `download_url` in `/app/latest/`
  therefore always carries a token; it's only ever minted into a response that
  required auth to fetch, it names a single path, and it expires (30 min,
  checked at request start so a slow mobile download isn't cut off).
  Returns JSON 403 rather than redirecting, because there is no Django login
  *view* here — a redirect would land on the SPA catch-all and return HTML to
  something that asked for a binary.

- **Coverage/heatmap responses are `{results, truncated, observation_limit}`
  envelopes.** They group raw observations in Python rather than paginating, so
  they're bounded (20 000 coverage / 5 000 heatmap). They used to be bare
  arrays with the cap applied as a silent slice, which made an incomplete
  answer indistinguishable from a complete one — on a map page, missing APs
  look exactly like a quiet neighborhood, and there's prior form for that
  confusion here (see "the heatmap showing nothing" below, where the data was
  fine and the *display* was the problem). `truncated` is computed by fetching
  one row past the cap rather than a second `COUNT(*)`. The PWA shows a
  `.warning-text` line above the map; keep new consumers doing the same
  instead of reading `results` and dropping the flag.

- **Anti-stalking tracker detection was designed, then explicitly cut.** An
  earlier plan draft included a `trackers` app with `SuspectedTracker`
  correlation/alerting ("this device has followed you across N locations").
  The maintainer rejected it outright — not deferred, rejected. BLE detection
  is just another passive `BLEObservation` log (device type is an
  informational badge, e.g. "possible AirTag"), with no derived alert state,
  no sighting-clustering job, no dismiss/"mark as mine" workflow. Do not
  reintroduce this without an explicit new ask.
  **Partly reversed 2026-11-11 for whyfi USB only:** the user explicitly
  asked for "clients following me", chose "with alerts" over an
  informational-only list, and an adjustable places threshold. See the
  "USB 👣 With me" entry. BLE stays as above (no follower logic), and nothing
  server-side was added.

- **BLE signature labels come from a vendored catalog, matched on the backend
  and (since 2026-11-08) identically on the phone.** (The "only on the backend"
  rule below was lifted for standalone use: see the next paragraph.) Fieldwatch's `fieldwatch-signatures-v2.json` (MIT, see `NOTICE`)
  is kept byte-for-byte unmodified in `backend/scans/signatures/` so an update
  is a file swap plus `manage.py relabel_ble_signatures`. The matcher is a
  port of Fieldwatch's `SignatureEngine.kt`; it stays in one place, like the
  position estimators, so stored history can be relabeled and phone and PWA
  never disagree. The phone only sends the complete advert
  (`manufacturer_records`, `service_data`). Old APKs send just the first
  record in `manufacturer_data`, which is still labeled. Labels are
  pattern matches, not identifications, and carry no alert state (see the
  anti-stalking entry below): the catalog's `attentionNote` is shown as plain
  text, deliberately not styled as a warning. Quirks ported on purpose: a
  device UUID spelled `0xFEED` gets no 16-bit alias (Fieldwatch's `hexOnly`
  keeps the `x`), and Apple Continuity / Find My filtering keys on the first
  payload byte only.
  Wi-Fi uses the same catalog (`wifi_signatures.py`). Its observations
  store no SSID, so both ingest and relabel label from `AccessPoint.ssid`
  (the AP's latest known name), keeping the two consistent. The app sends
  only vendor IE *OUIs* (`vendor_ie_ouis`), not IE bodies: a scan carries
  hundreds of APs. Ingest and relabel lock the device / AP row because the
  `signature_ids` union is a read-modify-write (a review found relabel
  could drop a concurrent sighting's ids).
  **Two matchers, one behaviour.** The phone carries a Kotlin port
  (`com.whyfi.app.signatures`, catalog in assets) so standalone phones get
  labels offline. Parity is enforced, not hoped for: the shared fixture
  `signature_parity_cases.json` (generated from the catalog by
  `manage.py generate_signature_parity`, synthetic only, ~6.5k cases) is
  checked by `scans/test_signature_parity.py` and Android's
  `SignatureParityTest`, which also pins the asset's SHA-256. A catalog or
  matcher change means: change both ports, regenerate, copy the fixture to
  `android/app/src/test/resources/`. A real-data check also exists: export
  adverts to `android/app/build/parity-real.json` (never commit it, it's
  scan data); on 2026-11-08, 23,148 real adverts matched 100 %.
  `signatures/match/` (`scans/signature_lookup.py`) is kept only for v97
  APKs, which ask the server; newer phones match locally. They win over the SIG /
  OUI vendor on the BLE screen and add a Catalog column for Wi-Fi and in
  reports. Why it mattered: the SIG lists alone missed real devices, e.g. a
  Nespresso Vertuo writes its company ID byte-swapped (0x2502, not 0x0225)
  and is only recognisable by its vendor UUID / "Venus_" name; Tesla keys by
  their name pattern; car hotspots by SSID.

- **The phone keeps its own scan history (recordings), server optional.**
  Since Room v2 (`MIGRATION_1_2`) every pass is stored in a recording
  (`RecordingEntity`: Start→Stop, a single scan, or a lone LAN sweep/range)
  and stays after upload (`PendingScanEntity.syncState`) instead of being
  deleted. Why: standalone use ("whyfi SA") for new / one-time users, and
  less server work; the user wants several recordings and missions on the
  phone. `RecordingStore` owns it; `UploadWorker` uploads only passes of
  recordings with `syncAllowed` (true when a server was set up at recording
  time; standalone ones wait for "ask on connect" after the setup QR, the
  user's choice 2026-11-08). Storage limit (`StoragePolicy`, default 500 MB,
  the old outbox setting key): uploaded recordings go first, oldest first;
  never-uploaded ones are never removed automatically, the Recordings screen
  warns instead (user's choice). Ingest is idempotent on `client_scan_id`, so
  re-uploads are safe. Ask on connect (`ui/ServerConnection.kt`): once per
  server (URL + token) it offers standalone recordings for upload (all /
  choose / keep); kept ones get a per-row Upload in Recordings. Without a
  server, remote control, crash-report sending and USB-mission upload are
  hidden. **GitHub release APKs are built with an empty
  `WHYFI_PUBLIC_URL`**: the server build bakes your server's address in as
  the Settings default, which must not go into a public download.
  **Test builds go to the local server's Download page only** (user,
  2026-11-08: "to not clutter GitHub"); publish a GitHub release only when
  asked. Same key, so server builds install over the GitHub one; the baked
  URL is only a default, without a token the app stays standalone.
- **Mission works without a server** (user: "I would like to have a map
  anyway"). It is the third phone tab; the map and the phone's position
  (`MissionController.watchHere`, permission asked on open, "Turn on" when
  location is off) show before any target. Without a server, or when it
  can't be reached, readings come from the phone's stored passes
  (`mission/LocalMissionPoints.kt`, same near-filter and weights as the
  backend views; DB prefilter `instr(payloadJson, needle)`, newest 400
  passes). The apex is then the local weighted centroid; the estimator
  comparison is server only. Layout: favorites on top, map in between,
  status below (a Column). The MapView is wrapped in a clipping FrameLayout
  with outline clips, because as a full-screen background with bars painted
  over it the favorites ended up hidden (user, 2026-11-08). No Mission chip
  on Scan any more (it's a tab). Since 2026-11-09 laid out like the USB
  Map: map, a controls bar (status, Track switch, layer toggles, ⓘ ⟳ ⌖), then
  the devices-to-track chips. Without Track only the phone's position updates
  (user's choice); a picked target loads once. BLE favorites show their
  advertised name (last pass, stored scans via `MissionController.loadBleNames`,
  then catalog label). Since v104 (2026-11-09) the map zooms to the radio's
  usual range around the estimate (`radioRangeM`: BLE 30 m, Wi‑Fi 80 m, cell
  1 km; user: "zoom in to scan width"). Toggles: ◎ Accuracy, Cones, Close
  (the round "orange circles" = readings too near the estimate for a cone),
  Readings (dots), 24 h, Latest. "Latest" = newest session, no gap over 30 min
  (`LocalMissionPoints.latestSession`), on server or phone data alike; the
  old phone-only "Latest recording" showed nothing while 24 h had server
  data. Filtered views use the local centroid, not the server's estimate.
- **Reports (v105, 2026-11-09):** Scan's report button builds the newest
  scan mission's report from its stored passes (`PhoneReports.recording`),
  with the live location path, LAN sweep and public IP added, and only the
  radios ticked under "What to scan". Before, it used the in-memory session
  tally, which is empty after a restart ("GPS only" report), and mission
  reports lacked the path map. Missions → Report on the newest mission gets
  the same extras.
- **USB camera recognition uses the Fieldwatch catalog** (v105):
  `SniffedDevices.catalog` (set when `LocalSignatures.catalog` loads)
  matches MAC prefix (not randomized MACs) and SSID/WPS names; CAMERA and
  SURVEILLANCE fleets make a device a camera, HOME/LOCK/THERMOSTAT/AUDIO
  hint IoT. A client that keeps uploading (video-like) and isn't a phone
  vendor or randomized now counts as a camera too (Tapo uses TP-Link
  addresses). The user has at least two cameras at home that were never
  listed: check on their next capture.
- **USB Mission tab looks like the phone's** (v105): map edge to edge,
  controls bar (status; Start/Stop, toggles, ⓘ ⟳ ⌖), then one condensed
  device bar ("All" + targets). Path is drawn as a line. The legend moved
  into ⓘ. Net ops has a single bottom bar with the categories (tap the
  selected one again for all devices); the Live tab keeps its kind chips.
  The inline USB test shows a ⌄ button while there's more to scroll.
- **Phone sub views stay inside the tab frame** (v106): radio results
  (`ScanDetailScreen`) and Missions render as page 0 of the pager, under
  the tab bar; back closes them. Phone hide list ("blacklist") lives in
  `FavoritesRepository.hidden(kind)` (view only, reports unchanged).
  **Hidden APs are shared phone ↔ USB** (v107, user's request): one store,
  `SettingsRepository.monitorHiddenApMacs` / `hiddenApKeys` flow, keys
  "ssid:<name>" or lowercase BSSID; phone Wi‑Fi uses
  `FavoritesRepository.wifiHiddenKey`. Mission reset/delete no longer clears
  it; continuing a mission merges its hidden APs in. Missions still log
  `ap_hidden` events. BLE/cell hidden lists stay phone-only.
- **USB Scan tab "⏱ Seen" filter** (v108, 2026-11-10): All / 1 / 2 / 5 /
  10 / 60 min (`usbmon/MonitorAgeFilter.kt`, `monitorSeenWithinMin`),
  measured from the newest device heard; favorites always shown. Phone
  results need none (they show the last pass only). v110: one shared chip
  `SeenFilterChip` (MapControls.kt), labelled "⏱ Seen: any time" / "⏱ Seen
  ≤ N min" (the user didn't recognise "⏱ All"), first in the USB Scan and
  Net ops bars and the USB Mission device bar (stale MACs join the map's
  exclusion set), and first in the phone Mission device bar (readings by
  age, `missionSeenWithinMin`). Phone Mission Track is a Start/Stop button
  like USB. USB replay already has a time slider.
- **USB 🔍 search** (v111, 2026-11-10): one field above the bottom chips on
  Live, Net ops and Map (`MonitorSearchBar`, not persisted). `MonitorSearch`
  ANDs words, substring over MAC (± separators), vendor, kind, names, SSID,
  probes, associated BSSID+SSID, WPS, security, chN, catalog reasons,
  status, favorite/hidden; a matching client keeps its AP. Applies on top of
  ⏱ Seen; the hidden-AP list is not filtered.
- **USB wall-clock first/last seen** (v112, 2026-11-10): native
  `firstMs/lastMs` are ms since that capture started (steady_clock − start),
  NOT wall time; `lastRssiBootMs` is elapsedRealtime. `MonitorSeenClock`
  takes capture start = max(lastRssiBootMs − lastMs), then snapshot
  at_ms/clock_ms → wall (fallback: newest device ≈ snapshot time); folds
  snapshots earliest-first/latest-last (continue restarts the clock). Net ops
  tables: "Last seen" (clock · ago, 3rd column) + "First seen"; replay spans
  follow the slider (`MonitorReplayMission.seenSpans`). PDF §4 adds First/
  Last seen and sorts by wall last seen. "Recorded" devices from earlier
  sessions keep that label live.
- **USB 👣 With me** (v113, 2026-11-11): `MonitorCoTravel` groups each
  device's readings by the *receiver's* position into places ≥100 m apart
  (v114; was 500 m in v113; fixes worse than 50 m skipped);
  qualifies at ≥N places (chip 2/3/5, default 3, `monitorCoTravelMinPlaces`)
  over ≥10 min (keeps drive-by fixed APs out). Live: the capture service
  places devices heard in the last 5 s at the current fix (one lookup per
  poll), exposes `MonitorUiState.coTravel`, and notifies once per device and
  mission (channel `whyfi_cotravel`, event `co_travel_alert` in the PDF
  timeline; continued missions re-seed places and alerted MACs from the log).
  ⊘ in the table = `monitorCoTravelIgnored` (no alert); hidden APs never
  alert; 🔔 chip = `monitorCoTravelAlerts`. Replay/stopped missions: computed
  from `evidence.samples`. Net ops category first; row tap → Mission map.
- **PDF times** (v116, 2026-11-11, user: "still missing time and date info
  in reports"): `ReportFormat.period/clock/duration/isoLocal`
  (report/ReportTable.kt). Every PDF cover shows "start – end (duration)";
  times carry the date only when the data spans days; "Pass started" is
  local time, not the raw UTC ISO stamp. `SurveyTally` keeps first/last
  seen per device (injectable clock; recordings replay each pass's own
  time), so the session tables get First/Last seen. Mission PDF: §2 Last
  seen, §3 First/Last seen, timeline dated.
- **USB missions feed server localization** (2026-11-11): on upload (and
  `manage.py import_monitor_missions [--force|--mission ID]` for older
  uploads) `scans/monitor_import.py` rebuilds AP readings from the log like
  MonitorSampleReconciler + MonitorLocationPolicy (fix within 180 s, best
  effective accuracy; readings worse than 100 m skipped), one ScanSession
  per receiver fix, strongest reading per AP, as plain WiFiObservations.
  Source = Sensor type `usb_adapter` named "<phone>_USB" (user's choice),
  `parent` = phone, created deactivated (its token never authenticates).
  client_scan_id `usb:<mission>:<provider>:<boot ms>`; re-import replaces.
  Phone tokens still see only their own sessions (the app's Dashboard
  backfill must not pick a USB session). RemoteScanPage hides usb_adapter
  sensors. Logs without `clock_ms`/receiver fixes (pre-2026-11) yield
  nothing. Backfill 2026-11-11: 3 of 9 missions had data → 7,559
  observations, 1,138 APs (995 not seen by the phone). USB RSSI is the
  Realtek PHY reading, a different scale from ScanResult.
- **USB missions upload automatically** (v117, 2026-11-11; user expected
  "upload everything"; supersedes AGENTS.md's explicit-upload-only rule).
  After every Stop `MonitorUploadWorker` sends the log (any network) and
  log+PCAP (unmetered), unique work per mission, retry with backoff; setting
  `monitorAutoUpload` (default on, USB Settings → Mission upload). Server:
  log required, PDF/PCAP optional; re-upload by the same sensor replaces the
  files it carries and force re-imports (was a silent 200 no-op, so
  continued missions never updated). `.uploaded` = "<ms> <log bytes>";
  `isUploaded` false once the log grew; old time-only markers count as
  uploaded; uploaded missions can be continued now. Missions: "Upload so
  far" on the open mission, "Upload all (N)", "Close mission" (= Reset,
  then upload). Live cards: "first · last (ago)" from `seenSpans` = mission
  log snapshot spans (read when a capture starts/stops) merged with live
  spans; Last-seen sort and Net ops use it, so "Recorded" devices get times.
- **Map controls float on the map** (v109, 2026-11-10, user: recentering
  was hard to find while driving): `MapOverlayControls` (MapControls.kt) at
  the map's lower right on both maps, bottom up ⌖ follow, ⟳, ⓘ, ◧ layers
  (panel with the layer chips). Bars below keep status + Track (phone) or
  Start/Stop (USB). `MapButtons` is gone.
- **Capture health logging** (v109): USB capture writes a `health` event
  (heap, native heap, thermal status, battery) to the mission log and the
  diagnostic trace once a minute; ExitReasonRecorder also records
  LOW_MEMORY and EXCESSIVE_RESOURCE_USAGE exits. Investigating: capture
  stopped after 5–6 min while driving and the phone UI froze (earlier, a
  2026-11-07 OOM crash at the 256 MB heap limit is on the server). 📍 on a phone results
  row or a USB Scan card opens that device on its Mission map; a located
  non-favorite gets its own chip on phone Mission (☆ stars it).
- **Both maps share controls** (`mission/MapControls.kt`): `MapLayerChip`,
  `MapButtons` (ⓘ ⟳ ⌖), `LocationFixList`/`MapDetailsPanel` (permission,
  providers, each provider's fix) and the "gps ±8 m" status prefix
  (`fixSummary`). USB map layers: `MonitorMapLayers` (accuracy, cones,
  readings, path), toggled in its controls bar (the old in-map "±" chip is
  gone).
- **Naming (2026-11-09): "recordings" are called missions everywhere in the
  UI** (🎯 Missions; code identifiers stay Recording*). Scan headers: "whyfi
  phone" and "whyfi USB" (the user chose "whyfi USB", not "whyfi pro"), each
  with 🎯 Missions and a report button. "What to scan" is remembered and the
  scan report covers only those radios (`ScanUiState.scanOptions`). Scan's
  radio chips fall back to the last pass's counts (they showed 0/– after a
  restart while the tap showed results).
- **Radio chips on Scan open the results whenever a pass exists**, also
  while scanning (before, a running continuous scan made them untappable,
  which read as broken).
- **Tabs (2026-11-09): phone Scan · Mission · LAN · Settings; USB Scan ·
  Mission · Net ops · Settings.** Both first tabs are "Scan" 🔍, the map is
  "Mission" 🎯 at place 2 in both. Saved USB missions are the USB Scan tab's
  🎯 Missions (sub view, MonitorTab.MISSIONS, like the phone's Missions list
  which also opens inside the Scan tab). Net ops (preview) shows the device
  category tables (APs, Unassociated, IoT, …) as the old Devices tab did,
  until the user says what Net ops should do. Each workspace remembers its
  last tab in settings (`phoneTab`, `monitorTab`), across switching and
  restarts. The USB
  monitor test runs inline in its Settings card (bounded height, scrolls;
  stops the probe when the card leaves composition). Earlier: USB "Setup"
  was renamed Settings (both workspaces say Settings, ⚙️). Adapter settings use the phone's collapsible
  `SettingsSection` (ui/SettingsScreen.kt). Swiping switches USB tabs too
  (`pointerInput` drag on the workspace, not on Map). The workspace switch
  shows the phone's teal track in the phone position instead of grey.

- **LAN MACs: the ARP table is closed (Android 10+), NetBIOS is the way.**
  `/proc/net/arp` is unreadable for apps since Android 10 and `ip neigh`
  since targetSdk 30, so the sweep's MACs come from the NetBIOS node-status
  reply's unit ID (`LanNameResolver.parseNetbiosMac`; Samba's all-zero IDs
  dropped), vendor via `assets/oui.tsv`. The router row also shows the
  connected BSSID as its "Wi-Fi radio" (`LanScanner.gatewayRadio`): UI and
  report only, never uploaded as a LAN MAC, since it isn't one.

- **Scan positions come from a live subscription, never getLastKnownLocation()
  alone.** Until 2026-11 each scan took the newest last-known GPS/network fix
  with no age, accuracy or jump checks, which is why positions jumped: 944 of
  1,459 positions were network fixes, and 45 sat over 1 km from the fused fix
  taken at the same moment. `scan/LiveLocationTracker.kt` now keeps GPS (1 s),
  network and platform fused running while scanning (battery cost accepted,
  same as Fieldwatch), and `scan/FixSelector.kt` applies Fieldwatch's gates:
  75 m, 30 s, no hop over 40 m faster than 42 m/s (raised by the fix's own
  measured speed, for the Autobahn and trains).
  **Only GPS may override the jump gate.** Network *and* fused positions come
  from Wi-Fi/cell databases that relocated access points fool: in August the
  live DB had Las Vegas scans with hours of identical network/fused fixes in
  Iowa, Germany, New York, California and Tokyo, claiming 7–42 m accuracy,
  while every one of the 45 GPS fixes that week was in Vegas.
  The stored history is cleaned non-destructively by
  `manage.py clean_session_locations` (`scans/location_quality.py`;
  originals in `raw_*`, `--revert` undoes it). Two rehearsals on a copy of
  the live DB showed simpler rules doing harm: "prefer fused" swapped
  correct positions for wrong ones, and majority voting kept the fake Iowa
  run. Hence the track-consistency pass with GPS weighted 10x, and airliner
  speed allowed only for stretches the phone recorded nothing (otherwise
  dropping scans "explains" a teleport as a flight). Run the cleanup with
  `--dry-run` first, and check against a DB copy before changing its rules.

 Apple's
  AirTag U1 ranging protocol is proprietary and not accessible to
  third-party Android apps. `UwbLocateManager` only attempts real UWB ranging
  when both the phone has UWB hardware *and* the target supports an
  Android-compatible ranging profile (e.g. Google Find My Device network
  partner trackers). Otherwise it degrades to BLE-RSSI proximity. Don't
  imply in UI copy that this works for any tracker — it doesn't.

- **APK signing keystore must persist across builds.** Android refuses
  in-place updates if the signing key changes between versions. The
  `android-builder` service is pointed at a keystore kept outside git
  (referenced via `.env`/docker secret, generated once). If you regenerate
  the keystore, every existing install will need to be uninstalled and
  reinstalled — treat that as a breaking, deliberate action, not routine
  maintenance.

- **Single ingest endpoint (`POST /api/v1/scan-sessions/`) for all radio
  types**, not one endpoint per radio. One physical scan pass on the phone
  naturally produces WiFi + cellular + BLE + GNSS readings from the same
  instant/location; splitting them into N calls breaks atomicity and
  multiplies retry/idempotency states. `client_scan_id` is the idempotency
  key for the whole session.

- **Android build pipeline is Docker-only by design** (Gradle + Android SDK
  cmdline-tools, no Android Studio, no emulator in the toolchain). Physical
  device is still required to exercise real radios; nothing in this repo
  emulates WiFi/cellular/BLE/GNSS/NFC hardware.

- **The "Build Android App" button does not give the backend Docker socket
  access.** The obvious way to let a web app trigger a Docker build is
  mounting `/var/run/docker.sock` into the container and shelling out to
  `docker`/`docker compose` — that's host-root-equivalent access from a
  container that's reachable via NPM, which directly contradicts "safe and
  secure." Instead: `android-builder` runs always-on (`restart:
  unless-stopped`, no `profiles:` gate) as a dumb poll loop
  (`android/docker-build.sh`) watching the shared `build_output` volume for
  a `request.txt` file containing a release UUID; it writes
  `<uuid>.state`/`.log`/`.apk` files back. `distribution/services.py`
  (`trigger_build`/`sync_build_status`) is the only thing that reads/writes
  those files on the Django side — the builder container never touches the
  database or the Docker API, and the backend never touches Docker at all.
  `AppRelease` doubles as both "a published release" and "a build attempt
  in flight" (`build_status` QUEUED/BUILDING/SUCCESS/FAILED) rather than a
  separate tracking model — `/app/latest/` filters to `SUCCESS` with a
  non-empty `apk_file` so an in-progress attempt never gets served as the
  current release. Don't reach for Docker socket access as a "simpler"
  alternative if this gets extended — it isn't simpler, it's a different
  risk category entirely.

- **CSRF bit everyone forgets, including this project once**: the trigger
  endpoint is a session-authenticated POST — Django's CSRF protection
  correctly rejected it (403) the first time it was exercised against a
  real login session, because `login`/`logout` deliberately skip
  `SessionAuthentication` (see below) and nothing else had ever set the
  `csrftoken` cookie. Fixed by decorating `/auth/session/` with
  `@ensure_csrf_cookie` (called on every app load, before anything else) and
  having `api/client.ts`'s `post()` read that cookie into an `X-CSRFToken`
  header. All of this was invisible to the test suite until a dedicated
  test used Django's real `Client(enforce_csrf_checks=True)` instead of
  DRF's `force_authenticate` (which bypasses CSRF middleware entirely) — see
  `distribution/tests.py`'s `CsrfProtectionTests`. If you add another
  session-authenticated write endpoint, use the existing `post()` helper
  rather than a bespoke fetch call, and consider adding a matching
  real-`Client` CSRF test, not just a `force_authenticate` one.

- **All API reads require login; only `/health/` and `/auth/*` are public.**
  Originally v1 shipped with open (`AllowAny`) read endpoints on the
  assumption of a LAN-trusted deployment. The maintainer is fronting this
  with Nginx Proxy Manager (i.e., potentially internet-reachable) and asked
  for it locked down. Reused Django's existing superuser/session auth rather
  than building a separate account system — logging into the PWA *is*
  logging into `/admin/`, same credentials, same session cookie. Sensor
  tokens (Android ingest) are untouched, layered independently via
  `ScanSessionViewSet.get_authenticators()` being action-aware (token for
  `create`, session for everything else) — don't collapse these back into
  one auth path. `/app/latest/` accepts *either* (session for the PWA's
  Download page, sensor token for the installed app's own update check).
  Login/logout deliberately skip DRF's `SessionAuthentication` (no session
  exists yet at login; a CSRF-forced logout is harmless/idempotent).
  **Correction, since superseded**: this originally said no CSRF-token
  plumbing was needed anywhere since all session-protected endpoints were
  GET — that stopped being true the moment `/android-build/trigger/` (a
  session-authenticated POST) was added, and it broke exactly as you'd
  expect (403 CSRF Failed) the first time it was actually exercised.
  Fixed by decorating `/auth/session/` with `@ensure_csrf_cookie` (the
  frontend calls it on every app load, before anything else, so the
  `csrftoken` cookie is guaranteed to exist by the time any POST happens)
  and having `api/client.ts`'s `post()` helper read that cookie and send it
  as `X-CSRFToken`. Any *new* session-authenticated write endpoint gets this
  for free through the same `post()` helper — don't reintroduce a
  CSRF-exempt shortcut for one instead of using it.
  Cross-origin use of the Settings page's "point at a different backend"
  override does **not** carry the session cookie (no CORS configured) — that
  path is now effectively view-only-if-served-from-that-origin-directly
  until someone asks for CORS+credentials to be wired up.

- **`api/client.ts` throws `ApiError(status, body, path)` on non-2xx, not a
  bare `Error` with a generic message.** The Sensors tab's first version
  caught any failure and always displayed "Could not create sensor." —
  which meant a real reported bug (sensor creation failing in the browser)
  couldn't be diagnosed at all from the user's description, even though the
  identical request via curl worked fine. Every catch block showing an
  error to the user should include `err.message` (see `describeError()` in
  `SensorsTab.tsx`/`DownloadPage.tsx`) — don't add a new "Could not X."
  catch-all without it; you'll regret it exactly the same way.

- **Gunicorn had no access logging at all originally** — `entrypoint.sh`'s
  `exec gunicorn ...` had no `--access-logfile`/`--error-logfile`, so when a
  scan silently failed to reach the backend, `docker compose logs backend`
  showed *nothing*, not even a rejected request. Fixed with
  `--access-logfile - --error-logfile -`. If you're debugging "the phone
  says it scanned but nothing shows up," check these logs first — before
  this fix, that check was impossible.

- **The Android app's backend URL is pre-fillable at build time
  (`WHYFI_PUBLIC_URL` → `BuildConfig.DEFAULT_BACKEND_URL`), the token
  deliberately isn't.** Same reasoning as the signing keystore: unlike the
  keystore, a token baked into the APK would be identical for every phone
  that downloads the same build from the Download page, defeating the
  entire point of per-device sensor tokens. Don't add a "pre-fill token"
  version of this without rethinking the whole one-token-per-device model
  first.

- **APK downloads are fetched with `downloadWithProgress()` (streaming
  `fetch()` + manual byte-count comparison against the server-reported
  `apk_size`), not a bare `<a href={download_url}>`.** A real APK install
  failure was reported after a build that both `apksigner verify` and a
  byte-identical signing-certificate comparison against a previously
  working build confirmed was fine server-side — meaning the corruption (if
  that's what it was) most likely happened in transit (flaky mobile
  network, or the reverse proxy mishandling a large binary response), and a
  plain anchor download gives the page no way to detect that; Android's
  installer just fails with an unhelpful generic "app not installed" and no
  clue why. Don't go back to a bare `<a href>` for this download — the
  size-mismatch check is the only thing that would actually surface that
  failure mode to the user instead of silently repeating it.

- **`SettingsRepository` uses plain `SharedPreferences`, not
  `androidx.security.crypto.EncryptedSharedPreferences`.** It originally
  did. A build that changed nothing about `SettingsRepository` (only
  `CellularManager`, `ScanCoordinator`, `ScanScreen`, and a `BuildConfig`
  field) started crashing immediately on launch — before any UI even
  rendered — specifically on GrapheneOS. `EncryptedSharedPreferences`
  initializes eagerly and unconditionally in `MainActivity.onCreate()`, and
  it touches Android Keystore directly; that library has been stuck at
  `1.1.0-alpha06` for years with a genuine history of Keystore-related
  crashes on hardened/nonstandard Keystore implementations. This was a
  reasoned best-guess fix made *without* an actual device crash log/stack
  trace in hand — if crashes persist after this change, the next step is
  getting a real `adb logcat` capture rather than guessing again. Don't
  reintroduce `EncryptedSharedPreferences` for this without a concrete
  reason; a sensor token in app-private `SharedPreferences` (standard
  Android sandboxing, same threat model as the vast majority of Android
  apps storing API tokens) is a reasonable tradeoff against crashing the
  whole app.

- **NFC was removed entirely, on purpose, not deferred.** It existed (a
  working `NfcReaderManager` + foreground dispatch + `NFCObservation`
  model/endpoints), but there was never a dedicated screen for it — it only
  fired if you tapped a tag while the app happened to be open, surfaced via
  a small status line. When asked "do we even scan NFC? if not cut it off,"
  the maintainer chose removal over building it a proper UI. Don't re-add
  `NfcReaderManager`/`NFCObservation`/the NFC manifest permission without an
  explicit new ask — this wasn't a bug fix, it was a deliberate feature cut.

- **The heatmap "showing nothing" turned out to be real data at a zoom
  level where it was invisible, not missing data.** Verified via direct API
  checks: the points were there, spanning ~250km because the user had
  traveled with the phone between scans. `fitBounds` correctly zoomed out
  to fit that whole span, which made the fixed-pixel-radius heat blobs
  imperceptibly small — indistinguishable from an empty map. Fixed with a
  time-range filter (Last hour/24h/7 days/All time, defaulting to 24h) so
  the default view is local and visible; "All time" is still available but
  explicitly warns about this exact effect. `channel-congestion` had a
  related issue (only ever looked at the single most-recent scan session,
  under-representing "what's actually around here") — now defaults to a
  rolling 24h window via the same `since` param the heatmap already
  supported. Lesson: when a user reports "I see nothing," verify the data
  exists server-side *before* assuming it's a bug in the query — here it
  was a zoom/visibility bug, not a missing-data bug, and those need
  different fixes.

- **LAN scanner uses a TCP-connect sweep, not ICMP ping.** Android apps
  can't open raw ICMP sockets without root, so `LanScanner` probes a
  handful of common ports per candidate host — a connection succeeding (or
  even just responding fast enough to imply a live host) serves as both the
  "is anyone home" check and the port scan in one pass, rather than two
  separate operations. MAC-address/vendor lookup via `/proc/net/arp` is
  attempted but usually returns nothing on modern non-rooted Android
  (restricted since API 23+) — degrades to a blank MAC rather than failing
  the scan. The sweep refuses subnets wider than /24 (>512 hosts) rather
  than trying to enumerate something like a /16. This is the one place in
  the app that makes active outbound connections rather than passively
  listening — see the updated `DISCLAIMER.md`.

- **Android's `Location` object's `.accuracy`/`.provider` were being
  captured and then thrown away** — `ScanCoordinator` read a `Location` for
  lat/lon but never looked at the other two fields. Added
  `location_accuracy_meters`/`location_provider` end to end (model →
  ingest serializer → Android DTO) since "where am I, how much can I trust
  this fix, and by what method" is a materially different (and more
  useful) question than a bare coordinate pair.

- **BLE scan "ending instantly" was `BluetoothAdapter.getDefaultAdapter()`
  silently returning null (or `bluetoothLeScanner` null when Bluetooth was
  off), not a timing bug.** `BleDeviceScanner.scan()` returned `emptyList()`
  immediately in either case — the `delay(durationMs)` was never reached, so
  a 6-second scan appeared to finish in ~0ms. Fixed by switching to
  `BluetoothManager`-based adapter lookup (the static getter is deprecated
  since API 33 and known-unreliable on hardened ROMs like GrapheneOS) and
  adding `unavailableReason()` so the UI states *why* a radio returned
  nothing instead of silently finishing. The same pattern was then applied
  to WiFi (`wifiManager.isWifiEnabled`) and cellular
  (`ServiceState.STATE_POWER_OFF`, covers airplane mode) — all three check
  the *actual radio state*, not the airplane-mode flag directly, so e.g.
  WiFi re-enabled individually while airplane mode stays on doesn't trigger
  a false warning. If you add a new radio type, give it the same
  `unavailableReason()` shape rather than letting it fail silently.

- **Scans used to get cancelled just by switching tabs.** `ScanScreen`/
  `LanScreen` ran scans via `rememberCoroutineScope()`, and
  `MainActivity`'s `when(selectedTab)` fully removes the losing tab's
  composable from composition — which cancels that scope immediately,
  including whatever `runScan()`/`runLanScan()` coroutine was mid-flight.
  Backgrounding the whole app made it worse (BLE scanning is also
  OS-throttled for backgrounded apps). Fixed by moving scan execution into
  `ScanForegroundService`: independently *started* (survives its UI client
  unbinding) with a `StateFlow<ScanUiState>` the screens bind to and
  observe. The persistent notification while scanning is intentional, not
  just an Android requirement for foreground services — it's the honest way
  to signal "this is still scanning even though you switched away." Don't
  move scan logic back onto a Composable-scoped coroutine.

- **Android app had no dark/light theme logic at all** — `MainActivity` used
  a bare `MaterialTheme { }` with no `colorScheme` argument, which resolves
  to `lightColorScheme()` regardless of the OS setting. Added `WhyfiTheme`
  (System/Light/Dark, same teal accent as the PWA) with the preference
  persisted in `SettingsRepository`. The PWA's theme (`frontend/src/
  theme.ts`, `data-theme` attribute + CSS variables) and the Android app's
  are independent implementations (different rendering stacks) — if you
  touch one, check whether the other's default is still visually
  consistent.

- **`AccessPoint.last_seen_at` (auto_now) only updates when `.save()` is
  actually called** — the ingest path only called `.save()` when the SSID
  changed, so an AP seen again with an unchanged SSID (the common case)
  silently kept its old `last_seen_at`, making genuinely-just-scanned
  networks look stale/absent from anything sorted or filtered by recency.
  Fixed by always saving the `AccessPoint` on every ingested observation for
  it, not just on SSID changes. If you add another `get_or_create`-then-
  conditionally-save pattern anywhere, check whether an `auto_now` field is
  depending on that save actually firing every time.

- **`python manage.py makemigrations` run via `docker compose exec` writes
  the migration file into the *container's* filesystem, not the host's** —
  `backend/` isn't bind-mounted (see `docker-compose.yml`), so a migration
  generated this way only persists as long as that specific container
  exists. It happened once already: `0003_bleobservation_device_name_and_
  more.py` was generated, applied to the dev database, and the backend
  image kept building "successfully" for several rebuilds afterward — but
  the file itself only lived in a container that eventually got recreated,
  silently deleting it. The failure only surfaced later as a fresh test
  database erroring with `column ... does not exist` (the dev DB still had
  the columns from the original `migrate` run against the same Postgres
  volume; a brand new test DB did not, because the migration file was
  gone). **Always `docker cp` a freshly generated migration file out of the
  container and into the host's `backend/scans/migrations/` right after
  `makemigrations`, before doing anything else** — don't trust that a
  passing `docker compose exec ... test` run right after generating a
  migration means the file made it to disk.

## PWA update gotcha: an open tab never reloads itself

`vite.config.ts` uses `registerType: "autoUpdate"`, and the generated
service worker does call `skipWaiting()`/`clientsClaim()` — but that only
makes the *new* SW take over future network requests. It does **not**
reload a tab that's already open, so an installed PWA left running keeps
executing the *old* in-memory JS bundle indefinitely after every deploy,
no matter how many times the server-side code changes. This produced
several rounds of "I made this fix, the user says nothing changed" even
though the exact same fix was independently verified correct via a direct
authenticated HTTP request against the running container.

Fixed in `src/main.tsx` by calling `registerSW({ immediate: true,
onNeedRefresh: () => window.location.reload() })` from
`virtual:pwa-register` — forces an actual reload the moment a new version
is detected, rather than silently updating the SW and leaving the open
page on stale code. Needs `/// <reference types="vite-plugin-pwa/client"
/>` in `vite-env.d.ts` for the `virtual:pwa-register` import to typecheck.

Since the *old* SW (from before this fix existed) won't have this
reload-on-update logic yet, the very first update after shipping this
still needs one manual close-and-reopen (or hard refresh) of the
installed app — every update after that should auto-reload on its own.

## "Current scan only" display mode (global, percent-based slider)

`FilterContext` has `mapDisplayMode: "accumulate" | "current-scan"` plus a
`scanIndexPercent` (0-100) and a `scanTimelineLabel` set by whichever map
page is mounted. This restores the old per-page TimeSlider/Path-mode
concept (removed earlier this project, see the "Detail pages: remove Path
mode" work) but as one shared global control instead of N independent
per-page ones — the same pattern as `compactTables`/`showScanPoints`.

Key design point: the slider position is a **percent**, not a raw index,
because every page has a different number of distinct scans within the
current time/scan filter. Each page independently resolves that shared
percent against its own local chronological list
(`src/currentScan.ts::resolveCurrentScan`), so `scanIndexPercent=100`
always means "latest scan" regardless of which page is open.

For the combined Heatmap page (multiple devices, not one), a plain
per-device percent index would desync — device A's "scan 3 of 8" and
device B's "scan 3 of 12" aren't the same physical scan pass.
`resolveCurrentScanMultiDevice` instead builds ONE shared timeline of
distinct `scan_session_id`s across every active device (a single scan
pass can observe several APs/towers/BLE devices at once), then shows only
that one scan's reading per device. This needed `observed_at` added to
the coverage endpoints' per-point payload (alongside the `scan_session_id`
already added for the location-pin feature) purely to sort/build that
timeline.

`RadioMap`'s `MapPoint.normalizedWeight` is an escape hatch for this mode:
normally heat-cell color/size is normalized against the min/max weight of
whatever's in the current render batch, but "current scan only" passes
just one point per device — nothing else in that batch to normalize
against. Callers pre-compute `normalizedWeight` against that device's full
signal range instead, so a single visible cell's size/color still means
the same thing as you scrub between scans, and RadioMap uses it in place
of the local min/max calculation when present.

## Coverage shape: convex hull, NOT a fitted ellipse

`classifyCoverage` (frontend/src/geo.ts) draws each device's coverage area
as the **convex hull of the actual measurement points**. This has now been
round-tripped twice — original convex hull → weighted-covariance ellipse →
back to convex hull — so don't "improve" it back into an ellipse without
re-reading this.

Why the ellipse lost: a 95%-confidence covariance ellipse *extrapolates*
outward from the spread of sightings, so it routinely claimed coverage
tens of meters past anywhere a reading was actually taken, and looked like
"ovals all over" the map. Capping the semi-axes (`maxRadiusMeters`) treated
the symptom, not the cause. The hull can never claim area you didn't
physically stand in, which is the honest thing for a passive survey tool
that only knows where the *phone* was.

Consequences that are deliberate, not bugs:
- Collinear or near-duplicate readings produce no polygon (hull returns
  `[]`) and fall back to `{kind:"points"}` — a zero-area sliver would be
  worse than showing the raw points.
- The hull's edge passes exactly *through* the outermost readings, so the
  gradient's weak/orange edge lands on real measurements.
- The weighted centroid still marks the estimated device location (gradient
  center + radio icon) inside the hull, keeping "where the device is" and
  "where I measured it from" visually distinct.

## Solo mode = cone from the known AP, or an RSSI range estimate if not known yet

The two map display modes (see MapDisplayMode in FilterContext.tsx) answer
different questions, and the shapes are built from different math:

- **Accumulate** — convex hull of every reading up to the slider position
  (see the coverage-shape note above). Answers "where did I detect this?"
- **Solo** — one scan only. Answers "given this one reading, where's the
  device?" `soloShapes` (coverageConfig.ts) has two paths, tried in order:
  1. **Cone** (`conePolygon` in geo.ts) — used whenever the device's
     position is already known from its *entire* sighting history (the
     weighted centroid, computed by the caller from the *full* geotagged
     list, not the slider-filtered one — so the AP's known position stays
     stable as you scrub Solo's slider). The cone runs from that real,
     known apex to wherever the phone stood for this one reading — a
     measured `haversineDistanceMeters`, not a guess. Green at the apex,
     fading to that one reading's own `signalStrengthColor` at the far
     end. A radio-type icon marks the apex, same as Accumulate's centroid.
  2. **Range blob** (`circlePolygon` + `estimateRangeMeters`, log-distance
     path loss) — the fallback when there's no known position yet (a
     brand-new device with only this one sighting ever) or apex and
     reading are too close for `conePolygon` to have a meaningful bearing
     (returns null under ~5m). Flat-colored by that reading's own
     `signalStrengthColor`, no center icon — a single reading with no
     anchor gives a distance, never a direction, so marking an exact spot
     would be a lie.
  Forced-mobile BLE devices (worn headphones/wearables) always skip
  straight to the blob: their sightings scatter with wherever the person
  walked, so a weighted centroid of that scatter isn't a meaningful "AP
  position" to point a cone at.

**Bug that shipped once in the blob path, don't reintroduce it**: blobs
originally set `gradientCenter` to the phone's own reading position,
reusing Accumulate's green→orange gradient. That gradient means "green =
strong signal here = the device is near this exact spot" — true for
Accumulate's centroid, false for a lone reading's own position. A weak
reading taken far from the device rendered *green at the phone's own
position*, exactly backwards (caught by an actual bug report: user
standing in a garden, weak signal, saw green under their feet). The blob
path must stay a flat `color`, never `gradientCenter`.

**Cone gradient positioning is NOT the default 50%/50%.** Unlike
Accumulate's hull (symmetric around its own centroid by construction) or
the old blob (a circle drawn *around* its center point, so trivially
centered), a cone's apex sits at one *corner* of the shape, not the middle.
`ensureGradientDef` in RadioMap.tsx takes explicit `cx`/`cy` fractions for
this reason, computed by `fractionalPosition` from the apex's actual
position within the polygon's own bounding box — and the y-axis is
inverted (north = smaller fraction) because Leaflet's SVG renderer draws in
screen space, where higher latitude is further *up* the screen. Verified
with a standalone script before shipping: an eastward cone's apex lands at
x=0 (west edge), a north-pointing cone's apex lands at y=1 (south/bottom
edge) — get this backwards and green renders at the wrong end of every
cone. `r` is fixed at 150% (not the default 50%) since an off-center
anchor's farthest corner can be up to ~141% away in a unit bounding box.

Cellular's path-loss reference (used only by the blob fallback) is **+10
dBm at 1 m** while WiFi is -40 and BLE is -59. That looks wrong at a glance
but isn't: a macro cell transmits orders of magnitude harder, and
calibrating it like a short-range radio put -100 dBm at ~50 m when it
really means well over a kilometer. Cellular also gets its own 1500 m
ceiling since `RADIUS_CAP_METERS` is Infinity for it.

Both shapes are drawn soft — corner-smoothed (`smoothPolygon`, Chaikin,
1 pass so a cone's apex stays a recognizable point rather than fully
rounding away) plus a CSS blur (`.coverage-soft`) — because both are
estimates (the blob from an uncalibrated path-loss model; the cone's
*length* is real but its ~22° half-angle is stylized, not a measured
antenna pattern). A crisp edge would claim precision neither model has.

## The android-builder built stale source for days (green builds, missing code)

`android/Dockerfile` does `COPY . .` into `/workspace`, and docker-compose
originally bind-mounted **only** the keystore and the build-output volume —
not the app source. So the always-on watcher built whatever source was frozen
into the image when it was last `docker compose build`-ed. Clicking "Build
Android App" produced a perfectly green `SUCCESS` and a working APK that
simply did not contain recent work: the remote-control feature was entirely
absent from a freshly built APK while every backend test passed.

This is the *same trap* as the `backend/` migrations one further up — a
container that doesn't see host source — and it's worse here because there is
no error at all, just silently old code.

Fixed by bind-mounting `./android:/workspace` in docker-compose, so the
watcher always compiles current source. The `COPY` stays as a fallback for
running the image standalone.

Two things that fall out of that mount:

- The `ENTRYPOINT` had to change from `["./docker-build.sh"]` to
  `["sh", "./docker-build.sh"]`. The image's `chmod +x` only applied to the
  baked copy; the bind-mounted file carries the *host's* permissions, and
  this repo lives on a filesystem that hands out 0666 and doesn't preserve
  exec bits, so the old entrypoint would fail with permission denied.
- Gradle now writes `android/app/build/` and `android/.gradle/` on the host
  (root-owned, both already gitignored). That's the price of the mount, and
  it buys incremental builds across runs.

**Verification lesson:** compile-checking with `docker run -v "$PWD/android":/workspace`
proved nothing about the button, because the button's container had no such
mount. When verifying a build pipeline, exercise the pipeline — trigger a real
build and grep the resulting APK's dex for a symbol that only exists in the
new code (`unzip -o app.apk 'classes*.dex' && grep -a RemoteControlAgent classes*.dex`).

## Remote scanning control: reconciliation, not push

The PWA can start/stop scanning on a phone. It is **not** implemented by the
backend telling the phone anything, because the backend cannot: the phone is
behind carrier NAT, and there are two independent Android walls.

Since **Android 12** an app can't start a foreground service from the
background (`ForegroundServiceStartNotAllowedException`; exemptions are
`BOOT_COMPLETED`, high-priority FCM, notification interaction). Since
**Android 11** a background-started *location* FGS gets no location access
without `ACCESS_BACKGROUND_LOCATION`. Clearing only the first — which is all
FCM would do — yields a service that starts and scans nothing.

**So don't reach for FCM.** It wouldn't work without also adding background
location, it contradicts this project's Play-Services-free posture (see the
`FUSED_PROVIDER` decision), and both restrictions exist precisely to stop
covert remote activation of a device's sensors — a property worth keeping
rather than engineering around.

The phone polls `POST /sensors/me/heartbeat/` instead, sending observed state
and receiving desired state. Desired state (`SensorScanPolicy`), not a
command queue: idempotent, no stale command replayed after an offline
stretch, and "stop then start again" is just two writes where the last wins.
`policy_revision`/`reported_policy_revision` is the Kubernetes
generation/observedGeneration trick — without it the UI can only say "sent",
never "the phone has it and still isn't scanning".

Other decisions here that would otherwise look arbitrary:

- The poll lives inside the existing `ScanForegroundService`, not a second
  service. Two FGSs means two persistent notifications; users kill one and
  you'd have no idea which.
- `foregroundServiceType` stays `location|connectedDevice`. **Do not add
  `dataSync`** for the polling: it carries Android 15's 6h-per-24h FGS
  timeout at `targetSdk` 35+, which would silently kill this feature on the
  next SDK bump. `location` has no timeout, and the real work is scanning.
- `stopIfIdle()` became `stopIfNothingKeepsUsAlive()`. The service used to
  die whenever idle, which would leave nothing alive to be reached.
- Remote stop is *graceful* (finishes the pass in flight); the local button
  still stops immediately. `enqueueForUpload()` is the last thing a pass
  does, so cancelling mid-pass silently discards its data — tolerable when a
  human just pressed the button, not when nobody is watching.
- No `RECEIVE_BOOT_COMPLETED`: a location FGS started from boot gets no
  location access anyway, so it'd be a running service that scans nothing —
  worse than being honestly off.
- Long-polling/WebSocket rejected: `entrypoint.sh` runs gunicorn with 3
  **sync** workers, so a few hanging requests deadlock the backend, PWA
  included.
- The phone acts on **changes** of `remote_scan_enabled`, not its level
  (`scan/RemoteScanDecision.kt`, 2026-11-07). Applying the level on every
  heartbeat stopped a locally started continuous scan after one pass
  whenever remote control was armed with remote scanning off, and would
  restart a locally stopped loop while it was on. Whoever acted last (phone
  or web UI) wins; the first heartbeat after arming (or an app restart) still
  starts a wanted remote scan.
- `Sensor.last_seen_at` now means "last contact" (heartbeats bump it every
  few seconds via `SensorTokenAuthentication`). `last_scan_upload_at` was
  added to preserve "last actually contributed data".

## Android outbox: retry policy and the MB quota

Two latent bugs that only became dangerous once scanning could run
unattended.

`UploadWorker` used to `Result.retry()` on *any* non-2xx, including a
permanent 400 from the ingest serializer. One poison payload would wedge the
entire queue forever: the phone keeps scanning, the map stays empty, and
nothing anywhere says why. It now deletes on 4xx except 401/403/408/429 —
those four are about the token or timing rather than the payload, so the scan
data is still good and stays queued.

The queue cap is a **storage quota in MB (user-set, default 100)**, not a
scan count. A count is the wrong unit: payload size swings by an order of
magnitude between a quiet street and an apartment block, so a fixed count
means wildly different disk use. Eviction is oldest-first, and never evicts
the last row — a single scan larger than the whole quota would otherwise
discard every scan forever. Sizes come from
`SUM(LENGTH(CAST(payloadJson AS BLOB)))`; the `CAST` matters because SQLite's
`LENGTH()` on TEXT counts characters, not bytes. No Room schema change, so no
version bump.

## Tab navigation: HorizontalPager (experimental API, opt-in)

The four main tabs (Scan/LAN/Mission/Settings since 2026-11-08; Overview
was removed at the user's request) use
`HorizontalPager` from `androidx.compose.foundation.pager` for swipe-between-tabs.
In Compose BOM 2024.06.00 (foundation 1.6.8) this API is still
`@ExperimentalFoundationApi` — `WhyfiApp` carries `@OptIn(ExperimentalFoundationApi::class)`
rather than waiting for a stable annotation, since the pager is the standard
Compose approach and the API surface (`HorizontalPager`, `rememberPagerState`,
`animateScrollToPage`) hasn't changed between 1.6 and 1.7. When the BOM is
bumped past foundation 1.7 (where the API stabilised), the opt-in can be removed.

The pager wraps only the four tab screens; swiping is off while Mission is
shown, since dragging its map would flip pages. Drill-downs
(ScanDetailScreen, RecordingsScreen) early-return above the pager, so swipe never reaches them —
the system back button closes those via their existing `BackHandler`s. This is
load-bearing: a swipe that switched tabs while a detail screen was open would
feel like the back button broke.

Bidirectional sync between `pagerState.currentPage` and `selectedTab` uses two
`LaunchedEffect`s (one per direction) rather than `derivedStateOf` or a single
observer, because each side needs to call `animateScrollToPage` (tab tap) or
write `selectedTab` (swipe) — the write direction differs, so collapsing them
into one observer risks feedback loops.

## Button label shortening on Scan tab

"Scan once" and "Start continuous scanning" were stacked vertically as
full-width buttons. They now share a row at equal width (`Modifier.weight(1f)`).
Labels were shortened to "Scan once" / "Start" (idle) and "Scan once" / "Stop"
(running) — "Throttled" replaces the longer "Scan throttled — try again shortly"
when the WiFi throttle is active. The original labels would overflow a
half-width button on narrow screens. The `enabled` and `onClick` logic is
unchanged.

## In-app sensor enable: what can and can't be turned on without leaving the app

The Scan tab shows a one-tap enable button below each radio's "turned off"
unavailable-reason message. The enable paths differ per radio because Android
restricts which settings a normal app can change:

- **Bluetooth** — CAN enable in-app. `BluetoothAdapter.ACTION_REQUEST_ENABLE`
  via `ActivityResultContracts.StartActivityForResult()` shows a system dialog
  overlay ("Allow whyfi to turn on Bluetooth?"); the app stays visible. The
  existing 2-second availability polling loop picks up the new state
  automatically — no manual refresh needed.
- **WiFi** — CANNOT enable in-app on API 29+. `WifiManager.setWifiEnabled()`
  is restricted to system apps on Android 10+; calling it from a normal app
  throws. The button opens `Settings.ACTION_WIFI_SETTINGS` (API 29+) or
  `Settings.ACTION_WIRELESS_SETTINGS` (older), which leaves the app briefly
  and returns on back. Don't try `setWifiEnabled()` — it will crash.
- **GPS/Location** — CANNOT enable in-app. The button opens
  `Settings.ACTION_LOCATION_SOURCE_SETTINGS`. Same leave-and-return pattern.
- **Cellular (airplane mode)** — CANNOT toggle in-app on modern Android.
  The button opens `Settings.ACTION_AIRPLANE_MODE_SETTINGS`.

The Bluetooth launcher is registered unconditionally at the top of
`ScanScreen` (launchers cannot live inside conditionals). The "no hardware"
unavailable reasons ("This device has no Bluetooth adapter", "This device
has no GPS hardware") intentionally show no button — there's nothing to
enable. `PermissionHelper.isBluetoothEnabled()` and `isWifiEnabled()` were
added alongside the existing `isLocationServicesEnabled()` as the central
place for sensor-state checks.

## Superseded monitor-mode decision

Monitor-mode reception was once deferred to a separate Linux sensor because
the phone lacked a usable adapter path. This decision was superseded on
2026-10-21: a USB monitor-mode adapter now works with the Android app, and
the maintainer has moved the project toward authorized pentesting. The
current Android Monitor feature remains receive-only; active RF tests
require separate design and implementation. See `AGENTS.md` and
`docs/roadmap.md` for current scope.

Monitor location subscriptions run from `ScanForegroundService`'s background
coroutine. The four-argument `LocationManager.requestLocationUpdates` overload
needs a Looper on the calling thread; using it there silently failed because
registration errors were caught. `LocationSnapshot.requestUpdates` now passes
`Looper.getMainLooper()` explicitly. This is a source-level diagnosis; confirm
GPS/network/fused delivery and geotagged samples on a physical phone.

## Open/deferred (v-next, not forgotten, just not now)

- Matter/Thread device discovery (via BLE commissioning adverts + mDNS) —
  schema intentionally left open (new radio-type Observation model would
  follow the existing pattern), not designed yet.
- Self-hosted offline map tiles (v1 uses public OSM tiles, requires internet
  on the viewing device).
- Watching a *specific* WiFi/BLE/LAN device for online/offline transitions.
  Remote scanning control is a reasonable foundation, but it needs its own
  watch-list model and a per-device "seen during this scan" notion.

## mockloc: dev-only emulator GPS/RSSI spoofing tool

`mockloc/` is a standalone dev-only Android app (Java, not Kotlin) for
testing the scanner on an Android emulator without a physical device. It
spoofs GPS via `LocationManager.addTestProvider()` along a configurable
walk path (circle/oval/rectangle, live-adjustable) and models a
directional RSSI antenna pattern (36-sector smoothed, per-session) exposed
over a local HTTP server on port 8080.

**Why standalone, not part of the main app:** it's a dev tool, not a
feature. Keeping it separate means the main APK ships no mock-location
code, no `ACCESS_MOCK_LOCATION` permission (which AGP rejects in release
builds anyway — it lives in `mockloc/app/src/debug/AndroidManifest.xml`),
and no test-provider registration that could accidentally ship to a real
device. It's built on demand via the Gradle Docker image, not part of
docker-compose or the APK distribution.

**Why the RSSI is HTTP-only:** Android has no "test WiFi provider" API —
the emulator's WiFi HAL always returns "AndroidWifi" at a fixed -50 dBm.
mockloc can only *compute* synthetic RSSI; it cannot inject it into the
emulator's scan results. The HTTP server is the bridge: whyfi can read it
from a debug hook to overlay synthetic signal data on its own scans.
**Wiring that into whyfi's scan path is a separate, not-yet-done task** —
the model and server exist, the integration does not.

**The `addTestProvider` powerRequirement gotcha:** the 9th arg to
`addTestProvider` is `powerRequirement`, which must be 1-3 (Criteria
constants), NOT 0. Passing 0 throws `IllegalArgumentException: powerUsage
is out of range of [1, 3] (too low)`. The 10th arg is `accuracy`, also
1-3. This bit us during initial bring-up — don't reintroduce it.

## Local dev APK signing: persistent keystore

## Android test delivery

The maintainer tests Android changes by installing APKs from whyfi's Download
page. After successful Android checks, trigger the normal distribution build
for Android UI or behavior changes unless the maintainer explicitly requests
source-only work. Verify the published artifact contains the changed class and
report its version; a local `assembleDebug` result is not sufficient delivery.

When testing the Android app on a physical device or emulator, always
sign with the **persistent debug keystore** at `~/.android/whyfi-debug.keystore`
(alias `whyfi-debug`, password `android`), NOT an ad-hoc `/tmp/debug.keystore`.
A stable signature means `adb install -r` updates the app in place,
preserving the user's backend URL + sensor token settings. A signature
mismatch forces an uninstall, which wipes those settings — frustrating
for the user who has to reconfigure every time.

Sign command:
```bash
apksigner sign --ks ~/.android/whyfi-debug.keystore --ks-pass pass:android \
  --ks-key-alias whyfi-debug --key-pass pass:android \
  --out app-signed.apk app-aligned.apk
```
The keystore was generated once and lives outside the repo (it's a dev
credential, not committed). If it's ever regenerated, every installed
copy needs one final reinstall before updates work again.

## Favorites sort and mission chip remove

Scan detail tables sort favorited rows to the top via a stable
`sortedByDescending { it.isFavorite }` on the already-mapped `DataTableRow`
list — the sort runs *after* `ScanDiff.rowsFor` returns (so signal order
within each group is preserved) but *before* the rows are passed to
`DataTable`. This is deliberately a post-map sort rather than changing
`ScanDiff` itself: `ScanDiff.rowsFor` is shared and its sort order
(serving-cell-first for cellular, signal-descending for WiFi/BLE) is
load-bearing for the diff/summary logic, not just display.

Mission view's favorite `FilterChip`s carry a `trailingIcon` with a "x"
text that's a separate clickable tap target from the chip's own
`onClick`. Tapping the x calls `favoritesRepository.toggleFavorite` to
unfavorite, and if the removed favorite was the currently-selected
target, also calls `missionController.clearSelection()` so the map
doesn't keep showing stale data for something no longer tracked. Used
`Text("x")` rather than `Icons.Filled.Close` to avoid pulling in the
`material-icons-extended` dependency — the codebase had no prior Icon
usage and the text glyph is sufficient for a chip remove control.
## Dashboard backfill from backend on fresh install

When `LastScanStore` has no local scan (fresh install, cleared file), and
the app is configured (backend URL + token set), `ScanForegroundService.onCreate`
fetches the latest scan session from the backend via `LatestScanFetcher`:
`GET /api/v1/scan-sessions/?limit=1` for the session summary, then the
per-radio detail endpoints (`wifi-observations/`, `cell-observations/`, etc.)
for the observations. The observations are mapped back from the read-serializer
DTOs to the ingest-serializer DTOs (`ScanSessionUploadRequest`) so the existing
display pipeline (ScanDiff, RadioFormat, DashboardScreen) works unchanged.

The reconstructed pass is **display-only**: it is never written to
`LastScanStore` (that file is for locally-scanned passes only) and never
enters the upload outbox (it already exists on the backend). The
`client_scan_id` is set to the backend session's UUID for traceability.
`completedScanCount` is set to 1 (we don't know the real count, just that
there was at least one). The pass is ephemeral — it lives in `ScanUiState`
until a real local scan replaces it. Re-fetching on every cold start is
cheap and keeps the Dashboard fresh.

This required adding `SensorTokenAuthentication` as an additional
authenticator for the scan-session list/retrieve/detail actions in
`ScanSessionViewSet.get_authenticators()` (session auth still works for
the PWA; both are tried in order). The queryset is scoped to the
sensor's own sessions when a sensor token is used, so a device only sees
its own scans.

## Two workspaces: phone radios vs USB adapter (2026-11-07)

The app has a single workspace toggle switch (Material `Switch`, 📱/🔌 on
the thumb) left of each workspace's tab row (`ui/Workspace.kt`,
`WorkspaceToggle`; maintainer asked for a smaller control, then for one
toggle rather than two buttons in one): **Phone
radios** (Scan, LAN, Mission, Settings; teal) and **USB adapter**
(Scan, Mission, Net ops, Settings; amber). They are different jobs (periodic passes
uploaded as sessions vs a live channel-tuned capture saved as missions), so
they don't share a tab bar. The Devices tab (category chips) was removed
2026-11-08 at the user's request; Live lists every device. Adapter-only settings (USB monitor test, noise
filter) moved from Settings to Setup (`usbmon/AdapterSettings.kt`).

The switch is deliberately available **without an adapter plugged in**
(maintainer request: develop, test and demo the adapter UI without
hardware). Since 2026-11-08 capture needs **no USB monitor test** (user:
"have USB ready without a test run"); the test in Setup is optional. The
adapter status strip and the "USB device connected" banner were removed at
the user's request (no hint bars). The choice is saved
(`SettingsRepository.workspace`).

## LAN sweep targets and the mission PDF layout (2026-11-07)

- LAN sweeps take a `LanTarget` (`lan/LanTarget.kt`): Automatic (WiFi first,
  then wired), one interface, or a custom range (CIDR, start-end, start-last
  octet). Custom ranges are **private address space only** (RFC 1918 +
  100.64/10) and capped at `MAX_HOSTS_TO_SCAN`: a TCP-connect sweep of
  public addresses would probe other people's machines.
- The mission PDF is built from `MonitorReportContent` (pure table/legend
  data, tested) and drawn by `MonitorReportPdf` (layout primitives). Order:
  cover (key/values, stat tiles, contents), 1 overview map (route + numbered
  pinned devices), 2–5 tables, 6 per-device maps, appendices A details,
  B evidence files, C timeline, D method. Marker numbers must match the
  positions table's # column. No emulator, so layout is checked on a phone.

## Overview, LAN one-liner, GPS path, phone reports (2026-11-07)

- "Dashboard" is labelled **Overview** (no title inside the page; the
  composable is still `DashboardScreen`). The satellite radio is labelled GPS.
- The LAN screen is deliberately minimal (maintainer: "reduced to the max"):
  one row = 📶/✏️ toggle, field (WiFi subnet read-only, or a custom range),
  Scan. No interface picker or explanatory text on screen; the interface
  list goes into the LAN report's appendix. Hosts with web ports get browser
  chips (`lan/LanWebLinks.kt`).
- `ScanForegroundService.locationTrack` holds this session's path
  (`scan/LocationTrack.kt`: GPS > fused > network, ≤5,000 points), fed by
  `LiveLocationTracker.onLocation`. The GPS screen keeps location on while
  visible (`watchLocation`).
- LAN, GPS and Overview PDFs: `report/PhoneReports.kt` (drawn with
  `report/ReportPdf`, contents in `report/PhoneReportContent.kt`), written to
  external files `reports/` (FileProvider path added) and opened in the
  default PDF viewer. One file per kind is kept.

## Public IP, LAN names, scan report (2026-11-07)

- After a pass the app asks `https://ident.me` for the public IP (at most
  every 5 min, `scan/PublicIp.kt`, maintainer request); shown on Overview and
  in the Overview/scan reports. It's a third-party call: don't add it to
  uploads without asking.
- LAN hostnames: reverse DNS, then unicast mDNS PTR (5353) and NetBIOS node
  status (137) for unnamed hosts after the sweep (`lan/LanNameResolver.kt`).
- When scanning stops (continuous Stop, or a single scan finishing) the
  service writes the scan report (`PhoneReports.scan`: session devices from
  `SurveyTally.devices()`, pass positions, path, public IP); the Scan tab's
  Report button opens it, regenerating if passes ran since.
- Reports only contain sections that have data (`PhoneReports.Sections`),
  matching what the screen shows.

## In-app update from the user's server and GitHub (v118/v119, 2026-11-11)

User saw Fieldwatch's in-app update and asked for the same. Fieldwatch asks
GitHub (a fixed `dist/app-update.json` + APK on `main`). whyfi v118 asked only
the configured server (`GET app/latest/` with the sensor token); the user then
asked for "updates from both local and GitHub" (v119). Decisions:

- **Two sources, newest wins** (`AppUpdate.best`; the server on a tie):
  the configured server and `api.github.com/repos/inv1sible/whyfi/releases/latest`
  (anonymous GET, nothing about the phone is sent). A standalone install
  therefore updates from GitHub. Switch "Also look on GitHub" in Settings →
  App update (`update_from_github`, default on).
- **A GitHub release is visible to the app only through its title
  "whyfi <name> (<versionCode>)"**: the code is the last bracket of the title
  (`AppUpdate.githubRelease`). Keep that title format. Drafts and pre-releases
  are ignored; the APK must be an asset under
  `github.com/inv1sible/whyfi/releases/download/`; GitHub's asset `digest`
  (sha256) is checked after the download.
- **One signing key for both** (user asked for this; it already was so):
  server builds and GitHub releases come from `android-builder` with the
  keystore at `ANDROID_KEYSTORE_PATH` (outside git, never publish it). Its
  certificate SHA-256 is `AppUpdate.OFFICIAL_SIGNER`. A copy signed with
  another key (someone's own build) does not ask GitHub, because Android would
  refuse that update; Settings says so. Losing the keystore would break
  updates for every install: it needs a backup.
- Check on app start (once per process and server, silent unless newer) plus
  "Check for update" in phone Settings and USB Settings → App update.
  `update/AppUpdate.kt` (pure, tested), `AppUpdater.kt`, `AppUpdateUi.kt`
  (`AppUpdateController` singleton + `AppUpdateDialog`, mounted in `WhyfiApp`).
- "Later" stores `update_skipped_code`: the start check stays quiet about that
  build, the Settings button still offers it, a newer build asks again.
- **The server download is pinned to the configured server**
  (`AppUpdate.pinnedUrl`): only path + token come from the server's
  `download_url`. "Update now" asks the offered build's own source again first
  because that token expires after 30 min.
- Before the installer opens: zip header, same package, announced and higher
  version code, same signing certificate as the installed app. The server may
  be plain HTTP, so this is the integrity check; Android enforces the signer
  as well. Unreadable signers (old Android) are let through to the installer.
- **Never while a scan or USB capture runs**: the install kills the process.
  The start offer waits; the manual one disables "Update now".
- Android always asks to confirm (`ACTION_VIEW` + `REQUEST_INSTALL_PACKAGES`).
  Silent install via `PackageInstaller` was deliberately not done.
- Builds before v118 have no updater: the first in-app update is the one
  *after* v118.


## USB import: dropped readings, Live fix banner (2026-11-12)

User: "showing dropped-for-no-position readings in the USB import summary …
rename the tab … style the table … a Live warning when capturing without a
GPS fix … status banner in red, orange and green, subtle colors".

- `ap_readings(snapshots, fixes, stats=None)` fills `stats` with `no_fix`
  (no receiver fix within 3 min), `poor_fix` (best effective accuracy >
  `MAX_EFFECTIVE_ACCURACY_M` = 100 m), `unpaired` (logs without the boot
  clock). `import_summary` gained `readings`, `dropped_no_fix`,
  `dropped_poor_fix`, `dropped_unpaired`, `position_limit_m`,
  `best_fix_accuracy_m`. Older summaries lack them; all stored missions were
  re-imported with `import_mission(m, force=True)` on 2026-11-12 (derived
  data only; the logs are the source).
- Web: nav tab "USB Monitoring" (route still `/monitor-missions`), page
  "USB monitoring" with search + sortable Uploaded/Sensor, an Import column
  (badge ok/warning/danger/neutral + "N readings positioned, M dropped
  (reasons)" + a hint with the best fix when nothing was kept).
- App: `usbmon/MonitorFixQuality.classify(fixes, nowBootMs)` → GOOD (≤ 30 m
  effective), FAIR (≤ 100 m), POOR (worse, no fix, or older than 3 min),
  using `MonitorLocationPolicy.select` like the capture. `FixBanner` on the
  Live tab (MonitorScreen), re-judged every 5 s, tints
  green/orange/red at 10–16 % alpha with the colour on a "●" dot. Shown
  before and during capture. Test build v121 (2026.11.12-0524) on the
  Download page; no GitHub release.

## USB RSSI: Kestrel PHY status is separate (2026-12-25)

`rx_pkt_attrib.physt` is the legacy descriptor's in-frame PHY-status bit,
not a generation-independent signal-validity flag. It stays false on Kestrel
even when a matched PPDU status supplies valid RSSI. `MonitorRssi.h` selects
decoding using the radio's reported generation; retain Jaguar's existing
PHY-status and CCK checks. Do not set Kestrel's descriptor bit to work around
the distinction or derive signal values from detection counts.

Regression gate (no radio required): `gradle :app:testNativeRssi` in the
Android builder, also an automatic dependency of every `preBuild`.
`sh android/check-native-rssi.sh` runs it with a host C++20 compiler.
It covers the actual Kestrel PHY parser and the upstream Jaguar parser
feeding the app decoder, missing status, range checks, and CCK/OFDM/HE behavior.
The builder image supplies the host compiler. Hardware validation is separate;
an older mission without RSSI cannot gain it retrospectively.

Current driver pin: `f7d939a` (2026-12-25). Upstream `20fb807` (#629) now
normalizes Jaguar CCK power inside FrameParser. The app consumes path A's
normalized single power and keeps the `physt` gate. The former local
AGC/PWDB bridge and PatchJaguarRssi.cmake were removed together; ppdu_type
and evm[2] must not be interpreted as those legacy debug fields anymore.
The JNI diagnostic array retains its old shape, with those fields reserved.
The EepromManager 0bda:0811 patch remains. The native source list includes
upstream Usb3Switch.cpp and KestrelUsb3Switch.cpp, but whyfi does not invoke
the optional USB-speed switches or enable another driver family.

Historical: the earlier unadapted `fd9bdaf` -> `20fb807` experiment failed the
parser-to-app gate. That blocker was resolved by migrating the decoder and
removing the old parser patch as part of the current driver upgrade.

## Focus area: place search, circle or polygon (2026-11-11)

User: "let the user search for a location, select on a map with a location
picker and a region circle or polygon". The focus area existed as a circle
(`◎ Focus area` on the Heatmap map, global via FilterContext, honoured by the
WiFi/Cellular/BLE/LAN lists, channel congestion, dashboard, reports, export).
Now:

- **Shape:** `FocusArea = circle {lat,lng,radiusM} | polygon {points}`
  (`frontend/src/focusArea.ts`; backend `scans/area.py` with `Circle`,
  `Polygon.contains` (ray casting on degrees), `parse_area`). Query: circle
  as before (`area_lat/area_lng/area_radius_m`), polygon as
  `area_polygon=lat,lng;lat,lng;…` (3–200 corners; wins over a circle; a
  malformed one means *no* filter, like a half circle). Every view goes
  through `area.contains()`; `within_area` still judges the estimated
  position (weighted centroid), not single readings.
- **Place search** (`placeSearch.ts`, `components/PlaceSearch.tsx`): typed
  coordinates (decimal, N/E, DMS) are resolved in the browser; anything else
  goes to OpenStreetMap's Nominatim **only on Enter/Go** (no autocomplete:
  Nominatim policy, and the user is privacy-minded). The circle's radius
  comes from the hit's bounding box (100 m–20 km). The UI says where the
  query goes. No server-side proxy, no API key.
- **Polygon drawing** in `RadioMap.tsx` without a plugin: "⬠ Polygon" →
  click corners → Done/Cancel; corners are draggable afterwards. The circle's
  centre pin stays draggable, the radius field remains.
- **Persistence:** FilterContext keeps the area in `localStorage`
  (`whyfi.focusArea`) and writes `?area=c:lat,lng,r` / `?area=p:…` into the
  current URL (`history.replaceState`); a pasted link with `?area=` wins on
  load. Pages that call `setSearchParams` (Localization, Settings) drop the
  param from the URL but the context keeps the area.
- **Visibility:** `GlobalFilterBar` shows "◎ Focus area: … · Edit on the map
  · Clear" on every filtered page. The controls to set it live on the
  Heatmap map only (the detail pages' maps are not filtered by it).
- Polling deps use `areaQuery(filter.area)` (a string) instead of the
  circle's three primitives.
- **Scans page + combined filters (2026-11-11, user: "location filter added
  to scans, time date picker … combine filters, like scans and location"):**
  `/scans` is in `GlobalFilterBar`'s LIST_PATHS; `GET /scan-sessions/` takes
  `since`/`until` (on `started_at`), `session_limit` and `area_*`
  (`api.scanSessionsIn(opts)`), and the export follows the same opts, so
  "Export scans" writes exactly what is listed (the hint says so; a full
  backup needs "All scans" + no area). `recent_session_ids(n, …, area=)`:
  with an area, "last N scans" means the last N recorded *inside* it
  (`session_ids_in_area`), on every endpoint — otherwise a survey elsewhere
  this morning emptied every page about last week's site. Scans without a
  position are never inside an area. Tests: `scans/test_scan_list_filters.py`.
