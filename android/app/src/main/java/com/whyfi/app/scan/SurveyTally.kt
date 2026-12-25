package com.whyfi.app.scan

import com.whyfi.app.data.remote.BleObservationDto
import com.whyfi.app.data.remote.CellObservationDto
import com.whyfi.app.data.remote.SatelliteObservationDto
import com.whyfi.app.data.remote.WifiObservationDto

/**
 * What the Dashboard shows: an immutable snapshot of everything this phone
 * has heard since the scanner started.
 *
 * Immutable on purpose. [SurveyTally] holds mutable maps, and putting one of
 * those inside a `StateFlow` value would leave Compose comparing a reference
 * to itself and never recomposing — the counts would silently stop moving.
 */
data class SurveyStats(
    val passCount: Int = 0,
    val startedAtMs: Long = 0L,
    val uniqueWifi: Int = 0,
    val uniqueCellular: Int = 0,
    val uniqueBle: Int = 0,
    val uniqueSatellites: Int = 0,
    /** Band name -> unique AP count. Keys are [RadioFormat]'s band constants. */
    val wifiByBand: Map<String, Int> = emptyMap(),
    val strongestWifi: StrongestSighting? = null,
    val strongestCellular: StrongestSighting? = null,
    val strongestBle: StrongestSighting? = null,
) {
    val hasData: Boolean get() = passCount > 0
}

data class StrongestSighting(val label: String, val detail: String, val signal: Int)

/**
 * Running totals across every pass in this scanning session.
 *
 * Stores one compact record per *unique device*, not one record per pass —
 * so an hour of continuous scanning costs a few hundred bytes per distinct
 * device rather than a full payload every 30 seconds. That matters: the
 * phone is otherwise a write-through pipe (see [ScanCoordinator]) and this
 * is the only place that accumulates.
 *
 * Lives in [ScanForegroundService] and therefore dies with it, which is by
 * design rather than an oversight — the full survey lives on the backend.
 * The Dashboard says so rather than letting the number look like an all-time
 * figure. Don't "fix" this with a Room table without reading AGENTS.md first.
 */
class SurveyTally(private val clock: () -> Long = System::currentTimeMillis) {

    private data class WifiSeen(val ssid: String, val band: String, val bestRssi: Int, val firstMs: Long = 0, val lastMs: Long = 0)
    private data class SignalSeen(val label: String, val detail: String, val best: Int, val firstMs: Long = 0, val lastMs: Long = 0)

    private val wifi = HashMap<String, WifiSeen>()
    private val cellular = HashMap<String, SignalSeen>()
    private val ble = HashMap<String, SignalSeen>()
    private val satellites = HashSet<String>()

    private var passCount = 0
    private var startedAtMs = 0L

    /** Marks the start of a new pass — bumps [passCount] and, on the very
     * first pass, starts the clock [SurveyStats.startedAtMs] reads. Call
     * this once per pass, before any of the four `recordXxx` methods below
     * — those are called once per radio phase as each finishes (see
     * ScanForegroundService.runOnePass), and must NOT themselves touch
     * passCount, or one pass would count as up to four. */
    @Synchronized
    fun beginPass() {
        if (passCount == 0) startedAtMs = System.currentTimeMillis()
        passCount++
    }

    @Synchronized
    fun recordWifi(observations: List<WifiObservationDto>) {
        for (ap in observations) {
            val existing = wifi[ap.bssid]
            val now = clock()
            // Keep the strongest reading ever taken of this AP, not the latest
            // — walking past a router and back shouldn't downgrade it.
            wifi[ap.bssid] = if (existing == null || ap.rssi > existing.bestRssi) WifiSeen(
                ssid = RadioFormat.ssidLabel(ap.ssid),
                band = RadioFormat.bandFor(ap.frequencyMhz),
                bestRssi = ap.rssi,
                firstMs = existing?.firstMs ?: now, lastMs = now,
            ) else existing.copy(lastMs = now)
        }
    }

    @Synchronized
    fun recordCellular(observations: List<CellObservationDto>) {
        for (cell in observations) {
            val key = ScanDiff.cellKey(cell.mcc, cell.mnc, cell.tacOrLac, cell.cellId)
            val signal = cell.signalDbm ?: continue
            val existing = cellular[key]
            val now = clock()
            cellular[key] = if (existing == null || signal > existing.best) SignalSeen(
                label = cell.carrierName.ifBlank { "${cell.mcc}-${cell.mnc}" },
                detail = "${cell.radioType} · ${cell.cellId}",
                best = signal,
                firstMs = existing?.firstMs ?: now, lastMs = now,
            ) else existing.copy(lastMs = now)
        }
    }

    @Synchronized
    fun recordBle(observations: List<BleObservationDto>) {
        for (device in observations) {
            val existing = ble[device.bleMac]
            val now = clock()
            ble[device.bleMac] = if (existing == null || device.rssi > existing.best) SignalSeen(
                label = device.deviceName.ifBlank { "(unnamed)" },
                detail = device.deviceTypeGuess,
                best = device.rssi,
                firstMs = existing?.firstMs ?: now, lastMs = now,
            ) else existing.copy(lastMs = now)
        }
    }

    @Synchronized
    fun recordSatellite(observations: List<SatelliteObservationDto>) {
        for (sat in observations) {
            satellites += "${sat.constellation}-${sat.svid}"
        }
    }

    /** Every unique device this session with its strongest reading, for
     * the scan report: (id, label, detail, best signal), strongest first. */
    data class SeenDevice(val id: String, val label: String, val detail: String, val best: Int, val firstMs: Long = 0, val lastMs: Long = 0)
    data class SessionDevices(
        val wifi: List<SeenDevice>, val cellular: List<SeenDevice>, val ble: List<SeenDevice>, val satellites: List<String>,
    )

    @Synchronized
    fun devices(): SessionDevices = SessionDevices(
        wifi = wifi.map { (bssid, w) -> SeenDevice(bssid, w.ssid, w.band, w.bestRssi, w.firstMs, w.lastMs) }.sortedByDescending { it.best },
        cellular = cellular.map { (key, c) -> SeenDevice(key, c.label, c.detail, c.best, c.firstMs, c.lastMs) }.sortedByDescending { it.best },
        ble = ble.map { (mac, b) -> SeenDevice(mac, b.label, b.detail, b.best, b.firstMs, b.lastMs) }.sortedByDescending { it.best },
        satellites = satellites.sorted(),
    )

    @Synchronized
    fun reset() {
        wifi.clear()
        cellular.clear()
        ble.clear()
        satellites.clear()
        passCount = 0
        startedAtMs = 0L
    }

    @Synchronized
    fun snapshot(): SurveyStats = SurveyStats(
        passCount = passCount,
        startedAtMs = startedAtMs,
        uniqueWifi = wifi.size,
        uniqueCellular = cellular.size,
        uniqueBle = ble.size,
        uniqueSatellites = satellites.size,
        wifiByBand = wifi.values.groupingBy { it.band }.eachCount(),
        strongestWifi = wifi.values.maxByOrNull { it.bestRssi }
            ?.let { StrongestSighting(it.ssid, it.band, it.bestRssi) },
        strongestCellular = cellular.values.maxByOrNull { it.best }
            ?.let { StrongestSighting(it.label, it.detail, it.best) },
        strongestBle = ble.values.maxByOrNull { it.best }
            ?.let { StrongestSighting(it.label, it.detail, it.best) },
    )
}
