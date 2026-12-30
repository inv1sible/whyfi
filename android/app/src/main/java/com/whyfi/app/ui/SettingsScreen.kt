package com.whyfi.app.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whyfi.app.BuildConfig
import com.whyfi.app.data.SettingsRepository
import com.whyfi.app.update.AppUpdateSettings
import com.whyfi.app.data.ThemePreference
import com.whyfi.app.diagnostics.CrashLogReader
import com.whyfi.app.diagnostics.CrashReportSender
import com.whyfi.app.permissions.PermissionHelper
import com.whyfi.app.scan.ScanForegroundService
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import org.json.JSONObject

// Mirrors SETUP_QR_PREFIX in frontend/src/pages/settings/SensorsTab.tsx —
// change one, change both. Lets a scan tell "this is a whyfi setup code"
// apart from an arbitrary QR code before it tries to parse JSON out of it.
private const val SETUP_QR_PREFIX = "whyfi-setup:"

@Composable
fun SettingsScreen(
    settingsRepository: SettingsRepository,
    themePreference: ThemePreference,
    onThemePreferenceChange: (ThemePreference) -> Unit,
    service: ScanForegroundService?,
) {
    val serverConfigured = rememberServerConfigured()
    var savedMessage by remember { mutableStateOf<String?>(null) }
    var quotaMb by remember { mutableStateOf(settingsRepository.outboxQuotaMb.toString()) }
    var adaptiveScan by remember { mutableStateOf(settingsRepository.adaptiveScanEnabled) }
    var stationaryInterval by remember { mutableStateOf(settingsRepository.stationaryIntervalSeconds.toString()) }
    var walkingInterval by remember { mutableStateOf(settingsRepository.walkingIntervalSeconds.toString()) }
    var drivingInterval by remember { mutableStateOf(settingsRepository.drivingIntervalSeconds.toString()) }
    val outboxUsage = rememberOutboxUsage(quotaMb.toIntOrNull() ?: settingsRepository.outboxQuotaMb)

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var remoteControlOn by remember { mutableStateOf(settingsRepository.remoteControlEnabled) }
    val permissionsGranted = PermissionHelper.hasAllRequiredPermissions(context)

    Column(
        // Scrollable: this screen has outgrown a single phone height.
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsHeader(themePreference, onThemePreferenceChange)


        AppUpdateSettings(settingsRepository)

        // -- Location source --
        SettingsSection("Location source", "Best fresh fix per scan: GPS, network, fused") {
                Text(
                    "While scanning, whyfi keeps GPS, network and Android's fused location (API 31+) " +
                        "running and gives each scan the best fresh fix: within 75 m and 30 s, with " +
                        "implausible jumps rejected. A scan with no such fix gets no position rather " +
                        "than a stale one. GPS stays on while scanning, which costs battery.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }

        // -- Remote control -- (server only: hidden when standalone)
        if (serverConfigured) SettingsSection("Remote control", if (remoteControlOn) "On: the web UI drives scanning" else "Off") {
                Text(
                    "Lets whyfi in your browser start and stop scanning on this phone, and set how often it scans. " +
                        "The phone checks in with the backend every few seconds and does what it's told — Android " +
                        "doesn't allow a server to wake a phone's scanner, so the app has to stay running, which means " +
                        "a permanent notification and extra battery use. After a reboot or force-stop, come back here " +
                        "to switch it on again.",
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(
                        checked = remoteControlOn,
                        enabled = permissionsGranted && service != null,
                        onCheckedChange = { wanted ->
                            if (wanted) ScanForegroundService.start(context)
                            service?.setRemoteControlEnabled(wanted)
                            remoteControlOn = wanted
                        },
                    )
                    Text(if (remoteControlOn) "On — obeying the backend" else "Off")
                }
                if (!permissionsGranted) {
                    Text(
                        "Grant scanning permissions on the Scan tab first.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (remoteControlOn) {
                    // Vendor battery managers (Samsung, Xiaomi, OnePlus…) kill even
                    // foreground services; without an exemption the agent quietly
                    // dies overnight and the web UI just shows the phone as offline.
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }) {
                        Text("Exempt whyfi from battery optimisation")
                    }
                }
        }

        ServerConnectionSection(settingsRepository)


        // -- Scan cadence --
        SettingsSection("Scan cadence", if (adaptiveScan) "Follows movement: $stationaryInterval / $walkingInterval / $drivingInterval s" else "One fixed interval") {
                Text(
                    "A phone sitting on a desk keeps re-scanning the same airwaves; a phone in a car covers new " +
                        "ground every second. With this on, the scanner picks its interval from how the phone is " +
                        "actually moving — which is where most of the battery saving is.",
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(
                        checked = adaptiveScan,
                        onCheckedChange = {
                            adaptiveScan = it
                            settingsRepository.adaptiveScanEnabled = it
                        },
                    )
                    Text(if (adaptiveScan) "On — interval follows movement" else "Off — one fixed interval")
                }

                if (adaptiveScan) {
                    IntervalField("Stationary (seconds)", stationaryInterval) { stationaryInterval = it }
                    IntervalField("Walking (seconds)", walkingInterval) { walkingInterval = it }
                    IntervalField("Driving (seconds)", drivingInterval) { drivingInterval = it }
                    Text(
                        "30 seconds is the practical floor while WiFi is included — Android allows 4 WiFi scans " +
                            "per 2 minutes, so a shorter interval produces no extra scans. Movement is detected " +
                            "with the phone's motion sensors; speed (to tell walking from driving) comes from the " +
                            "positions each scan already records, so nothing extra wakes the GPS.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = {
                            val stationary = stationaryInterval.toIntOrNull()
                            val walking = walkingInterval.toIntOrNull()
                            val driving = drivingInterval.toIntOrNull()
                            if (stationary == null || walking == null || driving == null ||
                                listOf(stationary, walking, driving).any { it < SettingsRepository.MIN_INTERVAL_SECONDS }
                            ) {
                                savedMessage = "Each interval must be at least ${SettingsRepository.MIN_INTERVAL_SECONDS} seconds."
                            } else {
                                settingsRepository.stationaryIntervalSeconds = stationary
                                settingsRepository.walkingIntervalSeconds = walking
                                settingsRepository.drivingIntervalSeconds = driving
                                // Read back: the setters clamp, so show what was stored.
                                stationaryInterval = settingsRepository.stationaryIntervalSeconds.toString()
                                walkingInterval = settingsRepository.walkingIntervalSeconds.toString()
                                drivingInterval = settingsRepository.drivingIntervalSeconds.toString()
                                savedMessage = "Scan cadence saved."
                            }
                        },
                    ) {
                        Text("Save scan cadence")
                    }
                    if (remoteControlOn) {
                        Text(
                            "Remote control is on, so these are driven from the web UI — whatever you set here " +
                                "will be replaced by the backend's values on the next check-in.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                savedMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }

        // -- Offline storage --
        SettingsSection("Storage on this phone", "Using $outboxUsage") {
                Text(
                    "Every scan is kept on the phone as a mission (Scan → 🎯 Missions), with or without a server. " +
                        "When this limit is reached, missions that are already uploaded are removed first, oldest " +
                        "first. Missions that aren't uploaded are never removed automatically; the Missions " +
                        "screen warns instead. A scan pass is roughly 5–30 KB depending on how many networks and " +
                        "devices are around.",
                )
                Text("Currently using $outboxUsage", style = MaterialTheme.typography.bodyMedium)

                OutlinedTextField(
                    value = quotaMb,
                    onValueChange = { quotaMb = it.filter(Char::isDigit) },
                    label = { Text("Storage limit (MB)") },
                    modifier = Modifier.fillMaxWidth(),
                )

                Button(
                    onClick = {
                        val parsed = quotaMb.toIntOrNull()
                        if (parsed == null || parsed < SettingsRepository.MIN_OUTBOX_QUOTA_MB) {
                            savedMessage = "Storage limit must be at least ${SettingsRepository.MIN_OUTBOX_QUOTA_MB} MB."
                        } else {
                            settingsRepository.outboxQuotaMb = parsed
                            // Read back, since the setter clamps to the allowed range.
                            quotaMb = settingsRepository.outboxQuotaMb.toString()
                            savedMessage = "Storage limit saved."
                            // A lower limit applies now, not at the next scan.
                            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                runCatching { com.whyfi.app.data.local.RecordingStore(context.applicationContext).enforceLimit() }
                            }
                        }
                    },
                ) {
                    Text("Save storage limit")
                }
                savedMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }

        // -- 🔑 Lucky shot --
        LuckyShotSection(settingsRepository)

        CrashLogSection()
        ScanLogSection()
    }
}

/** 🔑 Lucky-shot wordlist management (handshake harvest). The built-in list
 *  ships in assets/luckyshot_wordlist.txt; these words are tried after it
 *  and after the SSID-derived mutations. */
@Composable
private fun LuckyShotSection(settingsRepository: SettingsRepository) {
    val context = LocalContext.current
    var userWords by remember { mutableStateOf(settingsRepository.luckyShotUserWords) }
    var saved by remember { mutableStateOf<String?>(null) }
    val builtinCount = remember {
        runCatching {
            context.assets.open("luckyshot_wordlist.txt").bufferedReader().readLines()
                .count { it.isNotBlank() }
        }.getOrDefault(0)
    }
    SettingsSection(
        "🔑 Lucky shot",
        "Password guesses for captured handshakes · built-in $builtinCount + yours",
    ) {
        Text(
            "When Net ops shows a 🔑 on a device, its Wi-Fi handshake was captured and can be " +
                "cracked offline (a lucky shot, wifite-style). The phone tries the built-in " +
                "wordlist, then the words below, then guesses derived from the network's name. " +
                "One word per line; nothing is sent to the server.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = userWords,
            onValueChange = { userWords = it },
            label = { Text("Your words (one per line)") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
        )
        Button(onClick = {
            settingsRepository.luckyShotUserWords = userWords
            saved = "Saved."
        }) {
            Text("Save words")
        }
        saved?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Human-readable size of whatever is currently queued for upload, against
 * the configured budget. The read itself is shared with the Dashboard —
 * see [rememberOutboxStatus]. */
@Composable
private fun rememberOutboxUsage(quotaMb: Int): String {
    val status = rememberOutboxStatus(quotaMb) ?: return "…"
    val plural = if (status.count == 1) "" else "s"
    return "${formatBytes(status.bytes)} of $quotaMb MB" +
        if (status.serverConfigured) " (${status.count} scan$plural waiting to upload)" else ""
}

/** A settings card folded to its title and a one-line summary; tap to open.
 * Shared by the phone's Settings and the USB adapter's Settings tab. */
@Composable
fun SettingsSection(title: String, summary: String, content: @Composable () -> Unit) {
    var expanded by rememberSaveable(title) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(if (expanded) "▴" else "▾", style = MaterialTheme.typography.titleMedium)
            }
            if (expanded) content()
        }
    }
}

@Composable
private fun IntervalField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter(Char::isDigit)) },
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ThemeOption(
    label: String,
    value: ThemePreference,
    current: ThemePreference,
    onSelect: (ThemePreference) -> Unit,
) {
    FilterChip(selected = current == value, onClick = { onSelect(value) }, label = { Text(label) })
}

/** Lines of the step log sent with "Send scan log": several passes' worth. */
private const val TRACE_SEND_LINES = SCAN_LOG_SEND_LINES

/** A long log folded to [collapsedLines] lines (its start, or its end when
 * [fromEnd]) with a toggle to show all of it. */
@Composable
internal fun CollapsibleLog(text: String, collapsedLines: Int, fromEnd: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    // Wrap or one line per entry with sideways scrolling (user, 2026-12-21).
    var wrap by rememberSaveable { mutableStateOf(true) }
    val lines = remember(text) { text.lines() }
    val hidden = lines.size - collapsedLines
    val shown = when {
        expanded || hidden <= 0 -> text
        fromEnd -> "… $hidden earlier lines\n" + lines.takeLast(collapsedLines).joinToString("\n")
        else -> lines.take(collapsedLines).joinToString("\n") + "\n… $hidden more lines"
    }
    SelectionContainer {
        Text(shown, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, softWrap = wrap,
            modifier = if (wrap) Modifier else Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()))
    }
    Row {
        if (hidden > 0) TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Show less" else "Show all ${lines.size} lines")
        }
        TextButton(onClick = { wrap = !wrap }) { Text(if (wrap) "No wrap" else "Wrap") }
    }
}

