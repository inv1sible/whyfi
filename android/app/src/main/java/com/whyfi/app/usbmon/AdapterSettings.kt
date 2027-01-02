package com.whyfi.app.usbmon

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.whyfi.app.BuildConfig
import com.whyfi.app.data.SettingsRepository
import com.whyfi.app.ui.SettingsSection
import com.whyfi.app.ui.SettingsHeader
import com.whyfi.app.ui.ServerConnectionSection
import com.whyfi.app.ui.CrashLogSection
import com.whyfi.app.ui.ScanLogSection
import com.whyfi.app.update.AppUpdateSettings

/** 🔑 Lucky-shot wordlist management (handshake harvest). The built-in list
 *  ships in assets/luckyshot_wordlist.txt; these words are tried after it
 *  and after the SSID-derived mutations. */
@Composable
internal fun LuckyShotSection(settingsRepository: SettingsRepository) {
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
        "Lucky shot",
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
        // The full built-in list (user 2026-12-31: "I would like to see
        // all entries of the wordlist").
        var showBuiltin by remember { mutableStateOf(false) }
        TextButton(onClick = { showBuiltin = true }) {
            Text("Show built-in list ($builtinCount entries)")
        }
        if (showBuiltin) AlertDialog(
            onDismissRequest = { showBuiltin = false },
            title = { Text("Built-in wordlist ($builtinCount)") },
            text = {
                // Lazy + instant search (user 2026-12-31): only matching
                // visible rows render.
                val entries = remember { runCatching {
                    context.assets.open("luckyshot_wordlist.txt").bufferedReader().readLines()
                }.getOrDefault(emptyList()) }
                var q by remember { mutableStateOf("") }
                Column {
                    OutlinedTextField(
                        value = q, onValueChange = { q = it },
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        placeholder = { Text("Search the built-in list…") },
                        singleLine = true,
                    )
                    val shown = if (q.isBlank()) entries else entries.filter { it.contains(q, ignoreCase = true) }
                    Text("${shown.size} of ${entries.size}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    androidx.compose.foundation.lazy.LazyColumn(
                        Modifier.heightIn(max = 380.dp)
                    ) {
                        items(shown.size) { i -> Text(shown[i], style = MaterialTheme.typography.bodySmall) }
                    }
                }
            },
            confirmButton = { TextButton({ showBuiltin = false }) { Text("Close") } },
        )
    }
}

/** Settings that only concern the external USB adapter, shown in the
 * adapter workspace's Settings tab, folded like the phone's (SettingsSection). */
@Composable
fun AdapterSettings(
    settingsRepository: SettingsRepository,
    themePreference: com.whyfi.app.data.ThemePreference,
    onThemePreferenceChange: (com.whyfi.app.data.ThemePreference) -> Unit,
) {
    // Same frame as the phone's Settings (user, 2026-12-21: harmonize):
    // version and theme, app update, server; then the adapter's own
    // sections; crash log and scan log last.
    SettingsHeader(themePreference, onThemePreferenceChange)
    AppUpdateSettings(settingsRepository)
    ServerConnectionSection(settingsRepository)

    var monitorTestPassed by remember { mutableStateOf(settingsRepository.monitorTestPassed) }
    var recordPcap by remember { mutableStateOf(settingsRepository.monitorRecordPcap) }
    var noisePatterns by remember { mutableStateOf(settingsRepository.monitorNoisePatterns) }
    var noiseMessage by remember { mutableStateOf<String?>(null) }

    SettingsSection("USB monitor test", if (monitorTestPassed) "Passed" else "Optional, not run yet") {
        run {
            Text(
                if (monitorTestPassed) "Passed: this phone has received frames from an adapter."
                else "Optional: checks that a plugged-in adapter delivers frames. Capture works without it.",
                style = MaterialTheme.typography.bodySmall,
            )
            // In the card itself (user, 2026-11-09), scrolling inside it.
            UsbMonitorTestDialog(
                settingsRepository.backendUrl ?: BuildConfig.DEFAULT_BACKEND_URL,
                settingsRepository.sensorToken ?: "",
                onDismiss = {},
                onSuccessfulTest = {
                    settingsRepository.monitorTestPassed = true
                    monitorTestPassed = true
                },
                inline = true,
            )
        }
    }

    val patternCount = noisePatterns.lines().count { it.isNotBlank() }
    LuckyShotSection(settingsRepository)
    SettingsSection("PCAP recording", if (recordPcap) "On — every capture is recorded (200 MB cap)" else "Off — no PCAP, no lucky shot") {
        Text("Captures record a PCAP by default — the lucky shot and Pixie-Dust need it, and the mission keeps the raw evidence. Turn it off to save storage; the change applies to the next capture.",
            style = MaterialTheme.typography.bodySmall)
        TextButton({
            recordPcap = !recordPcap
            settingsRepository.monitorRecordPcap = recordPcap
        }) { Text(if (recordPcap) "PCAP on" else "PCAP off") }
    }
    SettingsSection("Noise filter", if (patternCount == 0) "No patterns" else "$patternCount pattern${if (patternCount == 1) "" else "s"} for Live's Hide noise") {
        run {
            Text("Live's Hide noise button matches these case-insensitive patterns against device names, SSIDs, vendors, MACs and activity. One pattern per line. Favorites always remain visible. Raw captures and reports are unchanged.",
                style = MaterialTheme.typography.bodySmall)
            val validation = MonitorNoiseFilter.compile(noisePatterns)
            OutlinedTextField(value = noisePatterns, onValueChange = {
                noisePatterns = it
                noiseMessage = null
            }, label = { Text("Noise patterns (e.g. unknown device)") },
                minLines = 2, maxLines = 6, isError = validation.error != null,
                modifier = Modifier.fillMaxWidth())
            validation.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(onClick = {
                settingsRepository.monitorNoisePatterns = noisePatterns
                noiseMessage = "Noise patterns saved."
            }, enabled = validation.error == null) { Text("Save noise patterns") }
            noiseMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }

    var autoUpload by remember { mutableStateOf(settingsRepository.monitorAutoUpload) }
    // Moved out of the Net ops burger (user 2027-01-02: "to not overload").
    var coTravelAlerts by remember { mutableStateOf(settingsRepository.monitorCoTravelAlerts) }
    var threatsAlerts by remember { mutableStateOf(settingsRepository.monitorThreatsAlerts) }
    SettingsSection("Net ops alerts", if (coTravelAlerts || threatsAlerts) "On by default — only what you enabled is off" else "All off") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("🔔 With me alerts", Modifier.weight(1f))
            Switch(coTravelAlerts, { coTravelAlerts = it; settingsRepository.monitorCoTravelAlerts = it })
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("🔔 Threat alerts", Modifier.weight(1f))
            Switch(threatsAlerts, { threatsAlerts = it; settingsRepository.monitorThreatsAlerts = it })
        }
    }
    SettingsSection("Mission upload", if (!settingsRepository.isConfigured) "No server set" else if (autoUpload) "After every Stop" else "Manual") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Upload missions automatically after every Stop: the log on any network, the PCAP on Wi‑Fi. " +
                "The server adds the AP readings to its WiFi data (source \"<phone>_USB\"). Local files stay.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            Switch(autoUpload, { autoUpload = it; settingsRepository.monitorAutoUpload = it })
        }
    }

    CrashLogSection()
    ScanLogSection()
}
