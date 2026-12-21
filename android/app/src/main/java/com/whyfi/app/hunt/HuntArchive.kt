package com.whyfi.app.hunt

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.whyfi.app.report.ReportFormat
import com.whyfi.app.scan.LocationSnapshot
import com.whyfi.app.ui.ReportButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import java.io.File
import java.text.DateFormat
import java.util.Date

/** "🗂 Hunts": every saved hunt; open one to line its walk up on the map
 * afterwards, or write its report (user, 2026-12-21). [source] (a
 * HuntSource.name) keeps only that mode's hunts: the phone's Bluetooth ones
 * on the phone, the adapter's on the USB adapter (user, 2026-12-21). */
@Composable
fun HuntArchiveDialog(source: String? = null, onDismiss: () -> Unit) {
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) { HuntArchive(source, onDismiss) }
    }
}

@Composable
private fun HuntArchive(source: String?, onClose: () -> Unit) {
    val context = LocalContext.current
    var reload by remember { mutableIntStateOf(0) }
    var hunts by remember { mutableStateOf<List<HuntSummary>?>(null) }
    var open by remember { mutableStateOf<File?>(null) }
    var confirmDelete by remember { mutableStateOf<HuntSummary?>(null) }
    LaunchedEffect(reload) {
        hunts = withContext(Dispatchers.IO) {
            HuntStore.list(context.applicationContext).filter { source == null || it.source == source }
        }
    }

    open?.let { file ->
        BackHandler { open = null; reload++ }
        HuntWalkEditor(file) { open = null; reload++ }
        return
    }
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClose) { Text("← Close") }
            Text("🗂 Hunts" + when (source) { null -> ""; "Bluetooth" -> " · phone Bluetooth"; else -> " · $source" },
                style = MaterialTheme.typography.headlineSmall)
        }
        Text("Every hunt is kept with its steps. Open one to pin its walk to the map, or write its report.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val list = hunts
        when {
            list == null -> Text("Loading…")
            list.isEmpty() -> Text("No hunts saved here yet. Hunts are saved from version 2026.12.21-2300 on.",
                style = MaterialTheme.typography.bodyMedium)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(list, key = { it.file.name }) { h ->
                    Surface(tonalElevation = 2.dp, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            Text(h.label, style = MaterialTheme.typography.titleSmall)
                            Text(listOf(
                                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(h.startedWallMs)),
                                ReportFormat.duration(h.durationMs), "${h.steps} steps", "${h.readings} readings",
                            ).joinToString(" · ") + if (h.aligned) " · 📍 on the map" else "",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton({ open = h.file }) { Text("🗺 Walk on map") }
                                ReportButton(enabled = true) {
                                    val (record, walk) = withContext(Dispatchers.IO) { HuntStore.load(h.file) }
                                        ?: throw IllegalStateException("Could not read this hunt")
                                    com.whyfi.app.report.PhoneReports.hunt(context, record, walk)
                                }
                                Spacer(Modifier.weight(1f))
                                TextButton({ confirmDelete = h }) { Text("🗑") }
                            }
                        }
                    }
                }
            }
        }
    }
    confirmDelete?.let { h ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this hunt?") },
            text = { Text("${h.label}, ${DateFormat.getDateTimeInstance().format(Date(h.startedWallMs))}. Its steps and alignment are gone afterwards.") },
            confirmButton = { TextButton({ HuntStore.delete(h.file); confirmDelete = null; reload++ }) { Text("Delete") } },
            dismissButton = { TextButton({ confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

/** A saved hunt's walk on the map: pin the start, tap where it ended, turn
 * and scale; every change is saved with the hunt. */
@Composable
private fun HuntWalkEditor(file: File, onBack: () -> Unit) {
    val context = LocalContext.current
    var loaded by remember { mutableStateOf<HuntRecord?>(null) }
    var failed by remember { mutableStateOf(false) }
    val walk = remember { WalkMapState() }
    LaunchedEffect(file) {
        val r = withContext(Dispatchers.IO) { HuntStore.load(file) }
        if (r == null) failed = true else { walk.apply(r.second); loaded = r.first }
    }
    fun saveAlignment() {
        val a = walk.alignment()
        Thread { runCatching { HuntStore.saveAlignment(file, a) } }.start()
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp)) {
            TextButton({ saveAlignment(); onBack() }) { Text("← Hunts") }
            Text(loaded?.label ?: "", style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f))
            loaded?.let { r ->
                ReportButton(enabled = true) { com.whyfi.app.report.PhoneReports.hunt(context, r, walk.alignment()) }
            }
        }
        val record = loaded
        when {
            failed -> Text("Could not read this hunt.", Modifier.padding(16.dp))
            record == null -> Text("Loading…", Modifier.padding(16.dp))
            record.steps.isEmpty() -> Text("This hunt has no steps: nothing was walked while it listened.", Modifier.padding(16.dp))
            else -> Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                val overlay = remember(record) { WalkOverlay(walk, { record.steps }, { false }, onPlaced = ::saveAlignment) }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        Configuration.getInstance().userAgentValue = ctx.packageName
                        Configuration.getInstance().osmdroidTileCache = File(ctx.cacheDir, "osmdroid")
                        MapView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            setTileSource(TileSourceFactory.MAPNIK)
                            setMultiTouchControls(true)
                            maxZoomLevel = 22.0
                            val centre = walk.anchor
                                ?: record.startLat?.let { lat -> lat to record.startLng!! }
                                ?: LocationSnapshot.lastKnownCandidates(ctx).maxByOrNull { it.time }?.let { it.latitude to it.longitude }
                            if (centre != null) { controller.setZoom(20.0); controller.setCenter(GeoPoint(centre.first, centre.second)) }
                            else { controller.setZoom(4.0); controller.setCenter(GeoPoint(50.0, 10.0)) }
                            overlays.add(overlay)
                        }
                    },
                    update = { it.invalidate() },
                )
                WalkControls(walk, record.steps.size, record.headingRelative, live = false,
                    modifier = Modifier.align(Alignment.TopStart), startOpen = true, onChanged = ::saveAlignment)
                Text("© OpenStreetMap contributors", style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.BottomStart).padding(4.dp))
            }
        }
    }
}
