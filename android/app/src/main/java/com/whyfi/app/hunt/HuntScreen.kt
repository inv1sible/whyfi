package com.whyfi.app.hunt

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.whyfi.app.mission.SignalColor
import kotlin.math.cos
import kotlin.math.sin

/** Map | Hunt switch, shown in the line above the map once one device is
 * picked. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapHuntToggle(hunting: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    SingleChoiceSegmentedButtonRow(modifier.height(34.dp)) {
        SegmentedButton(!hunting, { onChange(false) }, SegmentedButtonDefaults.itemShape(0, 2), icon = {}) {
            Text("Map", style = MaterialTheme.typography.labelMedium)
        }
        SegmentedButton(hunting, { onChange(true) }, SegmentedButtonDefaults.itemShape(1, 2), icon = {}) {
            Text("Hunt", style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** Hunt's buttons in the line above the view, where the map has its ⏱
 * filter: ↺ starts over (peak, history, direction ring), 🗂 saved hunts, 🔊/🔇 the Geiger sound. */
@Composable
fun HuntBarActions(session: HuntSession) {
    val s by session.state.collectAsState()
    Row(verticalAlignment = Alignment.CenterVertically) {
        // Compact, so 🔊 (the Geiger sound, last in the row) keeps its room
        // next to Aim on the USB adapter (user, 2026-12-21: "bring back the
        // Geiger button"). The report lives in 🗂 (user: "remove the report
        // button in the hunt view").
        androidx.compose.material3.IconButton({ session.reset() }, Modifier.size(40.dp)) {
            Text("↺", style = MaterialTheme.typography.titleLarge)
        }
        // Saved hunts of this source: line their walks up on the map afterwards.
        var archive by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
        androidx.compose.material3.IconButton({ archive = true }, Modifier.size(40.dp)) {
            Text("🗂", style = MaterialTheme.typography.titleMedium)
        }
        if (archive) HuntArchiveDialog(source = s.target?.source?.name) { archive = false }
        // Aim: which port has the directional antenna, tap to cycle off → A → B.
        // Only with two antennas that both deliver (s.antennas, found by the source).
        if (s.target?.source?.supportsAim == true && s.antennas != 1) {
            androidx.compose.material3.TextButton({
                session.setAim(AimAntenna.entries[(s.aim.ordinal + 1) % AimAntenna.entries.size])
            }, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp)) {
                Text("Aim ${s.aim.label}", maxLines = 1)
            }
        }
        androidx.compose.material3.IconButton({ session.setSound(!s.soundOn) }, Modifier.size(40.dp)) {
            Text(if (s.soundOn) "🔊" else "🔇", style = MaterialTheme.typography.titleMedium)
        }
    }
}

/** The close-range finder, sized to fit without scrolling: one status
 * line, the number with trend and peak, the meter bar, a minute of
 * history, and the compass ring filling the rest. Buttons live in the line
 * above (HuntBarActions). */
