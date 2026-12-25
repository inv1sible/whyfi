# Screenshots

The gallery below is historical: all 24 images date from 2026-08-03, before
the current USB workspace, Track and Hunt. Fresh phone captures are pending.

## Capture checklist

Start with these six phone screenshots, using **build 183 or newer**. They
cover the USB workflow for the release; the old gallery stays labeled until
actual replacements are available. Planned filenames below are not links
to images that already exist.

| File | Where | What should be visible |
|---|---|---|
| `android-usb-scan.png` | 🔌 USB adapter → Scan, during capture | A few lab APs and clients, live RSSI values, adapter/status strip and capture controls |
| `android-usb-track.png` | USB adapter → Track, Map view | A selected lab AP, receiver path/measurement points, a device estimate and its uncertainty if available |
| `android-usb-hunt.png` | USB adapter → Track → select a device → Hunt | Target card, current dBm, signal history and direction ring after collecting readings; Aim only with suitable antennas |
| `android-usb-net-ops.png` | USB adapter → Net ops | Populated lab-device inventory and search/filter controls; a second shot with the category menu open is optional |
| `android-usb-missions.png` | USB adapter → Scan → Missions, after Stop | One completed demo mission, file sizes and report/replay/export actions; Create PDF first if a report is wanted |
| `android-usb-settings.png` | USB adapter → Settings | Version header and expanded USB monitor test showing the connected adapter; keep server/account sections collapsed |

Use the **ALFA AWUS036ACH** for the main set if convenient; use the TP-Link
for an optional second adapter/status shot. One directional and one omni
antenna are needed only to illustrate Aim. A normal Hunt screenshot is sufficient.

For the map, collect a short walk around your own test AP with location
enabled and changing RSSI. Show the observed result: if there is no estimate
or Hunt direction, do not add one to the image. Report that gap separately
so it can be checked before using the screenshot as a feature example.

### Format and delivery

- **Original PNG screenshots**, portrait, at the phone's native resolution;
  do not resize, crop controls or send compressed messenger copies. A width
  of 1080 pixels or more is useful if the phone supports it.
- Use **English**, one consistent theme (**Dark** preferred), normal text
  scaling and Do Not Disturb. Keep workspace tabs and useful status text
  visible; dismiss keyboards, dialogs and notification banners.
- Use a lab/demo setup suitable for **public GitHub documentation**. Remove
  real SSIDs, MAC addresses, client/probe names, identifying map locations,
  server URLs, tokens and personal notifications. Prefer demo data; otherwise
  cover sensitive content with solid masks. Hide an entire setup QR code,
  since it may contain a token.
- Attach the six files **in the chat**, individually or as
  `whyfi-screenshots.zip`. If copying directly to the shared server, use
  `/var/opt/whyfi-screenshot-inbox/` (outside Git), then provide that path.
  Keep raw/unreviewed captures outside the repository. Reviewed publication
  copies will go in the repository's `screenshots/` directory.
- Include a short note: **app build, phone model/Android version, adapter,
  theme**, which images may be published, and any redactions still needed.
  Filenames are helpful but optional; the gallery can be organized afterward.

Optional extras: a demo mission **PDF** (original file), a **JPEG** photo of
the phone/OTG/adapter setup, and Phone radios **Scan** and **Track** screens.
Raw logs and PCAPs are not needed for the screenshot update.

For the later web gallery, capture browser PNGs at roughly **1440 × 900**
desktop pixels (and optionally 390 pixels wide on mobile): dashboard,
heatmap, localization comparison, monitor missions and Download. Use a demo
environment and exclude setup QR codes and credentials. This can follow
the six phone images; it does not block the USB documentation update.

Published screenshots live in [`../screenshots/`](../screenshots/). Grouped below by
where they were taken: the PWA on desktop, the native Android app, and the
same PWA on mobile.

## Desktop (PWA, August 2026)

<table>
<tr>
<td align="center" valign="top">WiFi<br/><img src="../screenshots/20260803054951-desktop_wifi.png" width="350"/></td>
<td align="center" valign="top">Heatmap<br/><img src="../screenshots/20260803055214-desktop_heatmap.png" width="350"/></td>
</tr>
<tr>
<td align="center" valign="top">Download APK<br/><img src="../screenshots/20260803055313-desktop-download-apk.png" width="350"/></td>
<td align="center" valign="top">Remote devices<br/><img src="../screenshots/20260803055520-desktop_remote-devices.png" width="350"/></td>
</tr>
<tr>
<td align="center" valign="top">LAN scans<br/><img src="../screenshots/20260803055605-desktop_lan-scans.png" width="350"/></td>
<td align="center" valign="top">Settings<br/><img src="../screenshots/20260803055707-desktop_settings-sensors.png" width="350"/></td>
</tr>
<tr>
<td align="center" valign="top">Printed report<br/><img src="../screenshots/20260803055923-ddesktop_printed-report.png" width="350"/></td>
<td align="center" valign="top">PDF report<br/><img src="../screenshots/20260803060113-ddesktop_pdf-report.png" width="350"/></td>
</tr>
</table>

## App (native Android, August 2026)

<table>
<tr>
<td align="center" valign="top">Dashboard<br/><img src="../screenshots/21-app_dashboard.png" width="200"/></td>
<td align="center" valign="top">Scan<br/><img src="../screenshots/22-app_scan.png" width="200"/></td>
</tr>
<tr>
<td align="center" valign="top">LAN<br/><img src="../screenshots/23-app_LAN.png" width="200"/></td>
<td align="center" valign="top">Settings<br/><img src="../screenshots/24-app_settings.png" width="200"/></td>
</tr>
<tr>
<td align="center" valign="top">Settings<br/><img src="../screenshots/25-app_settings.png" width="200"/></td>
<td align="center" valign="top">Settings<br/><img src="../screenshots/26-app_settings.png" width="200"/></td>
</tr>
</table>

## Mobile (PWA, August 2026)

<table>
<tr>
<td align="center" valign="top">Dashboard<br/><img src="../screenshots/01-mobile_dashboard.png" width="200"/></td>
<td align="center" valign="top">WiFi<br/><img src="../screenshots/02-mobile_wifi.png" width="200"/></td>
</tr>
<tr>
<td align="center" valign="top">BLE<br/><img src="../screenshots/03-mobile_BLE.png" width="200"/></td>
<td align="center" valign="top">Cellular<br/><img src="../screenshots/04-mobile_celular.png" width="200"/></td>
</tr>
<tr>
<td align="center" valign="top">GPS<br/><img src="../screenshots/05-mobile_GPS.png" width="200"/></td>
<td align="center" valign="top">Heatmap<br/><img src="../screenshots/06-mobile_heatmap.png" width="200"/></td>
</tr>
<tr>
<td align="center" valign="top">LAN scans<br/><img src="../screenshots/07-mobile_LAN-scans.png" width="200"/></td>
<td align="center" valign="top">Remote<br/><img src="../screenshots/08-mobile_remote.png" width="200"/></td>
</tr>
<tr>
<td align="center" valign="top">Settings<br/><img src="../screenshots/09-mobile_settings-1.png" width="200"/></td>
<td align="center" valign="top">Settings<br/><img src="../screenshots/10-mobile_settings-2.png" width="200"/></td>
</tr>
</table>
