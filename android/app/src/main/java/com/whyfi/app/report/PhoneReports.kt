package com.whyfi.app.report

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.whyfi.app.ble.BleDeviceInfo
import com.whyfi.app.scan.RadioKind
import com.whyfi.app.scan.ScanDiff
import com.whyfi.app.scan.ScanUiState
import com.whyfi.app.scan.TrackPoint
import com.whyfi.app.usbmon.MonitorReportContent
import com.whyfi.app.usbmon.MonitorTileMap
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The phone's LAN, GPS and Overview PDF reports, laid out like the mission
 * report: cover with key figures and contents, a map, tables, appendix.
 * Written under the app's external files dir (reports/), shared through
 * the FileProvider and opened in the default PDF viewer.
 */
object PhoneReports {
    private const val AUTHORITY_SUFFIX = ".monitorfiles"

    private fun file(context: Context, kind: String): File {
        val dir = File(context.getExternalFilesDir(null) ?: throw IOException("No app storage available"), "reports")
        dir.mkdirs()
        // Keep the folder small: older reports of the same kind are replaced.
        dir.listFiles { f -> f.name.startsWith("whyfi-$kind-") }?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        return File(dir, "whyfi-$kind-$stamp.pdf")
    }

    private fun write(doc: ReportPdf, target: File): File {
        val temporary = File(target.parentFile, "${target.name}.tmp")
        try {
            temporary.outputStream().use { doc.writeTo(it) }
            if (!temporary.renameTo(target)) throw IOException("Could not save the PDF report")
        } finally {
            doc.close()
            temporary.delete()
        }
        return target
    }

    private fun now() = DateFormat.getDateTimeInstance().format(Date())
    private val time get() = DateFormat.getTimeInstance(DateFormat.MEDIUM)
    private fun route(track: List<TrackPoint>) = track.map { it.lat to it.lng }

    suspend fun lan(context: Context, state: ScanUiState): File = withContext(Dispatchers.IO) {
        val generated = now()
        val devices = state.lanDevices
        val doc = ReportPdf("LAN scan report", state.lanTargetLabel ?: "Local network", "whyfi · LAN scan · generated $generated")
        doc.keyValues(listOf(
            "Swept" to (state.lanTargetLabel ?: "unknown range"),
            "Finished" to if (state.lanFinishedAtMs > 0) DateFormat.getDateTimeInstance().format(Date(state.lanFinishedAtMs)) else "still running",
            "Location" to (state.lanLatitude?.let { "%.6f, %.6f".format(Locale.US, it, state.lanLongitude ?: 0.0) +
                (state.lanAccuracyM?.let { a -> " · ±%.0f m".format(Locale.US, a) } ?: "") } ?: "no fix"),
            "Report generated" to generated,
        ) + listOfNotNull(state.lanGateway?.let { g ->
            "Router Wi‑Fi radio" to "${g.gatewayIp} · ${g.bssid}${g.vendor?.let { " · $it" } ?: ""} (BSSID, not its LAN MAC)"
        }))
        doc.statTiles(LanReportContent.stats(devices, state.lanTotal))
        doc.subheading("Contents")
        doc.bullets(listOf("1  Location", "2  Devices", "Appendix A  Banners and ONVIF", "Appendix B  Network interfaces",
            "Appendix C  Method"), muted = false)

        doc.heading("1", "Location")
        val lat = state.lanLatitude
        val lng = state.lanLongitude
        if (lat == null || lng == null) {
            doc.paragraph("No location fix was available when the sweep finished.", muted = true)
        } else {
            val marker = MonitorReportContent.MapMarker(1, "Sweep", lat, lng, (state.lanAccuracyM ?: 0f).toDouble())
            doc.figure(260f, "Where the phone was when the sweep finished; the ring is the fix's accuracy.") { canvas, area ->
                MonitorTileMap.drawOverview(context, canvas, area, emptyList(), listOf(marker))
            }
        }
        doc.heading("2", "Devices")
        doc.table(LanReportContent.devicesTable(devices))

        doc.pageBreak()
        doc.heading("A", "Appendix A · Banners and ONVIF")
        doc.table(LanReportContent.detailsTable(devices))
        doc.heading("B", "Appendix B · Network interfaces")
        doc.table(LanReportContent.interfacesTable(state.lanNetworkReport))
        doc.heading("C", "Appendix C · Method")
        doc.bullets(listOf(
            "Each address gets a short TCP connect on common service ports; no root and no ICMP ping are needed.",
            "A device that answers on none of them is not listed, so a quiet device can be missing.",
            "ONVIF cameras are found by a WS-Discovery multicast probe on the local network.",
            "Device types are guesses from open ports, banners and ONVIF replies.",
            "Android 10+ hides the ARP table from apps. MAC addresses come from NetBIOS replies (Windows, most NAS), with the vendor from the MAC prefix; other hosts have none.",
            "Map tiles © OpenStreetMap contributors.",
        ), muted = false)
        write(doc, file(context, "lan"))
    }