@Composable
fun HuntScreen(session: HuntSession, modifier: Modifier = Modifier) {
    val s by session.state.collectAsState()
    Column(
        modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        s.target?.let { TargetCard(it) }
        Text(
            s.error ?: listOfNotNull(
                s.channel?.takeIf { !s.lost }?.let { "ch $it" },
                when {
                    s.paused -> "Paused · Start below"
                    s.lost -> (if (s.readings == 0) "waiting" else "not heard") + (s.info?.let { " · $it" } ?: "…")
                    else -> "%.0f/s".format(s.perSecond)
                },
                if (s.antennas == 1) "1 antenna" else if (s.chainA != null && s.chainB != null) "A ${s.chainA} · B ${s.chainB}" else null,
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, maxLines = 1,
            color = when {
                s.error != null -> MaterialTheme.colorScheme.error
                s.paused -> MaterialTheme.colorScheme.primary
                s.lost -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        // Walk check: steps while walking, then what the walk showed.
        (if (s.walkSteps > 0 && !s.paused) "🚶 walking · ${s.walkSteps} steps" else s.walkNote)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2,
                color = if (it.contains("reflection") || it.contains("colder")) Color(0xFF1565C0)
                        else if (it.contains("on track") || it.contains("warmer")) Color(0xFFE65100)
                        else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val dim = s.lost || s.paused
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(s.smoothed?.let { "%.0f".format(it) } ?: "—", fontSize = 52.sp, fontWeight = FontWeight.Bold,
                color = if (dim) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
            Column {
                Text(HuntMath.trendLabel(if (dim) null else s.trendDb).replace("Listening…", "—"),
                    style = MaterialTheme.typography.titleMedium,
                    color = when (val trend = s.trendDb) {
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> when {
                            dim -> MaterialTheme.colorScheme.onSurfaceVariant
                            trend >= 2f -> Color(0xFFE65100)
                            trend <= -2f -> Color(0xFF1565C0)
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                    })
                Text("dBm" + (if (s.meterOmni) " omni" else s.lastRaw?.let { " · last $it" } ?: "") +
                    (s.peak?.let { " · peak %.0f".format(it) } ?: ""),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        SignalMeter(s.smoothed, s.peak, dim)
        if (s.aiming) AimMeter(s.aimDb?.takeIf { !s.paused }?.let { it - s.aimCentre })
        Sparkline(s.history, Modifier.fillMaxWidth().height(36.dp))
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            DirectionRing(s, Modifier.fillMaxHeight().aspectRatio(1f, matchHeightConstraintsFirst = true))
        }
    }
}

/** Who is hunted, in full: name and kind, the whole MAC (selectable to
 * copy), vendor and model; tap for every known fact. The bar's chip cuts
 * the label off (user, 2026-12-21: "MAC addresses that are cut off where it
 * gets interesting"). */
@Composable
private fun TargetCard(target: HuntTarget) {
    var open by androidx.compose.runtime.saveable.rememberSaveable(target.id) { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.material3.Surface(
        onClick = { open = !open },
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(target.label, style = MaterialTheme.typography.titleSmall, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(target.id.uppercase(), style = MaterialTheme.typography.bodyMedium,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                }
                val facts = if (open) target.details else target.details.take(2)
                if (facts.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(facts.joinToString(if (open) "\n" else " · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (open) Int.MAX_VALUE else 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
            com.whyfi.app.ui.SendScanLogButton("📤 Log", compact = true)
        }
    }
}

@Composable
private fun SignalMeter(dbm: Float?, peak: Float?, lost: Boolean) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.fillMaxWidth().height(16.dp)) {
        val r = size.height / 2
        drawRoundRect(track, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
        dbm?.let {
            val w = size.width * HuntMath.level(it)
            drawRoundRect(Color(SignalColor.signalStrengthColorArgb(it.toDouble())).copy(alpha = if (lost) 0.35f else 1f),
                size = Size(w.coerceAtLeast(size.height), size.height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
        }
        peak?.let {
            val x = size.width * HuntMath.level(it)
            drawLine(onSurface, Offset(x, -4f), Offset(x, size.height + 4f), strokeWidth = 3f)
        }
    }
}

/** Aim: directional minus omni, centred on 0 dB, ±15 dB to the ends;
 * right and orange = pointing at it. */
@Composable
private fun AimMeter(db: Float?) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val mark = MaterialTheme.colorScheme.onSurface
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("aim", style = MaterialTheme.typography.labelMedium)
        Canvas(Modifier.weight(1f).height(16.dp)) {
            val r = size.height / 2
            drawRoundRect(track, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
            val mid = size.width / 2
            db?.let {
                val x = mid + mid * (it / 15f).coerceIn(-1f, 1f)
                val color = if (it >= 3f) Color(0xFFE65100) else if (it <= -3f) Color(0xFF1565C0) else Color(0xFF9E9E9E)
                drawRect(color, topLeft = Offset(minOf(mid, x), 0f), size = Size(kotlin.math.abs(x - mid).coerceAtLeast(4f), size.height))
            }
            drawLine(mark, Offset(mid, -4f), Offset(mid, size.height + 4f), strokeWidth = 3f)
        }
        Text(db?.let { "%+.0f dB".format(it) } ?: "—", style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.widthIn(min = 52.dp))
    }
}

@Composable
private fun Sparkline(history: List<Pair<Long, Float>>, modifier: Modifier) {
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height))
        if (history.size < 2) return@Canvas
        val end = history.last().first
        val start = end - 60_000
        val lo = (history.minOf { it.second } - 3f)
        val hi = (history.maxOf { it.second } + 3f)
        val path = Path()
        history.forEachIndexed { i, (t, v) ->
            val x = size.width * (t - start) / 60_000f
            val y = size.height * (1 - (v - lo) / (hi - lo))
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, line, style = Stroke(width = 4f, cap = StrokeCap.Round))
    }
}

/** Compass ring turned so that up is the way the operator faces: each
 * sector coloured by its signal, a gap where none was taken yet, the
 * weakest sector marked, and an arrow toward the suggested direction. */
@Composable
private fun DirectionRing(s: HuntState, modifier: Modifier) {
    val outline = MaterialTheme.colorScheme.outline
    val arrow = MaterialTheme.colorScheme.primary
    val text = MaterialTheme.colorScheme.onSurface
    val filled = s.bins.filter { !it.isNaN() }
    val lo = filled.minOrNull() ?: 0f
    val hi = filled.maxOrNull() ?: 0f
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val heading = s.headingDeg ?: 0f
            val c = Offset(size.width / 2, size.height / 2)
            val radius = size.minDimension / 2 * 0.86f
            val band = radius * 0.22f
            drawCircle(outline, radius, c, style = Stroke(1.5f))
            drawCircle(outline, radius - band, c, style = Stroke(1.5f))
            rotate(-heading, c) {
                s.bins.forEachIndexed { i, v ->
                    if (v.isNaN()) return@forEachIndexed
                    // Colour by place between the ring's weakest and strongest.
                    val rel = if (hi - lo < 1f) 0.5f else (v - lo) / (hi - lo)
                    val color = Color(SignalColor.signalStrengthColorArgb((-90.0 + 50.0 * rel)))
                    drawArc(color, startAngle = i * HuntMath.BIN_DEG - 90f, sweepAngle = HuntMath.BIN_DEG - 1f,
                        useCenter = false, topLeft = Offset(c.x - radius + band / 2, c.y - radius + band / 2),
                        size = Size((radius - band / 2) * 2, (radius - band / 2) * 2), style = Stroke(band))
                }
                // North tick.
                drawLine(text, Offset(c.x, c.y - radius - 10f), Offset(c.x, c.y - radius + 6f), strokeWidth = 4f)
                s.direction.nullDeg?.let { deg ->
                    val a = Math.toRadians((deg - 90f).toDouble())
                    val p = Offset(c.x + (radius - band / 2) * cos(a).toFloat(), c.y + (radius - band / 2) * sin(a).toFloat())
                    drawCircle(Color.Black, band * 0.42f, p, style = Stroke(4f))
                }
                // Walk arrow: where the last walks say it gets warmer. A full
                // arrow (dashed look: tertiary colour) when the ring has none,
                // else just a marker outside the ring.
                s.walkBearing?.let { deg ->
                    val a = Math.toRadians((deg - 90f).toDouble())
                    val walkColor = Color(0xFF26A69A)
                    if (s.direction.bearingDeg == null) {
                        val tip = Offset(c.x + (radius - band - 12f) * cos(a).toFloat(), c.y + (radius - band - 12f) * sin(a).toFloat())
                        drawLine(walkColor, c, tip, strokeWidth = 10f, cap = StrokeCap.Round,
                            pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(28f, 18f)))
                        for (sgn in listOf(-1, 1)) {
                            val b = a + sgn * Math.toRadians(150.0)
                            drawLine(walkColor, tip, Offset(tip.x + 38f * cos(b).toFloat(), tip.y + 38f * sin(b).toFloat()),
                                strokeWidth = 10f, cap = StrokeCap.Round)
                        }
                    } else {
                        val p = Offset(c.x + (radius + 14f) * cos(a).toFloat(), c.y + (radius + 14f) * sin(a).toFloat())
                        drawCircle(walkColor, 9f, p)
                    }
                }
                // The second lobe: thinner, half transparent (maybe the real one).
                s.direction.secondDeg?.let { deg ->
                    val a = Math.toRadians((deg - 90f).toDouble())
                    val tip = Offset(c.x + (radius - band - 12f) * cos(a).toFloat(), c.y + (radius - band - 12f) * sin(a).toFloat())
                    val second = arrow.copy(alpha = 0.45f)
                    drawLine(second, c, tip, strokeWidth = 7f, cap = StrokeCap.Round)
                    for (sgn in listOf(-1, 1)) {
                        val b = a + sgn * Math.toRadians(150.0)
                        drawLine(second, tip, Offset(tip.x + 30f * cos(b).toFloat(), tip.y + 30f * sin(b).toFloat()),
                            strokeWidth = 7f, cap = StrokeCap.Round)
                    }
                }
                s.direction.bearingDeg?.let { deg ->
                    val a = Math.toRadians((deg - 90f).toDouble())
                    val tip = Offset(c.x + (radius - band - 12f) * cos(a).toFloat(), c.y + (radius - band - 12f) * sin(a).toFloat())
                    drawLine(arrow, c, tip, strokeWidth = 14f, cap = StrokeCap.Round)
                    val side = Math.toRadians(150.0)
                    for (sgn in listOf(-1, 1)) {
                        val b = a + sgn * side
                        drawLine(arrow, tip, Offset(tip.x + 44f * cos(b).toFloat(), tip.y + 44f * sin(b).toFloat()),
                            strokeWidth = 14f, cap = StrokeCap.Round)
                    }
                }
            }
            // You face up.
            drawCircle(text, 8f, c)
        }
        val close = (s.smoothed ?: -100f) >= HuntMath.CLOSE_DBM && !s.lost
        val bearing = s.direction.bearingDeg
        Text(
            when {
                bearing != null && s.headingDeg != null -> HuntMath.turnLabel(HuntMath.turn(bearing, s.headingDeg)) +
                    (if (close) " · very close" else "") +
                    (s.direction.secondDeg?.let { "\nthin arrow: " + HuntMath.turnLabel(HuntMath.turn(it, s.headingDeg)) } ?: "")
                close -> "very close: walk and follow the number"
                s.walkBearing != null && s.headingDeg != null -> "🚶 from your walks: " + HuntMath.turnLabel(HuntMath.turn(s.walkBearing, s.headingDeg))
                s.direction.coverageDeg < (if (s.aiming) 90 else 180) -> "turn slowly · ${s.direction.coverageDeg}° so far, or walk a few steps"
                else -> "no clear direction: move a few metres"
            },
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}
