package com.whyfi.app.hunt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.SystemClock
import com.whyfi.app.usbmon.UsbMonitorNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Where a [HuntSource] reports to. */
interface HuntSink {
    fun reading(reading: HuntReading)
    /** A failure, in one line, shown instead of the status. */
    fun error(message: String)
    /** How listening goes (channel, frames heard), for the status line. */
    fun info(message: String) {}
    /** A line for the scan log (Settings → Send scan log). */
    fun log(message: String) {}
    /** How many antennas actually deliver signal (USB adapter: 1 or 2),
     * with a short note, e.g. "antenna B silent". */
    fun antennas(count: Int, note: String) {}
}

/** Delivers readings of one device while started. */
interface HuntSource {
    /** Short description for the status line, e.g. "Bluetooth". */
    val name: String

    fun start(scope: CoroutineScope, sink: HuntSink): AutoCloseable

    /** Has two antennas to compare (USB adapter), for Hunt's aim. */
    val supportsAim: Boolean get() = false

    /** Aim on or off: readings then carry each antenna's own value. */
    fun setAim(on: Boolean) {}
}

/** The phone's own Bluetooth: a continuous low-latency scan filtered to one
 * address, every advertisement reported (several a second). */
class BleHuntSource(private val context: Context, private val mac: String) : HuntSource {
    override val name = NAME
    companion object { const val NAME = "Bluetooth" }

    @SuppressLint("MissingPermission")
    override fun start(scope: CoroutineScope, sink: HuntSink): AutoCloseable {
        val onReading = sink::reading
        val onError = sink::error
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val scanner = runCatching { adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner }.getOrNull()
        if (scanner == null) {
            onError(if (adapter == null) "This phone has no Bluetooth." else "Bluetooth is off or not permitted.")
            return AutoCloseable {}
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                onReading(HuntReading(result.timestampNanos / 1_000_000, result.rssi))
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onScanResult(0, it) }
            }

            override fun onScanFailed(errorCode: Int) {
                onError("Bluetooth scan failed (code $errorCode). Wait 30 s and open Hunt again.")
            }
        }
        val filter = runCatching { ScanFilter.Builder().setDeviceAddress(mac.uppercase()).build() }.getOrNull()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(0)
            .build()
        val started = runCatching { scanner.startScan(listOfNotNull(filter), settings, callback) }
        if (started.isFailure) {
            onError("Bluetooth scan refused: ${started.exceptionOrNull()?.message ?: "no permission"}")
            return AutoCloseable {}
        }
        return AutoCloseable { runCatching { scanner.stopScan(callback) } }
    }
}

/** The USB adapter: the native capture buffers every frame the device sends
 * and stays on one channel while it is heard there. The channel is found by
 * itself: it starts on [channel] (where the device was last heard); when
 * nothing comes for [SILENT_UNLOCK_MS] it hops all channels again and locks
 * onto the channel of the next frame heard. That can be a neighbour on
 * 2.4 GHz (1 Mbps frames are heard several channels away), so the native
 * side moves the lock to the AP's own channel once a beacon names it. Needs a
 * running capture; armed before one starts it applies once it does. */
class UsbHuntSource(private val mac: String, private val channel: Int?) : HuntSource {
    override val name = NAME
    override val supportsAim = true

    @Volatile private var aimOn = false

    override fun setAim(on: Boolean) {
        aimOn = on
        if (UsbMonitorNative.loadError == null) UsbMonitorNative.setHuntSplit(on)
    }