/** The version line and the theme choice, at the top of both workspaces'
 * Settings (user, 2026-12-21: harmonize phone and USB settings). */
@Composable
fun SettingsHeader(themePreference: ThemePreference, onThemePreferenceChange: (ThemePreference) -> Unit) {
    // Compact: one line per section, details on tap (SettingsSection).
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SelectionContainer {
            Text("whyfi ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f))
        }
        ThemeOption("System", ThemePreference.SYSTEM, themePreference, onThemePreferenceChange)
        ThemeOption("Light", ThemePreference.LIGHT, themePreference, onThemePreferenceChange)
        ThemeOption("Dark", ThemePreference.DARK, themePreference, onThemePreferenceChange)
    }
}

/** Server connection by QR code, pasted setup code or by hand; shared by
 * both workspaces' Settings. */
@Composable
fun ServerConnectionSection(settingsRepository: SettingsRepository) {
    val serverConfigured = rememberServerConfigured()
    // Pre-filled from the build (WHYFI_PUBLIC_URL) if nothing's saved yet;
    // never pre-filled with a token; see MEMORY.md.
    var backendUrl by remember {
        mutableStateOf(settingsRepository.backendUrl ?: BuildConfig.DEFAULT_BACKEND_URL)
    }
    var token by remember { mutableStateOf(settingsRepository.sensorToken ?: "") }
    var savedMessage by remember { mutableStateOf<String?>(null) }
    SettingsSection(if (serverConfigured) "Server connection" else "Connect to a server (optional)", if (serverConfigured) "Connected to ${android.net.Uri.parse(backendUrl).host ?: backendUrl}" else "Not connected: whyfi works on its own") {
            Text(
                "whyfi works on its own: scans, labels, reports and missions all stay on this phone. Connecting your " +
                    "self-hosted whyfi server adds the web map, history across devices, better Track estimates and remote control. " +
                    "Scan the setup QR code from Settings → Sensors in whyfi in your browser.",
                style = MaterialTheme.typography.bodySmall,
            )

            val qrScanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
                val raw = result.contents
                when {
                    raw == null -> Unit // user backed out of the scanner; nothing to report
                    !raw.startsWith(SETUP_QR_PREFIX) -> savedMessage = "That QR code isn't a whyfi setup code."
                    else -> runCatching {
                        val payload = JSONObject(raw.removePrefix(SETUP_QR_PREFIX))
                        val newBackend = payload.getString("backend")
                        val newToken = payload.getString("token")
                        val name = payload.optString("name", "")
                        backendUrl = newBackend
                        token = newToken
                        settingsRepository.backendUrl = newBackend
                        settingsRepository.sensorToken = newToken
                        savedMessage = if (name.isNotBlank()) "Configured for \"$name\" and saved." else "Configured and saved."
                    }.onFailure { e ->
                        savedMessage = "Could not read that QR code: ${e.message}"
                    }
                }
            }
            Button(onClick = {
                qrScanLauncher.launch(
                    ScanOptions()
                        .setPrompt("Scan the setup QR code from Settings → Sensors on the whyfi web UI")
                        .setBeepEnabled(false)
                        .setOrientationLocked(false),
                )
            }) {
                Text("Scan QR to configure")
            }

            // Paste alternative for devices without a camera (emulator)
            // or when copying the setup string from the web UI is easier.
            // Accepts the same whyfi-setup:{...} payload the QR encodes.
            var pasteField by remember { mutableStateOf("") }
            OutlinedTextField(
                value = pasteField,
                onValueChange = { pasteField = it },
                label = { Text("Or paste setup code") },
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = {
                val raw = pasteField.trim()
                when {
                    raw.isEmpty() -> savedMessage = "Paste a setup code first."
                    !raw.startsWith(SETUP_QR_PREFIX) -> savedMessage = "That isn't a whyfi setup code."
                    else -> runCatching {
                        val payload = JSONObject(raw.removePrefix(SETUP_QR_PREFIX))
                        val newBackend = payload.getString("backend")
                        val newToken = payload.getString("token")
                        val name = payload.optString("name", "")
                        backendUrl = newBackend
                        token = newToken
                        settingsRepository.backendUrl = newBackend
                        settingsRepository.sensorToken = newToken
                        pasteField = ""
                        savedMessage = if (name.isNotBlank()) "Configured for \"$name\" and saved." else "Configured and saved."
                    }.onFailure { e ->
                        savedMessage = "Could not read that setup code: ${e.message}"
                    }
                }
            }) {
                Text("Apply pasted code")
            }

            OutlinedTextField(
                value = backendUrl,
                onValueChange = { backendUrl = it },
                label = { Text("Backend URL (e.g. http://192.168.1.50:8000)") },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("Sensor token") },
                modifier = Modifier.fillMaxWidth(),
            )

            Button(onClick = {
                settingsRepository.backendUrl = backendUrl
                settingsRepository.sensorToken = token
                savedMessage = "Saved."
            }) {
                Text("Save")
            }

            savedMessage?.let { Text(it) }
    }
}

