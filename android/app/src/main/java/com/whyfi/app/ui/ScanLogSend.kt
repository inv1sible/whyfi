package com.whyfi.app.ui

import android.content.Context
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.whyfi.app.BuildConfig
import com.whyfi.app.data.SettingsRepository
import com.whyfi.app.diagnostics.CrashReportSender
import com.whyfi.app.diagnostics.DiagnosticTrace
import kotlinx.coroutines.launch

/** Sends the scan log (DiagnosticTrace, the newest [SCAN_LOG_SEND_LINES]
 * lines) to the configured server, from either workspace: the USB adapter's
 * Hunt and Settings send it without switching to the phone's Settings
 * (user, 2026-12-21). */
object ScanLogSend {
    suspend fun send(context: Context): String {
        val settings = SettingsRepository(context.applicationContext)
        if (!settings.isConfigured) return "No server set: connect one in Settings first."
        return CrashReportSender.send(
            settings.backendUrl ?: BuildConfig.DEFAULT_BACKEND_URL,
            settings.sensorToken ?: "",
            DiagnosticTrace.isoUtc(java.util.Date()),
            "Scan log — diagnostic report, not a crash\n\n" + (DiagnosticTrace.tail(context, SCAN_LOG_SEND_LINES) ?: ""),
        )
    }
}

/** Lines of the step log sent with "Send scan log": several passes' worth. */
const val SCAN_LOG_SEND_LINES = 1500

/** A "Send log" button with its result below; hidden without a server. */
@Composable
fun SendScanLogButton(label: String = "📤 Send log", modifier: Modifier = Modifier) {
    if (!rememberServerConfigured()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sending by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    Column(modifier) {
        TextButton(enabled = !sending, onClick = {
            sending = true
            message = null
            scope.launch {
                message = try { ScanLogSend.send(context) } finally { sending = false }
            }
        }) { Text(if (sending) "Sending…" else label) }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