    /** Hunt report from a [com.whyfi.app.hunt.HuntRecord] snapshot (HuntSession.reportRecord). */
    suspend fun hunt(context: Context, record: com.whyfi.app.hunt.HuntRecord, walk: com.whyfi.app.hunt.WalkAlignment? = null): File = withContext(Dispatchers.IO) {
        val generated = now()
        val doc = ReportPdf("Hunt report", record.label, "whyfi · Hunt · ${record.id.uppercase()} · generated $generated")
        HuntReport.build(doc, record, generated, walk?.takeIf { it.anchorLat != null }?.let { a ->
            { canvas: android.graphics.Canvas, area: android.graphics.RectF, pts: List<Triple<Double, Double, Int>>, strongest: Int? ->
                com.whyfi.app.usbmon.MonitorTileMap.drawWalk(context, canvas, area, pts, strongest)
                Unit
            } to a
        })
        write(doc, file(context, "hunt"))
    }

    suspend fun gps(context: Context, state: ScanUiState, track: List<TrackPoint>): File = withContext(Dispatchers.IO) {
        val generated = now()
        val satellites = ScanDiff.rowsFor(RadioKind.SATELLITE, state.latestPass, state.previousPass)
        val doc = ReportPdf("GPS report", "Location path and accuracy", "whyfi · GPS · generated $generated")
        doc.keyValues(listOf(
            "Path" to if (track.isEmpty()) "no positions recorded" else ReportFormat.period(track.first().atMs, track.last().atMs),
            "Last position" to (track.lastOrNull()?.let { "%.6f, %.6f".format(Locale.US, it.lat, it.lng) +
                (it.accuracyM?.let { a -> " · ±%.0f m · ${it.provider}".format(Locale.US, a) } ?: "") } ?: "–"),
            "Report generated" to generated,
        ))
        doc.statTiles(GpsReportContent.stats(track, satellites))
        doc.subheading("Contents")
        doc.bullets(listOf("1  Path map", "2  Accuracy by source", "3  Positions", "Appendix A  Satellites in the last pass",
            "Appendix B  Method"), muted = false)

        doc.heading("1", "Path map")
        if (track.isEmpty()) doc.paragraph("No position was recorded this session.", muted = true)
        else {
            val last = track.last()
            val marker = MonitorReportContent.MapMarker(1, "Last fix", last.lat, last.lng, last.accuracyM ?: 0.0)
            doc.figure(340f, "The phone's path (blue) from ${track.size} positions; marker 1 is the last fix, its ring the reported accuracy.") { canvas, area ->
                MonitorTileMap.drawOverview(context, canvas, area, route(track), listOf(marker))
            }
        }
        doc.heading("2", "Accuracy by source")
        doc.table(GpsReportContent.providersTable(track))
        doc.heading("3", "Positions")
        doc.table(GpsReportContent.trackTable(track, ReportFormat.clock(track.map { it.atMs })))

        doc.pageBreak()
        doc.heading("A", "Appendix A · Satellites in the last pass")
        doc.table(OverviewReportContent.passTable(RadioKind.SATELLITE, satellites))
        doc.heading("B", "Appendix B · Method")
        doc.bullets(listOf(
            "Positions come from Android's GPS, fused and network providers while scanning or while the GPS screen is open.",
            "GPS fixes are always kept; fused only after 5 s without GPS, network only after 15 s without either, so the path doesn't zigzag between sources.",
            "Fixes worse than ±500 m and repeats within 1 m are dropped; the path keeps the last 5,000 positions.",
            "Accuracy is Android's 68 % radius, not a guaranteed bound.",
            "Map tiles © OpenStreetMap contributors.",
        ), muted = false)
        write(doc, file(context, "gps"))
    }