    override fun start(scope: CoroutineScope, sink: HuntSink): AutoCloseable {
        if (UsbMonitorNative.loadError != null) {
            sink.error("USB capture library unavailable.")
            return AutoCloseable {}
        }
        var locked: Int? = channel
        UsbMonitorNative.setHunt(mac, locked ?: 0)
        sink.log("hunt usb: $mac, ${locked?.let { "channel $it" } ?: "hopping (channel unknown)"}")
        val job = scope.launch {
            var lastHeard = huntNowMs()
            var lastInfo = 0L
            var lastLog = huntNowMs()
            val window = mutableListOf<Int>()  // signal values since the last log line
            // Antennas: frames with each path's own value while both paths
            // listen (aim not alternating them). One path silent = no antenna.
            var withPath = 0; var withA = 0; var withB = 0
            var reported = -1
            fun judge(count: Int, note: String) {
                if (count == reported) return
                reported = count
                sink.log("hunt usb antennas: $count connected ($note)")
                sink.antennas(count, note)
            }
            while (isActive) {
                val now = huntNowMs()
                val flat = UsbMonitorNative.huntReadings()
                var i = 0
                while (i + 4 < flat.size) {
                    fun path(v: Long) = v.toInt().takeIf { it > -1000 }
                    val reading = HuntReading(flat[i], flat[i + 1].toInt(), path(flat[i + 2]), path(flat[i + 3]),
                        flat[i + 4].toInt().takeIf { it > 0 })
                    lastHeard = now
                    if (locked == null && reading.channel != null) {
                        locked = reading.channel
                        UsbMonitorNative.setHunt(mac, reading.channel)
                        sink.log("hunt usb: heard on channel ${reading.channel}, staying there")
                    }
                    window += reading.rssi
                    if (!aimOn && (reading.chainA != null || reading.chainB != null)) {
                        withPath++
                        if (reading.chainA != null) withA++
                        if (reading.chainB != null) withB++
                        if (withPath >= ANTENNA_SAMPLE) {
                            when {
                                withA >= withPath * 3 / 10 && withB >= withPath * 3 / 10 -> judge(2, "both antennas heard")
                                withB <= withPath / 20 -> judge(1, "antenna B silent")
                                withA <= withPath / 20 -> judge(1, "antenna A silent")
                            }
                            withPath = 0; withA = 0; withB = 0
                        }
                    }
                    sink.reading(reading)
                    i += 5
                }
                val stats = UsbMonitorNative.stats()
                val receiving = stats.getOrElse(UsbMonitorNative.Stat.STAGE.ordinal) { 0L } == 5L
                // The native side moves a lock to the AP's own channel once a
                // beacon names it (a neighbour channel only hears 1 Mbps frames).
                val tunedNow = stats.getOrElse(UsbMonitorNative.Stat.CURRENT_CHANNEL.ordinal) { 0L }.toInt()
                if (receiving && locked != null && tunedNow > 0 && tunedNow != locked) {
                    sink.log("hunt usb: moved from channel $locked to the AP's own channel $tunedNow")
                    locked = tunedNow
                }
                if (!receiving) lastHeard = now  // nothing to time out before the capture runs
                if (locked != null && now - lastHeard > SILENT_UNLOCK_MS) {
                    sink.log("hunt usb: nothing on channel $locked for ${SILENT_UNLOCK_MS / 1000} s, searching all channels")
                    locked = null
                    lastHeard = now
                    UsbMonitorNative.setHunt(mac, 0)
                }
                if (now - lastInfo >= 1_000) {
                    lastInfo = now
                    val frames = stats.getOrElse(UsbMonitorNative.Stat.HUNT_FRAMES.ordinal) { 0L }
                    val withSignal = stats.getOrElse(UsbMonitorNative.Stat.HUNT_WITH_RSSI.ordinal) { 0L }
                    val tuned = stats.getOrElse(UsbMonitorNative.Stat.CURRENT_CHANNEL.ordinal) { 0L }
                    if (receiving && UsbMonitorNative.rxChains() == 1) judge(1, "adapter has one antenna path")
                    sink.info(when {
                        !receiving -> "capture not receiving"
                        locked == null -> "searching channels (now $tuned) · $frames frames"
                        else -> "ch $locked · $frames frames, $withSignal with signal"
                    })
                    if (now - lastLog >= 10_000) {
                        lastLog = now
                        sink.log("hunt usb: tuned $tuned, locked ${locked ?: "-"}, frames $frames, with signal $withSignal" +
                            if (window.isEmpty()) "" else ", dBm min ${window.min()} max ${window.max()} last ${window.last()}")
                        window.clear()
                        val d = UsbMonitorNative.huntDiag()
                        fun r(lo: Long, hi: Long) = if (hi == -1000L) "-" else "$lo..$hi"
                        if (d.size >= 12 && d[0] + d[1] > 0) sink.log(
                            "hunt usb diag: cck ${d[0]} (agc dBm ${r(d[2], d[3])}), ofdm ${d[1]} (gain dBm ${r(d[4], d[5])}, " +
                                "pwdb dBm ${r(d[6], d[7])}), last rate ${d[8]} agc ${d[9]} gainA ${d[10]} pwdb ${d[11]}")
                        if (d.size >= 19 && d[12] + d[15] > 0) sink.log(
                            "hunt usb antennas: A ${d[12]} (dBm ${r(d[13], d[14])}), B ${d[15]} (dBm ${r(d[16], d[17])}), switches ${d[18]}" +
                                if (d.size >= 23) ", split ${d[19]}, path ${d[20]}, chains ${d[21]}, switchable ${d[22]}" else "")
                    }
                }
                delay(100)
            }
        }
        return AutoCloseable {
            job.cancel()
            UsbMonitorNative.setHuntSplit(false)
            UsbMonitorNative.setHunt("", 0)
        }
    }

    companion object {
        const val NAME = "USB adapter"
        private const val SILENT_UNLOCK_MS = 8_000L
        /** Frames with per-antenna values judged at a time for the antenna count. */
        private const val ANTENNA_SAMPLE = 60
    }
}

/** Android's elapsed-realtime clock, the one both sources timestamp in. */
internal fun huntNowMs(): Long = SystemClock.elapsedRealtime()
