# Docs rework plan (December 2026 – January 2027)

Goal: a colleague with no help gets whyfi running at the January 2027 install
party, by **A · app only** (GitHub release) or **B · own server**. Deadline
and timeline: [roadmap](../roadmap.md#timeline-install-party-january-2027).

Open items are marked **🚧 TODO** in the documents themselves, so
`grep -rn "🚧" README.md docs/` lists everything that is left.

## Structure

| File | Audience | Status |
|---|---|---|
| `README.md` | everyone | 🟡 USB quick start and current release link; screenshot replacements pending |
| `docs/app-guide.md` | app users | 🟡 current Scan/Track/Net ops navigation, optional USB test, on-demand PDF and RSSI/location requirements; screenshots and remaining marked checks pending |
| `docs/server-setup.md` | server operators | 🟡 was `deployment.md`: prerequisites, `.env` table, signing key, build, QR pairing, updates. Needs the dry run |
| `docs/hunting.md` | app users | 🟡 new: hunting step by step, aim, reflections, walk check, 2 SVG diagrams. Update after v142/v143 field test, add Hunt screenshot |
| `docs/usb-adapters.md` | app users | 🟡 new: supported / in testing / later. Update after adapter tests |
| `docs/test-checklist.md` | maintainer | 🟡 moved out of `android-setup.md` verbatim; step 10 to be split up |
| `docs/android-setup.md` | developers | ✅ build notes only; permissions table updated |
| `docs/roadmap.md` | everyone | ✅ timeline, find/track/locate track, stale USB line fixed |
| `docs/architecture.md`, `docs/api.md` | developers | ⚪ not reviewed yet |
| `docs/screenshots.md` | everyone | 🟡 canonical six-screen USB capture checklist and delivery requirements; existing gallery labeled August 2026 |
| `docs/dev/` | developers | ✅ design notes and dated plans moved here |
| install-party cheat sheet | party guests | ⚪ one printable page: QR to the release, 5 steps, who to ask |

Left in place on purpose (code comments link to them): `ap-localization-design.md`
in the repo root and `docs/superpowers/plans/`. `MEMORY.md` in the root is
the agents' project memory, referenced from `AGENTS.md`; not user docs.

## Screenshots

The authoritative shot list, formats, privacy review and upload locations
are in [the screenshot capture checklist](../screenshots.md#capture-checklist).
The first batch is six Android USB screens; phone-radio and web screenshots
can follow. Existing images are explicitly historical until replacements
arrive. Replace image references together and remove superseded files only
after confirming nothing still links to them.

## Decisions

- 2026-12-21: README pitch "find, track, locate and infiltrate" (maintainer).
- 2026-12-21: two install paths, one signing key per phone; the docs warn
  about switching between GitHub and server builds.
