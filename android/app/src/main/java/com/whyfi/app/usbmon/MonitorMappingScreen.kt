package com.whyfi.app.usbmon

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.whyfi.app.BuildConfig
import com.whyfi.app.scan.MonitorUiState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private data class MapMissionData(
    val path: String,
    val samples: List<MonitorGeoSample>,
    val targets: Set<String>,
    val labels: Map<String, String>,
    val events: List<MonitorMission.ReplayEvent>,
    val receiverFixes: List<MonitorReceiverFix>,
    val deviceSamples: List<MonitorGeoSample>,
)

internal data class MonitorLocationTarget(val mac: String, val label: String, val readings: Int)

/** Live local map while capturing, with access to retained mission logs. */
@Composable
internal fun MonitorMappingView(
    context: Context,
    state: MonitorUiState,
    favorites: Set<String>,
    hiddenAps: Set<String>,
    activeMissionId: String?,
    selectedMissionLogPath: String?,
    replayMission: MonitorReplayMission?,
    replayCutoffMs: Long,
    followReceiver: Boolean,
    selectedMac: String?,
    onTargetsChanged: (List<MonitorLocationTarget>) -> Unit,
    onSummaryChanged: (String) -> Unit,
    refreshToken: Int,
    recenterToken: Int,
    showGeoDetails: Boolean,
    onSelectAp: (String) -> Unit,
    onFavoriteAp: (String) -> Unit,
    modifier: Modifier = Modifier,
    onUserPan: () -> Unit = {},
    liveLocations: List<Location> = emptyList(),
    onLocationPermissionChanged: () -> Unit = {},
    layers: MonitorMapLayers = MonitorMapLayers(),
) {
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        onLocationPermissionChanged()
    }
    val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val permitted = fine || coarse
    var clockMs by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) { delay(2_000); clockMs = SystemClock.elapsedRealtime() }
    }
    val receiverFixes = (if (state.running) state.locationFixes else emptyList()) +
        liveLocations.map { fix ->
            MonitorLocationCandidate(fix.provider ?: "unknown", fix.elapsedRealtimeNanos / 1_000_000,
                fix.latitude, fix.longitude,
                if (fix.hasAccuracy() && fix.accuracy.isFinite() && fix.accuracy >= 0f)
                    fix.accuracy.toDouble() else 1_000.0,
                if (fix.hasSpeed() && fix.speed.isFinite() && fix.speed >= 0f)
                    fix.speed.toDouble() else 15.0)
        }
    val fixes = receiverFixes.groupBy { it.provider }.mapNotNull { (_, candidates) ->
        candidates.maxByOrNull { it.bootMs }
    }.sortedBy { it.provider }
    val rawReceiver = MonitorLocationPolicy.select(receiverFixes, clockMs)
    var liveAnchor by remember { mutableStateOf<MonitorLocationCandidate?>(null) }
    LaunchedEffect(rawReceiver?.fix?.bootMs, rawReceiver?.fix?.provider, selectedMissionLogPath) {
        liveAnchor = if (selectedMissionLogPath != null || rawReceiver == null) null
            else MonitorLocationPolicy.stabilize(liveAnchor, rawReceiver.fix)
    }
    val locationManager = remember(context) { context.getSystemService(Context.LOCATION_SERVICE) as LocationManager }
    val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER) +
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listOf(LocationManager.FUSED_PROVIDER) else emptyList()
    val providerStatus = providers.joinToString(" · ") { provider ->
        val enabled = runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false)
        "$provider ${if (enabled) "on" else "off"}"
    }
    val replay = selectedMissionLogPath != null
    val currentLog = remember(state.missionLogPath, activeMissionId) {
        state.missionLogPath?.let(::File) ?: activeMissionId?.let {
            File(context.getExternalFilesDir(null), "monitor-missions/$it/mission.jsonl")
        }
    }
    val log = if (replay) selectedMissionLogPath?.let(::File) else currentLog
    val logPath = log?.absolutePath
    var data by remember { mutableStateOf<MapMissionData?>(null) }
    LaunchedEffect(logPath, replay, state.running, refreshToken) {
        if (log == null || replay) {
            data = null
        } else {
            do {
                val loaded = withContext(Dispatchers.IO) {
                    if (!log.isFile) return@withContext null
                    val evidence = MonitorEvidence.read(log)
                    val names = evidence.inventoryAt().asSequence()
                        .map { device -> device.mac to (device.ssid.takeIf { it.isNotBlank() }
                            ?: device.wpsName.takeIf { it.isNotBlank() } ?: if (device.randomized) "randomized MAC" else "Device") }
                        .toMap() + evidence.labels
                    MapMissionData(log.absolutePath, evidence.samples, evidence.targets, names, evidence.events,
                        evidence.receiverFixes, evidence.radioSamples)
                }
                data = loaded
                if (state.running) delay(10_000)
            } while (state.running)
        }
    }
    val shown = if (replay) replayMission?.takeIf { it.log.absolutePath == logPath }?.let {
        MapMissionData(it.log.absolutePath, it.samples, it.targets, it.labels, it.events,
            it.receiverFixes, it.deviceSamples)
    } else data?.takeIf { it.path == logPath }
    val favoriteTargets = (if (replay) shown?.targets.orEmpty() else favorites) - hiddenAps
    val cutoffMs = replayCutoffMs
    val targets = (favoriteTargets + listOfNotNull(selectedMac)).sorted()
    val allApTargets = shown?.deviceSamples.orEmpty().asSequence()
        .filter { (!replay || it.atMs <= cutoffMs) && it.mac !in hiddenAps }
        .map { it.mac }.toSet()
    val apTargetMacs = shown?.deviceSamples.orEmpty().mapTo(mutableSetOf()) { it.mac }
    val estimateTargets = (targets + allApTargets).distinct()
    val mac = selectedMac?.takeIf { it in targets }
    val readings = remember(shown, replay, cutoffMs, selectedMac, hiddenAps) {
        val savedReadings = shown?.samples?.let { all ->
            all.filter { (!replay || it.atMs <= cutoffMs) && (it.mac !in hiddenAps || it.mac == selectedMac) }
        }.orEmpty()
        val apReadings = shown?.deviceSamples.orEmpty().filter { sample ->
            (sample.mac !in hiddenAps || sample.mac == selectedMac) &&
                (!replay || sample.atMs <= cutoffMs)
        }
        val apMacs = apReadings.mapTo(mutableSetOf()) { it.mac }
        savedReadings.filter { it.mac !in apMacs } + apReadings
    }
    val rawReceiverPath = shown?.receiverFixes?.let { all ->
        if (replay) all.filter { it.atMs <= cutoffMs } else all
    }.orEmpty()
    val receiverPath = remember(rawReceiverPath) { MonitorLocationPolicy.bestRoute(rawReceiverPath) }
    val locatedApCount = shown?.deviceSamples.orEmpty().asSequence()
        .filter { !replay || it.atMs <= cutoffMs }.map { it.mac }.distinct().count()
    val route = if (mac == null) readings else readings.filter { it.mac == mac }
    val replayReceiver = rawReceiverPath.lastOrNull()?.let { latest ->
        MonitorLocationPolicy.select(rawReceiverPath.map { it.candidate() },
            latest.bootMs + (cutoffMs - latest.atMs).coerceAtLeast(0))
    }?.let { MonitorLocationPolicy.displayAt(it, receiverPath.lastOrNull()?.candidate()) }
        ?: readings.takeIf { receiverPath.isEmpty() }?.maxByOrNull { it.atMs }?.let { sample ->
        MonitorSelectedLocation(
            MonitorLocationCandidate(sample.locationSource.ifBlank { "recorded" }, 0L,
                sample.lat, sample.lng, sample.gpsAccuracyM, sample.speedMps), sample.fixAgeMs,
            MonitorLocationPolicy.effectiveAccuracy(sample.gpsAccuracyM, sample.fixAgeMs, sample.speedMps),
        )
    }
    val hasMission = replay || activeMissionId != null || state.missionLogPath != null
    val mapReceiver = if (!hasMission) null else if (replay) replayReceiver else
        MonitorLocationPolicy.displayAt(rawReceiver, liveAnchor ?: receiverPath.lastOrNull()?.candidate())
    val liveLabels = state.devices.associate { (device, guess) -> device.mac to MonitorMission.deviceName(device, guess) }
    val displayLabels = estimateTargets.associateWith { target ->
        MonitorMission.displayTarget(target,
            if (replay) shown?.labels?.get(target) else liveLabels[target] ?: shown?.labels?.get(target))
    }
    val readingCounts = remember(readings) { readings.groupingBy { it.mac }.eachCount() }
    val targetOptions = targets.map { target ->
        MonitorLocationTarget(target, displayLabels[target].orEmpty(), readingCounts[target] ?: 0)
    }
    LaunchedEffect(targetOptions) { onTargetsChanged(targetOptions) }
    val estimateKey = remember(shown, cutoffMs, estimateTargets) { Any() }
    var estimated by remember { mutableStateOf<Pair<Any, Map<String, MonitorEstimate>>?>(null) }
    LaunchedEffect(estimateKey) {
        val calculated = withContext(Dispatchers.Default) {
            val byMac = readings.groupBy { it.mac }
            estimateTargets.mapNotNull { target ->
                MonitorLocalization.estimate(byMac[target].orEmpty())
                    ?.let { target to it }
            }.toMap()
        }
        estimated = estimateKey to calculated
    }
    val estimates = estimated?.takeIf { it.first == estimateKey }?.second.orEmpty()
    val visibleEstimates = if (mac == null) estimates else estimates.filterKeys { it == mac }
    val summary = if (replay) {
        "${if (mapReceiver?.held == true) "Position held · " else ""}$locatedApCount devices with positions · ${rawReceiverPath.size} receiver fixes"
    } else if (mapReceiver == null) {
        "No recent fix · $locatedApCount devices with positions"
    } else {
        "${mapReceiver.fix.provider} ±${mapReceiver.effectiveAccuracyM.toInt()} m${if (mapReceiver.held) " · position held" else ""} · $locatedApCount devices with positions"
    }
    LaunchedEffect(summary) { onSummaryChanged(summary) }

    // Edge to edge, like the phone's Mission map.
    Column(modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            if (mapReceiver != null || estimates.isNotEmpty() || receiverPath.isNotEmpty()) {
                MonitorLocationMap(mapReceiver, visibleEstimates, mac, route, displayLabels, Modifier.fillMaxSize(),
                    mapKey = logPath.orEmpty(), recenterToken = recenterToken.toString(),
                    focusToken = if (replay && followReceiver) replayCutoffMs.toString() else "",
                    followReceiver = followReceiver && mac == null,
                    layers = layers,
                    receiverPath = receiverPath, onUserPan = onUserPan, onEstimateTap = { tappedMac ->
                        if (tappedMac in apTargetMacs) {
                            onSelectAp(tappedMac)
                            if (tappedMac !in favorites) onFavoriteAp(tappedMac)
                        }
                    })
                if (mac != null && estimates[mac] == null && route.isEmpty()) {
                    Surface(Modifier.align(Alignment.TopCenter), tonalElevation = 4.dp) {
                        Text("No location readings for ${displayLabels[mac]} at this point.",
                            modifier = Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else {
                Text(when {
                    !hasMission -> "Location warms up in the background. Start, continue or replay a mission to populate the map."
                    replay && shown == null -> "Loading mission map…"
                    mac != null -> "No location readings for ${displayLabels[mac]} at this point."
                    else -> "No receiver location or device estimate available yet."
                }, style = MaterialTheme.typography.bodySmall)
            }
            com.whyfi.app.mission.MapDetailsPanel(showGeoDetails, Modifier.align(Alignment.TopCenter)) {
                GeoDetailsContent(context, fine, coarse, providerStatus, permitted, fixes, clockMs,
                    { permissionLauncher.launch(it) }, replay, replayReceiver, state, mac, route,
                    targets, estimates, displayLabels)
            }
        }
    }
}

@Composable
private fun GeoDetailsContent(
    context: Context,
    fine: Boolean, coarse: Boolean, providerStatus: String, permitted: Boolean,
    fixes: List<MonitorLocationCandidate>, clockMs: Long,
    requestPermission: (Array<String>) -> Unit,
    replay: Boolean, replayReceiver: MonitorSelectedLocation?, state: MonitorUiState,
    mac: String?, route: List<MonitorGeoSample>, targets: List<String>,
    estimates: Map<String, MonitorEstimate>, displayLabels: Map<String, String>,
) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (replay) {
                Text("Recorded receiver at selected time", style = MaterialTheme.typography.titleSmall)
                Text(replayReceiver?.let { selected ->
                    "${selected.fix.provider}: %.6f, %.6f · ±%.0f m · fix age %d s%s".format(
                        selected.fix.lat, selected.fix.lng, selected.effectiveAccuracyM, selected.ageMs / 1_000,
                        if (selected.held) " · position held within reported accuracy" else "")
                } ?: "No geotagged reading before this point.", style = MaterialTheme.typography.bodySmall)
            }
            // Shared with the phone's Mission map (mission/MapControls.kt).
            com.whyfi.app.mission.LocationFixList(context, fixes.map { fix ->
                com.whyfi.app.mission.FixInfo(fix.provider, fix.lat, fix.lng, fix.accuracyM, (clockMs - fix.bootMs).coerceAtLeast(0))
            }, { requestPermission(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) },
                staleAfterMs = MonitorLocationPolicy.MAX_FIX_AGE_MS)
            Text("app v${BuildConfig.VERSION_CODE}", style = MaterialTheme.typography.bodySmall)
            Text("Legend: blue = phone fixes, its path and measurements · teal = estimated device position · " +
                "circles = accuracy/uncertainty · cones = illustrative RSSI, not a bearing.", style = MaterialTheme.typography.bodySmall)
            if (!replay && (state.running || state.receiverFixCount > 0 || state.geoDiagnostics.radioReadings > 0)) {
                val diagnostics = state.geoDiagnostics
                Text("Capture location updates: ${if (state.locationUpdatesRegistered) "registered" else "unavailable"}",
                    style = MaterialTheme.typography.bodySmall)
                Text("Saved receiver fixes in this capture: ${state.receiverFixCount} (independent of favorites)",
                    style = MaterialTheme.typography.bodySmall)
                Text("Pinned devices heard: ${diagnostics.favoriteDevicesHeard} · without RSSI: ${diagnostics.favoriteWithoutRssi} · " +
                    "new signal readings: ${diagnostics.radioReadings} · saved: ${state.geoSamples} · " +
                    "awaiting fix: ${diagnostics.noMatchingFix} · no RSSI: ${diagnostics.missingRssi} · " +
                    "no channel: ${diagnostics.missingChannel} · limit: ${diagnostics.sampleCap}",
                    style = MaterialTheme.typography.bodySmall)
                Text(state.geoStatus, style = MaterialTheme.typography.bodySmall)
                Text("AP and client estimates also use saved radio snapshots; the counters above describe pinned live samples.",
                    style = MaterialTheme.typography.bodySmall)
            }
            if (mac != null && state.running && !replay) {
                val device = state.devices.firstOrNull { it.first.mac == mac }?.first
                val bootMs = device?.lastRssiBootMs
                val matchingFix = bootMs?.let { MonitorLocationPolicy.select(state.locationFixes, it) }
                Text(when {
                    device == null -> "$mac: no frames heard during this capture yet"
                    bootMs == null -> "$mac: heard, but no RSSI timestamp from adapter"
                    matchingFix == null -> "$mac: last RSSI ${((clockMs - bootMs) / 1_000).coerceAtLeast(0)} s ago; no Android fix within ${MonitorLocationPolicy.MAX_FIX_AGE_MS / 1_000} s of that reading"
                    else -> "$mac: last RSSI ${((clockMs - bootMs) / 1_000).coerceAtLeast(0)} s ago on channel ${device.lastRssiChannel}; matching ${matchingFix.fix.provider} fix ±${matchingFix.effectiveAccuracyM.toInt()} m"
                }, style = MaterialTheme.typography.bodySmall)
            }
            when {
                targets.isEmpty() -> Text(if (replay) "No pinned device in this mission."
                    else "Use All device estimates or star an AP/station to focus its recorded readings.",
                    style = MaterialTheme.typography.bodySmall)
                mac != null && route.isEmpty() -> Text("${displayLabels[mac]}: no location-tagged signal at this point in the timeline.",
                    style = MaterialTheme.typography.bodySmall)
                mac != null -> estimates[mac]?.let { estimate ->
                    Text("${displayLabels[mac]} estimate: %.6f, %.6f · uncertainty ≥ %.0f m%s".format(
                        estimate.lat, estimate.lng, estimate.uncertaintyM,
                        if (estimate.provisional) " · provisional" else ""),
                        style = MaterialTheme.typography.bodySmall)
                    Text(estimate.advice.take(2).joinToString(" "), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

/** Which device the USB map focuses on, as one line above the map like the
 * phone Mission's "Locate by" picker: the focus and its reading count, the
 * ⏱ Seen filter at the end. Replaced the chip bar under the map
 * (user, 2026-12-20: "move the select stuff above the map in a dropdown"). */
@Composable
internal fun MonitorMapTargetSelector(
    targets: List<MonitorLocationTarget>,
    selectedMac: String?,
    onSelect: (String?) -> Unit,
    seenWithinMin: Int,
    onSeenWithin: (Int) -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val current = targets.firstOrNull { it.mac == selectedMac }
    Row(modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth().clickable { expanded = true }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Show ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(current?.label ?: "All devices", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text(current?.let { " · ${it.readings} readings" }
                    ?: " · ${targets.size} pinned", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Text(if (expanded) " ▴" else " ▾", style = MaterialTheme.typography.bodyMedium)
            }
            DropdownMenu(expanded, { expanded = false }) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text("All devices" + if (current == null) "  ✓" else "")
                            Text("every estimate on the map", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    onClick = { expanded = false; onSelect(null) },
                )
                targets.forEach { target ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(target.label + if (target.mac == current?.mac) "  ✓" else "", maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text("${target.mac} · ${if (target.readings == 0) "no readings yet" else "${target.readings} readings"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        },
                        onClick = { expanded = false; onSelect(target.mac) },
                    )
                }
                if (targets.isEmpty()) DropdownMenuItem(
                    enabled = false,
                    text = { Text("Star an AP or station (☆) to focus it here.", style = MaterialTheme.typography.bodySmall) },
                    onClick = {},
                )
            }
        }
        trailing?.invoke()
        com.whyfi.app.mission.SeenFilterChip(seenWithinMin, null, onSeenWithin)
    }
}