    /**
     * Numbered report sections that exist only when they have something to
     * show, so a report never carries sections the screen didn't (the
     * contents list is built from the same list).
     */
    private class Sections {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        fun add(title: String, present: Boolean, render: () -> Unit) { if (present) items += title to render }
        fun contents(appendix: List<String>): List<String> =
            items.mapIndexed { i, (title, _) -> "${i + 1}  $title" } + appendix
        fun render(doc: ReportPdf) = items.forEachIndexed { i, (title, body) -> doc.heading("${i + 1}", title); body() }
    }

    private fun publicIpLine(state: ScanUiState): String =
        state.publicIp?.let { "$it · checked ${time.format(Date(state.publicIpAtMs))} via ident.me" } ?: "not known"

    suspend fun overview(context: Context, state: ScanUiState, track: List<TrackPoint>): File = withContext(Dispatchers.IO) {
        val generated = now()
        val survey = state.survey
        val rowsByKind = if (state.latestPass == null) emptyMap()
        else RadioKind.entries.associateWith { ScanDiff.rowsFor(it, state.latestPass, state.previousPass) }
        val doc = ReportPdf("Overview report", "Scanning session", "whyfi · overview · generated $generated")
        doc.keyValues(listOf(
            "Session" to ReportFormat.period(survey.startedAtMs, System.currentTimeMillis()),
            "Last pass" to (state.latestPass?.startedAt?.let { ReportFormat.isoLocal(it) } ?: "none"),
            "Public IP" to publicIpLine(state),
            "Report generated" to generated,
        ))
        doc.statTiles(OverviewReportContent.stats(survey, state.lanDeviceCount))

        val pass = state.latestPass
        val passMarker = pass?.latitude?.let { lat -> pass.longitude?.let { lng ->
            MonitorReportContent.MapMarker(1, "Last pass", lat, lng, (pass.locationAccuracyMeters ?: 0f).toDouble())
        } }
        val sections = Sections()
        sections.add("Map", track.isNotEmpty() || passMarker != null) {
            doc.figure(320f, "The phone's path this session (blue); marker 1 is where the last pass was taken, its ring the fix accuracy.") { canvas, area ->
                MonitorTileMap.drawOverview(context, canvas, area, route(track), listOfNotNull(passMarker))
            }
        }
        val changes = OverviewReportContent.changesTable(rowsByKind)
        sections.add("Changes since the previous pass", changes.rows.isNotEmpty()) { doc.table(changes) }
        val bands = OverviewReportContent.bandsTable(survey)
        sections.add("WiFi by band", bands.rows.isNotEmpty()) { doc.table(bands) }
        val strongest = OverviewReportContent.strongestTable(survey)
        sections.add("Strongest heard", strongest.rows.isNotEmpty()) { doc.table(strongest) }
        val appendices = listOf(RadioKind.WIFI, RadioKind.CELLULAR, RadioKind.BLE, RadioKind.SATELLITE)
            .filter { rowsByKind[it].orEmpty().isNotEmpty() }
        val letters = "ABCDEFG"
        doc.subheading("Contents")
        doc.bullets(sections.contents(appendices.mapIndexed { i, k -> "Appendix ${letters[i]}  Last pass: ${k.label}" } +
            "Appendix ${letters[appendices.size]}  Notes"), muted = false)
        sections.render(doc)
        doc.pageBreak()
        appendices.forEachIndexed { i, kind ->
            doc.heading("${letters[i]}", "Appendix ${letters[i]} · Last pass: ${kind.label}")
            doc.table(OverviewReportContent.passTable(kind, rowsByKind[kind].orEmpty()))
        }
        val notes = letters[appendices.size]
        doc.heading("$notes", "Appendix $notes · Notes")
        doc.bullets(listOf(
            "Totals cover this scanning session only and reset when the scanner stops; the web app has every uploaded scan.",
            "Bluetooth devices rotate their MAC address, so some new and gone entries are the same device.",
            "Signal levels are what this phone heard; they depend on its antenna, orientation and surroundings.",
            "Map tiles © OpenStreetMap contributors.",
        ), muted = false)
        write(doc, file(context, "overview"))
    }

