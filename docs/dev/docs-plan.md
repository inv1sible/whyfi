# Docs rework plan (December 2026 – January 2027)

Goal: a colleague with no help gets whyfi running at the January 2027 install
party, by **A · app only** (GitHub release) or **B · own server**. Deadline
and timeline: [roadmap](../roadmap.md#timeline-install-party-january-2027).

Open items are marked **🚧 TODO** in the documents themselves, so
`grep -rn "🚧" README.md docs/` lists everything that is left.

## Structure

| File | Audience | Status |
|---|---|---|
| `README.md` | everyone | 🟡 rewritten: pitch (find, track, locate, infiltrate), choose your setup, feature list, doc map. Screenshots and the release link still old |
| `docs/app-guide.md` | app users | 🟡 new: install, permissions, workspaces, scan/map, Hunt, aim, USB, server pairing. Screenshots missing, Monitor details to verify |
| `docs/server-setup.md` | server operators | 🟡 was `deployment.md`: prerequisites, `.env` table, signing key, build, QR pairing, updates. Needs the dry run |
| `docs/hunting.md` | app users | 🟡 new: hunting step by step, aim, reflections, walk check, 2 SVG diagrams. Update after v142/v143 field test, add Hunt screenshot |
| `docs/usb-adapters.md` | app users | 🟡 new: supported / in testing / later. Update after adapter tests |
| `docs/test-checklist.md` | maintainer | 🟡 moved out of `android-setup.md` verbatim; step 10 to be split up |
| `docs/android-setup.md` | developers | ✅ build notes only; permissions table updated |
| `docs/roadmap.md` | everyone | ✅ timeline, find/track/locate track, stale USB line fixed |
| `docs/architecture.md`, `docs/api.md` | developers | ⚪ not reviewed yet |
| `docs/screenshots.md` | everyone | 🚧 all images from 2026-08-03 |
| `docs/dev/` | developers | ✅ design notes and dated plans moved here |
| install-party cheat sheet | party guests | ⚪ one printable page: QR to the release, 5 steps, who to ask |

Left in place on purpose (code comments link to them): `ap-localization-design.md`
in the repo root and `docs/superpowers/plans/`. `MEMORY.md` in the root is
the agents' project memory, referenced from `AGENT.md`; not user docs.

## Screenshots

All 24 current screenshots date from 2026-08-03. Use demo data or a test
environment, or blur real SSIDs, MAC addresses, locations and tokens: these go
on public GitHub.

Phone (portrait, 1080 px wide is enough), maintainer to take:

1. 📱 Scan: list with device labels.
2. 📱 Mission map: device estimate with uncertainty circle and route.
3. 📱 Hunt (Bluetooth): meter, sparkline, ring with arrow.
4. 🔌 Live: APs with clients, unassociated devices.
5. 🔌 Map with AP estimates.
6. 🔌 Hunt with aim bar (after v141 works).
7. 🔌 Missions list; one page of a mission PDF.
8. Settings with "Scan QR to configure".

Web app (desktop 1440 px, mobile 390 px):

9. Dashboard (desktop and mobile).
10. Heatmap / map.
11. Localization page with the estimator comparison.
12. Monitor Missions page.
13. Download page with build log and QR code.
14. Settings → Sensors with a setup QR (token blurred).
15. Floor plans.

Replaced images get deleted rather than kept, so the README never shows
outdated screens.

## Decisions

- 2026-12-21: README pitch "find, track, locate and infiltrate" (maintainer).
- 2026-12-21: two install paths, one signing key per phone; the docs warn
  about switching between GitHub and server builds.
