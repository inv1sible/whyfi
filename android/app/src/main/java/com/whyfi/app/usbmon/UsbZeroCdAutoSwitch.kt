package com.whyfi.app.usbmon

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whyfi.app.diagnostics.DiagnosticTrace
import kotlinx.coroutines.launch

/** One preparation attempt per attachment. Retained across activity rotation;
 * permission denial/failure is reported, not automatically retried. */
class UsbZeroCdAutoSwitch(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val attempted = mutableSetOf<Int>()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { scanAttached() }
    }

    init {
        ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        scanAttached()
    }

    fun scanAttached() {
        val attached = manager.deviceList.values.toList()
        attempted.retainAll(attached.map { it.deviceId }.toSet())
        attached.filter { UsbZeroCd.isZeroCd(it.vendorId, it.productId) && attempted.add(it.deviceId) }
            .forEach { cd -> viewModelScope.launch {
                Toast.makeText(context, "Preparing USB adapter: switching CD to Wi-Fi…", Toast.LENGTH_LONG).show()
                val result = UsbZeroCdSwitcher.switch(context, manager, cd)
                DiagnosticTrace.log(context, "usbmon: automatic mode switch: ${result.message}")
                Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
            } }
    }

    override fun onCleared() {
        context.unregisterReceiver(receiver)
        super.onCleared()
    }
}