    /** The whole session, written when scanning stops (Scan tab). */
    suspend fun scan(
        context: Context,
        state: ScanUiState,
        track: List<TrackPoint>,
        devices: com.whyfi.app.scan.SurveyTally.SessionDevices,
        /** For a stored recording: when it ended, and the file name kind. */
        endedAtMs: Long? = null,
        fileKind: String = "scan",
    ): File = withContext(Dispatchers.IO) {
        val generated = now()
        val survey = state.survey
        val positions = state.passPositions
        val doc = ReportPdf("Scan report", "Scanning session", "whyfi · scan · generated $generated")
        val last = track.lastOrNull() ?: positions.lastOrNull()
        doc.keyValues(listOf(
            "Session" to ReportFormat.period(survey.startedAtMs, endedAtMs ?: System.currentTimeMillis()),
            "Passes" to "${survey.passCount} this session · ${state.completedScanCount} completed",
            "Public IP" to publicIpLine(state),
            "Last position" to (last?.let { "%.6f, %.6f".format(Locale.US, it.lat, it.lng) +
                (it.accuracyM?.let { a -> " · ±%.0f m · ${it.provider}".format(Locale.US, a) } ?: "") } ?: "no fix"),
            "Report generated" to generated,
        ))
        doc.statTiles(ScanReportContent.stats(survey, state.publicIp, state.scanOptions))

        val path = track.ifEmpty { positions }
        val markers = positions.lastOrNull()?.let { listOf(MonitorReportContent.MapMarker(1, "Last pass", it.lat, it.lng, it.accuracyM ?: 0.0)) }.orEmpty()
        // Only the radios picked in "What to scan" are reported.
        val asked = state.scanOptions
        val satellites = if (!asked.includeGnss) emptyList() else ScanDiff.rowsFor(RadioKind.SATELLITE, state.latestPass, state.previousPass)
        val sections = Sections()
        sections.add("Map", path.isNotEmpty()) {
            doc.figure(330f, "The phone's path (blue) over ${positions.size} pass positions; marker 1 is the last pass, its ring the fix accuracy.") { canvas, area ->
                MonitorTileMap.drawOverview(context, canvas, area, route(path), markers)
            }
        }
        sections.add("Location accuracy", path.isNotEmpty()) {
            doc.statTiles(GpsReportContent.stats(path, satellites).take(5))
            doc.table(GpsReportContent.providersTable(path))
        }
        sections.add("WiFi access points", asked.includeWifi && devices.wifi.isNotEmpty()) { doc.table(ScanReportContent.sessionTable(RadioKind.WIFI, devices.wifi, state.catalogLabels)) }
        sections.add("Cell towers", asked.includeCellular && devices.cellular.isNotEmpty()) { doc.table(ScanReportContent.sessionTable(RadioKind.CELLULAR, devices.cellular)) }
        sections.add("Bluetooth devices", asked.includeBle && devices.ble.isNotEmpty()) { doc.table(ScanReportContent.sessionTable(RadioKind.BLE, devices.ble, state.catalogLabels)) }
        sections.add("Satellites in the last pass", satellites.isNotEmpty()) { doc.table(OverviewReportContent.passTable(RadioKind.SATELLITE, satellites)) }
        val lan = state.lanDevices.isNotEmpty()
        sections.add("LAN devices (last sweep)", lan) { doc.table(LanReportContent.devicesTable(state.lanDevices)) }
        doc.subheading("Contents")
        doc.bullets(sections.contents(listOfNotNull(
            if (positions.isNotEmpty()) "Appendix A  Pass positions" else null,
            "Appendix ${if (positions.isNotEmpty()) "B" else "A"}  Notes",
        )), muted = false)
        sections.render(doc)
        doc.pageBreak()
        var notes = "A"
        if (positions.isNotEmpty()) {
            doc.heading("A", "Appendix A · Pass positions")
            doc.table(GpsReportContent.trackTable(positions, ReportFormat.clock(positions.map { it.atMs })))
            notes = "B"
        }
        doc.heading(notes, "Appendix $notes · Notes")
        doc.bullets(listOf(
            "Each device is listed once with the strongest reading this session; every pass is kept in the mission on the phone (Missions → Share) and, when uploaded, in the web app.",
            "Bluetooth devices rotate their MAC address, so one device can appear several times.",
            "The public IP comes from ident.me and is what the internet saw at that time; it changes with the network.",
            "Positions use GPS first, then fused, then network fixes; accuracy is Android's 68 % radius.",
            "Map tiles © OpenStreetMap contributors.",
        ), muted = false)
        write(doc, file(context, fileKind))
    }

