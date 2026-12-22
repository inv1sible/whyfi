package com.whyfi.app.hunt

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.whyfi.app.mission.SignalColor
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * The hunt's walk on the map (user, 2026-12-21: "an initial point and
 * orientation in the map and then overlay the map with the pedestrian
 * walk"). The steps and headings come from the hunt; the user pins them
 * down: the point where the walk started, the turn that lines the gyro's
 * zero up with the map, and the step length. "I'm here now" sets turn and
 * step length at once from where the walk really ended.
 */
class WalkMapState {
    enum class Placing { START, NOW }

    /** Where the walk was pinned (lat, lng) and at which step that point lies. */
    var anchor by mutableStateOf<Pair<Double, Double>?>(null)
    var anchorStep by mutableIntStateOf(0)
    var turnDeg by mutableFloatStateOf(0f)
    var stepM by mutableFloatStateOf(DEFAULT_STEP_M)
    var placing by mutableStateOf<Placing?>(null)
    var shown by mutableStateOf(true)

    /** Every step as a map point, with the signal at that step. */
    fun geoPath(steps: List<HuntStep>): List<Triple<Double, Double, Float?>> {
        val (lat0, lng0) = anchor ?: return emptyList()
        val pts = HuntMath.pathPoints(steps, stepM, turnDeg)
        val a = pts[anchorStep.coerceIn(0, pts.size - 1)]
        return pts.map { p ->
            val (lat, lng) = HuntMath.offset(lat0, lng0, (p.x - a.x).toDouble(), (p.y - a.y).toDouble())
            Triple(lat, lng, p.dbm)
        }
    }

    /** A tap on the map while [placing]: returns a message for the user, or null. */
    fun place(lat: Double, lng: Double, steps: List<HuntStep>): String? {
        val mode = placing ?: return null
        placing = null
        when (mode) {
            Placing.START -> {
                anchor = lat to lng
                anchorStep = 0
                return "Start set. Walk, then tap 🎯 where you are to line the path up."
            }
            Placing.NOW -> {
                val (lat0, lng0) = anchor ?: run {
                    // No start yet: the walk hangs from where the user is now.
                    anchor = lat to lng
                    anchorStep = steps.size
                    return "Pinned where you are now. Set 📍 Start too to turn the path onto the map."
                }
                val raw = HuntMath.pathPoints(steps, 1f)
                val a = raw[anchorStep.coerceIn(0, raw.size - 1)]
                val b = raw.last()
                val (tapE, tapN) = HuntMath.metresBetween(lat0, lng0, lat, lng)
                val fit = HuntMath.fitWalk((b.x - a.x).toDouble(), (b.y - a.y).toDouble(), tapE, tapN)
                    ?: return "Walk a few more steps away from the start first."
                turnDeg = fit.first
                stepM = fit.second
                return "Path lined up: turned %.0f°, step %.2f m.".format(fit.first, fit.second)
            }
        }
    }

    fun clear() {
        anchor = null; anchorStep = 0; turnDeg = 0f; stepM = DEFAULT_STEP_M; placing = null
    }

    fun alignment() = WalkAlignment(anchor?.first, anchor?.second, anchorStep, turnDeg, stepM)

    fun apply(a: WalkAlignment?) {
        if (a == null) { clear(); return }
        anchor = if (a.anchorLat != null && a.anchorLng != null) a.anchorLat to a.anchorLng else null
        anchorStep = a.anchorStep; turnDeg = a.turnDeg; stepM = a.stepM; placing = null
    }

    companion object {
        const val DEFAULT_STEP_M = 0.7f
    }
}

/** Draws a walk on an osmdroid map and takes the placing taps. Redraws
 * itself once a second while [live] (the hunt listens). [onPlaced] runs
 * after a tap placed something (the archive saves the alignment). */
