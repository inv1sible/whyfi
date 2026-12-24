package com.whyfi.app.usbmon

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Shared by automatic preparation and the manual diagnostic fallback. */
internal object UsbZeroCdSwitcher {
    data class Result(val device: UsbDevice?, val message: String)

    private val mutex = Mutex()

    suspend fun switch(context: Context, manager: UsbManager, cd: UsbDevice): Result = mutex.withLock {
        if (!UsbZeroCd.isZeroCd(cd.vendorId, cd.productId))
            return@withLock Result(null, "Not a supported CD-mode adapter")
        try {
            val before = manager.deviceList.values.map { it.deviceId }.toSet()
            if (cd.deviceId !in before) return@withLock Result(null, "Adapter disconnected")
            if (!manager.hasPermission(cd) && !requestPermission(context, manager, cd))
                return@withLock Result(null, "USB permission denied")
            val detail = withContext(Dispatchers.IO) {
                try { eject(manager, cd) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { "Eject failed: ${error.message ?: error.javaClass.simpleName}" }
            }
            // Some sticks disappear before returning a status wrapper. The
            // newly enumerated Wi-Fi identity is the success criterion.
            for (attempt in 0 until 20) {
                if (attempt > 0) delay(500)
                val attached = manager.deviceList.values.toList()
                val arrived = UsbZeroCd.switchedDevice(cd.deviceId, before, attached.map {
                    UsbZeroCd.Device(it.deviceId, it.vendorId, it.productId)
                })
                if (arrived != null) {
                    val wifi = attached.first { it.deviceId == arrived.id }
                    return@withLock Result(wifi, "Adapter switched to Wi-Fi mode")
                }
            }
            Result(null, (detail ?: "Wi-Fi adapter did not appear after the eject") +
                ". Replug it or use USB Settings to send a report.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result(null, "Mode switch failed: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun eject(manager: UsbManager, cd: UsbDevice): String? {
        val connection = manager.openDevice(cd) ?: return "Cannot open the CD-mode adapter"
        try {
            val msc = (0 until cd.interfaceCount).map { cd.getInterface(it) }
                .firstOrNull { it.interfaceClass == 8 && it.interfaceSubclass == 6 && it.interfaceProtocol == 0x50 }
                ?: return "No mass-storage interface on this adapter"
            if (!connection.claimInterface(msc, true)) return "Cannot claim the CD-mode interface"
            val endpoints = (0 until msc.endpointCount).map { msc.getEndpoint(it) }
            val out = endpoints.firstOrNull {
                it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
            } ?: return "No bulk-OUT endpoint"
            val input = endpoints.firstOrNull {
                it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
            } ?: return "No bulk-IN endpoint"
            var tag = 0x57464920
            // Clear initial unit attention before sending the existing eject.
            connection.bulkTransfer(out, UsbZeroCd.unitReadyCbw(tag), 31, 5_000)
            val csw = ByteArray(13)
            connection.bulkTransfer(input, csw, 13, 5_000)
            tag++
            val sent = connection.bulkTransfer(out, UsbZeroCd.ejectCbw(tag), 31, 5_000)
            if (sent != 31) return "Eject not accepted by the adapter ($sent bytes sent)"
            val got = connection.bulkTransfer(input, csw, 13, 5_000)
            return if (got == 13 && !UsbZeroCd.cswOk(csw, tag))
                "Eject sent, but the adapter did not confirm it" else null
        } finally {
            connection.close()
        }
    }
}