    /** WiFi, cellular or BLE: the last pass from the detail screen. */
    suspend fun radio(
        context: Context,
        kind: RadioKind,
        state: ScanUiState,
        track: List<TrackPoint>,
        bleInfo: Map<String, BleDeviceInfo.Info>,
    ): File = withContext(Dispatchers.IO) {
        val generated = now()
        val rows = ScanDiff.rowsFor(kind, state.latestPass, state.previousPass)
        val pass = state.latestPass
        val raw = (state.previousPass?.bleObservations.orEmpty() + pass?.bleObservations.orEmpty()).associateBy { it.bleMac }
        val summaries = if (kind != RadioKind.BLE) emptyMap() else rows.associate { row ->
            val i = bleInfo[row.key]
            val dto = raw[row.key]
            row.key to BleDeviceSummary(
                vendor = i?.vendor ?: "–", vendorSource = i?.vendorSource.orEmpty(),
                services = i?.services?.joinToString(", ").orEmpty(), addressType = i?.addressType ?: "–",
                connectable = if (i?.connectable == true) "yes" else "no", txPower = i?.txPower?.let { "$it dBm" } ?: "–",
                raw = dto?.let { (it.manufacturerRecords.ifEmpty { listOfNotNull(it.manufacturerData.ifBlank { null }) } + it.serviceData).joinToString("\n") }.orEmpty(),
            )
        }
        val title = "${kind.label} report"
        val doc = ReportPdf(title, "Last scan pass", "whyfi · ${kind.label} · generated $generated")
        doc.keyValues(listOf(
            "Pass started" to (pass?.startedAt?.let { ReportFormat.isoLocal(it) } ?: "none"),
            "Location" to (pass?.latitude?.let { "%.6f, %.6f".format(Locale.US, it, pass.longitude ?: 0.0) +
                (pass.locationAccuracyMeters?.let { a -> " · ±%.0f m".format(Locale.US, a) } ?: "") } ?: "no fix"),
            "Report generated" to generated,
        ))
        doc.statTiles(RadioReportContent.stats(kind, rows,
            if (kind == RadioKind.BLE) summaries.values.map { it.vendor }.filter { it != "–" }.distinct().size else null))
        doc.subheading("Contents")
        doc.bullets(listOfNotNull("1  Map", "2  Devices", if (kind == RadioKind.BLE) "3  Vendors" else null,
            if (kind == RadioKind.BLE) "Appendix A  Advertisement details" else null, "Appendix ${if (kind == RadioKind.BLE) "B" else "A"}  Notes"), muted = false)

        doc.heading("1", "Map")
        val marker = pass?.latitude?.let { lat -> pass.longitude?.let { lng ->
            MonitorReportContent.MapMarker(1, "Pass", lat, lng, (pass.locationAccuracyMeters ?: 0f).toDouble())
        } }
        if (marker == null && track.isEmpty()) doc.paragraph("No location fix was recorded for this pass.", muted = true)
        else doc.figure(300f, "Marker 1 is where the pass was taken, its ring the fix accuracy; blue is the phone's path this session.") { canvas, area ->
            MonitorTileMap.drawOverview(context, canvas, area, route(track), listOfNotNull(marker))
        }

        doc.heading("2", "Devices")
        doc.table(if (kind == RadioKind.BLE) RadioReportContent.bleTable(rows, summaries) else OverviewReportContent.passTable(kind, rows, state.catalogLabels))
        var notes = "A"
        if (kind == RadioKind.BLE) {
            doc.heading("3", "Vendors")
            doc.table(RadioReportContent.vendorsTable(summaries.values))
            doc.pageBreak()
            doc.heading("A", "Appendix A · Advertisement details")
            doc.table(RadioReportContent.bleDetailsTable(summaries))
            notes = "B"
        }
        doc.heading(notes, "Appendix $notes · Notes")
        doc.bullets(when (kind) {
            RadioKind.BLE -> listOf(
                "Vendors come from the Fieldwatch signature catalog (matched by the whyfi server: vendor UUIDs, name patterns), else the Bluetooth SIG company identifier in manufacturer data, else a vendor's registered service UUID, else the MAC prefix (only meaningful for a public address). Catalog labels are pattern matches, not identifications.",
                "Most phones and wearables use rotating private addresses, so one device can appear under several MACs.",
                "Android does not report whether an address is public or random; the address column is read from the MAC's top bits.",
            )
            RadioKind.CELLULAR -> listOf(
                "Neighbouring cells often report only partial identity; those rows show what the modem gave.",
                "Signal is what this phone's modem measured; it depends on the band and the phone.",
            )
            else -> listOf(
                "Hidden networks are listed by BSSID; one access point often broadcasts several BSSIDs.",
                "Signal is what this phone heard; it depends on its antenna, orientation and surroundings.",
            )
        } + "Map tiles © OpenStreetMap contributors.", muted = false)
        write(doc, file(context, kind.name.lowercase(Locale.ROOT)))
    }

