package com.whyfi.app.usbmon

import android.Manifest
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.location.Location
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.whyfi.app.data.SettingsRepository
import com.whyfi.app.scan.KickState
import com.whyfi.app.scan.MonitorUiState
import com.whyfi.app.scan.LocationSnapshot
import com.whyfi.app.scan.ScanForegroundService
import com.whyfi.app.ui.components.DataTable
import com.whyfi.app.ui.components.DataTableRow
import com.whyfi.app.ui.components.LeadingIcon
import com.whyfi.app.ui.components.MapCardIcon
import com.whyfi.app.ui.components.TableColumn
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Local receive session; completed missions can be uploaded explicitly.
 * [setup] is the adapter workspace's settings (USB test, noise filter),
 * shown in the Setup tab. Capture needs no prior USB monitor test. */
@Composable
fun MonitorScreen(
    service: ScanForegroundService?,
    settingsRepository: SettingsRepository,
    toggle: @Composable () -> Unit,
    setup: @Composable () -> Unit,
) {
    MonitorWorkspace(service, settingsRepository, toggle, setup)
}

/** What a capture is filtered to. The six device categories are grouped
 * under one Devices section (chips) rather than six top-level tabs. */
private enum class MonitorTab(val label: String) {
    MISSIONS("Missions"), NEARBY("Live"), MAPPING("Map"), ACCESS_POINTS("APs"), UNASSOCIATED("Unassociated"),
    IOT("IoT"), CAMERAS("Cameras"), PHONES_LAPTOPS("Phones / laptops"), CLIENTS("Other clients"), SETUP("Settings"), NET_OPS("Net ops"),
    CO_TRAVEL("👣 With me"), THREATS("⚠ Threats"),
}

private val DEVICE_CATEGORIES = listOf(
    MonitorTab.THREATS, MonitorTab.CO_TRAVEL, MonitorTab.ACCESS_POINTS, MonitorTab.UNASSOCIATED, MonitorTab.IOT,
    MonitorTab.CAMERAS, MonitorTab.PHONES_LAPTOPS, MonitorTab.CLIENTS,
)

/** The adapter workspace's top-level tabs, with emoji icons like the phone
 * workspace's tabs (no icon library dependency). */
private enum class MonitorSection(val label: String, val icon: String) {
    // Same tabs as the phone workspace where they match: Scan 🔍, Mission 🎯
    // (the map), Settings ⚙️. Saved missions are a sub view of Scan; Net ops
    // lists devices by category until it gets its own features.
    LIVE("Scan", "🔍"), MAP("Track", "🎯"), NET_OPS("Net ops", "🛰️"), SETUP("Settings", "⚙️"),
}

private fun sectionOf(tab: MonitorTab): MonitorSection = when (tab) {
    MonitorTab.NEARBY -> MonitorSection.LIVE
    MonitorTab.MAPPING -> MonitorSection.MAP
    MonitorTab.MISSIONS -> MonitorSection.LIVE
    MonitorTab.NET_OPS -> MonitorSection.NET_OPS
    MonitorTab.SETUP -> MonitorSection.SETUP
    in DEVICE_CATEGORIES -> MonitorSection.NET_OPS
    else -> MonitorSection.LIVE
}

private fun tabOf(section: MonitorSection): MonitorTab = when (section) {
    MonitorSection.LIVE -> MonitorTab.NEARBY
    MonitorSection.MAP -> MonitorTab.MAPPING
    MonitorSection.NET_OPS -> MonitorTab.NET_OPS
    MonitorSection.SETUP -> MonitorTab.SETUP
}

private enum class NearbySort { NEWEST, RSSI, LAST_SEEN }