/** The crash log kept after a crash, to read and send; both workspaces. */
@Composable
fun CrashLogSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settingsRepository = remember { SettingsRepository(context.applicationContext) }
    val serverConfigured = rememberServerConfigured()
    SettingsSection("Crash log", if (remember { CrashLogReader.readCrashLog(context) } == null) "No crash recorded" else "A crash was recorded") {
            Text(
                "If whyfi crashes, the exception is written to this app's private storage before Android's normal " +
                    "crash handling takes over, so it can be read and sent from here afterward — no computer, adb, or " +
                    "root needed. Reviewed and acted on from the web UI's Crashes & logs page.",
            )

            var crashLogVersion by remember { mutableStateOf(0) }
            var crashLogMessage by remember { mutableStateOf<String?>(null) }
            var sendingCrashLog by remember { mutableStateOf(false) }
            val crashLogText = remember(crashLogVersion) { CrashLogReader.readCrashLog(context) }

            if (crashLogText == null) {
                Text("No crash recorded.", style = MaterialTheme.typography.bodyMedium)
            } else {
                // Header and exception line first; the full trace on demand.
                CollapsibleLog(crashLogText, collapsedLines = 6, fromEnd = false)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Crash reports go to your server: hidden when standalone.
                    if (serverConfigured) Button(
                        enabled = !sendingCrashLog,
                        onClick = {
                            val parsed = CrashLogReader.parse(crashLogText)
                            if (parsed == null) {
                                crashLogMessage = "Could not parse the crash log."
                            } else {
                                sendingCrashLog = true
                                crashLogMessage = null
                                scope.launch {
                                    try {
                                        crashLogMessage = CrashReportSender.send(
                                            settingsRepository.backendUrl ?: BuildConfig.DEFAULT_BACKEND_URL, settingsRepository.sensorToken ?: "", parsed.occurredAt, parsed.stackTrace,
                                            parsed.appVersion ?: CrashReportSender.unknownVersionLabel(),
                                        )
                                    } finally {
                                        sendingCrashLog = false
                                    }
                                }
                            }
                        },
                    ) {
                        Text(if (sendingCrashLog) "Sending…" else "Send to server")
                    }
                    TextButton(onClick = {
                        CrashLogReader.clearCrashLog(context)
                        crashLogVersion++
                        crashLogMessage = "Crash log cleared."
                    }) {
                        Text("Clear log")
                    }
                }
                crashLogMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
    }
}

