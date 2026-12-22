package com.whyfi.app.usbmon

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.whyfi.app.BuildConfig
import com.whyfi.app.diagnostics.CrashReportSender
import com.whyfi.app.diagnostics.DiagnosticTrace
import java.util.Date
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val ACTION_USB_PERMISSION = "com.whyfi.app.USB_MONITOR_PERMISSION"
private val DURATIONS_MS = listOf(60_000, 180_000, 600_000)
private const val MAX_LISTED = 200

/**
 * SPIKE — "USB monitor test" (Settings → Diagnostics). Finds an attached USB
 * WiFi stick, asks Android for permission, hands the device fd to the native
 * devourer probe for the chosen mode and duration, shows live counts and the
 * devices heard (with a vendor/kind guess), and produces a report that can be
 * sent through the crash-report channel — MACs and network names only if the
 * user ticks the box.
 */
@Composable
fun UsbMonitorTestDialog(
    backendUrl: String,
    token: String,
    onDismiss: () -> Unit,
    onSuccessfulTest: () -> Unit = {},
    /** True: drawn in place (USB Settings card) instead of a full-screen
     * dialog, scrolling inside a bounded height. */
    inline: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val usbManager = remember { context.getSystemService(Context.USB_SERVICE) as UsbManager }

    var usbDevices by remember { mutableStateOf(usbManager.deviceList.values.toList()) }
    var running by remember { mutableStateOf(false) }
    // Inline, the card can fold or the tab change mid-test: stop the probe
    // with the screen instead of leaving it running unseen.
    val runningNow by rememberUpdatedState(running)
    DisposableEffect(Unit) { onDispose { if (runningNow) UsbMonitorNative.stop() } }
    var status by remember { mutableStateOf<String?>(null) }
    var stats by remember { mutableStateOf(LongArray(0)) }
    var lastRun by remember { mutableStateOf<UsbMonitorReport.Run?>(null) }
    var mode by remember { mutableStateOf(UsbMonitorNative.Mode.SURVEY) }
    var durationMs by remember { mutableStateOf(DURATIONS_MS[0]) }
    var includeDetails by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf<List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>>(emptyList()) }
    var oui by remember { mutableStateOf<OuiTable?>(null) }
    val report = remember(lastRun, includeDetails) {
        lastRun?.let { UsbMonitorReport.format(it.copy(includeDeviceDetails = includeDetails)) }
    }
    var sendMessage by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    // ZeroCD: ejecting a stick that presents itself as an installer CD, then
    // testing the Wi-Fi adapter it becomes ("Switch & Test"). The function
    // lives below startTest (local funs declare before use).
    var switching by remember { mutableStateOf(false) }
    var switchStatus by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        oui = withContext(Dispatchers.IO) {
            runCatching { context.assets.open("oui.tsv").use { OuiTable.read(it) } }.getOrNull()
        }
    }
    fun snapshotDevices() = SniffedDevices.parse(UsbMonitorNative.devices()).map { d ->
        d to SniffedDevices.guess(d) { oui?.vendorOf(it) }
    }
    // Live counters and device list while the native test runs.
    LaunchedEffect(running) {
        var tick = 0
        while (running) {
            stats = UsbMonitorNative.stats()
            if (tick++ % 4 == 0) devices = withContext(Dispatchers.Default) { snapshotDevices() }
            delay(500)
        }
    }
    // Leaving the screen mid-test stops the radio cleanly; the screen stays
    // on while capturing (a long run would otherwise be cut by screen-off).
    val view = LocalView.current
    DisposableEffect(running) {
        view.keepScreenOn = running
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(Unit) { onDispose { if (running) UsbMonitorNative.stop() } }

    fun startTest(device: UsbDevice) {
        running = true
        lastRun = null
        devices = emptyList()
        sendMessage = null
        val runMode = mode
        val runDuration = durationMs
        scope.launch {
            val startedAt = System.currentTimeMillis()
            DiagnosticTrace.clear(context)
            DiagnosticTrace.log(context, "usbmon: test started for ${describe(device)} (${runMode.name}, ${runDuration / 1000} s)")
            var result: String? = null
            if (UsbMonitorNative.loadError != null) {
                result = "native library failed to load: ${UsbMonitorNative.loadError}"
            } else if (UsbZeroCd.isZeroCd(device.vendorId, device.productId)) {
                // The virtual installer CD, not the NIC: NetDevOpen would fail
                // with a confusing error (bench report 2026-12-22).
                result = "This stick is in CD-ROM (installer) mode — switch it to Wi-Fi mode first"
            } else if (!usbManager.hasPermission(device) && !requestPermission(context, usbManager, device)) {
                result = "USB permission denied"
            } else {
                status = "Running for ${runDuration / 1000} s — keep the stick plugged in…"
                result = withContext(Dispatchers.IO) {
                    val connection = usbManager.openDevice(device)
                        ?: return@withContext "UsbManager.openDevice returned null"
                    try {
                        UsbMonitorNative.run(
                            connection.fileDescriptor,
                            context.cacheDir.absolutePath,
                            DiagnosticTrace.traceFile(context).absolutePath,
                            "",
                            runMode.channels,
                            runMode.dwellMs,
                            runDuration,
                        ).ifEmpty { null }
                    } finally {
                        connection.close()
                    }
                }
            }
            DiagnosticTrace.log(context, "usbmon: test ended: ${result ?: "OK"}")
            val finalStats = if (UsbMonitorNative.loadError == null) UsbMonitorNative.stats() else LongArray(0)
            if (UsbMonitorReport.qualifiesForAdvancedMode(result, finalStats)) {
                onSuccessfulTest()
            }
            stats = finalStats
            val finalDevices = if (UsbMonitorNative.loadError == null) {
                withContext(Dispatchers.Default) { snapshotDevices() }
            } else {
                emptyList()
            }
            devices = finalDevices
            lastRun = UsbMonitorReport.Run(
                device = describe(device),
                androidInfo = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                appVersion = BuildConfig.VERSION_NAME,
                result = result,
                durationMs = System.currentTimeMillis() - startedAt,
                stats = finalStats,
                perChannel = if (UsbMonitorNative.loadError == null) UsbMonitorNative.perChannel() else LongArray(0),
                trace = DiagnosticTrace.tail(context, 80),
                logcat = withContext(Dispatchers.IO) { ownLogcat() },
                mode = "${runMode.label}, ${runMode.dwellMs} ms per channel",
                devices = finalDevices,
                vendorPrefixes = oui?.size ?: 0,
            )
            status = if (result == null) "Finished." else "Failed: $result"
            running = false
        }
    }

    fun switchZeroCd(cdDevice: UsbDevice, thenTest: Boolean) {
        switching = true
        switchStatus = null
        scope.launch {
            // TEST UNIT READY first, its answer ignored: a freshly enumerated
            // mass-storage device answers the first command with CHECK
            // CONDITION (unit attention), so an eject judged on its own
            // status byte reads as "refused" (bench report 2026-12-22).
            val detail = withContext(Dispatchers.IO) { runCatching {
                if (!usbManager.hasPermission(cdDevice) && !requestPermission(context, usbManager, cdDevice))
                    return@withContext "USB permission denied"
                val connection = usbManager.openDevice(cdDevice) ?: return@withContext "openDevice returned null"
                try {
                    // The mass-storage (BBB) interface: class 8, subclass 6,
                    // protocol 0x50.
                    val msc = (0 until cdDevice.interfaceCount)
                        .map { cdDevice.getInterface(it) }
                        .firstOrNull { it.interfaceClass == 8 && it.interfaceSubclass == 6 && it.interfaceProtocol == 0x50 }
                        ?: return@withContext "no mass-storage interface — not a ZeroCD stick"
                    if (!connection.claimInterface(msc, true)) return@withContext "claimInterface failed"
                    val out = (0 until msc.endpointCount).map { msc.getEndpoint(it) }
                        .firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                        ?: return@withContext "no bulk-OUT endpoint"
                    val inp = (0 until msc.endpointCount).map { msc.getEndpoint(it) }
                        .firstOrNull { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                        ?: return@withContext "no bulk-IN endpoint"
                    var tag = 0x57464920  // "WFI "
                    connection.bulkTransfer(out, UsbZeroCd.unitReadyCbw(tag), 31, 5_000)
                    val csw = ByteArray(13)
                    connection.bulkTransfer(inp, csw, 13, 5_000)   // outcome ignored (unit attention)
                    tag++
                    val sent = connection.bulkTransfer(out, UsbZeroCd.ejectCbw(tag), 31, 5_000)
                    if (sent != 31) return@withContext "eject not accepted by the stick ($sent bytes sent)"
                    // Some sticks re-enumerate the moment the eject lands, so
                    // a missing confirmation is not a failure — the poll below
                    // is the judge.
                    val got = connection.bulkTransfer(inp, csw, 13, 5_000)
                    when {
                        got == 13 && UsbZeroCd.cswOk(csw, tag) -> null
                        got == 13 -> "eject sent, the stick answered status ${csw[12]} (not good) — checking whether it switched anyway"
                        else -> "eject sent without confirmation — checking whether it switched anyway"
                    }
                } finally {
                    connection.close()
                }
            }.getOrElse { it.message ?: it.javaClass.simpleName } }
            // Judge by the re-enumeration, not the status byte: poll until the
            // CD is gone and a Wi-Fi-mode Realtek device is attached.
            var arrived: UsbDevice? = null
            repeat(20) {
                if (it > 0) delay(500)   // give the stick a moment first
                val now = usbManager.deviceList.values.toList()
                val cdGone = now.none { d -> UsbZeroCd.isZeroCd(d.vendorId, d.productId) }
                arrived = now.firstOrNull { d ->
                    d.vendorId == UsbZeroCd.REALTEK_VENDOR && !UsbZeroCd.isZeroCd(d.vendorId, d.productId)
                }?.takeIf { cdGone }
                if (arrived != null) return@repeat
            }
            usbDevices = usbManager.deviceList.values.toList()
            switching = false
            if (arrived != null) {
                switchStatus = "Switched — testing ${describe(arrived!!)}…"
                if (thenTest) startTest(arrived!!)
            } else {
                switchStatus = (detail ?: "eject sent, but the stick did not re-enumerate as a Wi-Fi adapter") +
                    ". Replug it, or send a report."
            }
        }
    }

    val content: @Composable () -> Unit = {
                if (!inline) Text("USB monitor test (experimental)", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Puts an RTL8812AU/8821AU USB WiFi stick into monitor mode (receive only — nothing is transmitted) " +
                        "and lists the access points and clients it hears, with a guess at what each device is. " +
                        "Nothing is stored. The report sent to the server contains counts and vendors only, " +
                        "unless you tick the box to include device details.",
                    style = MaterialTheme.typography.bodyMedium,
                )

                Text("Mode", style = MaterialTheme.typography.titleSmall)
                UsbMonitorNative.Mode.entries.forEach { m ->
                    FilterChip(selected = mode == m, enabled = !running, onClick = { mode = m }, label = { Text(m.label) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DURATIONS_MS.forEach { ms ->
                        FilterChip(
                            selected = durationMs == ms, enabled = !running, onClick = { durationMs = ms },
                            label = { Text(if (ms < 120_000) "${ms / 1000} s" else "${ms / 60_000} min") },
                        )
                    }
                }

                if (usbDevices.isEmpty()) {
                    Text("No USB device attached. Plug the stick in via an OTG adapter, then refresh.")
                }
                usbDevices.forEach { device ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (UsbZeroCd.isZeroCd(device.vendorId, device.productId)) {
                            // Realtek ZeroCD (bench report 2026-12-22): the
                            // stick presents a virtual installer CD — one
                            // button ejects it and runs the test on the
                            // Wi-Fi adapter it becomes.
                            Button(enabled = !running && !switching, onClick = { switchZeroCd(device, thenTest = true) }) {
                                Text(if (switching) "Switching…" else "Switch & Test")
                            }
                        } else {
                            Button(enabled = !running, onClick = { startTest(device) }) { Text("Test") }
                        }
                        // Selectable, with a copy button (user, 2026-12-21: "I cannot copy/paste the infos").
                        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                        Column(Modifier.weight(1f).padding(top = 4.dp)) {
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Text(describeLong(device), style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(describeLong(device)))
                            }) { Text("Copy") }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !running, onClick = { usbDevices = usbManager.deviceList.values.toList() }) {
                        Text("Refresh devices")
                    }
                    // Sendable at any time (user, 2026-12-22): the attached
                    // sticks' details, the current status/errors, and — after a
                    // run — the full test report.
                    TextButton(enabled = !sending, onClick = {
                        sending = true
                        scope.launch {
                            try {
                                val manual = buildString {
                                    append("USB monitor test (spike) — manual diagnostic report\n")
                                    append("Attached devices (${usbDevices.size}):\n")
                                    usbDevices.forEach { append(describeLong(it)).append('\n') }
                                    append('\n')
                                    switchStatus?.let { append("Mode switch: $it\n") }
                                    status?.let { append("Test status: $it\n") }
                                    append('\n')
                                    append(lastRun?.let { UsbMonitorReport.format(it.copy(includeDeviceDetails = includeDetails)) }
                                        ?: "No test was run in this session.")
                                }
                                sendMessage = CrashReportSender.send(backendUrl, token, DiagnosticTrace.isoUtc(Date()), manual)
                            } finally {
                                sending = false
                            }
                        }
                    }) { Text(if (sending) "Sending…" else "Send report now") }
                    if (running) {
                        OutlinedButton(onClick = { UsbMonitorNative.stop() }) { Text("Stop early") }
                    } else if (!inline) {
                        TextButton(onClick = onDismiss) { Text("Close") }
                    }
                }

                status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                switchStatus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (stats.isNotEmpty()) {
                    UsbMonitorReport.summary(stats).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }

                if (devices.isNotEmpty()) {
                    HorizontalDivider()
                    if (oui == null) Text("Vendor table not loaded — vendors unknown.", color = MaterialTheme.colorScheme.error)
                    DeviceList(devices)
                }

                report?.let { text ->
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = includeDetails, onCheckedChange = { includeDetails = it }, enabled = !sending)
                        Text(
                            "Include device details (MAC addresses, network names) in the report",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Button(
                        enabled = !sending,
                        onClick = {
                            sending = true
                            scope.launch {
                                try {
                                    sendMessage = CrashReportSender.send(backendUrl, token, DiagnosticTrace.isoUtc(Date()), text)
                                } finally {
                                    sending = false
                                }
                            }
                        },
                    ) { Text(if (sending) "Sending…" else "Send report to server") }
                    sendMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    SelectionContainer {
                        Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
    }

    if (inline) {
        // Bounded height inside the Settings card; a small ⌄ in the lower
        // right says there's more below (tap scrolls down a page) and goes
        // away at the end.
        val scroll = rememberScrollState()
        val scrollScope = rememberCoroutineScope()
        androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { content() }
            if (scroll.canScrollForward) androidx.compose.material3.SmallFloatingActionButton(
                onClick = { scrollScope.launch { scroll.animateScrollBy(300f * context.resources.displayMetrics.density) } },
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                    .semantics { contentDescription = "Scroll down for more" },
            ) { Text("⌄", style = MaterialTheme.typography.titleLarge) }
        }
    } else Dialog(onDismissRequest = { if (!running) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { content() }
        }
    }
}

/** Chip behind well-known USB IDs (whyfi's own list; the rest unknown). */
internal fun usbChip(vendorId: Int, productId: Int): String? = when ("%04x:%04x".format(vendorId, productId)) {
    "0bda:8812", "0bda:881a", "0bda:881b", "0bda:881c" -> "RTL8812AU (supported)"
    "0bda:0811", "0bda:0821", "0bda:a811" -> "RTL8811AU/8821AU (should work, untested)"
    "0bda:8813" -> "RTL8814AU (in testing)"
    "0bda:b812", "0bda:b82c" -> "RTL8812BU/8822BU (not supported yet)"
    "0bda:c811", "0bda:c820" -> "RTL8811CU/8821CU (not supported yet)"
    "0bda:1a2b" -> "Realtek in CD-ROM mode (switch it in the test dialog)"
    "a69c:5725" -> "AIC8800 family (not supported by whyfi)"
    "0bda:b852", "0bda:b85a", "0bda:a85b", "0bda:b83a", "35bc:0100", "35bc:0108",
    "0586:3428", "0b05:1a62", "0db0:6931", "0db0:f0c8", "2001:3327",
    "3574:6121", "3574:6221", "3574:6241", "7392:6822" -> "RTL8852BU/8832BU Wi-Fi 6 (supported)"
    "0bda:c85a", "0bda:c832", "0bda:c85d", "35bc:0101", "35bc:0102" -> "RTL8852CU/8832CU Wi-Fi 6 (not compiled in this build)"
    "0e8d:7612" -> "MediaTek MT7612U (not supported yet)"
    "0e8d:7610" -> "MediaTek MT7610U (not supported yet)"
    "0e8d:7961", "3574:6211" -> "MediaTek MT7921AU (not supported)"
    else -> null
}

/** Everything Android tells about an attached device, one fact per line. */
internal fun describeLong(device: UsbDevice): String = listOfNotNull(
    describe(device),
    usbChip(device.vendorId, device.productId)?.let { "chip: $it" },
    "USB ${device.version} · class ${device.deviceClass} · ${device.interfaceCount} interface(s)",
    device.deviceName,
).joinToString("\n")

internal fun describe(device: UsbDevice): String =
    "%04x:%04x %s %s".format(
        device.vendorId, device.productId,
        device.manufacturerName.orEmpty(), device.productName.orEmpty(),
    ).trim()

/** Android's USB permission dialog, as a suspend call. */
internal suspend fun requestPermission(context: Context, usbManager: UsbManager, device: UsbDevice): Boolean =
    suspendCancellableCoroutine { cont ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                runCatching { context.unregisterReceiver(this) }
                if (cont.isActive) cont.resume(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        cont.invokeOnCancellation { runCatching { context.unregisterReceiver(receiver) } }
        // Explicit (package-scoped) intent: required for a mutable PendingIntent
        // on Android 14+, and mutable so the system can add the grant extras.
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        usbManager.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags))
    }

/** An app may read its own process's log lines; this captures devourer's
 * driver messages (tag "devourer") and ours, which the user can't reach
 * without adb otherwise. */
private fun ownLogcat(): String? = runCatching {
    val process = Runtime.getRuntime().exec(
        arrayOf("logcat", "-d", "-t", "300", "-v", "time", "devourer:V", "whyfiusb:V", "*:S"),
    )
    process.inputStream.bufferedReader().use { it.readText() }.also { process.waitFor() }
}.getOrNull()?.takeLast(20_000)

/** Devices grouped by guessed kind, strongest signal first. */
@Composable
private fun DeviceList(devices: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>) {
    val byKind = devices.groupBy { it.second.kind }
    Text("Heard ${devices.size} devices", style = MaterialTheme.typography.titleMedium)
    var listed = 0
    SniffedDevices.Kind.entries.forEach { kind ->
        val group = byKind[kind].orEmpty().sortedByDescending { it.first.bestRssi ?: -1000 }
        if (group.isEmpty()) return@forEach
        Text("${kind.label} (${group.size})", style = MaterialTheme.typography.titleSmall)
        group.forEach { (d, g) ->
            if (listed++ >= MAX_LISTED) return@forEach
            Column {
                Text(
                    listOfNotNull(
                        g.vendor ?: if (d.randomized) "randomized MAC" else "unknown vendor",
                        d.ssid.takeIf { it.isNotEmpty() }?.let { "\"$it\"" },
                        d.bestRssi?.let { "$it dBm" },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "${d.mac} · ch ${d.channels.joinToString(",")} · ${d.frames} frames",
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                )
                SniffedDevices.activity(d).takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                g.reasons.filterNot { it.startsWith("vendor:") }.takeIf { it.isNotEmpty() }?.let {
                    Text(it.joinToString("; "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (listed > MAX_LISTED) Text("… and ${listed - MAX_LISTED} more (see report)", style = MaterialTheme.typography.bodySmall)
}