class WalkOverlay(
    private val walk: WalkMapState,
    private val steps: () -> List<HuntStep>,
    private val live: () -> Boolean,
    private val onPlaced: () -> Unit = {},
) : Overlay() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val point = android.graphics.Point()
    // Redraw when the walk's turn, step or pin changes (slider, buttons),
    // also while the hunt is paused: checked four times a second.
    private var watched: MapView? = null
    private var drawnKey: Any? = null
    private fun key(): Any = listOf(walk.anchor, walk.anchorStep, walk.turnDeg, walk.stepM, walk.shown)
    private val watch = object : Runnable {
        override fun run() {
            val map = watched ?: return
            if (key() != drawnKey) map.invalidate()
            map.postDelayed(this, 250)
        }
    }

    override fun onDetach(mapView: MapView) {
        mapView.removeCallbacks(watch)
        if (watched === mapView) watched = null
        super.onDetach(mapView)
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        if (watched !== mapView) {
            watched?.removeCallbacks(watch)
            watched = mapView
            mapView.postDelayed(watch, 250)
        }
        drawnKey = key()
        if (live()) mapView.postInvalidateDelayed(1_000)
        if (!walk.shown) return
        val geo = walk.geoPath(steps())
        if (geo.isEmpty()) return
        val proj = mapView.projection
        val xy = geo.map { (lat, lng, _) -> proj.toPixels(GeoPoint(lat, lng), point); point.x.toFloat() to point.y.toFloat() }
        val d = mapView.resources.displayMetrics.density
        val line = Path().apply { moveTo(xy[0].first, xy[0].second); xy.drop(1).forEach { lineTo(it.first, it.second) } }
        paint.style = Paint.Style.STROKE; paint.strokeJoin = Paint.Join.ROUND
        paint.color = Color.WHITE; paint.strokeWidth = 5f * d
        canvas.drawPath(line, paint)
        paint.color = Color.rgb(24, 43, 51); paint.strokeWidth = 2f * d
        canvas.drawPath(line, paint)
        paint.style = Paint.Style.FILL
        geo.forEachIndexed { i, (_, _, dbm) ->
            if (i == 0) return@forEachIndexed
            paint.color = dbm?.let { SignalColor.signalStrengthColorArgb(it.toDouble()) } ?: Color.GRAY
            canvas.drawCircle(xy[i].first, xy[i].second, 3.2f * d, paint)
        }
        fun mark(i: Int, text: String, color: Int) {
            val (x, y) = xy[i]
            paint.style = Paint.Style.FILL; paint.color = Color.WHITE
            canvas.drawCircle(x, y, 10f * d, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 2f * d; paint.color = color
            canvas.drawCircle(x, y, 10f * d, paint)
            paint.style = Paint.Style.FILL; paint.textSize = 11f * d
            canvas.drawText(text, x - paint.measureText(text) / 2, y + 4f * d, paint)
        }
        mark(0, "S", Color.rgb(24, 43, 51))
        geo.indices.filter { geo[it].third != null }.maxByOrNull { geo[it].third!! }?.let { mark(it, "★", Color.rgb(230, 81, 0)) }
        mark(geo.size - 1, "●", Color.rgb(21, 101, 192))
    }

    override fun onSingleTapConfirmed(e: MotionEvent, mapView: MapView): Boolean {
        if (walk.placing == null) return false
        val gp = mapView.projection.fromPixels(e.x.toInt(), e.y.toInt())
        walk.place(gp.latitude, gp.longitude, steps())?.let {
            Toast.makeText(mapView.context, it, Toast.LENGTH_LONG).show()
        }
        onPlaced()
        mapView.invalidate()
        return true
    }
}

/** The live hunt's walk controls (Mission and USB map). */
@Composable
fun WalkMapPanel(session: HuntSession, modifier: Modifier = Modifier) {
    val s by session.state.collectAsState()
    val context = LocalContext.current
    WalkControls(session.walkMap, session.record?.steps?.size ?: 0, s.headingRelative, live = true, modifier = modifier,
        onCompass = { session.alignWalkToCompass { Toast.makeText(context, it, Toast.LENGTH_LONG).show() } })
}

/** The walk's controls on a map: a chip that opens pin, line-up, compass,
 * turn and step length. [live] = a hunt going on (🎯 means "here now");
 * a saved hunt says "where the walk ended" and has no compass. */
@Composable
fun WalkControls(
    walk: WalkMapState,
    steps: Int,
    headingRelative: Boolean,
    live: Boolean,
    modifier: Modifier = Modifier,
    startOpen: Boolean = false,
    onCompass: (() -> Unit)? = null,
    onChanged: () -> Unit = {},
) {
    var open by rememberSaveable { mutableStateOf(startOpen) }
    val endLabel = if (live) "🎯 I'm here" else "🎯 End"
    Surface(modifier.padding(6.dp), shape = MaterialTheme.shapes.small, tonalElevation = 4.dp, shadowElevation = 3.dp) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ open = !open }) { Text("🚶 Walk · $steps steps " + if (open) "▴" else "▾") }
                if (walk.anchor != null) FilterChip(walk.shown, { walk.shown = !walk.shown }, label = { Text("Show") })
            }
            walk.placing?.let {
                Text(when {
                    it == WalkMapState.Placing.START -> "Tap the map where the hunt began."
                    live -> "Tap the map where you are now."
                    else -> "Tap the map where the walk ended."
                }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            if (!open) return@Column
            if (walk.anchor == null && walk.placing == null) Text(
                "📍 Start: tap where the hunt began. Then $endLabel: tap where " +
                    (if (live) "you are now" else "the walk ended") + ". The path turns and scales to fit.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(260.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton({ walk.placing = WalkMapState.Placing.START }) { Text("📍 Start") }
                TextButton({ walk.placing = WalkMapState.Placing.NOW }) { Text(endLabel) }
                onCompass?.let { TextButton(it) { Text("🧭") } }
            }
            if (walk.anchor != null) {
                Text("Turn %.0f°".format(walk.turnDeg) + (if (headingRelative) "" else " (compass)"), style = MaterialTheme.typography.bodySmall)
                Slider(walk.turnDeg, { walk.turnDeg = it }, onValueChangeFinished = onChanged,
                    valueRange = -180f..180f, modifier = Modifier.width(260.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Step %.2f m".format(walk.stepM), style = MaterialTheme.typography.bodySmall)
                    TextButton({ walk.stepM = (walk.stepM - 0.05f).coerceAtLeast(HuntMath.MIN_STEP_M); onChanged() }) { Text("−") }
                    TextButton({ walk.stepM = (walk.stepM + 0.05f).coerceAtMost(HuntMath.MAX_STEP_M); onChanged() }) { Text("+") }
                    TextButton({ walk.clear(); onChanged() }) { Text("Clear") }
                }
            }
        }
    }
}