/** The scan log (DiagnosticTrace): read, wrap, send; both workspaces. */
@Composable
fun ScanLogSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settingsRepository = remember { SettingsRepository(context.applicationContext) }
    val serverConfigured = rememberServerConfigured()
    SettingsSection("Scan log", "What scanning, the USB adapter and Hunt did, to send to the server") {
            // Hangs never reach the crash log: the step log shows how far
            // the last scan passes got and what they were waiting for.
            var traceVersion by remember { mutableStateOf(0) }
            var traceMessage by remember { mutableStateOf<String?>(null) }
            var sendingTrace by remember { mutableStateOf(false) }
            val traceTail = remember(traceVersion) {
                com.whyfi.app.diagnostics.DiagnosticTrace.tail(context, TRACE_SEND_LINES)
            }
            if (traceTail == null) {
                Text("Nothing logged yet.", style = MaterialTheme.typography.bodyMedium)
            } else {
                // Newest steps first matter most: collapsed shows the end.
                CollapsibleLog(traceTail, collapsedLines = 6, fromEnd = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (serverConfigured) Button(
                        enabled = !sendingTrace,
                        onClick = {
                            sendingTrace = true
                            traceMessage = null
                            scope.launch {
                                try {
                                    traceMessage = CrashReportSender.send(
                                        settingsRepository.backendUrl ?: BuildConfig.DEFAULT_BACKEND_URL,
                                        settingsRepository.sensorToken ?: "",
                                        com.whyfi.app.diagnostics.DiagnosticTrace.isoUtc(java.util.Date()),
                                        "Scan log — diagnostic report, not a crash\n\n" +
                                            (com.whyfi.app.diagnostics.DiagnosticTrace.tail(context, TRACE_SEND_LINES) ?: ""),
                                    )
                                } finally {
                                    sendingTrace = false
                                }
                            }
                        },
                    ) {
                        Text(if (sendingTrace) "Sending…" else "Send scan log")
                    }
                    TextButton(onClick = { traceVersion++ }) { Text("Refresh") }
                }
                traceMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }

    }
}
