package com.whyfi.app.usbmon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/** Keep the selector current when a CD-mode stick re-enumerates as Wi-Fi. */
@Composable
internal fun rememberUsbDevices(manager: UsbManager): MutableState<List<UsbDevice>> {
    val context = LocalContext.current
    val devices = remember(manager) { mutableStateOf(manager.deviceList.values.toList()) }
    DisposableEffect(manager, context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                devices.value = manager.deviceList.values.toList()
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        devices.value = manager.deviceList.values.toList()
        onDispose { context.unregisterReceiver(receiver) }
    }
    return devices
}
