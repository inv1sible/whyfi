package com.whyfi.app.ui.components

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.whyfi.app.data.SettingsRepository
import com.whyfi.app.scan.RadioKind
import com.whyfi.app.scan.ScanForegroundService
import com.whyfi.app.scan.ScanOptions
import com.whyfi.app.scan.ScanUiState

/** The radios ticked under "What to scan", plus [kind] when the pull comes
 * from that radio's own table: pulling the GPS table always reads GPS. */
fun pullScanOptions(settings: SettingsRepository, kind: RadioKind? = null) = ScanOptions(
    includeWifi = settings.scanIncludeWifi || kind == RadioKind.WIFI,
    includeCellular = settings.scanIncludeCellular || kind == RadioKind.CELLULAR,
    includeBle = settings.scanIncludeBle || kind == RadioKind.BLE,
    includeGnss = settings.scanIncludeGnss || kind == RadioKind.SATELLITE,
)

/**
 * Pull down to scan once more (user, 2026-12-21). The spinner follows the
 * pass. During a continuous scan the next pass comes by itself, so a pull
 * only says so. When Android's Wi-Fi budget (4 scans per 2 minutes) is used
 * up, the pass still runs: the other radios are fresh and Wi-Fi shows
 * Android's last list, and a toast tells when Wi-Fi is fresh again.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PullToScan(
    service: ScanForegroundService?,
    uiState: ScanUiState,
    enabled: Boolean,
    options: () -> ScanOptions,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!enabled || service == null) {
        Box(modifier) { content() }
        return
    }
    val context = LocalContext.current
    PullToRefreshBox(
        isRefreshing = uiState.isScanning && !uiState.isContinuous,
        onRefresh = {
            if (uiState.isContinuous) {
                Toast.makeText(context, "Continuous scan is running: the next pass comes by itself.", Toast.LENGTH_SHORT).show()
                return@PullToRefreshBox
            }
            if (uiState.isScanning) return@PullToRefreshBox
            val opts = options()
            if (opts.includeWifi && !service.canScanNow(true)) {
                val waitS = ((service.nextWifiScanAtMs() - System.currentTimeMillis()) / 1000).coerceAtLeast(1)
                Toast.makeText(context, "Wi-Fi: Android allows 4 scans per 2 minutes. Showing its last list; fresh again in ${waitS}s.", Toast.LENGTH_LONG).show()
            }
            ScanForegroundService.start(context)
            service.scanOnce(opts)
        },
        modifier = modifier,
        content = content,
    )
}