    /** Opens [file] in the default PDF viewer; returns an error message, or null. */
    /** The scan report for a stored mission, rebuilt from its passes. The
     * Scan tab's report button uses this too (for the newest mission), so
     * both give the same report and it survives an app restart (the live
     * session tally doesn't). [live] and [track] add what only the running
     * app has for the current mission: the phone's location path, the LAN
     * sweep and the public IP. [asked] limits it to the radios ticked in
     * "What to scan"; null: the radios the passes actually contain. */
    suspend fun recording(
        context: Context,
        recording: com.whyfi.app.data.local.RecordingSummary,
        passes: List<com.whyfi.app.data.remote.ScanSessionUploadRequest>,
        catalogLabels: Map<String, String>,
        track: List<TrackPoint> = emptyList(),
        live: ScanUiState? = null,
        asked: com.whyfi.app.scan.ScanOptions? = null,
    ): File = withContext(Dispatchers.IO) {
        val radioPasses = passes.filter { it.lanObservations.isEmpty() && it.ftmObservations.isEmpty() }
        // First/last seen from each pass's own time, not the report's.
        var passMs = recording.startedAtMs
        val tally = com.whyfi.app.scan.SurveyTally { passMs }
        radioPasses.forEach {
            passMs = com.whyfi.app.scan.RecordingFormat.epochMs(it.startedAt) ?: passMs
            tally.beginPass()
            tally.recordWifi(it.wifiObservations); tally.recordCellular(it.cellObservations)
            tally.recordBle(it.bleObservations); tally.recordSatellite(it.satelliteObservations)
        }
        val positions = passes.mapNotNull { p ->
            val lat = p.latitude ?: return@mapNotNull null
            val lng = p.longitude ?: return@mapNotNull null
            TrackPoint(com.whyfi.app.scan.RecordingFormat.epochMs(p.completedAt) ?: recording.startedAtMs, lat, lng,
                p.locationAccuracyMeters?.toDouble(), p.locationProvider.ifBlank { "unknown" })
        }
        val until = recording.endedAtMs ?: Long.MAX_VALUE
        val path = track.filter { it.atMs in recording.startedAtMs..until }
        val radios = asked ?: com.whyfi.app.scan.ScanOptions(
            includeWifi = radioPasses.any { it.wifiObservations.isNotEmpty() },
            includeCellular = radioPasses.any { it.cellObservations.isNotEmpty() },
            includeBle = radioPasses.any { it.bleObservations.isNotEmpty() },
            includeGnss = radioPasses.any { it.satelliteObservations.isNotEmpty() },
        )
        val state = ScanUiState(
            scanOptions = radios,
            latestPass = radioPasses.lastOrNull(),
            previousPass = radioPasses.dropLast(1).lastOrNull(),
            completedScanCount = radioPasses.size,
            survey = tally.snapshot().copy(startedAtMs = recording.startedAtMs),
            passPositions = positions,
            publicIp = recording.publicIp ?: live?.publicIp,
            publicIpAtMs = if (recording.publicIp == null && live?.publicIp != null) live.publicIpAtMs else recording.endedAtMs ?: recording.startedAtMs,
            lanDevices = passes.lastOrNull { it.lanObservations.isNotEmpty() }?.lanObservations
                ?: live?.lanDevices.orEmpty(),
            // From the recording's own passes, so old recordings get labels too.
            catalogLabels = catalogLabels + (com.whyfi.app.signatures.LocalSignatures.catalog(context)
                ?.let { cat -> com.whyfi.app.signatures.LocalSignatures.labels(cat, passes).mapNotNull { (k, v) -> v?.let { k to it } }.toMap() }
                .orEmpty()),
        )
        scan(context, state, path, tally.devices(), endedAtMs = recording.endedAtMs, fileKind = "recording")
    }

    /** Shares a file (PDF report or a recording's raw JSON) through the chooser. */
    fun share(context: Context, file: File, mime: String): String? = try {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Share mission").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    } catch (e: Exception) {
        "Could not share: ${e.message}"
    }

    /** A recording's passes as one JSON array (the upload format), under reports/. */
    suspend fun exportJson(context: Context, recording: com.whyfi.app.data.local.RecordingSummary, json: String): File = withContext(Dispatchers.IO) {
        val dir = File(context.getExternalFilesDir(null) ?: throw IOException("No app storage available"), "reports").apply { mkdirs() }
        dir.listFiles { f -> f.name.startsWith("whyfi-recording-") && f.name.endsWith(".json") }?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(recording.startedAtMs))
        File(dir, "whyfi-recording-$stamp.json").apply { writeText(json) }
    }

    fun open(context: Context, file: File): String? = try {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Open report").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    } catch (_: android.content.ActivityNotFoundException) {
        "No PDF viewer installed."
    } catch (e: Exception) {
        "Could not open the report: ${e.message}"
    }
}
