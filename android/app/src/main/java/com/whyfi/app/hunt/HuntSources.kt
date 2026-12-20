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

/** Delivers readings of one device while started. */
interface HuntSource {
    /** Short description for the status line, e.g. "Bluetooth". */
    val name: String

    /** Starts listening; [onError] explains a failure in one line. */
    fun start(scope: CoroutineScope, onReading: (HuntReading) -> Unit, onError: (String) -> Unit): AutoCloseable
}

/** The phone's own Bluetooth: a continuous low-latency scan filtered to one
 * address, every advertisement reported (several a second). */
class BleHuntSource(private val context: Context, private val mac: String) : HuntSource {
    override val name = "Bluetooth"

    @SuppressLint("MissingPermission")
    override fun start(scope: CoroutineScope, onReading: (HuntReading) -> Unit, onError: (String) -> Unit): AutoCloseable {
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
 * and, with a known [channel], stops hopping there. Needs a running capture;
 * armed before one starts it applies once it does. */
class UsbHuntSource(private val mac: String, private val channel: Int?) : HuntSource {
    override val name = "USB adapter"

    override fun start(scope: CoroutineScope, onReading: (HuntReading) -> Unit, onError: (String) -> Unit): AutoCloseable {
        if (UsbMonitorNative.loadError != null) {
            onError("USB capture library unavailable.")
            return AutoCloseable {}
        }
        UsbMonitorNative.setHunt(mac, channel ?: 0)
        val job = scope.launch {
            while (isActive) {
                val flat = UsbMonitorNative.huntReadings()
                var i = 0
                while (i + 4 < flat.size) {
                    fun path(v: Long) = v.toInt().takeIf { it > -1000 }
                    onReading(HuntReading(flat[i], flat[i + 1].toInt(), path(flat[i + 2]), path(flat[i + 3]),
                        flat[i + 4].toInt().takeIf { it > 0 }))
                    i += 5
                }
                delay(100)
            }
        }
        return AutoCloseable {
            job.cancel()
            UsbMonitorNative.setHunt("", 0)
        }
    }
}

/** Android's elapsed-realtime clock, the one both sources timestamp in. */
internal fun huntNowMs(): Long = SystemClock.elapsedRealtime()