@Composable
private fun MonitorWorkspace(
    service: ScanForegroundService?,
    settingsRepository: SettingsRepository,
    toggle: @Composable () -> Unit,
    setup: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Warm up location independently of capture and of which Monitor tab is visible.
    val lifecycleOwner = LocalLifecycleOwner.current
    var locationPermissionRevision by remember { mutableIntStateOf(0) }
    var foreground by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var liveLocations by remember { mutableStateOf<Map<String, Location>>(emptyMap()) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) locationPermissionRevision++
            if (event == Lifecycle.Event.ON_START) foreground = true
            if (event == Lifecycle.Event.ON_STOP) foreground = false
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(context, locationPermissionRevision, foreground) {
        liveLocations = LocationSnapshot.lastKnownCandidates(context).associateBy { it.provider ?: "unknown" }
        val subscription = if (!foreground) null else LocationSnapshot.requestUpdates(context, minDistanceM = 0f, includeFused = true) { fix ->
            val provider = fix.provider ?: "unknown"
            if ((liveLocations[provider]?.elapsedRealtimeNanos ?: 0L) < fix.elapsedRealtimeNanos)
                liveLocations = liveLocations + (provider to Location(fix))
        }
        onDispose { subscription?.close() }
    }
    val usbManager = remember { context.getSystemService(Context.USB_SERVICE) as UsbManager }
    val emptyState = remember { kotlinx.coroutines.flow.MutableStateFlow(MonitorUiState()) }
    val state by (service?.monitorState ?: emptyState).collectAsState()
    var usbDevices by rememberUsbDevices(usbManager)
    var selectedDevice by remember { mutableStateOf(usbDevices.firstOrNull()) }
    LaunchedEffect(usbDevices) {
        if (usbDevices.none { it.deviceId == selectedDevice?.deviceId })
            selectedDevice = usbDevices.firstOrNull()
    }
    val allChannels = remember { UsbMonitorNative.DEFAULT_CHANNELS.toSet() }
    var channels by remember { mutableStateOf(settingsRepository.monitorChannels.intersect(allChannels).ifEmpty { allChannels }) }
    var allMode by rememberSaveable { mutableStateOf(true) }
    var showChannels by rememberSaveable { mutableStateOf(false) }
    var showUsb by rememberSaveable { mutableStateOf(selectedDevice == null) }
    var showFavoriteCards by rememberSaveable { mutableStateOf(true) }
    var showUnassociatedCards by rememberSaveable { mutableStateOf(true) }
    var showApCards by rememberSaveable { mutableStateOf(true) }
    var favorites by remember { mutableStateOf(settingsRepository.monitorFavoriteMacs) }
    // Shared with whyfi phone's Wi‑Fi results (SettingsRepository.hiddenApKeys).
    val hiddenAps by settingsRepository.hiddenApKeys.collectAsState()
    var showHiddenAps by rememberSaveable { mutableStateOf(false) }
    var hideNoise by remember { mutableStateOf(settingsRepository.monitorHideNoise) }
    var seenWithinMin by remember { mutableIntStateOf(settingsRepository.monitorSeenWithinMin) }
    // 👣 With me: threshold, alerts, ignored devices (MonitorCoTravel).
    var coTravelMinPlaces by remember { mutableIntStateOf(settingsRepository.monitorCoTravelMinPlaces) }
    var coTravelAlerts by remember { mutableStateOf(settingsRepository.monitorCoTravelAlerts) }
    var coTravelIgnored by remember { mutableStateOf(settingsRepository.monitorCoTravelIgnored) }
    // ⚠ Threats: ignored senders (MonitorThreats; for evil twins also
    // "ssid:<name>" keys) and notification toggle (Phase 2).
    var threatsIgnored by remember { mutableStateOf(settingsRepository.monitorThreatsIgnored) }
    var threatsAlerts by remember { mutableStateOf(settingsRepository.monitorThreatsAlerts) }
    // Net ops' unified list: multi-select category filters (burger menu next
    // to the search line below the table) and that search line's query. Null
    // from the repository = never set → all; an empty set is a deliberate
    // empty focus and survives a restart (sentinel-stored).
    var netOpsFilters by remember {
        mutableStateOf(settingsRepository.monitorNetOpsFilters?.mapNotNull { name ->
            MonitorNetOpsFilter.Filter.entries.firstOrNull { it.name == name }
        }?.toSet() ?: MonitorNetOpsFilter.ALL)
    }
    var netOpsQuery by rememberSaveable { mutableStateOf("") }
    // 🔍 Live's query (Net ops has its own search line below the table).
    var searchQuery by rememberSaveable { mutableStateOf("") }
    // Kind focus is multi-select now (user, 2026-12-22: "more than one
    // button at a time"); empty = every kind.
    var focusedKinds by remember { mutableStateOf<Set<SniffedDevices.Kind>>(emptySet()) }
    // Track map: which position-estimation method the estimate runs under
    // (user, 2026-12-22: test different methods on the same capture).
    var estimateMethod by rememberSaveable { mutableStateOf(MonitorLocalization.Method.PATH_LOSS_27.name) }
    val localizationMethod = MonitorLocalization.Method.entries.firstOrNull { it.name == estimateMethod } ?: MonitorLocalization.Method.PATH_LOSS_27
    // ⚡ Which frames a kick sends, cycled by the chip on the Net ops search
    // line. Session state only, like the estimate method above — the chip
    // restarts a running kick live, so nothing is persisted (user 2026-12-22).
    var kickMode by rememberSaveable { mutableStateOf(MonitorKickMode.DEAUTH.name) }
    val kickModeNow = MonitorKickMode.entries.firstOrNull { it.name == kickMode } ?: MonitorKickMode.DEAUTH
    // Intensity (user, 2026-12-23): 1x / continuous / aggressive — session
    // state like the mode, cycled from the burger menu's Kick section.
    var kickIntensity by rememberSaveable { mutableStateOf(MonitorKickIntensity.CONTINUOUS.name) }
    val kickIntensityNow = MonitorKickIntensity.entries.firstOrNull { it.name == kickIntensity } ?: MonitorKickIntensity.CONTINUOUS
    var autoUpdate by rememberSaveable { mutableStateOf(true) }
    var sortName by rememberSaveable { mutableStateOf(NearbySort.RSSI.name) }
    val nearbySort = NearbySort.entries.firstOrNull { it.name == sortName } ?: NearbySort.RSSI
    var matchesFirst by rememberSaveable { mutableStateOf(false) }
    var netOpsSort by rememberSaveable { mutableStateOf(MonitorNetOpsFilter.Sort.NEWEST.name) }
    // The Net ops leading icon column, collapsed on tap (user 2027-01-02:
    // a small button at the very left, above the six icons).
    var netOpsIconsCollapsed by rememberSaveable { mutableStateOf(false) }
    // 🙈 Net ops shows hidden devices while on (burger chip, user 2026-12-31).
    var netOpsShowHidden by rememberSaveable { mutableStateOf(false) }
    var recordedDevices by remember { mutableStateOf<List<SniffedDevices.Device>>(emptyList()) }
    var restoredMissionId by remember { mutableStateOf<String?>(null) }
    var vendorTable by remember { mutableStateOf<OuiTable?>(null) }
    var displayDevices by remember { mutableStateOf(state.devices) }
    var displayMatches by remember { mutableStateOf<Set<String>>(emptySet()) }
    var starting by remember { mutableStateOf(false) }
    // Re-read when the Setup tab (the new PCAP toggle's home) is left, so a
    // Settings change is live at the next Start (review: stale cached state).
    var error by remember { mutableStateOf<String?>(null) }
    // Kept in settings too, so switching to the phone and back (or
    // reopening the app) comes back to the same tab.
    var selectedName by rememberSaveable { mutableStateOf(settingsRepository.monitorTab ?: MonitorTab.NEARBY.name) }
    // Re-read when the Setup tab (the new PCAP toggle's home) is left, so a
    // Settings change is live at the next Start (review: stale cached state).
    var recordPcap by remember(selectedName) { mutableStateOf(settingsRepository.monitorRecordPcap) }
    // Read again whenever the tab changes, so patterns edited in Settings
    // apply on coming back (remembered once, they waited for an app restart).
    val noisePatterns = remember(selectedName) { MonitorNoiseFilter.compile(settingsRepository.monitorNoisePatterns).patterns }
    var selectedMissionLogPath by remember { mutableStateOf<String?>(null) }
    var replayMission by remember { mutableStateOf<MonitorReplayMission?>(null) }
    var replayFraction by remember { mutableFloatStateOf(1f) }
    var settledFraction by remember { mutableFloatStateOf(1f) }
    var replayPlaying by remember { mutableStateOf(false) }
    var selectedLocationMac by remember { mutableStateOf<String?>(null) }
    var locationTargets by remember { mutableStateOf<List<MonitorLocationTarget>>(emptyList()) }
    var locationRefresh by remember { mutableIntStateOf(0) }
    var locationRecenter by remember { mutableIntStateOf(0) }
    var followMe by rememberSaveable { mutableStateOf(false) }
    var showLocationDetails by remember { mutableStateOf(false) }
    var mapAccuracy by rememberSaveable { mutableStateOf(true) }
    var mapCones by rememberSaveable { mutableStateOf(true) }
    var mapReadings by rememberSaveable { mutableStateOf(true) }
    var mapPath by rememberSaveable { mutableStateOf(true) }
    var locationSummary by remember { mutableStateOf("") }
    var missionRevision by remember { mutableIntStateOf(0) }
    var pendingReset by remember { mutableStateOf(false) }
    // The same as Reset, asked from the open mission's card in Missions.
    var closingFromMissions by remember { mutableStateOf(false) }
    var continuingMissionId by remember { mutableStateOf<String?>(null) }
    var continueError by remember { mutableStateOf<String?>(null) }
    var missions by remember { mutableStateOf<List<MonitorMission.Stored>>(emptyList()) }
    var missionsLoading by remember { mutableStateOf(true) }
    var missionHeadersInitialized by remember { mutableStateOf(false) }
    val activeId = settingsRepository.activeMonitorMissionId
    LaunchedEffect(Unit) {
        vendorTable = withContext(Dispatchers.IO) {
            // Loaded first: it also sets SniffedDevices.catalog for the guesses.
            com.whyfi.app.signatures.LocalSignatures.catalog(context)
            runCatching { context.assets.open("oui.tsv").use { OuiTable.read(it) } }.getOrNull()
        }
    }
    LaunchedEffect(activeId) {
        if (activeId != null && restoredMissionId == activeId) return@LaunchedEffect
        recordedDevices = withContext(Dispatchers.IO) {
            MonitorMission.resume(context, activeId, false)?.let { files ->
                val evidence = MonitorEvidence.read(files.log)
                val cutoff = if (state.devices.isNotEmpty())
                    evidence.events.lastOrNull { it.event == "monitor_started" }?.atMs?.minus(1) ?: Long.MAX_VALUE
                    else Long.MAX_VALUE
                evidence.inventoryAt(cutoff)
            }.orEmpty()
        }
        displayDevices = MonitorInventory.merge(recordedDevices, state.devices.map { it.first }).map { d ->
            d to SniffedDevices.guess(d) { vendorTable?.vendorOf(it) }
        }
        displayMatches = MonitorInventory.matches(recordedDevices, state.devices.map { it.first })
        restoredMissionId = activeId
    }
    LaunchedEffect(state.devices, autoUpdate, recordedDevices, vendorTable) {
        if (autoUpdate) {
            displayDevices = MonitorInventory.merge(recordedDevices, state.devices.map { it.first }).map { d ->
                d to SniffedDevices.guess(d) { vendorTable?.vendorOf(it) }
            }
            displayMatches = MonitorInventory.matches(recordedDevices, state.devices.map { it.first })
        }
    }
    LaunchedEffect(missionRevision, state.running, state.missionLogPath, state.status == "Saving capture…") {
        if (!missionHeadersInitialized) {
            missions = withContext(Dispatchers.IO) { MonitorMission.cachedList(context) }
            missionHeadersInitialized = true
        }
        if (missions.isNotEmpty()) missionsLoading = false
        val showBatches = missions.isEmpty()
        val loadContext = currentCoroutineContext()
        missions = withContext(Dispatchers.IO) {
            MonitorMission.list(context) { batch ->
                if (showBatches && loadContext.isActive) { missions = batch; missionsLoading = false }
            }
        }
        missionsLoading = false
    }
    val resolvedHiddenAps = remember(hiddenAps, recordedDevices, displayDevices) {
        MonitorApVisibility.resolve(hiddenAps, recordedDevices + displayDevices.map { it.first })
    }
    val matchedMacs = displayMatches
    val deviceStatus = recordedDevices.associate { it.mac to if (it.mac in matchedMacs) "Seen again" else "Recorded" }
    LaunchedEffect(selectedMissionLogPath) {
        replayMission = null
        replayFraction = 1f
        settledFraction = 1f
        replayPlaying = false
        selectedMissionLogPath?.let { path ->
            replayMission = withContext(Dispatchers.IO) {
                File(path).takeIf { it.isFile }?.let { MonitorReplayMission.load(context, it, vendorTable) }
            }
        }
    }
    LaunchedEffect(replayFraction, selectedMissionLogPath) {
        if (selectedMissionLogPath != null) { delay(100); settledFraction = replayFraction }
    }
    val activeReplay = replayMission?.takeIf { it.log.absolutePath == selectedMissionLogPath }
    val timeline = activeReplay?.timeline ?: (0L to 0L)
    LaunchedEffect(replayPlaying, timeline, selectedMissionLogPath) {
        val durationMs = timeline.second - timeline.first
        while (selectedMissionLogPath != null && replayPlaying && durationMs > 0 && replayFraction < 1f) {
            delay(500)
            replayFraction = (replayFraction + 5_000f / durationMs).coerceAtMost(1f)
            if (replayFraction >= 1f) replayPlaying = false
        }
    }
    val replayCutoffMs = timeline.first + ((timeline.second - timeline.first) * settledFraction).toLong()
    val replaySnapshot = activeReplay?.snapshotAt(replayCutoffMs)
    val replayReferenceMs = replaySnapshot?.let { snapshot ->
        snapshot.clockMs.takeIf { it > 0 }?.plus((replayCutoffMs - snapshot.atMs).coerceAtLeast(0))
    } ?: replayCutoffMs
    var replayDevices by remember { mutableStateOf<List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>>(emptyList()) }
    var replaySeen by remember { mutableStateOf<Map<String, MonitorSeenClock.Span>>(emptyMap()) }
    LaunchedEffect(activeReplay, replayCutoffMs) {
        val (devices, seen) = withContext(Dispatchers.Default) {
            val replay = activeReplay
            if (replay != null && replay.snapshots.isNotEmpty()) replay.devicesAt(replayCutoffMs) to replay.seenSpans()
            else replay?.legacyDevicesAt(replayCutoffMs).orEmpty() to replay?.legacySeenAt(replayCutoffMs).orEmpty()
        }
        replayDevices = devices
        replaySeen = seen
    }
    // Live: wall-clock first/last seen of this capture's devices.
    val liveSeen = remember(state.devices) {
        MonitorSeenClock.spans(state.devices.map { it.first }, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
    }
    // Devices from earlier sessions of the open mission ("Recorded"): their
    // times are only in the mission log, read once when a capture starts or stops.
    var recordedSeen by remember { mutableStateOf<Map<String, MonitorSeenClock.Span>>(emptyMap()) }
    val openMissionId = settingsRepository.activeMonitorMissionId
    LaunchedEffect(openMissionId, state.running, missionRevision) {
        recordedSeen = withContext(Dispatchers.Default) {
            openMissionId?.let { File(context.getExternalFilesDir(null), "monitor-missions/$it/mission.jsonl") }
                ?.takeIf { it.isFile }
                ?.let { runCatching { MonitorSeenClock.fromSnapshots(MonitorEvidence.read(it).parsedSnapshots) }.getOrNull() }
                .orEmpty()
        }
    }
    val seenSpans = remember(recordedSeen, liveSeen) {
        HashMap(recordedSeen).also { MonitorSeenClock.merge(it, liveSeen) }
    }
    val replaying = selectedMissionLogPath != null
    // Net ops is one unified device list now; old persisted category tabs
    // (and NET_OPS picking up the last category) map onto it.
    val selected = MonitorTab.entries.firstOrNull { it.name == selectedName }
        ?.let { if (it in DEVICE_CATEGORIES) MonitorTab.NET_OPS else it }
        ?: MonitorTab.NEARBY
    // ⏱ Seen: one setting for Scan, Net ops and the Mission map. Judged on
    // wall-clock spans (bench report 2026-12-22): lastMs is a per-capture
    // clock, so a device merged from an earlier session carried the old run's
    // clock and days-old devices passed a < 1 min filter; the map slider and
    // the Live cards shared the same wrong math. In replay the moment judged
    // against is the cutoff being viewed, and the spans are the mission's.
    val ageBase = if (replaying) replayDevices else displayDevices
    val seenForFilter = if (replaying) replaySeen else seenSpans
    // Judged against the newest activity, not the wall clock of the moment
    // (commit review): a stopped capture keeps filtering as of its last heard
    // frame — the original "a replayed or stopped capture filters the same
    // way" contract — and the list and the map share this one moment.
    val filterNowMs = if (replaying) replayCutoffMs else
        seenForFilter.values.maxOfOrNull { it.lastMs } ?: System.currentTimeMillis()
    // "latest session" (the slider's left end) as a plain window in minutes —
    // over wall-clock last-seen when spans exist, else the capture clock.
    val seenWindowMin = MonitorAgeFilter.effectiveMinutes(seenWithinMin) {
        seenForFilter.values.map { it.lastMs }.ifEmpty { ageBase.map { it.first.lastMs } }
    }
    val staleMacs = remember(ageBase, seenWithinMin, favorites, seenForFilter, filterNowMs) {
        MonitorAgeFilter.staleMacs(ageBase, seenWindowMin, favorites, seenForFilter, filterNowMs)
    }
    val searchKeep = remember(displayDevices, replayDevices, searchQuery, favorites, resolvedHiddenAps, deviceStatus) {
        MonitorSearch.keep((displayDevices + replayDevices).distinctBy { it.first.mac }, searchQuery, deviceStatus, favorites) {
            MonitorApVisibility.isHidden(it, resolvedHiddenAps)
        }
    }
    val recentDevices = displayDevices.filter {
        it.first.mac !in staleMacs && (searchKeep == null || it.first.mac in searchKeep)
    }
    // 🙈 Per-device hides from the Live view (user 2026-12-31).
    var hiddenDevices by rememberSaveable { mutableStateOf(setOf<String>()) }
    // Live AP rows for MonitorKick's inference (also used by Net ops below).
    val kickAps = if (replaying) emptyList() else displayDevices.filter { it.first.isAp }
    val nearbyDevices = (if (showHiddenAps) displayDevices else recentDevices)
        // In the hidden view, the ⊘-hidden devices stay in the list —
        // they render as their own Show rows there (review: filtering them
        // everywhere made the restore list empty, since nearbyItems sees
        // only the filtered `devices`).
        .filter { row -> showHiddenAps || row.first.mac !in hiddenDevices }
        .filter {
            (focusedKinds.isEmpty() || it.second.kind in focusedKinds) || (showHiddenAps && MonitorApVisibility.isHidden(it.first, resolvedHiddenAps))
        }
    val noiseCount = nearbyDevices.count { row ->
        row.first.mac !in favorites && !MonitorApVisibility.isHidden(row.first, resolvedHiddenAps) &&
            MonitorNoiseFilter.matches(row, noisePatterns)
    }
    // ⚠ Threats live from the running capture (unfiltered: ⊘ in the list
    // dims the row instead of hiding it); replay of an old mission gets them
    // from its event log lines, not a second fold.
    val threatList = if (replaying) emptyList() else state.threats
    val twinList = if (replaying) emptyList() else state.evilTwins
    // Trails: live from the capture service; in replay (and for a stopped
    // mission after an app restart) from the mission log's readings.
    var loggedTrails by remember { mutableStateOf<List<MonitorCoTravel.Trail>>(emptyList()) }
    val activeMissionIdForTrails = settingsRepository.activeMonitorMissionId
    LaunchedEffect(activeReplay, replayCutoffMs, activeMissionIdForTrails, state.running, missionRevision) {
        loggedTrails = withContext(Dispatchers.Default) {
            val replay = activeReplay
            when {
                replay != null -> MonitorCoTravel.analyze(replay.samples, replayCutoffMs)
                state.running || activeMissionIdForTrails == null -> emptyList()
                else -> runCatching {
                    val log = File(context.getExternalFilesDir(null), "monitor-missions/$activeMissionIdForTrails/mission.jsonl")
                    if (log.isFile) MonitorCoTravel.analyze(MonitorEvidence.read(log).samples) else emptyList()
                }.getOrDefault(emptyList())
            }
        }
    }
    val coTravelTrails = (if (replaying || state.coTravel.isEmpty()) loggedTrails else state.coTravel)
        // No searchKeep here either: a query typed on Live must not strip 👣
        // marks from Net ops, where no search line is visible (final review).
        .filter { it.qualifies(coTravelMinPlaces) }
    // Per-device marks for the unified Net ops list — ⚠ senders, evil-twin
    // members and 👣 co-travellers, with the compact annotation for the
    // Activity cell and the MAC sets MonitorNetOpsFilter needs. All computed
    // before categoryDevices, so a marked row stays visible even when the
    // operator hid the device on Live (gate parity across the three marks —
    // commit review: the exemption first covered only ⚠/👥).
    val threatNotes = HashMap<String, String>()
    threatList.groupBy { it.sender }.forEach { (mac, ts) ->
        threatNotes[mac] = ts.joinToString(" · ") { "⚠ ${it.kind.label} ${it.count}/${MonitorThreats.WINDOW_MS / 1000}s" }
    }
    val twinNotes = HashMap<String, String>()
    val twinMacs = HashSet<String>()
    twinList.forEach { tw ->
        tw.bssids.forEach { mac ->
            twinMacs += mac
            twinNotes[mac] = (twinNotes[mac]?.plus(" · ") ?: "") +
                if (tw.kind == MonitorEvilTwin.Kind.SAME_SSID) "👥 twin ${tw.bssids.size} APs" else "👥 twin ch ${tw.channels.joinToString(",")}"
        }
    }
    val marked = threatNotes.keys + twinMacs + coTravelTrails.map { it.mac }
    // Net ops' unified list — its only consumer. The Live tab's searchQuery
    // and focusedKind chips no longer reach it (its search line is gone from
    // Net ops; the one search line below the table owns filtering via
    // netOpsQuery), and a device hidden on Live still shows here while marked.
    val categoryDevices = (if (replaying) replayDevices else displayDevices)
        .filter { it.first.mac !in staleMacs }
        .filter { replaying || it.first.mac in marked || !MonitorApVisibility.isHidden(it.first, resolvedHiddenAps) }
    val newDevices = state.devices.count { incoming -> displayDevices.none { it.first.mac == incoming.first.mac } }
    val coTravelNotes = HashMap<String, String>()
    coTravelTrails.forEach { t ->
        coTravelNotes[t.mac] = "👣 ${t.places.size} places"
    }

    val recordAction: (String, String) -> Unit = { event, details ->
        if (state.running) service?.logMonitorEvent(event, details)
        else MonitorMission.resume(context, settingsRepository.activeMonitorMissionId, false)?.let {
            MonitorMission.append(it, event, details)
        }
    }
    val setSeenWithin: (Int) -> Unit = { minutes ->
        seenWithinMin = minutes
        settingsRepository.monitorSeenWithinMin = minutes
        if (!replaying) recordAction("seen_filter", minutes.toString())
    }

    val setChannels: (Set<Int>) -> Unit = {
        channels = it
        settingsRepository.monitorChannels = it
        recordAction("channels_selected", it.sorted().joinToString())
    }
    val toggleFavorite: (String) -> Unit = { mac ->
        favorites = if (mac in favorites) favorites - mac else favorites + mac
        settingsRepository.monitorFavoriteMacs = favorites
        recordAction("favorite", "$mac:${mac in favorites}")
    }
    val setHiddenAps: (Set<String>) -> Unit = { next ->
        val previous = hiddenAps
        settingsRepository.monitorHiddenApMacs = next
        (previous - next).forEach { recordAction("ap_hidden", "$it:false") }
        (next - previous).forEach { recordAction("ap_hidden", "$it:true") }
    }
    val toggleHiddenAp: (SniffedDevices.Device) -> Unit = { device ->
        val key = MonitorApVisibility.key(device)
        val next = if (MonitorApVisibility.isHidden(device, resolvedHiddenAps)) resolvedHiddenAps - key - device.mac
            else resolvedHiddenAps + key
        setHiddenAps(next)
        if (displayDevices.any { it.first.mac == selectedLocationMac && MonitorApVisibility.isHidden(it.first, next) })
            selectedLocationMac = null
    }
    val restoreHiddenKey: (String) -> Unit = { key -> setHiddenAps(resolvedHiddenAps - key) }
    val continueMission: (MonitorMission.Stored) -> Unit = { mission ->
        if (!state.running && !starting && continuingMissionId == null) {
            continuingMissionId = mission.directory.name
            continueError = null
            scope.launch {
                try {
                    val (continued, evidence, inventory) = withContext(Dispatchers.IO) {
                        val copied = MonitorMission.continueAsNew(context, mission)
                        val loaded = MonitorEvidence.read(copied.log)
                        Triple(copied, loaded, loaded.inventoryAt())
                    }
                    val selectedFavorites = MonitorMission.favoritesAfter(evidence.initialFavorites, evidence.events, Long.MAX_VALUE)
                    val selectedHidden = MonitorMission.hiddenApsAfter(evidence.events)
                    settingsRepository.activeMonitorMissionId = continued.directory.name
                    favorites = selectedFavorites
                    settingsRepository.monitorFavoriteMacs = selectedFavorites
                    // Shared list: the mission's hidden APs join it.
                    settingsRepository.monitorHiddenApMacs = hiddenAps + selectedHidden
                    showHiddenAps = false
                    service?.clearFinishedMonitor()
                    recordedDevices = inventory
                    restoredMissionId = continued.directory.name
                    displayDevices = recordedDevices.map { d -> d to SniffedDevices.guess(d) { vendorTable?.vendorOf(it) } }
                    displayMatches = emptySet()
                    selectedMissionLogPath = null
                    selectedLocationMac = null
                    locationTargets = emptyList()
                    missionRevision++
                    selectedName = MonitorTab.NEARBY.name
                } catch (e: Exception) {
                    continueError = "Could not continue mission: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    continuingMissionId = null
                }
            }
        }
    }
    // 📍 The Start-time mission-center check (user 2027-01-02): more than
    // an hour after the last start, and ≥100 m from this mission's center,
    // offer a fresh mission — or continuing a former one standing right here.
    var driftSuggestion by remember { mutableStateOf<MissionDrift.Suggestion?>(null) }
    var driftChecked by rememberSaveable { mutableStateOf(false) }
    /** The async check window: the Start button must not fire a second
     *  beginMonitor into it (security review 11 — the double-tap race). */
    var driftChecking by remember { mutableStateOf(false) }
    var startAfterContinue by rememberSaveable { mutableStateOf(false) }

    val startCapture: () -> Unit = start@{
        if (continuingMissionId != null || starting || driftChecking) return@start
        val device = selectedDevice ?: run { showUsb = true; return@start }
        val currentService = service ?: return@start
        val selectedChannels = if (allMode) allChannels else channels
        if (selectedChannels.isEmpty()) {
            error = "Select at least one channel"
            showChannels = true
            return@start
        }
        starting = true
        error = null
        recordedDevices = MonitorInventory.merge(recordedDevices, state.devices.map { it.first })
        displayMatches = emptySet()
        scope.launch {
            try {
                if (!usbManager.hasPermission(device) && !requestPermission(context, usbManager, device)) {
                    error = "USB permission denied"
                    showUsb = true
                } else if (UsbZeroCd.isZeroCd(device.vendorId, device.productId)) {
                    // The virtual installer CD, not the NIC (ZeroCD, bench
                    // report 2026-12-22): the capture would fail NetDevOpen.
                    error = "This stick is in CD-ROM (installer) mode — run the USB monitor test to switch it to Wi-Fi mode"
                    showUsb = true
                } else {
                    val connection = usbManager.openDevice(device)
                    if (connection == null) {
                        error = "Could not open USB adapter"
                        showUsb = true
                    } else try {
                        ScanForegroundService.start(context)
                        currentService.startMonitor(connection, describe(device), selectedChannels.sorted().toIntArray(), UsbMonitorNative.MAX_RUN_MS, recordPcap)
                        // The drift check's hour starts here.
                        settingsRepository.monitorLastStartAtMs = System.currentTimeMillis()
                        driftChecked = false
                        showUsb = false
                    } catch (e: Exception) { connection.close(); throw e }
                }
            } catch (e: Exception) { error = e.message ?: "Could not start USB monitor" }
            finally { starting = false }
        }
    }
    val beginMonitor: () -> Unit = start@{
        if (continuingMissionId != null) return@start
        if (starting || driftChecking) return@start
        val lastStart = settingsRepository.monitorLastStartAtMs
        // Once per Start press, at most an hour apart (user 2027-01-02):
        // the permission launcher re-invokes beginMonitor, and the re-run
        // must go straight through.
        if (driftChecked || System.currentTimeMillis() - lastStart <= MissionDrift.MIN_INTERVAL_MS) {
            startCapture()
            return@start
        }
        driftChecked = true
        driftChecking = true
        scope.launch {
            try {
                val fix = com.whyfi.app.scan.LocationSnapshot.lastKnown(context)
                    ?.let { it.latitude to it.longitude }
                val centers = withContext(Dispatchers.IO) {
                    val active = missions.firstOrNull { it.directory.name == activeId }
                    val activeCenter = active?.let { m ->
                        MissionDrift.centerOf(
                            MonitorEvidence.read(m.log).receiverFixes.map { it.lat to it.lng },
                        )?.let { MissionDrift.Center(m.directory.name, m.name, it.first, it.second) }
                    }
                    val others = missions
                        .filter { it.directory.name != activeId }
                        .take(10)
                        .mapNotNull { m ->
                            MissionDrift.centerOf(
                                MonitorEvidence.read(m.log).receiverFixes.map { it.lat to it.lng },
                            )?.let { MissionDrift.Center(m.directory.name, m.name, it.first, it.second) }
                        }
                    activeCenter to others
                }
                val suggestion = MissionDrift.verdict(
                    System.currentTimeMillis(), lastStart, fix, centers.first, centers.second,
                )
                if (suggestion == null) { driftChecking = false; startCapture() }
                else driftSuggestion = suggestion
            } catch (e: Exception) {
                driftChecking = false
                startCapture()  // never block a start on the check itself
            } finally {
                driftChecking = false  // belt and braces for the dialog path
            }
        }
    }

    var pendingStart by remember { mutableStateOf(false) }
    val locationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        locationPermissionRevision++
        if (pendingStart) {
            pendingStart = false
            beginMonitor()
            if (!LocationSnapshot.hasLocationPermission(context)) {
                error = listOfNotNull(error, "Location permission denied; capture can run, but the PDF will have no position data.")
                    .joinToString(" · ")
            }
        }
    }
    val startMonitor: () -> Unit = {
        if (!LocationSnapshot.hasLocationPermission(context)) {
            pendingStart = true
            locationLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION))
        } else beginMonitor()
    }
    // Hunt: close-range finder for the device picked on the map. The adapter
    // stays on the device's channel while it runs; leaving the Map tab or
    // picking another device ends it, so the survey hops again.
    val hunt = remember { com.whyfi.app.hunt.HuntSession(context.applicationContext) }
    DisposableEffect(hunt) { onDispose { hunt.stop() } }
    // UX round 4 (user 2026-12-31): attacks start directly — no dialog. Tap
    // starts, the icon spins, tap again stops. Shared by rows and cards.
    // A once-per-session toast carries the authorized-engagements reminder
    // the deleted dialog used to show (review).
    var activeOpWarned by rememberSaveable { mutableStateOf(false) }
    fun warnOnce() {
        if (!activeOpWarned) {
            activeOpWarned = true
            Toast.makeText(context, "Active operation — transmits on the air (authorized engagements only)",
                Toast.LENGTH_LONG).show()
        }
    }

    fun startOrStopKick(row: Pair<SniffedDevices.Device, SniffedDevices.Guess>) {
        if (!MonitorKickUi.rowIsActive(state.kick?.ap, state.kick?.client, row.first.mac)) warnOnce()
        val active = state.kick
        if (MonitorKickUi.rowIsActive(active?.ap, active?.client, row.first.mac)) {
            scope.launch {
                val frames = withContext(Dispatchers.IO) { service?.kickStop() } ?: 0
                Toast.makeText(context, MonitorKickUi.stopToast(frames), Toast.LENGTH_SHORT).show()
            }
        } else {
            val target = MonitorKick.target(row, kickAps) ?: return
            if (hunt.showing) hunt.stop()
            scope.launch {
                val code = withContext(Dispatchers.IO) { service?.kickStart(target, kickModeNow, kickIntensityNow) } ?: -1
                Toast.makeText(context, MonitorKickUi.startToast(target, kickModeNow, code), Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun startOrStopHarvest(row: Pair<SniffedDevices.Device, SniffedDevices.Guess>) {
        val target = MonitorKick.target(row, kickAps) ?: run {
            // A greyed key on a device with no known AP (unassociated,
            // nothing probed): say so instead of silently doing nothing.
            Toast.makeText(context, "No AP known for this device yet — wait for an association or probe",
                Toast.LENGTH_SHORT).show()
            return
        }
        // Stop when the tapped row is EITHER end of the running harvest
        // (the kick path's ends-based check — review: an exact-pair match
        // could never stop a broadcast harvest, and a tap meant as stop
        // could start a second one).
        val active = state.harvest
        if (active?.result == null && active != null &&
            (active.ap == row.first.mac || active.client == row.first.mac ||
                (active.client.isEmpty() && active.ap == target.ap))) {
            scope.launch { withContext(Dispatchers.IO) { service?.harvestStop() } }
        } else {
            if (replaying) return  // live radio op (review)
            if (hunt.showing) hunt.stop()
            scope.launch { withContext(Dispatchers.IO) { service?.harvestStart(target) } }
        }
    }

    fun startOrStopPixie(row: Pair<SniffedDevices.Device, SniffedDevices.Guess>) {
        val mac = row.first.mac
        val w = state.wps
        if (w?.ap == mac && w.phase != "done") {
            scope.launch { withContext(Dispatchers.IO) { service?.wpsStop() } }
        } else {
            warnOnce()
            if (row.first.ssid.isBlank() || row.first.announcedChannel <= 0) {
                Toast.makeText(context, "Pixie-Dust needs the AP's SSID and channel — wait until it is heard",
                    Toast.LENGTH_SHORT).show()
            } else scope.launch {
                val code = withContext(Dispatchers.IO) {
                    service?.wpsStart(mac, row.first.ssid, row.first.announcedChannel)
                } ?: -1
                if (code != 0) Toast.makeText(context, "Pixie-Dust needs a running capture with the adapter",
                    Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 🧲 Karma result (the stop dialog's copy) — null = none shown.
    var karmaResult by remember { mutableStateOf<String?>(null) }

    fun startOrStopKarma(row: Pair<SniffedDevices.Device, SniffedDevices.Guess>) {
        val k = state.karma
        if (k != null) {
            val text = KarmaUi.resultText(k)
            scope.launch { withContext(Dispatchers.IO) { service?.karmaStop("user") } }
            karmaResult = text
            return
        }
        warnOnce()
        if (!KarmaUi.eligible(row.first, targeted = true)) {
            if (row.first.akms.contains("SAE") || row.first.security.contains("SAE"))
                Toast.makeText(context, "🧲 WPA3/SAE network — its clients never complete a WPA2 4-way against the lure", Toast.LENGTH_LONG).show()
            else
                Toast.makeText(context, "Karma needs the AP's SSID and channel — wait until it is heard", Toast.LENGTH_SHORT).show()
        } else scope.launch {
            val code = withContext(Dispatchers.IO) {
                service?.karmaStart(com.whyfi.app.scan.ScanForegroundService.KarmaTarget(
                    ssid = row.first.ssid, channel = row.first.announcedChannel))
            } ?: -1
            if (code != 0) Toast.makeText(context, "Karma needs a running capture with the adapter", Toast.LENGTH_SHORT).show()
        }
    }

    // 🧲 Any-probe mode: the burger's armed chip — the lure answers every
    // directed probe. Holds the strongest heard AP's channel.
    fun toggleKarmaAny() {
        val k = state.karma
        if (k != null) {
            val text = KarmaUi.resultText(k)
            scope.launch { withContext(Dispatchers.IO) { service?.karmaStop("user") } }
            karmaResult = text
            return
        }
        warnOnce()
        val ch = displayDevices
            .filter { KarmaUi.eligible(it.first, targeted = false) && it.first.announcedChannel > 0 }
            .maxByOrNull { it.first.bestRssi ?: -100 }?.first?.announcedChannel
        if (ch == null || ch <= 0) {
            Toast.makeText(context, "Any-probe karma needs a channel — wait until an AP is heard", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch {
            val code = withContext(Dispatchers.IO) {
                service?.karmaStart(com.whyfi.app.scan.ScanForegroundService.KarmaTarget(ssid = null, channel = ch))
            } ?: -1
            if (code != 0) Toast.makeText(context, "Karma needs a running capture with the adapter", Toast.LENGTH_SHORT).show()
        }
    }

    // 🔑 Lucky shot: the last run's outcome for the result dialog (null
    // message = still running, string = done). Harvest results toast via the
    // sticky monitorState.harvest.
    var luckyShotResult by remember { mutableStateOf<String?>(null) }
    var luckyShotRunning by remember { mutableStateOf(false) }
    // 🔑 Reveal + copy (UX round 2): the found PSK (remembered for the
    // session) and the hashcat-22000 line of the last inspected handshake.
    val foundPsks = remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var luckyShotPsk by remember { mutableStateOf<String?>(null) }
    var luckyShotHc by remember { mutableStateOf<String?>(null) }

    /** The replayed mission's karma catches — the pure parser, fed the
     *  log lines (unescapeField lives inside it). */
    fun replayKarmaSsids(): Map<String, String> =
        activeReplay?.log?.takeIf { it.isFile }?.readLines()?.let { LuckyShotUi.replayKarmaSsids(it) }
            ?: emptyMap()

    // 🧲 The lure's catches (user 2027-01-02): the client-keyed map from the
    // running state, or the replayed log's karma events. The caught SSID
    // rides the status line — and MonitorSearch matches it, so searching the
    // network name finds its catchers.
    // The state's map fills at Start (the rehydration) — but a session
    // that never Started must still see its catches (user 2027-01-02:
    // "still Caught (0)"): fall back to reading the ACTIVE mission's log
    // directly, remembered per mission + change, on IO. No Start needed.
    var logCatches by remember(activeId) { mutableStateOf<Map<String, String>?>(null) }
    LaunchedEffect(activeId, logCatches == null) {
        if (!replaying && state.karmaSsids.isEmpty() && logCatches == null && activeId != null) {
            logCatches = withContext(Dispatchers.IO) {
                runCatching {
                    val log = File(context.getExternalFilesDir(null), "monitor-missions/$activeId/mission.jsonl")
                    if (log.isFile) log.useLines { LuckyShotUi.replayKarmaSsids(it) } else emptyMap()
                }.getOrDefault(emptyMap())
            }
        }
    }
    val karmaCaughtSsids = when {
        replaying -> replayKarmaSsids()
        state.karmaSsids.isNotEmpty() -> state.karmaSsids
        else -> logCatches.orEmpty()
    }
    val karmaCaughtMacs = karmaCaughtSsids.keys
    /** The Key column's notes (user 2027-01-03): the lured network on
     *  caught rows, the AP's network on other complete keys. */
    val netOpsKeyNotes = remember(karmaCaughtSsids, replaying, displayDevices, replayDevices) {
        val rows = if (replaying) replayDevices else displayDevices
        val apSsidByMac = rows
            .filter { it.first.isAp && it.first.ssid.isNotBlank() }
            .associate { it.first.mac to it.first.ssid }
        karmaCaughtSsids.mapValues { "🧲 ${it.value.ifBlank { "not recoverable" }}" } + rows
            .filter { (d, _) -> d.mac !in karmaCaughtSsids &&
                (if (d.isAp) LuckyShotUi.apKeyState(d, rows) == LuckyShotUi.KeyState.COMPLETE
                    else LuckyShotUi.keyState(d) == LuckyShotUi.KeyState.COMPLETE) }
            .associate { (d, _) -> d.mac to "🔑 ${LuckyShotUi.keySsid(d, apSsidByMac, karmaCaughtSsids).ifBlank { "not recoverable" }}" }
    }
    // 🔑 Non-caught keys name their network too (user 2027-01-02: "missing
    // SSIDs to keys"): the AP row's SSID of the first complete pair; a caught
    // client always takes the lured network. Remembered — the per-AP key
    // aggregation is O(devices) per AP and must not run on every
    // recomposition (security review 12).
    val deviceStatusWithCatches = remember(deviceStatus, karmaCaughtSsids, replaying, displayDevices, replayDevices) {
        val rows = if (replaying) replayDevices else displayDevices
        val apSsidByMac = rows
            .filter { it.first.isAp && it.first.ssid.isNotBlank() }
            .associate { it.first.mac to it.first.ssid }
        deviceStatus +
            karmaCaughtSsids.mapValues { "🧲 ${it.value.ifBlank { "not recoverable" }}" } +
            rows
                .filter { (d, _) -> d.mac !in karmaCaughtSsids &&
                    (if (d.isAp) LuckyShotUi.apKeyState(d, rows) == LuckyShotUi.KeyState.COMPLETE
                        else LuckyShotUi.keyState(d) == LuckyShotUi.KeyState.COMPLETE) }
                .associate { (d, _) ->
                    d.mac to "🔑 ${LuckyShotUi.keySsid(d, apSsidByMac, karmaCaughtSsids).ifBlank { "not recoverable" }}" }
    }

    fun startLuckyShot(row: Pair<SniffedDevices.Device, SniffedDevices.Guess>) {
        // 🔑 Complete-handshake tap: the lucky shot. Reads the live
        // capture's PCAP (or the replayed mission's), filters to this
        // device's pairs and tries the built-in + user + SSID wordlist.
        if (luckyShotRunning) return
            val device = row.first
            val pcapPath = if (replaying) {
            activeReplay?.log?.parentFile?.let { File(it, "capture.pcap") }
                ?.takeIf { it.isFile }?.absolutePath
            } else state.pcapPath ?: activeId?.let {
                // No live capture (adapter absent or stopped): the OPEN
                // mission's stored PCAP still carries the evidence (user
                // 2026-12-31 — the lucky shot is offline work).
                File(context.getExternalFilesDir(null), "monitor-missions/$it/capture.pcap")
                    ?.takeIf { it.isFile }?.absolutePath
            }
            val pcap = pcapPath ?: run {
            Toast.makeText(context, "No PCAP for this capture — start the monitor with PCAP on", Toast.LENGTH_SHORT).show()
            return
        }
        luckyShotRunning = true
        // WPA3/SAE upfront (user 2026-12-31): the no-luck text explains it
        // only AFTER the ~80 s crack — say it when the tap happens, so
        // nobody waits a minute for a shot that can't verify. The hashcat
        // line is still produced for external cracking.
        val saeUpfront = LuckyShotUi.saeAp(
            displayDevices.map { it.first },
            if (device.isAp) listOf(device.mac) else device.bssids,
        ) != null
        Toast.makeText(
            context,
            if (saeUpfront) "🔑 Lucky shot running… (WPA3/SAE: a WPA2-style password won't verify here — the hashcat line is still produced)"
            else "🔑 Lucky shot running…",
            Toast.LENGTH_LONG,
        ).show()
        scope.launch(Dispatchers.Default) {
            try {
        var shotDetail: String? = null
        // A new run starts clean: a failed run must not offer
        // the previous run's copy buttons (review).
        luckyShotPsk = null
        luckyShotHc = null
        val outcome = runCatching {
            val hs = LuckyShot.extractHandshakes(File(pcap).readBytes())
                .filter { it.client == device.mac || it.ap == device.mac }
            if (hs.isEmpty()) { luckyShotPsk = null; luckyShotHc = null; return@runCatching "No complete handshake in this capture yet." }
            // The SSID of the AP the handshake belongs to (the
            // phone's own device rows are the source; the
            // cracker needs it as the PBKDF2 salt).
            val apMac = if (device.isAp) device.mac else hs.first().ap
            // 🧲 The salt chain (plan Task 7): a karma catch's AP is our
            // fake BSSID — no row, no beacon — so the client-keyed catch map
            // comes FIRST, then the row, then the beacons. Without this every
            // karma pair salts empty and never verifies.
            val karmaSsids = if (replaying) replayKarmaSsids() else state.karmaSsids
            val rowSsid = displayDevices
                .firstOrNull { it.first.mac == apMac }?.first?.ssid.orEmpty()
                .ifBlank { LuckyShot.ssidFor(File(pcap).readBytes(), apMac).orEmpty() }
            val ssid = LuckyShotUi.karmaSalt(hs.first().client, karmaSsids, rowSsid)
            // The hashcat line for external cracking, and the
            // session-remembered PSK: a row whose password is
            // already known reveals instantly without re-cracking.
            luckyShotHc = LuckyShot.hc22000(hs.first(), ssid)
            // Keyed with the SSID (the PBKDF2 salt) and
            // verified per use: a cached password only counts
            // while it still MIC-verifies against THIS
            // handshake (review).
            val pskKey = "$ssid|$apMac|${if (device.isAp) hs.first().client else device.mac}"
            val cachedRaw = foundPsks.value[pskKey]
            val known = LuckyShot.verifiedPsk(hs.first(), ssid, cachedRaw)
            if (cachedRaw != null && known == null)
                foundPsks.value = foundPsks.value - pskKey
            val builtin = context.assets.open("luckyshot_wordlist.txt")
                .bufferedReader().readLines()
            // The USER'S words first (user 2026-12-31: "start with that"),
            // then the built-ins, then the SSID mutations.
            val candidates = sequenceOf(
                *settingsRepository.luckyShotUserWords.lines()
                    .map { it.trim() }.filter { it.isNotEmpty() }.toList().toTypedArray()
            ) + LuckyShotWordlist.candidates(
                builtin, "", ssid)
            var found: String? = known
            // ONE pair only (the bench: several reconnect attempts × the
            // full wordlist × SAE-never-verify made runs take MINUTES — the
            // dialog arrived long after the user gave up). All pairs share
            // the SSID salt; one suffices.
            // Intermediate progress (user 2026-12-31): a silent ~80 s
            // spinner reads as a hang — a toast every 1,000 candidates
            // says it is working. `scope.launch` hops to Main (the crack
            // runs on Default, no Looper — the app-closing bug).
            val total = candidates.count()
            var lastProgress = 0
            if (found == null) found = LuckyShot.crack(hs.first(), ssid, candidates, onProgress = { tried ->
                if (tried - lastProgress >= 1000) {
                    lastProgress = tried
                    scope.launch {
                        Toast.makeText(context, "🔑 Lucky shot: $tried/$total candidates tried…", Toast.LENGTH_SHORT).show()
                    }
                }
            })
            if (found != null) foundPsks.value = foundPsks.value + (pskKey to found)
            luckyShotPsk = found
            // Mission log / PDF "Lucky shots" row (hidden-AP
            // scrubbing happens at report time, like kick).
            shotDetail = "ap=$apMac client=${device.mac} ssid=${MonitorMission.escapeField(ssid)} result=" +
                (found?.let { "found psk=$it" } ?: "noluck")
            found?.let { "🔑 PSK found: $it" }
                ?: {
                    // WPA3/SAE networks (the bench: UF-HME) cannot verify a
                    // PSK this way — say so instead of a bare no-luck.
                    val apDev = displayDevices.firstOrNull { it.first.mac == apMac }?.first
                    val sae = apDev?.akms?.contains("SAE") == true || apDev?.security?.contains("SAE") == true
                    if (sae) "No luck — this is a WPA3/SAE network (AKM ${apDev?.akms ?: "?"}): its handshake never verifies a WPA2-style password. Copy the hash for hashcat, or test on a WPA2-PSK network."
                    else "No luck — ${candidates.count()} candidates tried against SSID \"${ssid}\" (extend the wordlist in Settings; check the SSID matches the network's real name)"
                }()
        }.getOrElse { "Lucky shot failed: ${it.message}" }
        shotDetail?.let { detail ->
            // The event belongs to the mission whose PCAP was
            // cracked: the live capture, or the replayed
            // mission's own log — never the (possibly other)
            // active mission (review 2026-12-30).
            if (replaying) {
                activeReplay?.log?.parentFile?.name?.let { id ->
                    MonitorMission.resume(context, id, false)?.let {
                MonitorMission.append(it, "luckyshot", detail)
                    }
                }
            } else {
                recordAction("luckyshot", detail)
            }
        }
        luckyShotResult = outcome
        luckyShotRunning = false
        // Belt and braces (user: "no dialog at all"): the outcome also
        // toasts, so a result can never be silently lost. Toast needs a
        // Looper: this coroutine runs on Dispatchers.Default (no Looper) —
        // hop to Main or the toast kills the whole app ("it all closes",
        // the 2026-12-31 bench: both lucky shots crashed right at the
        // result, and the catch's second toast crashed uncaught).
        withContext(Dispatchers.Main) { Toast.makeText(context, outcome, Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
        // Anything runCatching missed still surfaces.
        luckyShotResult = "Lucky shot failed: ${e.message ?: e.javaClass.simpleName}"
        withContext(Dispatchers.Main) { Toast.makeText(context, luckyShotResult, Toast.LENGTH_LONG).show() }
            } finally {
                // A coroutine that dies mid-run must not wedge the guard —
                // every later tap would silently do nothing (the bench
                // "click does nothing" report).
                luckyShotRunning = false
            }
        }
    }

    var harvestShown by rememberSaveable { mutableStateOf("") }
    // The Net ops ⓘ legend (user, 2026-12-30: "these infos are crucial").
    var showIconLegend by rememberSaveable { mutableStateOf(false) }
    // Pixie result shown once (the harvest-toast pattern).
    var wpsResultShown by rememberSaveable { mutableStateOf("") }
    // ⚠ The threat info dialog (user 2026-12-31).
    var threatInfoMac by remember { mutableStateOf<String?>(null) }
    var threatInfoText by remember { mutableStateOf("") }
    // 🧭 gives way to ⚡ (user 2026-12-22): a kick and a hunt each want the
    // radio's channel, never both. While a continuous kick runs, starting a
    // hunt is refused with a toast — the kick's own start path stops a
    // showing hunt instead.
    val huntRefused: () -> Boolean = {
        if (state.kick == null) false
        else {
            Toast.makeText(context, "A kick is running — stop it before hunting", Toast.LENGTH_SHORT).show()
            true
        }
    }
    val startHunt: (String) -> Unit = { mac ->
        val device = state.devices.firstOrNull { it.first.mac == mac }
        val channel = device?.first?.let { it.lastRssiChannel ?: it.channels.firstOrNull() }
        val label = locationTargets.firstOrNull { it.mac == mac }?.label
            ?: device?.let { MonitorMission.deviceName(it.first, it.second) } ?: mac
        hunt.start(com.whyfi.app.hunt.HuntTarget(mac, label, com.whyfi.app.hunt.UsbHuntSource(mac, channel),
            device?.let { (d, g) -> huntDetails(d, g) }.orEmpty()))
        hunt.showing = true
    }
    // Hunting follows Start/Stop (the capture): stopped, the view stays frozen.
    LaunchedEffect(state.running) { hunt.setRunning(state.running) }
    // The map's receiver position likewise: live while capturing, otherwise
    // the last position from before Stop (or from opening the screen).
    var frozenLocations by remember { mutableStateOf<List<Location>?>(null) }
    LaunchedEffect(state.running, liveLocations) {
        if (state.running || frozenLocations == null) frozenLocations = liveLocations.values.toList()
    }

    val section = sectionOf(selected)
    val selectTab: (MonitorTab) -> Unit = { picked ->
        val tab = if (picked in DEVICE_CATEGORIES) MonitorTab.NET_OPS else picked
        settingsRepository.monitorTab = tab.name
        if (tab != MonitorTab.MAPPING) showLocationDetails = false
        if (tab == MonitorTab.MISSIONS || tab == MonitorTab.NEARBY || tab == MonitorTab.SETUP) replayPlaying = false
        selectedName = tab.name
    }
    val currentSelectTab by rememberUpdatedState(selectTab)
    // 🧭 on a device card.
    val huntDevice: (String) -> Unit = hunt@{ mac ->
        if (huntRefused()) return@hunt
        selectedMissionLogPath = null
        selectedLocationMac = mac
        followMe = false
        selectTab(MonitorTab.MAPPING)
        startHunt(mac)
    }
    LaunchedEffect(selected) { if (selected != MonitorTab.MAPPING) hunt.stop() }
    // Swipe left/right moves between tabs like the phone workspace's pager.
    // Not on Map, where a drag pans the map. Children that scroll
    // sideways (or sliders) consume their drags first, so this only sees
    // swipes nothing else wanted.
    val swipeTabs = if (section == MonitorSection.MAP) Modifier else Modifier.pointerInput(section) {
        val threshold = 72.dp.toPx()
        var total = 0f
        detectHorizontalDragGestures(
            onDragStart = { total = 0f },
            onDragEnd = {
                val next = when {
                    total < -threshold -> section.ordinal + 1
                    total > threshold -> section.ordinal - 1
                    else -> -1
                }
                MonitorSection.entries.getOrNull(next)?.let { currentSelectTab(tabOf(it)) }
            },
        ) { change, amount ->
            change.consume()
            total += amount
        }
    }
    Column(Modifier.fillMaxSize().then(swipeTabs)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            toggle()
            TabRow(section.ordinal, Modifier.weight(1f)) {
                MonitorSection.entries.forEach { entry ->
                    Tab(entry == section, { selectTab(tabOf(entry)) }, text = {
                        Text(entry.label,
                            maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall)
                    }, icon = { Text(entry.icon, fontSize = 16.sp) })
                }
            }
        }
        if (selected == MonitorTab.NEARBY) {
            // Top line like the phone's Scan tab: name, missions, report.
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("whyfi USB", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                TextButton({ selectTab(MonitorTab.MISSIONS) }) { Text("🎯 Missions") }
                val reportMission = missions.firstOrNull { it.directory.name == activeId } ?: missions.firstOrNull()
                if (reportMission != null && !state.running) com.whyfi.app.ui.ReportButton(enabled = true) {
                    withContext(Dispatchers.IO) { MonitorMission.ensureReport(context, reportMission) }
                }
            }
        }
        if (selected == MonitorTab.SETUP) {
            // Laid out like the phone's Settings tab (SettingsScreen).
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) { setup() }
        } else if (selected == MonitorTab.NEARBY) {
            // The receiver-position banner (MonitorFixQuality): judged at the
            // current boot clock, re-judged every few seconds so a fix that
            // ages out turns orange and then red without a new fix arriving.
            var nowBootMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(Unit) { while (true) { nowBootMs = SystemClock.elapsedRealtime(); delay(5_000) } }
            val fixStatus = remember(liveLocations, nowBootMs) {
                MonitorFixQuality.classify(liveLocations.values.map { fix ->
                    MonitorLocationCandidate(fix.provider ?: "unknown", fix.elapsedRealtimeNanos / 1_000_000,
                        fix.latitude, fix.longitude,
                        if (fix.hasAccuracy() && fix.accuracy.isFinite() && fix.accuracy >= 0f) fix.accuracy.toDouble() else 1_000.0,
                        if (fix.hasSpeed() && fix.speed.isFinite() && fix.speed >= 0f) fix.speed.toDouble() else 0.0)
                }, nowBootMs)
            }
            // Lazy: a long mission holds thousands of devices, and drawing a
            // card for each at once ran the app out of memory (crash report
            // 2026-10-27, OOM while accessibility walked the whole tree).
            CompositionLocalProvider(LocalSeenSpans provides seenSpans, LocalHuntAction provides huntDevice) {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
              item(key = "nearby-controls") {
               Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!showUsb && selectedDevice != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Adapter: ${describe(selectedDevice!!)}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    if (!state.running) TextButton({ showUsb = true }) { Text("Change") }
                }
                if (showUsb || selectedDevice == null) {
                    UsbPanel(usbDevices, selectedDevice, state.running,
                        {
                            usbDevices = usbManager.deviceList.values.toList()
                            if (selectedDevice !in usbDevices) selectedDevice = usbDevices.firstOrNull()
                        },
                        { selectedDevice = it; showUsb = false })
                }
                if (showChannels) ChannelPanel(state, allChannels, channels, allMode,
                    { allMode = it; recordAction("channel_mode", if (it) "all" else "selected") },
                    setChannels)
                FixBanner(fixStatus)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (searchKeep != null && nearbyDevices.isEmpty()) Text("Nothing matches “${searchQuery.trim()}”. ✕ clears the search.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.moveSuggested) Text("No new AP or distinct receiver position for 2 minutes. Try another spot.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                if (!state.running && state.missionLogPath != null) Text("Capture saved. PDF on request in Missions. Start continues; Reset closes this mission.",
                    style = MaterialTheme.typography.bodySmall)
                if (state.pcapTruncated) Text("PCAP recording stopped at the 200 MB limit.", color = MaterialTheme.colorScheme.error)
                if (nearbyDevices.isEmpty() && !state.running) Text(
                    if (selectedDevice == null) "Connect the USB adapter, then press Start below to capture."
                    else "No devices yet. Press Start below to capture; devices show up here as they are heard.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
               }
              }
                nearbyItems(nearbyDevices, favorites, toggleFavorite, resolvedHiddenAps, toggleHiddenAp, restoreHiddenKey,
                    showHiddenAps, hideNoise, noisePatterns, nearbySort,
                    showFavoriteCards, { showFavoriteCards = !showFavoriteCards },
                    showUnassociatedCards, { showUnassociatedCards = !showUnassociatedCards },
                    showApCards, { showApCards = !showApCards }, matchedMacs, matchesFirst, deviceStatus,
                    seen = seenSpans,
                    attacksReady = state.running,
                    kicking = if (replaying) null else state.kick,
                    harvesting = if (replaying) null else state.harvest?.takeIf { it.result == null }?.let { it.ap to it.client },
                    wps = if (replaying) null else state.wps,
                    karma = if (replaying) null else state.karma,
                    karmaEligible = { row -> KarmaUi.eligible(row.first, targeted = true) },
                    luckyRunning = luckyShotRunning,
                    onAttack = if (!replaying) { row, kind ->
                        // UX round 5: attacks run right on the card — start/
                        // stop; the icon spins here. No favorite-on-attack
                        // (the ★ alone toggles it, user 2026-12-31).
                        when (kind) {
                            CardAttack.KICK -> startOrStopKick(row)
                            CardAttack.HARVEST -> startOrStopHarvest(row)
                            CardAttack.PIXIE -> startOrStopPixie(row)
                            CardAttack.LUCKY -> startLuckyShot(row)
                            CardAttack.KARMA -> startOrStopKarma(row)
                        }
                    } else null,
                    kickable = { row -> !replaying && MonitorKick.target(row, kickAps) != null },
                    pixieEligible = { row -> LuckyShotUi.pixieDustEligible(row.first) },
                    onHideDevice = { mac ->
                        hiddenDevices = if (mac in hiddenDevices) hiddenDevices - mac else hiddenDevices + mac
                    },
                    hiddenDevices = hiddenDevices,
                    onUnhideDevice = { mac -> hiddenDevices = hiddenDevices - mac },
                    apMasks = buildMap<String, MutableList<Int>> {
                        for ((d, _) in displayDevices) for ((ap, mask) in d.handshakes) {
                            getOrPut(ap) { mutableListOf<Int>() }.add(mask)
                        }
                    },
                    onChannelFocus = { ch ->
                        // Focus the capture on one channel: the workspace
                        // channel set becomes just it (the Channels control
                        // and Start pick it up; a running capture applies it
                        // at the next Start — toast says so). Validated
                        // against the survey set so an attacker-claimed
                        // channel can never be persisted (review).
                        val ok = ch in UsbMonitorNative.DEFAULT_CHANNELS.toList()
                        if (!ok) {
                            Toast.makeText(context, "Channel $ch is not in the capture set — not focused", Toast.LENGTH_SHORT).show()
                            return@nearbyItems
                        }
                        channels = setOf(ch)
                        allMode = false
                        settingsRepository.monitorChannels = setOf(ch)
                        Toast.makeText(context,
                            if (state.running) "Focused on channel $ch — restart Start to apply"
                            else "Focused on channel $ch — the next capture listens only there",
                            Toast.LENGTH_LONG).show()
                    },
                    onLocate = { mac ->
                        // 📍 on a card: the Mission map, focused on that device.
                        selectedLocationMac = mac
                        followMe = false
                        selectTab(MonitorTab.MAPPING)
                        locationRecenter++
                    })
            }
            }
            // Same pattern as Net ops (user, 2026-12-22: all views alike):
            // the filter menu (burger) left of the single search line, below
            // the list.
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                // Two labeled menus (user 2027-01-03): Filter (the kinds)
                // and Options (time, order, view) — replacing the burger.
                MenuButton("▽", "Filter") {
                    SniffedDevices.Kind.entries.forEach { kind ->
                        MenuChip(kind in focusedKinds, {
                            focusedKinds = if (kind in focusedKinds) focusedKinds - kind else focusedKinds + kind
                            if (!replaying) recordAction("filter_focus", focusedKinds.joinToString(",") { it.name })
                        }, "${kindIcon(kind)} ${kind.label}")
                    }
                }
                MenuButton("⚙", "Options") {
                    MenuSection("Time")
                    MenuChip(seenWithinMin != 0, {
                        val options = MonitorAgeFilter.OPTIONS
                        setSeenWithin(options[(options.indexOf(seenWithinMin) + 1).mod(options.size)])
                    }, if (seenWithinMin != 0) "⏱ ${MonitorAgeFilter.label(seenWithinMin)}" else "⏱ Any time")
                    HorizontalDivider()
                    MenuSection("Order")
                    MenuChip(matchesFirst, {
                        focusedKinds = emptySet(); matchesFirst = !matchesFirst
                        recordAction("matches_first", matchesFirst.toString())
                    }, "Known first (${matchedMacs.size})")
                    // The three-state rotating cycler (user 2027-01-02).
                    MenuChip(false, {
                        val order = listOf(NearbySort.NEWEST, NearbySort.RSSI, NearbySort.LAST_SEEN)
                        val cur = order.firstOrNull { it.name == sortName } ?: NearbySort.NEWEST
                        sortName = order[(order.indexOf(cur) + 1) % order.size].name
                        recordAction("nearby_sort", sortName)
                    }, when (sortName) {
                        NearbySort.RSSI.name -> "↕ Strongest first"
                        NearbySort.LAST_SEEN.name -> "↕ Latest first"
                        else -> "↕ Newest first"
                    })
                    HorizontalDivider()
                    MenuSection("View")
                    MenuChip(showHiddenAps, { focusedKinds = emptySet(); showHiddenAps = !showHiddenAps },
                        "⊘ Hidden APs (${resolvedHiddenAps.size})")
                    MenuChip(hideNoise, {
                        hideNoise = !hideNoise
                        settingsRepository.monitorHideNoise = hideNoise
                        recordAction("noise_filter", if (hideNoise) "on" else "off")
                    }, "Hide noise ($noiseCount)")
                }
                OutlinedTextField(searchQuery, { searchQuery = it }, Modifier.weight(1f),
                    placeholder = { Text("Search ${nearbyDevices.size} devices…") }, singleLine = true)
            }
        } else if (selected == MonitorTab.MISSIONS) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ selectTab(MonitorTab.NEARBY) }) { Text("← Back") }
                Text("🎯 Missions", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                // The adapter's saved hunts, each with its walk to line up on the map.
                var hunts by remember { mutableStateOf(false) }
                TextButton({ hunts = true }) { Text("🗂 Hunts") }
                if (hunts) com.whyfi.app.hunt.HuntArchiveDialog(source = com.whyfi.app.hunt.UsbHuntSource.NAME) { hunts = false }
            }
            BackHandler { selectTab(MonitorTab.NEARBY) }
            MissionView(context, settingsRepository, missions, missionsLoading, { missionRevision++ }, vendorTable,
                onOpenLocation = { path, mac ->
                    selectedMissionLogPath = path
                    selectedLocationMac = mac
                    replayFraction = 1f
                    settledFraction = 1f
                    replayPlaying = false
                    locationTargets = emptyList()
                    selectedName = MonitorTab.MAPPING.name
                    locationRecenter++
                }, onContinue = continueMission, continuingMissionId = continuingMissionId,
                onClose = if (state.running) null else ({ closingFromMissions = true; pendingReset = true }),
                continueError = continueError, onDeleted = { path ->
                    missions = missions.filterNot { it.log.absolutePath == path }
                    if (File(path).parentFile?.name == settingsRepository.activeMonitorMissionId) {
                        settingsRepository.activeMonitorMissionId = null
                        favorites = emptySet()
                        settingsRepository.monitorFavoriteMacs = emptySet()
                        showHiddenAps = false
                        recordedDevices = emptyList()
                        displayDevices = emptyList()
                        displayMatches = emptySet()
                        selectedLocationMac = null
                        locationTargets = emptyList()
                        service?.clearFinishedMonitor()
                    }
                    missionRevision++
                    if (selectedMissionLogPath == path) {
                        selectedMissionLogPath = null
                        selectedLocationMac = null
                        replayMission = null
                    }
                }, activeLogPath = state.missionLogPath.takeIf { state.running },
                modifier = Modifier.weight(1f))
        } else if (selected == MonitorTab.MAPPING) {
          // No search line on the map, so a query typed in a list tab doesn't filter it.
          @Suppress("NAME_SHADOWING") val searchKeep: Set<String>? = null
          // The hunted device counts as a map target even while the map (which
          // reports the targets) isn't shown, and when it isn't a favorite.
          val huntingTarget = hunt.state.collectAsState().value.target
          val focusMac = selectedLocationMac?.takeIf { mac -> locationTargets.any { it.mac == mac } || huntingTarget?.id == mac }
          LaunchedEffect(focusMac, replaying) {
              if (hunt.active && (replaying || hunt.state.value.target?.id != focusMac)) hunt.stop()
          }
          MonitorMapTargetSelector(
              locationTargets.filter { searchKeep == null || it.mac in searchKeep } +
                  listOfNotNull(huntingTarget?.takeIf { t -> locationTargets.none { it.mac == t.id } }
                      ?.let { MonitorLocationTarget(it.id, it.label, 0) }),
              focusMac,
              onSelect = { mac ->
                  selectedLocationMac = mac
                  if (mac == null) focusedKinds = emptySet() else followMe = false
              },
              seenWithinMin, {},
              trailing = if (focusMac == null || replaying) null else ({
                  com.whyfi.app.hunt.MapHuntToggle(hunt.showing, { on ->
                      if (on) { if (!huntRefused()) startHunt(focusMac) } else hunt.showing = false
                  }, Modifier.padding(end = 4.dp))
              }),
              huntActions = if (hunt.showing && focusMac != null && !replaying) ({ com.whyfi.app.hunt.HuntBarActions(hunt) }) else null)
          if (hunt.showing && focusMac != null && !replaying) {
              BackHandler { hunt.showing = false }
              com.whyfi.app.hunt.HuntScreen(hunt, Modifier.weight(1f))
          } else
          Box(Modifier.weight(1f).fillMaxWidth()) {
            MonitorMappingView(context, state, favorites, staleMacs +
                (searchKeep?.let { keep -> ageBase.map { it.first.mac }.filterNot { it in keep } } ?: emptyList()) + if (replaying) emptySet() else
                resolvedHiddenAps.filterNot { it.startsWith("ssid:") }.toSet() +
                    displayDevices.filter { MonitorApVisibility.isHidden(it.first, resolvedHiddenAps) }.map { it.first.mac },
                settingsRepository.activeMonitorMissionId,
                selectedMissionLogPath, activeReplay,
                replayCutoffMs,
                // The Seen window as a wall-clock bound: the slider moves the
                // evidence (cones, accuracy rings, estimates, route), not
                // just the device list (bench round 2026-12-22).
                if (seenWindowMin > 0) filterNowMs - seenWindowMin * 60_000L else 0L,
                localizationMethod,
                followMe, selectedLocationMac,
                { locationTargets = it }, { locationSummary = it }, locationRefresh, locationRecenter,
                showLocationDetails, onSelectAp = { mac ->
                    selectedLocationMac = mac
                    followMe = false
                }, onFavoriteAp = toggleFavorite,
                Modifier.fillMaxSize(), onUserPan = { followMe = false }, liveLocations = frozenLocations.orEmpty(),
                onLocationPermissionChanged = { locationPermissionRevision++ },
                layers = MonitorMapLayers(mapAccuracy, mapCones, mapReadings, mapPath),
                )
            // Same buttons and layers as the phone's Mission map, on the map
            // itself, live and in replay (mission.MapOverlayControls).
            com.whyfi.app.mission.MapOverlayControls(
                Modifier.align(Alignment.BottomEnd),
                detailsOpen = showLocationDetails, onDetails = { showLocationDetails = !showLocationDetails },
                onRefresh = { locationRefresh++ },
                follow = followMe, onFollowChange = { enabled ->
                    followMe = enabled
                    if (enabled) { selectedLocationMac = null; locationRecenter++ }
                },
            ) {
                com.whyfi.app.mission.MapLayerChip("◎ Estimate: ${localizationMethod.label}", true) {
                    estimateMethod = MonitorLocalization.Method.entries[
                        (MonitorLocalization.Method.entries.indexOf(localizationMethod) + 1) % MonitorLocalization.Method.entries.size].name
                }
                com.whyfi.app.mission.MapLayerChip("◎ Accuracy", mapAccuracy) { mapAccuracy = !mapAccuracy }
                com.whyfi.app.mission.MapLayerChip("Cones", mapCones) { mapCones = !mapCones }
                com.whyfi.app.mission.MapLayerChip("Readings", mapReadings) { mapReadings = !mapReadings }
                com.whyfi.app.mission.MapLayerChip("Path", mapPath) { mapPath = !mapPath }
            }
          }
        } else {
            if (replaying && activeReplay?.snapshots?.isEmpty() == true) Text(
                "This older mission did not save device roles or category snapshots.",
                modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
            // Net ops: one unified device list. The multi-select filter menu
            // and the single search line sit below the table.
            val apMasksForEvidence = buildMap<String, MutableList<Int>> {
                val source = if (replaying) replayDevices else displayDevices
                for ((d, _) in source) for ((ap, mask) in d.handshakes) {
                    getOrPut(ap) { mutableListOf<Int>() }.add(mask)
                }
            }
            // 🔑 Rows with crackable evidence: a client's own complete 4-way
            // or the AP's aggregated client evidence (user 2027-01-02).
            val keyMacs = (if (replaying) replayDevices else displayDevices)
                .filter { (d, _) -> if (d.isAp) LuckyShotUi.apKeyState(d, replayDevices.ifEmpty { displayDevices }) == LuckyShotUi.KeyState.COMPLETE
                    else LuckyShotUi.keyState(d) == LuckyShotUi.KeyState.COMPLETE }
                .map { it.first.mac }.toSet()
            val netOpsRows = MonitorNetOpsFilter.keep(
                categoryDevices,
                netOpsFilters,
                threatNotes.keys, twinMacs, coTravelNotes.keys,
                karmaCaughtMacs, keyMacs,
            ).filter { netOpsQuery.isBlank() || (it.first.mac + " " + SniffedDevices.displayName(it.first, it.second) +
                " " + it.first.ssid + " " + it.first.probed.joinToString(" ") + " " + it.second.vendor.orEmpty())
                .contains(netOpsQuery, ignoreCase = true) }
                // Hidden devices (APs + ⊘-hidden) show in Net ops only while
                // the burger's 🙈 chip is on (user 2026-12-31).
                .filter { replaying || netOpsShowHidden || !MonitorApVisibility.isHidden(it.first, resolvedHiddenAps) }
                .filter { replaying || netOpsShowHidden || it.first.mac !in hiddenDevices }
            // APs for the client-kick inference: a client whose probes name
            // a beaconed SSID is kickable via that AP.
            val kickApsLocal = kickAps
            NetOpsTable(netOpsRows,
                threatNotes, twinNotes, coTravelNotes,
                threatsIgnored, coTravelIgnored,
                kickAps,
                // ⚡ needs a running capture: TX rides the live capture's
                // claimed handle. Without one the icon would look broken
                // (bench round 2026-12-22: "not able to execute a kick").
                kickEnabled = state.running,
                showIcons = !netOpsIconsCollapsed,
                keyNotes = netOpsKeyNotes,
                Modifier.weight(1f).padding(12.dp),
                referenceMs = replayReferenceMs.takeIf { replaying },
                matches = if (replaying) emptySet() else matchedMacs, matchesFirst = matchesFirst,
                sort = MonitorNetOpsFilter.Sort.entries.firstOrNull { it.name == netOpsSort }
                    ?: MonitorNetOpsFilter.Sort.NEWEST,
                favorites = if (replaying) emptySet() else favorites,
                harvesting = if (replaying) null else state.harvest
                    ?.takeIf { it.result == null }?.let { it.ap to it.client },
                deviceStatus = if (replaying) emptyMap() else deviceStatus,
                seen = if (replaying) replaySeen else seenSpans + recordedSeen,
                nowWallMs = if (replaying) replayCutoffMs else System.currentTimeMillis(),
                replaying = replaying,
                kicking = if (replaying) null else state.kick,
                kickMode = kickModeNow,
                kickIntensity = kickIntensityNow,
                onIgnoreThreat = { key ->
                    threatsIgnored = if (key in threatsIgnored) threatsIgnored - key else threatsIgnored + key
                    settingsRepository.monitorThreatsIgnored = threatsIgnored
                    if (!replaying) recordAction("threat_ignored", "$key:${key in threatsIgnored}")
                },
                onIgnoreCoTravel = { mac ->
                    coTravelIgnored = if (mac in coTravelIgnored) coTravelIgnored - mac else coTravelIgnored + mac
                    settingsRepository.monitorCoTravelIgnored = coTravelIgnored
                    if (!replaying) recordAction("co_travel_ignored", "$mac:${mac in coTravelIgnored}")
                },
                onOpenMap = { mac ->
                    selectedLocationMac = mac
                    followMe = false
                    selectedName = MonitorTab.MAPPING.name
                    locationRecenter++
                },
                onKick = ::startOrStopKick,
                onHarvest = ::startOrStopHarvest,
                onPixie = ::startOrStopPixie,
                onLuckyShot = ::startLuckyShot,
                onThreatInfo = { row ->
                    threatInfoMac = row.first.mac
                    val notes = listOfNotNull(threatNotes[row.first.mac], twinNotes[row.first.mac])
                    threatInfoText = if (notes.isEmpty()) "No note recorded for this device."
                    else notes.joinToString("\n")
                },
                wpsRunning = state.wps?.takeIf { it.phase != "done" },
                apMasks = apMasksForEvidence,
            )
            // A menu cycle of the kick settings (mode or intensity): with no
            // kick running it only turns the state; with one running it
            // restarts it live in the new settings — kickStart replaces the
            // running kick itself and refuses (-2) before touching it, so a
            // refused restart leaves the old kick running and BOTH settings
            // unchanged (the v178 chip ruling, extended to intensity).
            // Parses the live strings, not the composed nows (the
            // estimateMethod pattern): two taps before a recomposition must
            // not both cycle the same stale value.
            fun cycleKickSetting(compute: (MonitorKickMode, MonitorKickIntensity) ->
                Pair<MonitorKickMode, MonitorKickIntensity>) {
                val curMode = MonitorKickMode.entries.firstOrNull { it.name == kickMode } ?: MonitorKickMode.DEAUTH
                val curIntensity = MonitorKickIntensity.entries.firstOrNull { it.name == kickIntensity }
                    ?: MonitorKickIntensity.CONTINUOUS
                val (nextMode, nextIntensity) = compute(curMode, curIntensity)
                val active = state.kick
                if (active == null) {
                    kickMode = nextMode.name
                    kickIntensity = nextIntensity.name
                } else {
                    val target = MonitorKick.Target(active.ap, active.client)
                    scope.launch {
                        val code = withContext(Dispatchers.IO) {
                            service?.kickStart(target, nextMode, nextIntensity)
                        } ?: -1
                        // Both settings follow only a start that went live.
                        val settled = MonitorKickUi.modeAfterRestart(curMode, nextMode, code)
                        kickMode = settled.name
                        val settledIntensity = if (code >= 0) nextIntensity else curIntensity
                        kickIntensity = settledIntensity.name
                        Toast.makeText(context, MonitorKickUi.startToast(target, nextMode, code), Toast.LENGTH_SHORT).show()
                    }
                }
            }
            // Order lives in the burger now (user 2027-01-02: the three-state
            // cycler, same as the scan view). Column headers still sort their
            // own column on top of the burger's base order.
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                // Three labeled menus (user 2027-01-03): Filter (the
                // categories), Action (icons, kick, lure) and Options (time,
                // with me, order) — replacing the burger and the « icons chip.
                MenuButton("▽", "Filter") {
                    MonitorNetOpsFilter.Filter.entries.forEach { f ->
                        val count = categoryDevices.count { r -> f in MonitorNetOpsFilter.categories(r, threatNotes.keys, twinMacs, coTravelNotes.keys, karmaCaughtMacs, keyMacs) }
                        MenuChip(f in netOpsFilters,
                            { netOpsFilters = if (f in netOpsFilters) netOpsFilters - f else netOpsFilters + f
                              if (!replaying) recordAction("netops_filters", netOpsFilters.joinToString(",") { it.name }) },
                            "${f.label} ($count)")
                    }
                }
                MenuButton("⚒", "Action") {
                    MenuChip(netOpsIconsCollapsed, { netOpsIconsCollapsed = !netOpsIconsCollapsed },
                        if (netOpsIconsCollapsed) "Show action icons" else "Hide action icons")
                    HorizontalDivider()
                    MenuSection("Kick")
                    MenuChip(false, { cycleKickSetting { m, i -> m.next() to i } }, "⚡ Kick: ${kickModeNow.label}")
                    MenuChip(false, { cycleKickSetting { m, i -> m to i.next() } }, "⚡ Intensity: ${kickIntensityNow.label}")
                    HorizontalDivider()
                    MenuSection("Lure")
                    MenuChip(state.karma?.ssid == null && state.karma != null, { toggleKarmaAny() },
                        if (state.karma?.ssid == null && state.karma != null) "🧲 Any probe — running, tap to stop" else "🧲 Any probe")
                }
                MenuButton("⚙", "Options") {
                    MenuSection("Time")
                    MenuChip(seenWithinMin != 0, {
                        val options = MonitorAgeFilter.OPTIONS
                        setSeenWithin(options[(options.indexOf(seenWithinMin) + 1).mod(options.size)])
                    }, if (seenWithinMin != 0) "⏱ ${MonitorAgeFilter.label(seenWithinMin)}" else "⏱ Any time")
                    HorizontalDivider()
                    MenuSection("With me")
                    MenuChip(false, {
                        val options = MonitorCoTravel.PLACE_OPTIONS
                        coTravelMinPlaces = options[(options.indexOf(coTravelMinPlaces) + 1).mod(options.size)]
                        settingsRepository.monitorCoTravelMinPlaces = coTravelMinPlaces
                        if (!replaying) recordAction("co_travel_threshold", coTravelMinPlaces.toString())
                    }, "👣 ≥ $coTravelMinPlaces places")
                    HorizontalDivider()
                    MenuSection("Order")
                    MenuChip(false, {
                        val order = listOf(MonitorNetOpsFilter.Sort.NEWEST, MonitorNetOpsFilter.Sort.STRONGEST, MonitorNetOpsFilter.Sort.LATEST)
                        val cur = order.firstOrNull { it.name == netOpsSort } ?: MonitorNetOpsFilter.Sort.NEWEST
                        netOpsSort = order[(order.indexOf(cur) + 1) % order.size].name
                        recordAction("netops_order", netOpsSort.lowercase())
                    }, when (netOpsSort) {
                        MonitorNetOpsFilter.Sort.STRONGEST.name -> "↕ Strongest first"
                        MonitorNetOpsFilter.Sort.LATEST.name -> "↕ Latest first"
                        else -> "↕ Newest first"
                    })
                }
                OutlinedTextField(netOpsQuery, { netOpsQuery = it }, Modifier.weight(1f),
                    placeholder = { Text("Search ${netOpsRows.size} devices…") }, singleLine = true)
            }
        }
        if (selected != MonitorTab.MISSIONS && selected != MonitorTab.SETUP) {
            if (replaying && selected != MonitorTab.NEARBY && timeline.second > timeline.first) {
                Slider(replayFraction, onValueChange = { replayPlaying = false; replayFraction = it },
                    onValueChangeFinished = { settledFraction = replayFraction },
                    modifier = Modifier.fillMaxWidth().height(32.dp).padding(horizontal = 10.dp))
            }
            Surface(Modifier.fillMaxWidth(), tonalElevation = 5.dp, shadowElevation = 5.dp) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                    if (replaying && selected != MonitorTab.NEARBY) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton({
                                if (replayFraction >= 1f) { replayFraction = 0f; settledFraction = 0f }
                                replayPlaying = !replayPlaying
                            }, enabled = activeReplay != null && timeline.second > timeline.first,
                                modifier = Modifier.size(44.dp).semantics {
                                    contentDescription = if (replayPlaying) "Pause mission replay" else "Play mission replay at ten times speed"
                                }) { Text(if (replayPlaying) "Ⅱ" else "▶", style = MaterialTheme.typography.titleLarge) }
                            Text(activeReplay?.let {
                                "${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(replayCutoffMs))} · " +
                                    if (selected == MonitorTab.MAPPING) locationSummary else "${replayDevices.size} devices"
                            } ?: "Loading mission…", modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            TextButton({
                                selectedMissionLogPath = null
                                selectedLocationMac = null
                                locationTargets = emptyList()
                            }) { Text("Live") }
                        }
                    } else if (selected == MonitorTab.MAPPING) {
                        // Like the phone's Mission bar: Start/Stop and the
                        // status; the map's buttons and layers float on the
                        // map (PCAP stays on the Scan tab).
                        Row(Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (state.running) Button({ service?.stopMonitor() },
                                enabled = state.status != "Starting…" && state.status != "Stopping…" &&
                                    state.status != "Saving capture…") { Text("Stop") }
                            else Button(startMonitor, enabled = !starting && continuingMissionId == null && selectedDevice != null) {
                                Text(if (starting) "Starting…" else "Start")
                            }
                            // The time slider; the status it replaced is in ⓘ (user, 2026-12-21).
                            com.whyfi.app.mission.TimeRangeSlider(seenWithinMin,
                                "${ageBase.size - staleMacs.size}/${ageBase.size}", setSeenWithin, Modifier.weight(1f))
                        }
                    } else {
                        Text(if (selected == MonitorTab.MAPPING) locationSummary
                            else buildString {
                                append("${state.frames} frames")
                                // Compressed beamforming reports (VHT + HE) and distinct
                                // beamformee>beamformer links; shown while running so a 0 is visible too.
                                if (state.running || state.bfiFrames > 0)
                                    append(" · BFI ${state.bfiFrames} (${state.bfiLinks} ${if (state.bfiLinks == 1L) "link" else "links"})")
                                if (selected == MonitorTab.NEARBY) append(when {
                                    state.pcapPath != null -> " · PCAP ${formatPcapBytes(state.pcapBytes)}"
                                    state.running -> " · PCAP off"
                                    recordPcap -> " · PCAP armed"
                                    else -> " · PCAP off"
                                })
                                append(" · ${state.status}")
                            },
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (state.running) Button({ service?.stopMonitor() },
                                enabled = state.status != "Starting…" && state.status != "Stopping…" &&
                                    state.status != "Saving capture…") { Text("Stop") }
                            else Button(startMonitor, enabled = !starting && continuingMissionId == null && selectedDevice != null) {
                                Text(if (starting) "Starting…" else "Start")
                            }
                            if (selected == MonitorTab.NEARBY) TextButton({ pendingReset = true },
                                enabled = !state.running && !starting && !pendingStart && continuingMissionId == null) { Text("Reset") }
                            // The device-list refresh control (user 2026-12-31:
                            // compact icon toggle — 📜 auto feed, ✋ manual +
                            // ⟳; no text label).
                            IconButton({
                                autoUpdate = !autoUpdate
                                recordAction("update_mode", if (autoUpdate) "auto" else "manual")
                            }, modifier = Modifier.size(40.dp).semantics {
                                contentDescription = if (autoUpdate) "List updates: auto (paper roll) — tap to freeze"
                                else "List updates: manual (hand) — tap to follow the capture"
                            }) { Text(if (autoUpdate) "📜" else "✋", style = MaterialTheme.typography.titleMedium) }
                            if (!autoUpdate) {
                                IconButton({
                                    displayDevices = MonitorInventory.merge(recordedDevices, state.devices.map { it.first }).map { d ->
                                        d to SniffedDevices.guess(d) { vendorTable?.vendorOf(d.mac) }
                                    }
                                    displayMatches = MonitorInventory.matches(recordedDevices, state.devices.map { it.first })
                                    recordAction("display_refresh", "")
                                }, modifier = Modifier.size(40.dp).semantics {
                                    contentDescription = "Refresh displayed devices${if (newDevices > 0) ", $newDevices new" else ""}"
                                }) { Text("⟳", style = MaterialTheme.typography.titleMedium) }
                            }
                            Spacer(Modifier.weight(1f))
                            if (selected == MonitorTab.NET_OPS) {
                                TextButton({ showIconLegend = true }) { Text("ⓘ") }
                            }
                            if (selected == MonitorTab.NEARBY) {
                                TextButton({ showChannels = !showChannels }) {
                                    Text(if (showChannels) "Channels ▼" else "Channels ▲")
                                }
                            }
                        }
                    }
                }
            }
        }
        // Search lines live below each list now (Net ops and Live, user
        // 2026-12-22: all views alike); the map keeps no search line at all
        // (user, 2026-12-21).

        // 🧲 The first catch of a lure run toasts ONCE (user 2027-01-02:
        // a note when a pair is lured, without spamming — the counter in
        // the burger's 🧲 filter carries the running total after that).
        var karmaCatchNotified by remember { mutableStateOf(false) }
        LaunchedEffect(state.karma?.pairs) {
            val k = state.karma ?: run { karmaCatchNotified = false; return@LaunchedEffect }
            if (!karmaCatchNotified && k.pairs > 0) {
                karmaCatchNotified = true
                Toast.makeText(context,
                    "🧲 First catch — pairs are coming in. The burger's 🧲 Caught filter counts them.",
                    Toast.LENGTH_LONG).show()
            }
        }
        // 🔑 The FIRST complete key of a mission toasts once (user
        // 2027-01-02) — passive or lured, the moment the capture holds
        // something crackable.
        var keyNotifiedFor by remember { mutableStateOf(-1) }
        LaunchedEffect(displayDevices.size, missionRevision) {
            if (replaying || keyNotifiedFor == missionRevision) return@LaunchedEffect
            val any = displayDevices.any { (d, _) ->
                if (d.isAp) LuckyShotUi.apKeyState(d, displayDevices) == LuckyShotUi.KeyState.COMPLETE
                else LuckyShotUi.keyState(d) == LuckyShotUi.KeyState.COMPLETE
            }
            if (any) {
                keyNotifiedFor = missionRevision
                Toast.makeText(context,
                    "🔑 A complete handshake is in the capture — the 🔑 on the row is solid. Lucky shot!",
                    Toast.LENGTH_LONG).show()
            }
        }
        // 🔑 A finished harvest toasts once per result (the state is sticky
        // — harvestShown holds the last already-shown result identity).
        LaunchedEffect(state.harvest?.result) {
            val h = state.harvest ?: return@LaunchedEffect
            val r = h.result ?: return@LaunchedEffect
            val key = "${h.startedAtElapsedMs}:$r"
            if (harvestShown == key) return@LaunchedEffect
            harvestShown = key
            Toast.makeText(context, if (r == "complete")
                "🔑 Handshake captured — the 🔑 on the row turned solid. Try the lucky shot!"
                else "🔑 Harvest timed out without a full handshake (kick sent, nothing caught)",
                Toast.LENGTH_LONG).show()
        }
        if (karmaResult != null) AlertDialog(onDismissRequest = { karmaResult = null },
            title = { Text("🧲 Karma") },
            text = { Text(karmaResult.orEmpty()) },
            confirmButton = { TextButton({ karmaResult = null }) { Text("Close") } })

        if (luckyShotResult != null) AlertDialog(onDismissRequest = { luckyShotResult = null },
            title = { Text("🔑 Lucky shot") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(luckyShotResult.orEmpty())
                    // Not recovered -> THE HASH is the result (user
                    // 2026-12-31: "password not recovered, here is the
                    // hash"): shown in the dialog, copyable.
                    if (luckyShotPsk == null && luckyShotHc != null) {
                        Text("Hashcat-22000 line:", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer {
                            Text(luckyShotHc.orEmpty(), style = MaterialTheme.typography.bodySmall,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                        }
                    } else if (luckyShotHc != null) Text(
                        "The handshake is also copied as a hashcat-22000 line — paste into hashcat or an online cracker.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                Row {
                    if (luckyShotPsk != null) TextButton({
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(luckyShotPsk.orEmpty()))
                        Toast.makeText(context, "Password copied to the clipboard", Toast.LENGTH_SHORT).show()
                    }) { Text("Copy password") }
                    if (luckyShotHc != null) TextButton({
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(luckyShotHc.orEmpty()))
                        Toast.makeText(context, "Hashcat line copied to the clipboard", Toast.LENGTH_SHORT).show()
                    }) { Text("Copy hash") }
                    TextButton({ luckyShotResult = null }) { Text("Close") }
                }
            })

        // Pixie result (once per run): PIN + password with copy buttons.
        val wpsDone = state.wps?.takeIf { it.phase == "done" }
        if (wpsDone != null) {
            LaunchedEffect(wpsDone.ap, wpsDone.pin, wpsDone.psk, wpsDone.error) {
                val key = "${wpsDone.ap}|${wpsDone.pin}|${wpsDone.psk}|${wpsDone.error}"
                if (wpsResultShown != key) {
                    wpsResultShown = key
                }
            }
        }
        if (wpsDone != null && wpsResultShown == "${wpsDone.ap}|${wpsDone.pin}|${wpsDone.psk}|${wpsDone.error}") {
            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            AlertDialog(onDismissRequest = { },
                title = { Text("🪄 Pixie-Dust") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (wpsDone.error != null) "No luck: ${wpsDone.error}" else "The exchange finished.")
                        wpsDone.pin?.let { Text("PIN: $it", style = MaterialTheme.typography.bodyMedium) }
                        wpsDone.psk?.let { Text("Wi-Fi password: $it", style = MaterialTheme.typography.bodyMedium) }
                    }
                },
                confirmButton = {
                    Row {
                        if (wpsDone.pin != null) TextButton({
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(wpsDone.pin))
                            Toast.makeText(context, "PIN copied", Toast.LENGTH_SHORT).show()
                        }) { Text("Copy PIN") }
                        if (wpsDone.psk != null) TextButton({
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(wpsDone.psk))
                            Toast.makeText(context, "Password copied", Toast.LENGTH_SHORT).show()
                        }) { Text("Copy password") }
                        TextButton({ wpsResultShown = "" }) { Text("Close") }
                    }
                })
        }

        if (threatInfoMac != null) AlertDialog(
            onDismissRequest = { threatInfoMac = null },
            title = { Text("⚠ Threat near us") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    threatInfoText.split("\n").forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    HorizontalDivider()
                    val legend = MonitorIconLegend.THREAT
                    Text(legend.title, style = MaterialTheme.typography.bodyLarge)
                    Text(legend.description, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton({ threatInfoMac = null }) { Text("Close") } })

        // The Net ops icon legend, in the update dialog's style (user likes
        // that design): one block per leading icon, in render order.
        if (showIconLegend) AlertDialog(
            onDismissRequest = { showIconLegend = false },
            title = { Text("Net ops icons") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MonitorIconLegend.entries.forEach { e ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                if (e == MonitorIconLegend.MAP) "🗺" else e.glyph,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Column {
                                Text(e.title, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    e.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    "Tap: ${e.tap}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Text(
                        "Dimmed rows are ⊘-ignored threats — still visible, no longer counted.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = { TextButton({ showIconLegend = false }) { Text("OK") } },
        )

        // 📍 The drift suggestion (user 2027-01-02): offered at Start when
        // the receiver left the mission's area, or stands on a former
        // mission's ground.
        val closeCurrentMission: () -> Unit = {
            recordAction("mission_closed", "")
            val closedId = settingsRepository.activeMonitorMissionId
            if (closedId != null && settingsRepository.monitorAutoUpload && settingsRepository.isConfigured) runCatching {
                val dir = File(context.getExternalFilesDir(null), "monitor-missions/$closedId")
                MonitorUploadWorker.enqueue(context, closedId, File(dir, "capture.pcap").isFile)
            }
            settingsRepository.activeMonitorMissionId = null
            favorites = emptySet()
            settingsRepository.monitorFavoriteMacs = emptySet()
            showHiddenAps = false
            recordedDevices = emptyList()
            displayDevices = emptyList()
            displayMatches = emptySet()
            service?.clearFinishedMonitor()
            missionRevision++
        }
        LaunchedEffect(continuingMissionId) {
            // Continue-a-nearby-mission chosen in the drift dialog: once the
            // continue settled, the capture starts right after.
            if (continuingMissionId == null && startAfterContinue) {
                startAfterContinue = false
                startCapture()
            }
        }
        if (driftSuggestion != null) AlertDialog(
            onDismissRequest = { driftSuggestion = null },
            title = { Text(when (val sug = driftSuggestion) {
                is MissionDrift.Suggestion.NewMission -> "Moved away from this mission"
                is MissionDrift.Suggestion.ContinueNearby -> "Near \"${sug.mission.name}\""
                else -> "Mission area"
            }) },
            text = { Text(when (val sug = driftSuggestion) {
                is MissionDrift.Suggestion.NewMission ->
                    "You are about ${"%.0f".format(sug.distanceM)} m from this mission's center. Start a fresh mission here, or continue the current one?"
                is MissionDrift.Suggestion.ContinueNearby ->
                    "You are about ${"%.0f".format(sug.distanceM)} m from the center of mission \"${sug.mission.name}\". Continue it here, or keep the current mission?"
                else -> ""
            }) },
            confirmButton = { TextButton({
                val sug = driftSuggestion
                driftSuggestion = null
                when (sug) {
                    is MissionDrift.Suggestion.NewMission -> { closeCurrentMission(); startCapture() }
                    is MissionDrift.Suggestion.ContinueNearby -> {
                        missions.firstOrNull { it.directory.name == sug.mission.id }?.let { m ->
                            startAfterContinue = true
                            continueMission(m)
                        } ?: run { startCapture() }
                    }
                    else -> {}
                }
            }) { Text(when (driftSuggestion) {
                is MissionDrift.Suggestion.NewMission -> "New mission"
                is MissionDrift.Suggestion.ContinueNearby -> "Continue it"
                else -> "OK"
            }) } },
            dismissButton = { TextButton({
                driftSuggestion = null
                startCapture()
            }) { Text(when (driftSuggestion) {
                is MissionDrift.Suggestion.NewMission -> "Continue current"
                is MissionDrift.Suggestion.ContinueNearby -> "Keep current"
                else -> "Cancel"
            }) } })

        if (pendingReset) AlertDialog(onDismissRequest = { pendingReset = false; closingFromMissions = false },
            title = { Text(if (closingFromMissions) "Close this mission?" else "Start a fresh mission?") },
            text = { Text("This closes the current mission and clears favorites. Its PDF, log and PCAP remain saved in Missions" +
                (if (settingsRepository.monitorAutoUpload && settingsRepository.isConfigured) " and it is uploaded" else "") +
                "; Start then begins a new mission.") },
            confirmButton = { TextButton({
                pendingReset = false
                closingFromMissions = false
                closeCurrentMission()
            }) { Text(if (closingFromMissions) "Close mission" else "Reset") } },
            dismissButton = { TextButton({ pendingReset = false; closingFromMissions = false }) { Text("Cancel") } })

    }
}

/** Receiver-position banner on the Live tab (user, 2026-11-12): green,
 * orange or red for "readings will be positioned on the server / coarsely /
 * not at all", in subtle tints with the colour carried by the dot. */
@Composable
private fun FixBanner(status: MonitorFixQuality.Status) {
    val dark = isSystemInDarkTheme()
    val dot = when (status.level) {
        MonitorFixQuality.Level.GOOD -> Color(0xFF43A047)
        MonitorFixQuality.Level.FAIR -> Color(0xFFFB8C00)
        MonitorFixQuality.Level.POOR -> Color(0xFFE53935)
    }
    Surface(color = dot.copy(alpha = if (dark) 0.16f else 0.10f), shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("●", color = dot, style = MaterialTheme.typography.bodyMedium)
            Column {
                Text(status.headline, style = MaterialTheme.typography.bodyMedium)
                Text(status.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun UsbPanel(
    usbDevices: List<UsbDevice>, selectedDevice: UsbDevice?, running: Boolean,
    onRefresh: () -> Unit, onDevice: (UsbDevice) -> Unit,
) {
    Text("USB adapter", style = MaterialTheme.typography.titleMedium)
    if (usbDevices.isEmpty()) Text("Connect an RTL8812AU/8821AU adapter via USB OTG, then refresh.")
    usbDevices.forEach { device ->
        FilterChip(selectedDevice == device, { onDevice(device) }, enabled = !running, label = {
            Text(describe(device) + (usbChip(device.vendorId, device.productId)?.let { " · $it" } ?: ""))
        })
    }
    OutlinedButton(onRefresh, enabled = !running) { Text("Refresh adapters") }
}

@Composable
private fun ChannelPanel(
    state: MonitorUiState, allChannels: Set<Int>, channels: Set<Int>, allMode: Boolean,
    onAllMode: (Boolean) -> Unit, onChannels: (Set<Int>) -> Unit,
) {
    Text("Channels", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(allMode, { onAllMode(true) }, label = { Text("All") })
        FilterChip(!allMode, { onAllMode(false) }, label = { Text("Selected (${channels.size})") })
    }
    Text("Select channels for the next 10-minute session. Counts are received frames.", style = MaterialTheme.typography.bodySmall)
    UsbMonitorNative.DEFAULT_CHANNELS.toList().chunked(3).forEach { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            row.forEach { channel ->
                val frames = state.channelFrames[channel] ?: 0
                FilterChip(allMode || channel in channels, {
                    if (allMode) { onChannels(allChannels - channel); onAllMode(false) }
                    else onChannels(if (channel in channels) channels - channel else channels + channel)
                }, label = { Text("ch $channel ($frames)") })
            }
        }
    }
    OutlinedButton({ onChannels(state.channelFrames.keys.intersect(allChannels)); onAllMode(false) },
        enabled = state.channelFrames.isNotEmpty()) { Text("Use observed channels") }
    if (state.running) Text("Changes apply to the next session.", style = MaterialTheme.typography.bodySmall)
}

private fun formatPcapBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KiB".format(bytes / 1024.0)
    else -> "%.1f MiB".format(bytes / (1024.0 * 1024.0))
}

private fun relativeSeen(ageMs: Long): String = when {
    ageMs < 1_000 -> "now"
    ageMs < 60_000 -> "${ageMs / 1_000}s ago"
    else -> "${ageMs / 60_000}m ago"
}

/** Relationship view for use in the field. Its parent scrolls while the command bar stays fixed. */
/** Wall-clock first/last seen for the Live cards (MonitorSeenClock), keyed by MAC. */
private val LocalSeenSpans = staticCompositionLocalOf<Map<String, MonitorSeenClock.Span>> { emptyMap() }

/** 🧭 on a device card: open Hunt for that device (null hides the button). */
private val LocalHuntAction = staticCompositionLocalOf<((String) -> Unit)?> { null }

private fun nearbyOrder(
    sort: NearbySort, seen: Map<String, MonitorSeenClock.Span> = emptyMap(),
): Comparator<Pair<SniffedDevices.Device, SniffedDevices.Guess>> =
    if (sort == NearbySort.NEWEST) {
        // The composite default (the Net ops table's shape): newest hearing
        // first, then the strongest, then a stable tiebreak.
        compareByDescending<Pair<SniffedDevices.Device, SniffedDevices.Guess>> { it.first.lastMs }
            .thenByDescending { it.first.bestRssi ?: Int.MIN_VALUE }
            .thenBy { it.first.mac }
    } else if (sort == NearbySort.RSSI) {
        compareByDescending<Pair<SniffedDevices.Device, SniffedDevices.Guess>> { it.first.bestRssi ?: Int.MIN_VALUE }
            .thenByDescending { it.first.lastMs }
            .thenBy { it.first.mac }
    } else {
        // Wall clock first: capture-relative lastMs restarts with every
        // continued session, so "Recorded" devices would sort wrongly.
        compareByDescending<Pair<SniffedDevices.Device, SniffedDevices.Guess>> { seen[it.first.mac]?.lastMs ?: Long.MIN_VALUE }
            .thenByDescending { it.first.lastMs }
            .thenByDescending { it.first.bestRssi ?: Int.MIN_VALUE }
            .thenBy { it.first.mac }
    }

private fun LazyListScope.nearbyItems(
    devices: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>,
    favorites: Set<String>,
    onFavorite: (String) -> Unit,
    hiddenAps: Set<String>,
    onHideAp: (SniffedDevices.Device) -> Unit,
    onRestoreHiddenKey: (String) -> Unit,
    showHiddenAps: Boolean,
    hideNoise: Boolean,
    noisePatterns: List<Regex>,
    sort: NearbySort,
    showFavorites: Boolean,
    toggleFavorites: () -> Unit,
    showUnassociated: Boolean,
    toggleUnassociated: () -> Unit,
    showAps: Boolean,
    toggleAps: () -> Unit,
    matches: Set<String>,
    matchesFirst: Boolean,
    deviceStatus: Map<String, String>,
    seen: Map<String, MonitorSeenClock.Span> = emptyMap(),
    onLocate: ((String) -> Unit)? = null,
    // UX round 2: scan cards initiate active ops — ⚡ kick and 🔑 harvest
    // (favorite + jump to Net ops + the op dialog); a solid 🔑 jumps for the
    // attacks. Null = no attack icons render (replay).
    onAttack: ((Pair<SniffedDevices.Device, SniffedDevices.Guess>, CardAttack) -> Unit)? = null,
    kickable: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Boolean = { false },
    pixieEligible: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Boolean = { false },
    karmaEligible: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Boolean = { false },
    karma: com.whyfi.app.scan.KarmaState? = null,
    /** 📶 Focus: capture only on the tapped device's channel. */
    onChannelFocus: (Int) -> Unit = {},
    /** Precomputed per-AP aggregated client-evidence masks (the AP 🔑). */
    apMasks: Map<String, List<Int>> = emptyMap(),
    /** ⊘ Hide this device from the Live view (per-mission). */
    onHideDevice: ((String) -> Unit)? = null,
    /** ⊘-hidden Live devices (render + restore list). */
    hiddenDevices: Set<String> = emptySet(),
    onUnhideDevice: (String) -> Unit = {},
    attacksReady: Boolean = false,
    kicking: com.whyfi.app.scan.KickState? = null,
    harvesting: Pair<String, String>? = null,
    wps: com.whyfi.app.scan.WpsState? = null,
    luckyRunning: Boolean = false,
) {
    val order = if (matchesFirst) MonitorInventory.matchOrder(matches) else nearbyOrder(sort, seen)
    if (showHiddenAps) {
        val groups = MonitorApVisibility.groups(hiddenAps, devices.map { it.first })
        item(key = "hidden-title") { Text("Hidden devices (${groups.size} AP${if (groups.size == 1) "" else "s"}, ${hiddenDevices.size} other)", style = MaterialTheme.typography.titleMedium) }
        if (groups.isEmpty() && hiddenDevices.isEmpty()) item(key = "hidden-empty") { Text("Nothing hidden. Tap ⊘ on a card to hide it.") }
        items(groups.distinctBy { it.key }, key = { "hidden:" + it.key }) { group ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(group.label + if (group.count > 0) " · ${group.count} APs" else "",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton({ onRestoreHiddenKey(group.key) }) { Text("Show") }
            }
        }
        // ⊘-hidden Live devices (user 2026-12-31: "where can I find hidden
        // clients?") — one Show line each, first-seen order.
        val hiddenNames = devices.filter { it.first.mac in hiddenDevices }
        items(hiddenNames, key = { "hd:" + it.first.mac }) { row ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${row.first.mac} · ${SniffedDevices.displayName(row.first, row.second)}",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton({ onUnhideDevice(row.first.mac) }) { Text("Show") }
            }
        }
        return
    }
    val visibleDevices = if (hideNoise) devices.filterNot { row ->
        row.first.mac !in favorites && MonitorNoiseFilter.matches(row, noisePatterns)
    } else devices
    val newest = visibleDevices.maxOfOrNull { it.first.lastMs } ?: 0
    val pinned = visibleDevices.filter { it.first.mac in favorites && !MonitorApVisibility.isHidden(it.first, hiddenAps) }.sortedWith(order)
    val unassociated = visibleDevices.filter {
        it.first.mac !in favorites && !MonitorApVisibility.isHidden(it.first, hiddenAps) && it.first.isClient &&
            it.first.probeRequests > 0 && it.first.bssids.isEmpty()
    }.sortedWith(order)
    val aps = visibleDevices.filter { it.first.mac !in favorites && it.first.isAp && !MonitorApVisibility.isHidden(it.first, hiddenAps) }.sortedWith(order)
    val byBssid = visibleDevices.filter { it.first.isClient }.flatMap { row -> row.first.bssids.map { it to row } }.groupBy(
        { it.first }, { it.second },
    )
    if (pinned.isNotEmpty()) {
        item(key = "hdr-favorites") { NearbySectionHeader("Favorites", pinned.size, showFavorites, toggleFavorites) }
        if (showFavorites) items(pinned.distinctBy { it.first.mac }, key = { "fav:" + it.first.mac }) { row ->
            DeviceCard(row, newest, true, onFavorite,
                if (row.first.isAp) byBssid[row.first.mac].orEmpty() else emptyList(), favorites, sort,
                onHideAp = onHideAp, deviceStatus = deviceStatus, matches = matches, matchesFirst = matchesFirst, onLocate = onLocate,
                onAttack = onAttack, kickable = kickable, pixieEligible = pixieEligible, karmaEligible = karmaEligible, karma = karma, onChannelFocus = onChannelFocus,
                    apMask = if (row.first.isAp) apMasks[row.first.mac] ?: emptyList() else emptyList(),
                onHideDevice = onHideDevice,
                    attacksReady = attacksReady,
                    kicking = kicking, harvesting = harvesting, wps = wps, luckyRunning = luckyRunning)
        }
        item(key = "div-favorites") { HorizontalDivider() }
    }
    item(key = "hdr-unassociated") { NearbySectionHeader("Unassociated", unassociated.size, showUnassociated, toggleUnassociated) }
    if (showUnassociated) {
        if (unassociated.isEmpty()) item(key = "unassociated-empty") { Text("No probing stations without an observed AP association.") }
        items(unassociated.distinctBy { it.first.mac }, key = { "una:" + it.first.mac }) {
            DeviceCard(it, newest, false, onFavorite, sort = sort, showActivity = true,
                deviceStatus = deviceStatus, matches = matches, matchesFirst = matchesFirst, onLocate = onLocate,
                onAttack = onAttack, kickable = kickable, pixieEligible = pixieEligible, karmaEligible = karmaEligible, karma = karma, onChannelFocus = onChannelFocus,
                    apMask = if (it.first.isAp) apMasks[it.first.mac] ?: emptyList() else emptyList(),
                onHideDevice = onHideDevice,
                    attacksReady = attacksReady,
                    kicking = kicking, harvesting = harvesting, wps = wps, luckyRunning = luckyRunning)
        }
    }
    item(key = "div-unassociated") { HorizontalDivider() }
    item(key = "hdr-aps") { NearbySectionHeader("Access points", aps.size, showAps, toggleAps) }
    if (showAps) {
        if (aps.isEmpty()) item(key = "aps-empty") { Text("No access points received yet.") }
        items(aps.distinctBy { it.first.mac }, key = { "ap:" + it.first.mac }) { ap ->
            DeviceCard(ap, newest, false, onFavorite, byBssid[ap.first.mac].orEmpty(), favorites, sort,
                onHideAp = onHideAp, deviceStatus = deviceStatus, matches = matches, matchesFirst = matchesFirst, onLocate = onLocate,
                onAttack = onAttack, kickable = kickable, pixieEligible = pixieEligible, karmaEligible = karmaEligible, karma = karma, onChannelFocus = onChannelFocus,
                    apMask = if (ap.first.isAp) apMasks[ap.first.mac] ?: emptyList() else emptyList(),
                onHideDevice = onHideDevice,
                    attacksReady = attacksReady,
                    kicking = kicking, harvesting = harvesting, wps = wps, luckyRunning = luckyRunning)
        }
    }
}

@Composable
private fun NearbySectionHeader(title: String, count: Int, expanded: Boolean, onClick: () -> Unit) {
    TextButton(onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("$title ($count)", style = MaterialTheme.typography.titleMedium)
            Text(if (expanded) "▾" else "▸", style = MaterialTheme.typography.titleMedium)
        }
    }
}

private fun kindIcon(kind: SniffedDevices.Kind): String = when (kind) {
    SniffedDevices.Kind.ACCESS_POINT -> "📡"
    SniffedDevices.Kind.CAMERA -> "📷"
    SniffedDevices.Kind.IOT -> "⌂"
    SniffedDevices.Kind.PHONE_LAPTOP -> "▣"
    SniffedDevices.Kind.CLIENT -> "●"
}

/** The card-grid attacks (UX round 4): tap starts, icon spins, tap stops. */
internal enum class CardAttack { KICK, HARVEST, LUCKY, PIXIE, KARMA }

@Composable
private fun DeviceCard(
    row: Pair<SniffedDevices.Device, SniffedDevices.Guess>,
    newest: Long,
    favorite: Boolean,
    onFavorite: (String) -> Unit,
    stations: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>> = emptyList(),
    favorites: Set<String> = emptySet(),
    sort: NearbySort = NearbySort.RSSI,
    showActivity: Boolean = false,
    onHideAp: ((SniffedDevices.Device) -> Unit)? = null,
    hidden: Boolean = false,
    deviceStatus: Map<String, String> = emptyMap(),
    matches: Set<String> = emptySet(),
    matchesFirst: Boolean = false,
    onLocate: ((String) -> Unit)? = null,
    onAttack: ((Pair<SniffedDevices.Device, SniffedDevices.Guess>, CardAttack) -> Unit)? = null,
    kickable: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Boolean = { false },
    pixieEligible: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Boolean = { false },
    /** 📶 Focus: capture only on the tapped device's channel. */
    onChannelFocus: (Int) -> Unit = {},
    /** An AP row's per-client evidence masks (its own row carries none —
     *  the native export is client-side). */
    apMask: List<Int> = emptyList(),
    /** ⊘ Hide this device from the Live view (per-mission). */
    onHideDevice: ((String) -> Unit)? = null,
    /** ⊘-hidden Live devices (render + restore list). */
    hiddenDevices: Set<String> = emptySet(),
    onUnhideDevice: (String) -> Unit = {},
    /** Greyed state for the attack affordances when nothing is captured. */
    attacksReady: Boolean = false,
    kicking: com.whyfi.app.scan.KickState? = null,
    harvesting: Pair<String, String>? = null,
    wps: com.whyfi.app.scan.WpsState? = null,
    luckyRunning: Boolean = false,
    karmaEligible: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Boolean = { false },
    karma: com.whyfi.app.scan.KarmaState? = null,
) {
    var expanded by rememberSaveable(row.first.mac) { mutableStateOf(false) }
    val (device, guess) = row
    Card(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(kindIcon(guess.kind))
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(SniffedDevices.displayName(device, guess),
                        style = MaterialTheme.typography.titleSmall)
                    val channel = if (device.isAp) device.channels.joinToString("/")
                        else device.lastRssiChannel?.toString() ?: device.channels.joinToString("/")
                    Text("${(device.lastRssi ?: device.bestRssi)?.let { "$it dBm" } ?: "RSSI ?"} · ch ${channel.ifBlank { "?" }} · " +
                        (deviceStatus[device.mac] ?: relativeSeen((newest - device.lastMs).coerceAtLeast(0))),
                        style = MaterialTheme.typography.bodySmall)
                    LocalSeenSpans.current[device.mac]?.let { span -> Text(seenLine(span), style = MaterialTheme.typography.bodySmall) }
                }
                // UX round 5 (user 2026-12-31): row 1 carries the passive
                // actions (favorite, hide, locate, hunt); row 2 the attacks
                // (⚡ 🔑 🪄) — greyed when not applicable, spinning while
                // they run. No favorite-on-attack (the ★ alone toggles it).
                val keyState = if (device.isAp) LuckyShotUi.apKeyState(apMask)
                else LuckyShotUi.keyState(device)
                val kickSpinning = kicking != null &&
                    MonitorKickUi.rowIsActive(kicking.ap, kicking.client, device.mac)
                // Only the harvest's OWN ends spin — a BSS-wide harvest
                // (empty client) spins that AP alone, never every card
                // (user 2026-12-31: "clicking one key spins all APs").
                val harvestSpinning = harvesting != null &&
                    (harvesting.first == device.mac || harvesting.second == device.mac)
                val wpsSpinning = wps?.ap == device.mac && wps.phase != "done"
                // 🧲 The lure spins its own SSID's rows (targeted) or every
                // AP's (any-probe mode — the lure is on for everything).
                val karmaSpinning = karma != null &&
                    (karma.ssid == null || karma.ssid == device.ssid)

                @Composable fun cardIcon(glyph: String, desc: String, enabled: Boolean,
                             spinning: Boolean = false, dim: Boolean = false,
                             spinnerColor: Color? = null, onClick: () -> Unit) {
                    val color = if (enabled && !dim) androidx.compose.ui.graphics.Color.Unspecified
                    else MaterialTheme.colorScheme.onSurfaceVariant
                    IconButton(onClick, enabled = enabled,
                        modifier = Modifier.size(36.dp).semantics { contentDescription = desc }) {
                        if (spinning) androidx.compose.material3.CircularProgressIndicator(
                            strokeWidth = 2.dp, modifier = Modifier.size(18.dp),
                            color = spinnerColor ?: androidx.compose.ui.graphics.Color.Unspecified)
                        else Text(glyph, style = MaterialTheme.typography.titleMedium, color = color)
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                    Row {
                        cardIcon(if (favorite) "★" else "☆",
                            if (favorite) "Remove favorite" else "Add favorite", true,
                            onClick = { onFavorite(device.mac) })
                        // ONE hide icon (user 2026-12-31: "why both the huge
                        // icon and the ape?"): ⊘ hides the item — an AP from
                        // the whole mission (opsec), anything else from Live.
                        if (device.isAp && onHideAp != null) cardIcon(if (hidden) "↩" else "⊘",
                            if (hidden) "Show AP in mission" else "Hide this AP (mission-wide)", true,
                            onClick = { onHideAp(device) })
                        else if (onHideDevice != null) cardIcon("⊘", "Hide this device (Live view)", true,
                            onClick = { onHideDevice(device.mac) })
                        if (onLocate != null) cardIcon("📍", "Show on Track map", true,
                            onClick = { onLocate(device.mac) })
                        // 📶 Focus: the capture listens ONLY on this device's
                        // observed channel — the surest way to catch its
                        // handshake (user 2026-12-31). Applies at the next
                        // Start while a capture runs.
                        val focusCh = if (device.isAp) device.announcedChannel
                        else device.lastRssiChannel ?: device.channels.firstOrNull() ?: 0
                        if (focusCh > 0) cardIcon("📶", "Focus: capture only on channel $focusCh", true,
                            onClick = {
                                onChannelFocus(focusCh)
                            })
                        LocalHuntAction.current?.let { hunt ->
                            cardIcon("🧭", "Hunt this device", true, onClick = { hunt(device.mac) })
                        }

                    }
                    if (onAttack != null) Row {
                        cardIcon("⚡",
                            if (kickSpinning) "Kick running — tap to stop" else "Kick",
                            attacksReady && kickable(row), kickSpinning,
                            onClick = { onAttack(row, CardAttack.KICK) })
                        cardIcon("🔑",
                            when {
                                keyState == LuckyShotUi.KeyState.COMPLETE && luckyRunning -> "Lucky shot running"
                                keyState == LuckyShotUi.KeyState.COMPLETE -> "Handshake captured — tap for the lucky shot"
                                harvestSpinning -> "Harvest running — tap to stop"
                                keyState == LuckyShotUi.KeyState.PARTIAL -> "Partial handshake — tap to harvest"
                                else -> "No handshake heard yet"
                            },
                            keyState != LuckyShotUi.KeyState.NONE,
                            harvestSpinning || (luckyRunning && keyState == LuckyShotUi.KeyState.COMPLETE),
                            dim = keyState == LuckyShotUi.KeyState.PARTIAL,
                            spinnerColor = if (luckyRunning) MaterialTheme.colorScheme.tertiary else null,
                            onClick = { onAttack(row, if (keyState == LuckyShotUi.KeyState.COMPLETE) CardAttack.LUCKY else CardAttack.HARVEST) })
                        if (device.isAp) cardIcon("🪄",
                            if (wpsSpinning) "Pixie-Dust running — tap to stop" else "Pixie-Dust",
                            attacksReady && pixieEligible(row), wpsSpinning,
                            onClick = { onAttack(row, CardAttack.PIXIE) })
                        // 🧲 The lure: answers this SSID's probes as the AP.
                        if (device.isAp) cardIcon("🧲",
                            if (karmaSpinning) "Karma running — tap to stop" else "Karma lure",
                            attacksReady && karmaEligible(row), karmaSpinning,
                            onClick = { onAttack(row, CardAttack.KARMA) })
                    }
                }
            }
            if (device.isAp || device.security.isNotBlank() || device.wpsDetails.isNotBlank()) {
                val wps = when {
                    device.wpsState.isNotBlank() -> "WPS ${device.wpsState}"
                    device.wpsDetails.isNotBlank() -> "WPS advertised"
                    else -> "WPS —"
                }
                Text("${device.security.ifBlank { "Security —" }} · $wps",
                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (device.securityAlerts.isNotEmpty()) {
                Text("⚠ ${device.securityAlerts.joinToString(" · ")}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (showActivity && !expanded) SniffedDevices.activity(device).takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (expanded) {
                Text("${device.mac} · ${guess.kind.label}", style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace)
                Text(guess.reasons.joinToString("; ").ifBlank { "No identifying evidence" }, style = MaterialTheme.typography.bodySmall)
                SniffedDevices.activity(device).takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                device.securityDetails.takeIf { it.isNotBlank() }?.let {
                    Text("Security: $it", style = MaterialTheme.typography.bodySmall)
                }
                device.wpsDetails.takeIf { it.isNotBlank() }?.let {
                    Text("WPS: $it", style = MaterialTheme.typography.bodySmall)
                }
                if (stations.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Associated stations (${stations.size})", style = MaterialTheme.typography.labelLarge)
                    stations.sortedWith(if (matchesFirst) MonitorInventory.matchOrder(matches) else nearbyOrder(sort, LocalSeenSpans.current)).forEach {
                        DeviceCard(it, newest, it.first.mac in favorites, onFavorite, sort = sort,
                            onAttack = onAttack, kickable = kickable, pixieEligible = pixieEligible, karmaEligible = karmaEligible, karma = karma, onChannelFocus = onChannelFocus,
                            attacksReady = attacksReady,
                            kicking = kicking, harvesting = harvesting, wps = wps, luckyRunning = luckyRunning,
                            onHideAp = onHideAp, deviceStatus = deviceStatus, matches = matches, matchesFirst = matchesFirst, onLocate = onLocate)
                    }
                }
            } else if (stations.isNotEmpty()) {
                Text("${stations.size} associated stations · tap to expand", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Live's burger, in the same visual language as [NetOpsFilterMenu]:
 * sectioned (Filter / Time / View), divided, one condensed chip per line —
 * map-button emphasis when on (user, 2026-12-22) — and the menu closes
 * only on the burger or an outside tap. */
@Composable
private fun LiveFilterMenu(
    seenWithinMin: Int,
    onSeen: (Int) -> Unit,
    matchesFirst: Boolean = false,
    matchedCount: Int = 0,
    onMatchesFirst: () -> Unit = {},
    showHiddenAps: Boolean,
    hiddenCount: Int,
    onHiddenAps: () -> Unit,
    hideNoise: Boolean,
    noiseCount: Int,
    onHideNoise: () -> Unit,
    sortName: String,
    onSort: (String) -> Unit,
    focusedKinds: Set<SniffedDevices.Kind>,
    onKind: (SniffedDevices.Kind) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Text("☰", style = MaterialTheme.typography.titleLarge,
            modifier = Modifier
                .clickable { open = !open }
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .semantics { contentDescription = "Filter which devices the list shows" })
        DropdownMenu(open, { open = false }) {
            MenuColumn {
                MenuSection("Filter")
                SniffedDevices.Kind.entries.forEach { kind ->
                    MenuChip(kind in focusedKinds, { onKind(kind) }, "${kindIcon(kind)} ${kind.label}")
                }
                HorizontalDivider()
                MenuSection("Time")
                MenuChip(seenWithinMin != 0, {
                    val options = MonitorAgeFilter.OPTIONS
                    onSeen(options[(options.indexOf(seenWithinMin) + 1).mod(options.size)])
                }, if (seenWithinMin != 0) "⏱ ${MonitorAgeFilter.label(seenWithinMin)}" else "⏱ Any time")
                HorizontalDivider()
                // Order is a scan-view (Live) burger section — user
                // 2026-12-31: "I wanted sorting in scan view in the burger
                // menu. Not the net ops. Because there it conflicts with
                // column sorting." Net ops' column headers own its ordering.
                MenuSection("Order")
                // "Matches" never said matches what (user 2026-12-31):
                // these are the devices already recorded earlier in this
                // mission — "Known first (N)" says it. The mission event
                // key stays `matches_first` (log/PDF continuity).
                MenuChip(matchesFirst, onMatchesFirst, "Known first ($matchedCount)")
                // A rotating cycler, not two chips (user 2026-12-31: "make
                // the latest/strongest first a rotating button as it has been
                // before") — the ⏱ pattern: the label carries the state.
                // A three-state rotating cycler (user 2027-01-02):
                // Newest (composite default) -> Strongest -> Latest -> …
                MenuChip(false, {
                    val order = listOf(NearbySort.NEWEST, NearbySort.RSSI, NearbySort.LAST_SEEN)
                    val cur = order.firstOrNull { it.name == sortName } ?: NearbySort.NEWEST
                    onSort(order[(order.indexOf(cur) + 1) % order.size].name)
                }, when (sortName) {
                    NearbySort.RSSI.name -> "↕ Strongest first"
                    NearbySort.LAST_SEEN.name -> "↕ Latest first"
                    else -> "↕ Newest first"
                })
                HorizontalDivider()
                MenuSection("View")
                MenuChip(showHiddenAps, onHiddenAps, "⊘ Hidden APs ($hiddenCount)")
                MenuChip(hideNoise, onHideNoise, "Hide noise ($noiseCount)")
            }
        }
    }
}

/** The burger menus' shared frame: fixed width, tight padding (user,
 * 2026-12-22: condensed), vertical order over inline. */
@Composable
private fun MenuColumn(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.width(320.dp).padding(vertical = 4.dp), content = content)
}

/** A small caps section label between the dividers. */
@Composable
private fun MenuSection(label: String) {
    Text(label.uppercase(), style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 14.dp, top = 6.dp, bottom = 2.dp))
}

/** One condensed, full-width map-button-style toggle row. */
@Composable
private fun MenuChip(selected: Boolean, onClick: () -> Unit, label: String) {
    FilterChip(selected, onClick,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 1.dp).height(32.dp),
        label = { Text(label, maxLines = 1, style = MaterialTheme.typography.bodyMedium) })
}

/** "first 09:12 · last 15:48 (3m ago)"; times on another day carry their date. */
private fun seenLine(span: MonitorSeenClock.Span, nowMs: Long = System.currentTimeMillis()): String {
    val today = java.util.Calendar.getInstance().run { timeInMillis = nowMs; get(java.util.Calendar.DAY_OF_YEAR) to get(java.util.Calendar.YEAR) }
    fun at(ms: Long): String {
        val day = java.util.Calendar.getInstance().run { timeInMillis = ms; get(java.util.Calendar.DAY_OF_YEAR) to get(java.util.Calendar.YEAR) }
        val format = if (day == today) DateFormat.getTimeInstance(DateFormat.SHORT) else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        return format.format(Date(ms))
    }
    return "first ${at(span.firstMs)} · last ${at(span.lastMs)} (${MonitorSeenClock.ago((nowMs - span.lastMs).coerceAtLeast(0))})"
}

/** The Hunt card's facts about a target, most telling first: kind and
 * vendor, then what it announces (WPS maker, model, number), security,
 * channels, the APs it talks to, how much was heard. */
internal fun huntDetails(d: SniffedDevices.Device, g: SniffedDevices.Guess): List<String> = listOfNotNull(
    listOfNotNull(g.kind.label, g.vendor ?: if (d.randomized) "randomized MAC (no vendor)" else "vendor unknown").joinToString(" · "),
    listOf(d.wpsManufacturer, d.wpsModel, d.wpsModelNumber.takeIf { it.isNotBlank() }?.let { "#$it" } ?: "", d.wpsName)
        .filter { it.isNotBlank() }.distinct().joinToString(" ").takeIf { it.isNotBlank() },
    d.ssid.takeIf { it.isNotBlank() }?.let { "SSID $it" },
    d.securityDetails.takeIf { it.isNotBlank() },
    d.channels.takeIf { it.isNotEmpty() }?.let { "channels ${it.sorted().joinToString(",")}" },
    d.bssids.filter { !it.equals(d.mac, ignoreCase = true) }.takeIf { it.isNotEmpty() }
        ?.let { "with AP ${it.take(3).joinToString(", ") { b -> b.uppercase() }}" },
    d.probed.takeIf { it.isNotEmpty() }?.let { "probes ${it.take(4).joinToString(", ")}" },
    "${d.frames} frames" + (d.bestRssi?.let { " · best $it dBm" } ?: ""),
    d.wpsDetails.takeIf { it.isNotBlank() }?.let { "WPS $it" },
    g.reasons.takeIf { it.isNotEmpty() }?.let { "why: ${it.joinToString("; ")}" },
)

@Composable
private fun NetOpsTable(
    devices: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>,
    threatNotes: Map<String, String>,
    twinNotes: Map<String, String>,
    coTravelNotes: Map<String, String>,
    threatsIgnored: Set<String>,
    coTravelIgnored: Set<String>,
    /** Live AP rows, for [MonitorKick]'s SSID inference on clients with no
     * observed BSSID. */
    aps: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>,
    /** A capture is running — the only state in which ⚡ can work. */
    kickEnabled: Boolean,
    /** The leading icon column collapsed (user 2027-01-02). */
    showIcons: Boolean = true,
    /** The Key column's notes: mac -> "🧲 <lured ssid>" / "🔑 <key ssid>". */
    keyNotes: Map<String, String> = emptyMap(),
    modifier: Modifier,
    referenceMs: Long? = null,
    matches: Set<String> = emptySet(),
    matchesFirst: Boolean = false,
    deviceStatus: Map<String, String> = emptyMap(),
    onIgnoreThreat: (String) -> Unit = {},
    onIgnoreCoTravel: (String) -> Unit = {},
    seen: Map<String, MonitorSeenClock.Span> = emptyMap(),
    nowWallMs: Long = System.currentTimeMillis(),
    replaying: Boolean = false,
    /** The running continuous kick ([MonitorUiState.kick]): both of its
     * ends (the AP, and the client of a pair kick) carry the row mark. */
    kicking: KickState? = null,
    kickIntensity: MonitorKickIntensity = MonitorKickIntensity.CONTINUOUS,
    /** The mode the next start uses (the search line's mode chip). */
    kickMode: MonitorKickMode = MonitorKickMode.DEAUTH,
    onOpenMap: (String) -> Unit = {},
    onKick: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Unit = {},
    /** The Order menu's sort; favorites pin above it (UX round 2). */
    sort: MonitorNetOpsFilter.Sort = MonitorNetOpsFilter.Sort.NEWEST,
    favorites: Set<String> = emptySet(),
    /** 🔑 Partial-handshake tap: kick the pair and watch for the 4-way. */
    onHarvest: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Unit = {},
    /** 🔑 Complete-handshake tap: run the lucky shot against the wordlist. */
    onLuckyShot: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Unit = {},
    /** 🪄 The running WPS exchange (spins its AP's row; null = none). */
    wpsRunning: com.whyfi.app.scan.WpsState? = null,
    /** ⚠ tap: the threat info dialog for this row. */
    onThreatInfo: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Unit = {},
    /** Per-AP PER-CLIENT evidence masks from the pre-filter device set
     *  (review: filters/search must never decide the evidence, and no
     *  OR-collapsed union may synthesize a crackable pair). */
    apMasks: Map<String, List<Int>> = emptyMap(),
    /** 🪄 tap: the Pixie-Dust info dialog (attack comes next round). */
    onPixie: (Pair<SniffedDevices.Device, SniffedDevices.Guess>) -> Unit = {},
    /** The running harvest's (ap, client): its rows' 🔑 spins (null = none). */
    harvesting: Pair<String, String>? = null,
) {
    val clock = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    val day = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    fun wall(ms: Long) = (if (nowWallMs - ms > 86_400_000) day else clock).format(Date(ms))
    val rows = MonitorNetOpsFilter.pinFavorites(
        if (matchesFirst) devices.sortedWith(MonitorInventory.matchOrder(matches))
        else MonitorNetOpsFilter.ordered(devices, sort),
        favorites,
    )
    val newest = referenceMs ?: rows.filter { deviceStatus[it.first.mac] != "Recorded" }.maxOfOrNull { it.first.lastMs } ?: 0
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DataTable(
            isPinned = { it.key in favorites },
            columns = listOf(
                TableColumn("Device", 150.dp),
                TableColumn("MAC", 150.dp),
                TableColumn("Last seen", 150.dp),
                TableColumn("Manufacturer", 180.dp),
                TableColumn("History", 100.dp),
                TableColumn("RSSI", 70.dp),
                TableColumn("Channel", 80.dp),
                TableColumn("Security", 170.dp),
                // The key column (user 2027-01-03): names the network a
                // lured pair was caught for, or a spotted key belongs to.
                TableColumn("Key", 150.dp),
                TableColumn("WPS", 180.dp),
                TableColumn("First seen", 110.dp),
                TableColumn("Activity", 190.dp),
                TableColumn("Classification evidence", 240.dp),
            ),
            rows = rows.map { row ->
                val (device, guess) = row
                val marked = device.mac in threatNotes || device.mac in twinNotes || device.mac in coTravelNotes
                val threatMark = device.mac in threatNotes || device.mac in twinNotes
                val threatIgnored = threatMark && device.mac in threatsIgnored
                val coTravelIgnoredNow = !threatMark && device.mac in coTravelNotes && device.mac in coTravelIgnored
                val annotations = listOfNotNull(
                    threatNotes[device.mac], twinNotes[device.mac], coTravelNotes[device.mac],
                    // The running kick marks both of its ends; the empty
                    // client of a whole-BSS kick matches no real mac.
                    MonitorKickUi.activityNote(kicking?.takeIf {
                        device.mac == it.ap || (it.client.isNotEmpty() && device.mac == it.client)
                    }?.ap, kicking?.client, kicking?.modeLabel ?: "", kicking?.intensityLabel ?: ""),
                )
                DataTableRow(
                    key = device.mac,
                    onClick = { onOpenMap(device.mac) },
                    dimmed = threatIgnored || coTravelIgnoredNow,
                    isHidden = threatIgnored || coTravelIgnoredNow,
                    onHideToggle = if (marked) ({
                        if (threatMark) onIgnoreThreat(device.mac) else onIgnoreCoTravel(device.mac)
                    }) else null,
                    leadingIcons = if (showIcons) buildList {
                        add(LeadingIcon("Show on the Track map", vector = MapCardIcon, onClick = { onOpenMap(device.mac) }))
                        // ⚡ Visible at ALL times in the live view (user,
                        // 2026-12-31), greyed when no capture runs; never in
                        // replay (there is nothing to transmit on).
                        val kickTarget = if (!replaying) MonitorKick.target(row, aps) else null
                        if (!replaying) {
                            // The running kick's ends show a spinning wheel
                            // instead of ⚡ (user, 2026-12-23); the tap target
                            // stays (stop this kick).
                            val spinning = MonitorKickUi.rowIsActive(kicking?.ap, kicking?.client, device.mac)
                            add(LeadingIcon(
                                if (kickTarget?.broadcast == true) "Kick — ${kickMode.label} (${kickIntensity.label}) to this AP's whole BSS"
                                else if (kickTarget != null) "Kick — ${kickMode.label} (${kickIntensity.label}) from its AP to this client"
                                else "Kick — needs a known AP (BSSID or probed SSID)",
                                glyph = "⚡", alpha = if (kickEnabled && kickTarget != null) 1f else 0.4f,
                                onClick = { onKick(row) }, spinner = spinning))
                        }
                        // ALL icons on every live row, greyed when not
                        // applicable — a consistent order across rows (user
                        // 2026-12-31); 👣 dims without a co-travel trail.
                        add(LeadingIcon(
                            if (device.mac in coTravelNotes) "Travelling with us" else "No co-travel evidence",
                            glyph = "👣", alpha = if (device.mac in coTravelNotes) 1f else 0.4f))
                        // 🔑 Handshake evidence: on a CLIENT its own pairs;
                        // on an AP the union of its clients' evidence (the
                        // native export carries pairs client-side — the bench
                        // "no key on the UF-HME row" report). Solid = a
                        // crackable pair captured (tap = lucky shot — works
                        // live AND in replay), dimmed = partial (tap =
                        // harvest; on an AP that is the BSS-wide variant).
                        val keyState = if (device.isAp) LuckyShotUi.apKeyState(apMasks[device.mac] ?: emptyList())
                        else LuckyShotUi.keyState(device)
                        run {
                            val complete = keyState == LuckyShotUi.KeyState.COMPLETE
                            // While this pair's harvest runs, the 🔑 spins
                            // (the ⚡ pattern, UX round 2).
                            val spinning = harvesting != null &&
                                (harvesting.first == device.mac || harvesting.second == device.mac)
                            add(LeadingIcon(
                                if (complete) "Handshake captured — tap for the lucky shot"
                                else "Partial handshake — tap to harvest (kick + capture)",
                                glyph = "🔑", alpha = if (complete) 1f else 0.4f, spinner = spinning,
                                onClick = if (complete) ({ onLuckyShot(row) }) else ({ onHarvest(row) }),
                            ))
                        }
                        // 🧲 The magnet: lucky shoot THIS pair's password
                        // (user 2027-01-03) — on every row with complete
                        // key evidence, caught or overheard.
                        if (keyState == LuckyShotUi.KeyState.COMPLETE) add(LeadingIcon(
                            "Lucky shoot this pair's password",
                            glyph = "🧲", alpha = 1f,
                            onClick = { onLuckyShot(row) }))
                        // 🪄 on EVERY live row (user 2026-12-31: all icons,
                        // consistent order) — greyed unless this is a
                        // WPS-eligible AP with a capture running.
                        if (!replaying) add(LeadingIcon(
                            if (wpsRunning?.ap == device.mac) "Pixie-Dust running — tap to stop"
                            else if (device.isAp && LuckyShotUi.pixieDustEligible(device)) "WPS advertised, not locked — Pixie-Dust attack"
                            else if (device.isAp) "WPS — not advertised or setup-locked"
                            else "Pixie-Dust applies to access points",
                            glyph = "🪄", alpha = if (device.isAp && kickEnabled && LuckyShotUi.pixieDustEligible(device)) 1f else 0.4f,
                            spinner = wpsRunning?.ap == device.mac,
                            onClick = { onPixie(row) }))
                        // ⚠ LAST (user 2026-12-31: threats to the right) and
                        // clickable: the info dialog with this row's notes.
                        // Always shown, greyed without a threat mark.
                        add(LeadingIcon(
                            if (threatMark) "Threat near us" else "No threat mark",
                            glyph = "⚠", alpha = if (threatMark) 1f else 0.4f,
                            onClick = { onThreatInfo(row) }))
                    } else emptyList(),
                    // A sort key per column (user 2026-12-31: all columns
                    // sort right): times by zero-padded epoch, RSSI by
                    // positive-padded dBm, channels zero-padded, text as-is.
                    boldCells = if (device.mac in favorites) setOf(0) else emptySet(),
                    sortKeys = List(13) { i -> when (i) {
                        // "Last seen": always numeric (the empty fallback
                        // mixed with display text broke the order — user
                        // 2026-12-31). Unknown = 0, sorts first.
                        3 -> "%013d".format(seen[device.mac]?.lastMs ?: 0L)
                        // "RSSI"
                        6 -> device.bestRssi?.let { "%04d".format(1000 + it) } ?: ""
                        // "Channel"
                        7 -> device.channels.minOrNull()?.let { "%03d".format(it) } ?: ""
                        // "Key" (text): the lured/key network name
                        1 -> keyNotes[device.mac].orEmpty()
                        // "First seen" (numeric, zero-padded)
                        10 -> seen[device.mac]?.let { "%013d".format(it.firstMs) } ?: ""
                        else -> ""
                    } },
                    cells = listOf(
                        // Favorites bold (user 2026-12-31): markdown-style
                        // ** is not rendered by Text — use a leading ★ so the
                        // row reads pinned, plus bold via fontWeight on the
                        // row... DataTable has no per-cell style; the ★ mark
                        // is the visible distinction, the pin the structural
                        // one.
                        SniffedDevices.displayName(device, guess),
                        // Blank, not a dash, when empty (user 2027-01-03).
                        keyNotes[device.mac].orEmpty(),
                        device.mac,
                        seen[device.mac]?.let { "${wall(it.lastMs)} · ${MonitorSeenClock.ago((nowWallMs - it.lastMs).coerceAtLeast(0))}" }
                            ?: if (deviceStatus[device.mac] == "Recorded") "Recorded"
                            else MonitorSeenClock.ago((newest - device.lastMs).coerceAtLeast(0)),
                        guess.vendor ?: "—",
                        deviceStatus[device.mac] ?: if (referenceMs == null) "New" else "Replay",
                        device.bestRssi?.let { "$it dBm" } ?: "—",
                        device.channels.joinToString().ifBlank { "—" },
                        device.securityDetails.ifBlank { "—" },
                        device.wpsDetails.ifBlank { "—" },
                        seen[device.mac]?.let { wall(it.firstMs) } ?: "—",
                        (SniffedDevices.activity(device).ifBlank { guess.kind.label } +
                            annotations.joinToString(separator = " · ").let { if (it.isBlank()) "" else " · $it" }),
                        guess.reasons.joinToString("; ").ifBlank { "No identifying evidence" },
                    ),
                )
            },
            modifier = Modifier.weight(1f),
            showBadgeColumn = false,
            showSearch = false,
        )
    }
}

/** The burger next to the search line: which categories the unified Net ops
 * list shows, plus the configuration that used to sit in the bottom chip
 * bar. Multi-select union (see [MonitorNetOpsFilter]); every entry toggles
 * without closing — the menu closes only on the burger or a tap outside
 * (user, 2026-12-22). */
/** A labeled menu button (user 2027-01-03: "a filter button instead of
 *  the burger menu") — a tonal chip with its name, opening a dropdown. */
@Composable
private fun MenuButton(icon: String, label: String, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.clickable { open = !open },
        ) {
            // An ICON, not text (user 2027-01-03: "icons instead of the
            // texts in the menus") — the label rides semantics.
            Text(icon, style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    .semantics { contentDescription = "$label menu" })
        }
        DropdownMenu(open, { open = false }) { MenuColumn { content() } }
    }
}

@Composable
private fun NetOpsFilterMenu(
    selected: Set<MonitorNetOpsFilter.Filter>,
    allRows: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>,
    threatMacs: Set<String>,
    twinMacs: Set<String>,
    coTravelMacs: Set<String>,
    karmaCaughtMacs: Set<String> = emptySet(),
    keyMacs: Set<String> = emptySet(),
    seenWithinMin: Int,
    onSeen: (Int) -> Unit,
    matchesFirst: Boolean = false,
    matchedCount: Int = 0,
    onMatchesFirst: () -> Unit = {},
    sort: MonitorNetOpsFilter.Sort = MonitorNetOpsFilter.Sort.NEWEST,
    coTravelMinPlaces: Int,
    onCoTravelPlaces: (Int) -> Unit,
    coTravelAlerts: Boolean,
    onCoTravelAlerts: () -> Unit,
    threatsAlerts: Boolean,
    onThreatsAlerts: () -> Unit,
    kickMode: MonitorKickMode,
    onKickMode: () -> Unit,
    karmaAny: Boolean = false,
    onKarmaAny: () -> Unit = {},
    sortName: String = "NEWEST",
    onSort: (String) -> Unit = {},
    kickIntensity: MonitorKickIntensity,
    onKickIntensity: () -> Unit,
    onSet: (Set<MonitorNetOpsFilter.Filter>) -> Unit,
    showHiddenRows: Boolean = false,
    onShowHiddenRows: () -> Unit = {},
    hiddenCountForMenu: Int = 0,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Text("☰", style = MaterialTheme.typography.titleLarge,
            modifier = Modifier
                .clickable { open = !open }
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .semantics { contentDescription = "Filter which devices the list shows" })
        DropdownMenu(open, { open = false }) {
            // Select all / nothing as icons (user, 2026-12-22) — they stay in
            // the menu; only the burger or a tap outside closes it.
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("✓", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onSet(MonitorNetOpsFilter.ALL) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .semantics { contentDescription = "Select all categories" })
                Text("✕", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onSet(emptySet()) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .semantics { contentDescription = "Deselect all categories" })
            }
            HorizontalDivider()
            MenuColumn {
                MenuSection("Filter")
                MenuChip(showHiddenRows, onShowHiddenRows,
                    "🙈 Hidden devices (${hiddenCountForMenu})")
                MonitorNetOpsFilter.Filter.entries.forEach { f ->
                    val count = allRows.count { r -> f in MonitorNetOpsFilter.categories(r, threatMacs, twinMacs, coTravelMacs, karmaCaughtMacs, keyMacs) }
                    MenuChip(f in selected,
                        { onSet(if (f in selected) selected - f else selected + f) },
                        "${f.label} ($count)")
                }
                HorizontalDivider()
                MenuSection("Time")
                MenuChip(seenWithinMin != 0, {
                    val options = MonitorAgeFilter.OPTIONS
                    onSeen(options[(options.indexOf(seenWithinMin) + 1).mod(options.size)])
                }, if (seenWithinMin != 0) "⏱ ${MonitorAgeFilter.label(seenWithinMin)}" else "⏱ Any time")
                HorizontalDivider()
                HorizontalDivider()
                MenuSection("With me")
                MenuChip(false, {
                    val options = MonitorCoTravel.PLACE_OPTIONS
                    onCoTravelPlaces(options[(options.indexOf(coTravelMinPlaces) + 1).mod(options.size)])
                }, "👣 ≥ $coTravelMinPlaces places")
                // The 🔔 alert toggles moved to adapter Settings (user
                // 2027-01-02: "to not overload" the burger; on by default).
                HorizontalDivider()
                MenuSection("Order")
                // The three-state cycler (user 2027-01-02), same shape as
                // the scan view's: Newest (composite) -> Strongest -> Latest.
                MenuChip(false, {
                    val order = listOf(MonitorNetOpsFilter.Sort.NEWEST, MonitorNetOpsFilter.Sort.STRONGEST, MonitorNetOpsFilter.Sort.LATEST)
                    val cur = order.firstOrNull { it.name == sortName } ?: MonitorNetOpsFilter.Sort.NEWEST
                    onSort(order[(order.indexOf(cur) + 1) % order.size].name)
                }, when (sortName) {
                    MonitorNetOpsFilter.Sort.STRONGEST.name -> "↕ Strongest first"
                    MonitorNetOpsFilter.Sort.LATEST.name -> "↕ Latest first"
                    else -> "↕ Newest first"
                })
                HorizontalDivider()
                MenuSection("Kick")
                // Cyclers, not toggles (the ⏱ pattern): the label carries
                // the state, the tap advances it. While a kick runs, a cycle
                // restarts it live in the new setting (MonitorScreen's
                // cycleKickSetting).
                MenuChip(false, onKickMode, "⚡ Kick: ${kickMode.label}")
                MenuChip(false, onKickIntensity, "⚡ Intensity: ${kickIntensity.label}")
                HorizontalDivider()
                MenuSection("Lure")
                // Any-probe karma (classic): armed chip — on = the lure
                // answers every directed probe. Targeted 🧲 lives on the
                // Live card's attack row.
                MenuChip(karmaAny, onKarmaAny,
                    if (karmaAny) "🧲 Any probe — running, tap to stop" else "🧲 Any probe")
            }
        }
    }
}
