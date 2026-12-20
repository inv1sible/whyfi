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

/** The close-range finder: signal meter with peak, warmer/colder, a minute
 * of history, a compass ring of signal per heading with the suggested
 * direction, and the Geiger sound. [notice] shows above everything, e.g.
 * "capture not running" with a Start button. */
@Composable
fun HuntScreen(session: HuntSession, modifier: Modifier = Modifier, notice: (@Composable () -> Unit)? = null) {
    val s by session.state.collectAsState()
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        notice?.invoke()
        val target = s.target
        Text(
            listOfNotNull(
                target?.source?.name,
                s.channel?.let { "channel $it" },
                when {
                    s.paused -> "Paused · press Start below to hunt"
                    s.lost -> if (s.readings == 0) "waiting for the first reading" else "not heard for a few seconds"
                    else -> "%.0f readings/s".format(s.perSecond)
                },
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = if (s.paused) MaterialTheme.colorScheme.primary
                else if (s.lost) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        s.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }

        SignalMeter(s.smoothed, s.peak, s.lost || s.paused)
        Text(HuntMath.trendLabel(if (s.lost || s.paused) null else s.trendDb), style = MaterialTheme.typography.titleMedium,
            color = when (val trend = s.trendDb) {
                null -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> when {
                    s.lost -> MaterialTheme.colorScheme.onSurfaceVariant
                    trend >= 2f -> Color(0xFFE65100)
                    trend <= -2f -> Color(0xFF1565C0)
                    else -> MaterialTheme.colorScheme.onSurface
                }
            })
        Sparkline(s.history, Modifier.fillMaxWidth().height(56.dp))

        DirectionRing(s, Modifier.widthIn(max = 300.dp).fillMaxWidth().aspectRatio(1f))
        Text(s.direction.hint, style = MaterialTheme.typography.bodyMedium)
        if (s.headingDeg == null) Text("No compass on this phone: the direction ring stays empty.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton({ session.setSound(!s.soundOn) }) { Text(if (s.soundOn) "🔊 Sound on" else "🔇 Sound off") }
            OutlinedButton({ session.resetPeak() }) { Text("Reset peak") }
            OutlinedButton({ session.resetDirection() }) { Text("New spot") }
        }
        androidx.compose.material3.TextButton({ session.stop() }) { Text("End hunt") }
        if (s.chainA != null && s.chainB != null) Text(
            "Antenna paths: A ${s.chainA} dBm · B ${s.chainB} dBm",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("For your own devices and premises, and for finding unknown trackers, cameras or rogue access points.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SignalMeter(dbm: Float?, peak: Float?, lost: Boolean) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(dbm?.let { "%.0f".format(it) } ?: "—", fontSize = 64.sp, fontWeight = FontWeight.Bold,
            color = if (lost) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
        Text("dBm" + (peak?.let { " · peak %.0f".format(it) } ?: ""), style = MaterialTheme.typography.bodySmall)
        Canvas(Modifier.fillMaxWidth().height(22.dp).padding(top = 6.dp)) {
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
        Text(
            s.direction.bearingDeg?.let { "%.0f°".format(it) } ?: "${s.direction.coverageDeg}° of 360°",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}
