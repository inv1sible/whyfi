package com.whyfi.app.report

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.whyfi.app.hunt.HuntMath
import com.whyfi.app.hunt.HuntRecord
import com.whyfi.app.hunt.HuntRingShot
import com.whyfi.app.hunt.HuntStep
import com.whyfi.app.mission.SignalColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Content of the hunt PDF (user, 2026-12-21: "a written PDF report on a
 * tracking"): what was hunted, how the signal went, the walked path sketched
 * from steps and gyro, the direction rings, every walk check and a timeline.
 */
object HuntReport {
    /** Step length for the path sketch, the same guess as pedestrian dead reckoning uses. */
    const val STEP_M = 0.7f

    private val ORANGE = Color.rgb(230, 81, 0)
    private val BLUE = Color.rgb(21, 101, 192)

    fun build(doc: ReportPdf, r: HuntRecord, generated: String,
              onMap: Pair<(Canvas, RectF, List<Triple<Double, Double, Int>>, Int?) -> Unit, com.whyfi.app.hunt.WalkAlignment>? = null) {
        val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        fun at(ms: Long) = clock.format(Date(r.wallAt(ms)))
        val heard = r.samples.filter { it.heard && it.dbm != null }
        val first = heard.firstOrNull()
        val last = heard.lastOrNull()
        val peak = heard.maxByOrNull { it.dbm!! }
        val startMs = r.samples.firstOrNull()?.atMs
        val endMs = r.samples.lastOrNull()?.atMs
        val metres = r.steps.size * STEP_M

        doc.keyValues(listOf(
            "Target" to r.label,
            "Address" to r.id.uppercase(),
            "Heard via" to r.sourceName + when {
                r.antennas == 1 -> " · 1 antenna"
                r.aimLabel != "off" -> " · aim on antenna ${r.aimLabel}"
                else -> ""
            },
            "Hunt" to if (startMs != null && endMs != null)
                "${SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(r.wallAt(startMs)))}, ${at(startMs)}–${at(endMs)}"
            else "nothing recorded",
            "Report generated" to generated,
        ))
        doc.statTiles(listOf(
            ReportStat(peak?.dbm?.let { "%.0f dBm".format(it) } ?: "–", "Strongest signal" + (peak?.let { " at ${at(it.atMs)}" } ?: "")),
            ReportStat(if (first != null && peak != null) "%+.0f dB".format(peak.dbm!! - first.dbm!!) else "–", "Gain from first reading to strongest"),
            ReportStat(ReportFormat.duration(heard.size * 1000L), "Target heard (of ${ReportFormat.duration(r.samples.size * 1000L)} listening)"),
            ReportStat(ReportFormat.number(r.readings.toLong()), "Readings"),
            ReportStat("${r.walks.size}", "Walk checks · ${r.steps.size} steps ≈ %.0f m".format(metres)),
            ReportStat(r.rings.lastOrNull()?.bearingDeg?.let { "%.0f°".format(it) } ?: "none", "Last arrow (ring)"),
        ))
        doc.subheading("Contents")
        doc.bullets(listOf("1  Summary", "2  Signal over time", "3  Walked path", "4  Direction rings", "5  Walk checks",
            "Appendix A  Target details", "Appendix B  Timeline", "Appendix C  Method and limits"), muted = false)

        doc.heading("1", "Summary")
        doc.paragraph(summary(r, ::at))

        doc.heading("2", "Signal over time")
        if (heard.size < 2) doc.paragraph("Too few readings for a curve.", muted = true)
        else doc.figure(200f, "Smoothed signal in dBm, one point a second. Shaded: walks (orange = warmer or on track, " +
            "blue = colder, grey = no change). Gaps: target not heard or hunt paused. Dot: strongest reading.") { c, a ->
            drawTimeline(c, a, r, ::at)
        }

        doc.heading("3", "Walked path")
        val path = HuntMath.pathPoints(r.steps, STEP_M)
        if (path.size < 5) doc.paragraph("Fewer than five steps with a heading were recorded, so there is no path to draw.", muted = true)
        else doc.figure(300f, "Sketch from ${r.steps.size} steps at an assumed %.1f m each, turned by the phone's ".format(STEP_M) +
            (if (r.headingRelative) "gyro (up = the way you faced when the hunt began, not north). " else "compass (up = north). ") +
            "Dots: steps coloured by signal. S start, E end, ★ strongest step. A sketch, not a map.") { c, a ->
            drawPath(c, a, path)
        }

        if (onMap != null && r.steps.size >= 5) {
            val (draw, a) = onMap
            val state = com.whyfi.app.hunt.WalkMapState().also { it.apply(a) }
            val geo = state.geoPath(r.steps)
            val pts = geo.map { (lat, lng, dbm) -> Triple(lat, lng, dbm?.let { SignalColor.signalStrengthColorArgb(it.toDouble()) } ?: Color.GRAY) }
            val strongest = geo.indices.filter { geo[it].third != null }.maxByOrNull { geo[it].third!! }
            doc.figure(320f, "The same walk on the map, lined up by hand: turned %.0f°, step %.2f m. ".format(a.turnDeg, a.stepM) +
                "S start, E end, ★ strongest step; dots coloured by signal. Map © OpenStreetMap contributors.") { c, area ->
                draw(c, area, pts, strongest)
            }
        }

        doc.heading("4", "Direction rings")
        val best = r.rings.maxByOrNull { it.coverageDeg * 1_000_000L + it.atMs }
        val lastRing = r.rings.lastOrNull()
        if (best == null) doc.paragraph("No turn covered more than 60° of the circle, so no ring was kept. Turn slowly on the spot for a ring.", muted = true)
        else {
            val shown = listOfNotNull(best, lastRing.takeIf { it != null && it !== best })
            doc.figure(230f, "Signal by direction while turning on the spot" +
                (if (best.aiming) " (directional minus omni antenna)" else "") + ". Longer wedges = stronger. Arrow: where the ring pointed; dashed: second lobe (check it if the first is a reflection). " +
                "0° = " + (if (r.headingRelative) "the way you faced when the hunt began." else "north.")) { c, a ->
                val w = a.width() / shown.size
                shown.forEachIndexed { i, ring ->
                    val cell = RectF(a.left + i * w, a.top, a.left + (i + 1) * w, a.bottom)
                    drawRing(c, cell, ring, (if (ring === best) "Widest turn" else "Last ring") + " · ${at(ring.atMs)} · ${ring.coverageDeg}° covered")
                }
            }
        }

        doc.heading("5", "Walk checks")
        doc.table(ReportTable(
            listOf(ReportColumn("Time", 1.1f), ReportColumn("Steps", 0.7f, CellKind.NUMBER), ReportColumn("≈ m", 0.6f, CellKind.NUMBER),
                ReportColumn("Heading", 0.9f, CellKind.NUMBER), ReportColumn("Start → end", 1.5f), ReportColumn("Change", 0.9f, CellKind.NUMBER),
                ReportColumn("Verdict", 3.2f)),
            r.walks.map { w ->
                listOf(at(w.startMs), "${w.steps}", "%.0f".format(w.steps * STEP_M), w.headingDeg?.let { "%.0f°".format(it) } ?: "–",
                    "%.0f → %.0f dBm".format(w.startDbm, w.endDbm), "%+.0f dB".format(w.endDbm - w.startDbm),
                    w.note.substringAfter(": ", w.note))
            },
            empty = "No walk of five steps or more was made. Walk a few steps in a direction to compare the signal before and after.",
            note = "A walk ends 1.5 s after its last step and is compared with the signal before it; ±3 dB counts as no change.",
        ))

        doc.pageBreak()
        doc.heading("A", "Appendix A · Target details")
        if (r.details.isEmpty()) doc.paragraph("No further details were known for this target.", muted = true)
        else doc.bullets(r.details, muted = false)
        doc.heading("B", "Appendix B · Timeline")
        doc.table(ReportTable(
            listOf(ReportColumn("Time", 1f), ReportColumn("Event", 6f)),
            (r.events.map { it.atMs to it.text } + r.walks.map { it.atMs to "Walk: ${it.note}" })
                .sortedBy { it.first }.map { listOf(at(it.first), it.second) },
            empty = "No events.",
        ))
        doc.heading("C", "Appendix C · Method and limits")
        doc.bullets(listOf(
            "Signal: every reading of the target (Bluetooth advertisements or Wi-Fi frames), smoothed over the last two seconds, sampled once a second for this report.",
            "Rough guide: a Bluetooth tag at −40 to −55 dBm is usually within 1–2 m; a Wi-Fi access point at −25 dBm or more is very close. Walls, bodies and the phone's own case can cost 10–20 dB.",
            "Direction ring: readings sorted into 36 sectors by the way the phone faced. One antenna or Bluetooth uses the signal itself; aim uses directional minus omni antenna. The arrow is a weighted mean around the strongest sector.",
            "Walked path: steps from the motion sensor, heading from " + (if (r.headingRelative) "gyro and accelerometer (no compass, which the USB adapter disturbs)" else "the compass") +
                ", step length assumed %.1f m. It shows shape and turns, not exact distances.".format(STEP_M),
            "Reflections: a strong wall reflection can look like the device. A walk toward the arrow that gets colder marks it as a reflection; then try the dashed second lobe.",
            "This report covers the phone's hunt only; it does not prove where a device is.",
        ), muted = false)
    }

    private fun summary(r: HuntRecord, at: (Long) -> String): String {
        val heard = r.samples.filter { it.heard && it.dbm != null }
        if (heard.isEmpty()) return "The target was not heard during this hunt."
        val first = heard.first(); val last = heard.last(); val peak = heard.maxBy { it.dbm!! }
        val parts = mutableListOf<String>()
        parts += "The hunt for ${r.label} started at ${at(first.atMs)} with %.0f dBm. ".format(first.dbm) +
            "The strongest signal, %.0f dBm (%+.0f dB), came at ${at(peak.atMs)}; the last reading was %.0f dBm at ${at(last.atMs)}."
                .format(peak.dbm, peak.dbm!! - first.dbm!!, last.dbm)
        if (r.walks.isNotEmpty()) {
            fun n(word: String) = r.walks.count { it.note.contains(word) }
            val onTrack = n("on track"); val warmer = n("warmer"); val colder = n("colder"); val reflection = n("reflection")
            parts += "Of ${r.walks.size} walk checks, " + listOfNotNull(
                (onTrack).takeIf { it > 0 }?.let { "$it went toward the arrow and got stronger" },
                warmer.takeIf { it > 0 }?.let { "$it got warmer" },
                colder.takeIf { it > 0 }?.let { "$it got colder" },
                reflection.takeIf { it > 0 }?.let { "$it exposed a reflection" },
                (r.walks.size - onTrack - warmer - colder - reflection).takeIf { it > 0 }?.let { "$it changed little" },
            ).joinToString(", ") + "."
            val best = r.walks.maxBy { it.endDbm - it.startDbm }
            if (best.endDbm - best.startDbm >= 3) parts += "The best walk (${at(best.startMs)}, ${best.steps} steps) gained %+.0f dB.".format(best.endDbm - best.startDbm)
        }
        r.rings.lastOrNull()?.bearingDeg?.let { parts += "The last direction ring pointed to %.0f°.".format(it) }
        val gain = peak.dbm!! - first.dbm!!
        parts += when {
            gain >= 20 -> "The signal rose strongly, so the hunt closed in on the target."
            gain >= 8 -> "The signal rose clearly: the hunt got closer, but probably did not reach the target."
            else -> "The signal barely changed: the target may be further away, shielded, or the hunt stayed in one area."
        }
        return parts.joinToString(" ")
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun label(c: Canvas, text: String, x: Float, y: Float, color: Int = ReportPdf.MUTED, size: Float = 7.5f, center: Boolean = false) {
        paint.style = Paint.Style.FILL
        paint.pathEffect = null
        paint.color = color
        paint.textSize = size
        c.drawText(text, if (center) x - paint.measureText(text) / 2 else x, y, paint)
    }

    private fun drawTimeline(c: Canvas, a: RectF, r: HuntRecord, at: (Long) -> String) {
        val samples = r.samples
        val t0 = samples.first().atMs; val t1 = max(samples.last().atMs, t0 + 1)
        val values = samples.mapNotNull { it.dbm?.takeIf { _ -> it.heard } }
        val lo = (kotlin.math.floor((values.min() - 3) / 10f) * 10f)
        val hi = (kotlin.math.ceil((values.max() + 3) / 10f) * 10f).coerceAtLeast(lo + 10f)
        val plot = RectF(a.left + 34f, a.top + 10f, a.right - 10f, a.bottom - 20f)
        fun x(t: Long) = plot.left + (t - t0).toFloat() / (t1 - t0) * plot.width()
        fun y(v: Float) = plot.bottom - (v - lo) / (hi - lo) * plot.height()
        // Walks
        r.walks.forEach { w ->
            val d = w.endDbm - w.startDbm
            paint.style = Paint.Style.FILL; paint.pathEffect = null
            paint.color = when { d >= 3 -> ORANGE; d <= -3 -> BLUE; else -> Color.GRAY }
            paint.alpha = 40
            c.drawRect(x(w.startMs).coerceIn(plot.left, plot.right), plot.top, x(w.atMs).coerceIn(plot.left, plot.right), plot.bottom, paint)
            paint.alpha = 255
        }
        // Grid
        paint.strokeWidth = 0.4f
        var v = lo
        while (v <= hi) {
            paint.style = Paint.Style.STROKE; paint.color = ReportPdf.RULE_LIGHT
            c.drawLine(plot.left, y(v), plot.right, y(v), paint)
            label(c, "%.0f".format(v), a.left + 4f, y(v) + 3f)
            v += 10f
        }
        val ticks = 5
        for (i in 0..ticks) {
            val t = t0 + (t1 - t0) * i / ticks
            label(c, at(t), x(t), a.bottom - 6f, center = true)
        }
        // Line, broken where the target was not heard
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.4f; paint.color = ReportPdf.ACCENT; paint.pathEffect = null
        val line = Path()
        var open = false
        var prev = 0L
        samples.forEach { s ->
            val dbm = s.dbm
            if (!s.heard || dbm == null || s.atMs - prev > 3_000) open = false
            if (s.heard && dbm != null) {
                if (open) line.lineTo(x(s.atMs), y(dbm)) else line.moveTo(x(s.atMs), y(dbm))
                open = true
                prev = s.atMs
            }
        }
        c.drawPath(line, paint)
        samples.filter { it.heard && it.dbm != null }.maxByOrNull { it.dbm!! }?.let { p ->
            paint.style = Paint.Style.FILL; paint.color = ORANGE
            c.drawCircle(x(p.atMs), y(p.dbm!!), 3.5f, paint)
            label(c, "%.0f dBm".format(p.dbm), (x(p.atMs) + 5f).coerceAtMost(plot.right - 30f), y(p.dbm!!) - 4f, ORANGE, 8f)
        }
    }

    private fun drawPath(c: Canvas, a: RectF, pts: List<HuntMath.PathPoint>) {
        val minX = pts.minOf { it.x }; val maxX = pts.maxOf { it.x }
        val minY = pts.minOf { it.y }; val maxY = pts.maxOf { it.y }
        val span = max(max(maxX - minX, maxY - minY), 2f)
        val inner = RectF(a.left + 20f, a.top + 20f, a.right - 20f, a.bottom - 24f)
        val scale = min(inner.width(), inner.height()) / span
        val cx = (minX + maxX) / 2; val cy = (minY + maxY) / 2
        fun px(p: HuntMath.PathPoint) = inner.centerX() + (p.x - cx) * scale
        fun py(p: HuntMath.PathPoint) = inner.centerY() - (p.y - cy) * scale
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 0.8f; paint.color = Color.LTGRAY; paint.pathEffect = null
        val line = Path().apply { moveTo(px(pts[0]), py(pts[0])); pts.drop(1).forEach { lineTo(px(it), py(it)) } }
        c.drawPath(line, paint)
        paint.style = Paint.Style.FILL
        pts.forEach { p ->
            paint.color = p.dbm?.let { SignalColor.signalStrengthColorArgb(it.toDouble()) } ?: Color.GRAY
            c.drawCircle(px(p), py(p), 2.4f, paint)
        }
        fun mark(p: HuntMath.PathPoint, text: String, color: Int) {
            paint.style = Paint.Style.FILL; paint.color = Color.WHITE
            c.drawCircle(px(p), py(p), 7f, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.2f; paint.color = color
            c.drawCircle(px(p), py(p), 7f, paint)
            label(c, text, px(p), py(p) + 3f, color, 8f, center = true)
        }
        mark(pts.first(), "S", ReportPdf.INK)
        mark(pts.last(), "E", ReportPdf.INK)
        pts.filter { it.dbm != null }.maxByOrNull { it.dbm!! }?.let { mark(it, "★", ORANGE) }
        // Scale bar and up arrow
        val metres = listOf(1f, 2f, 5f, 10f, 20f, 50f).lastOrNull { it * scale <= inner.width() / 3 } ?: 1f
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.2f; paint.color = ReportPdf.INK
        val bx = a.left + 12f; val by = a.bottom - 10f
        c.drawLine(bx, by, bx + metres * scale, by, paint)
        label(c, "%.0f m".format(metres), bx + metres * scale + 4f, by + 3f, ReportPdf.INK)
        c.drawLine(a.right - 14f, a.top + 26f, a.right - 14f, a.top + 8f, paint)
        c.drawLine(a.right - 14f, a.top + 8f, a.right - 18f, a.top + 14f, paint)
        c.drawLine(a.right - 14f, a.top + 8f, a.right - 10f, a.top + 14f, paint)
    }

    private fun drawRing(c: Canvas, cell: RectF, ring: HuntRingShot, title: String) {
        label(c, title, cell.centerX(), cell.top + 14f, ReportPdf.INK, 8.5f, center = true)
        val radius = min(cell.width(), cell.height() - 40f) / 2 - 12f
        val cx = cell.centerX(); val cy = cell.top + 24f + (cell.height() - 34f) / 2
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 0.5f; paint.color = ReportPdf.RULE; paint.pathEffect = null
        c.drawCircle(cx, cy, radius, paint)
        c.drawCircle(cx, cy, radius / 2, paint)
        listOf(0, 90, 180, 270).forEach { d ->
            val rad = Math.toRadians(d.toDouble())
            label(c, "$d°", cx + (sin(rad) * (radius + 8f)).toFloat(), cy - (cos(rad) * (radius + 8f)).toFloat() + 3f, center = true)
        }
        val filled = ring.bins.filter { !it.isNaN() }
        if (filled.isEmpty()) return
        val lo = filled.min(); val hi = max(filled.max(), lo + 1f)
        paint.style = Paint.Style.FILL
        ring.bins.forEachIndexed { i, v ->
            if (v.isNaN()) return@forEachIndexed
            val f = 0.25f + 0.75f * (v - lo) / (hi - lo)
            val r = radius * f
            paint.color = if (ring.aiming) blend(BLUE, ORANGE, (v - lo) / (hi - lo)) else SignalColor.signalStrengthColorArgb(v.toDouble())
            // Canvas angles: 0° = east, clockwise; compass 0° = up.
            c.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), i * HuntMath.BIN_DEG - 90f, HuntMath.BIN_DEG - 0.8f, true, paint)
        }
        fun arrow(deg: Float, color: Int, dashed: Boolean) {
            val rad = Math.toRadians(deg.toDouble())
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 2f; paint.color = color
            paint.pathEffect = if (dashed) DashPathEffect(floatArrayOf(4f, 3f), 0f) else null
            c.drawLine(cx, cy, cx + (sin(rad) * radius).toFloat(), cy - (cos(rad) * radius).toFloat(), paint)
            paint.pathEffect = null
            paint.style = Paint.Style.FILL
            c.drawCircle(cx + (sin(rad) * radius).toFloat(), cy - (cos(rad) * radius).toFloat(), 3f, paint)
        }
        ring.secondDeg?.let { arrow(it, ORANGE, true) }
        ring.bearingDeg?.let { arrow(it, ORANGE, false) }
        label(c, ring.bearingDeg?.let { "arrow %.0f°".format(it) } ?: "no clear arrow", cx, cell.bottom - 6f, ORANGE, 8f, center = true)
    }

    private fun blend(a: Int, b: Int, f: Float): Int {
        val t = f.coerceIn(0f, 1f)
        return Color.rgb((Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
    }

}
