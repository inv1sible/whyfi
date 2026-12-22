package com.whyfi.app.usbmon

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/** The same OSM standard tile layer as the app's osmdroid map, for the PDF. */
internal object MonitorTileMap {
    private const val TILE_SIZE = 256.0
    private const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000

    private fun pixelX(lng: Double, zoom: Int): Double = (lng + 180.0) / 360.0 * TILE_SIZE * (1 shl zoom)

    private fun pixelY(lat: Double, zoom: Int): Double {
        val radians = lat.coerceIn(-85.0, 85.0) * PI / 180
        return (1 - ln(tan(radians) + 1 / cos(radians)) / PI) / 2 * TILE_SIZE * (1 shl zoom)
    }

    private fun metresPerPixel(lat: Double, zoom: Int): Double =
        156543.03392 * max(cos(lat * PI / 180), 0.01) / (1 shl zoom)

    private fun zoomFor(estimate: MonitorEstimate, width: Float, height: Float): Int =
        zoomForSpan(estimate.lat, max(220.0, max(estimate.uncertaintyM * 3.5, estimate.receiverSpreadM * 2)), width, height)

    /** Closest zoom at which [neededM] fits the shorter side of the area. */
    internal fun zoomForSpan(lat: Double, neededM: Double, width: Float, height: Float): Int =
        (19 downTo 3).firstOrNull { zoom -> min(width, height) * metresPerPixel(lat, zoom) >= neededM } ?: 3

    private data class TileResult(val file: File?, val networkAvailable: Boolean)

    private fun cachedTile(context: Context, zoom: Int, x: Int, y: Int, allowNetwork: Boolean): TileResult {
        val file = File(context.cacheDir, "monitor-map-tiles/$zoom/$x/$y.png")
        if (file.isFile && System.currentTimeMillis() - file.lastModified() < SEVEN_DAYS_MS)
            return TileResult(file, allowNetwork)
        if (!allowNetwork) return TileResult(file.takeIf { it.isFile }, false)
        // Only tiles actually visible in the report are requested. No route
        // prefetch, and stale files remain usable when the phone is offline.
        return try {
            val connection = URL("https://tile.openstreetmap.org/$zoom/$x/$y.png").openConnection() as HttpURLConnection
            connection.setRequestProperty("User-Agent", "whyfi-android/monitor-report (+https://github.com/inv1sible/whyfi)")
            connection.connectTimeout = 1800
            connection.readTimeout = 1800
            if (file.isFile) connection.ifModifiedSince = file.lastModified()
            try {
                if (connection.responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    file.setLastModified(System.currentTimeMillis())
                    TileResult(file, true)
                } else if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                    file.parentFile?.mkdirs()
                    val tmp = File(file.parentFile, "${file.name}.tmp")
                    connection.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    TileResult(if (tmp.renameTo(file)) file else file.takeIf { it.isFile }, true)
                } else TileResult(file.takeIf { it.isFile }, false)
            } finally { connection.disconnect() }
        } catch (_: Exception) { TileResult(file.takeIf { it.isFile }, false) }
    }

    /** Returns how many real map tiles could be drawn. All overlays remain when offline. */
    fun draw(context: Context, canvas: Canvas, area: RectF, estimate: MonitorEstimate,
             samples: List<MonitorGeoSample>): Int {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(230, 239, 240) }
        canvas.drawRect(area, paint)
        val zoom = zoomFor(estimate, area.width(), area.height())
        val centerX = pixelX(estimate.lng, zoom)
        val centerY = pixelY(estimate.lat, zoom)
        val left = centerX - area.width() / 2
        val top = centerY - area.height() / 2
        fun px(lng: Double) = area.left + (pixelX(lng, zoom) - left).toFloat()
        fun py(lat: Double) = area.top + (pixelY(lat, zoom) - top).toFloat()
        canvas.save()
        canvas.clipRect(area)
        val tilesDrawn = drawTiles(context, canvas, area, left, top, zoom, paint)
        MonitorSignalCones.draw(canvas, estimate, samples) { lat, lng ->
            PointF(px(lng), py(lat))
        }
        samples.forEach { sample ->
            paint.color = Color.WHITE
            canvas.drawCircle(px(sample.lng), py(sample.lat), 4f, paint)
            paint.color = Color.rgb(0, 94, 158)
            canvas.drawCircle(px(sample.lng), py(sample.lat), 2.7f, paint)
        }
        paint.color = Color.rgb(0, 125, 113)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        canvas.drawCircle(px(estimate.lng), py(estimate.lat),
            (estimate.uncertaintyM / metresPerPixel(estimate.lat, zoom)).toFloat(), paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(px(estimate.lng), py(estimate.lat), 6f, paint)
        paint.color = Color.rgb(0, 110, 97)
        canvas.drawCircle(px(estimate.lng), py(estimate.lat), 4f, paint)
        legendBar(canvas, area, tilesDrawn, "blue: receiver  |  teal: estimate  |  green→red: sampled RSSI cones", paint)
        canvas.restore()
        return tilesDrawn
    }

    /** Draws the OSM tiles under [area] whose top-left world pixel is
     * ([left], [top]); returns how many could be drawn. */
    private fun drawTiles(context: Context, canvas: Canvas, area: RectF, left: Double, top: Double, zoom: Int, paint: Paint): Int {
        var tilesDrawn = 0
        var allowNetwork = true
        val worldTiles = 1 shl zoom
        for (tx in floor(left / TILE_SIZE).toInt()..floor((left + area.width()) / TILE_SIZE).toInt()) {
            for (ty in floor(top / TILE_SIZE).toInt()..floor((top + area.height()) / TILE_SIZE).toInt()) {
                if (ty !in 0 until worldTiles) continue
                val tile = cachedTile(context, zoom, ((tx % worldTiles) + worldTiles) % worldTiles, ty, allowNetwork)
                allowNetwork = tile.networkAvailable
                val bitmap = tile.file?.let { BitmapFactory.decodeFile(it.absolutePath) } ?: continue
                val x = area.left + (tx * TILE_SIZE - left).toFloat()
                val y = area.top + (ty * TILE_SIZE - top).toFloat()
                canvas.drawBitmap(bitmap, null, RectF(x, y, x + TILE_SIZE.toFloat(), y + TILE_SIZE.toFloat()), paint)
                bitmap.recycle()
                tilesDrawn++
            }
        }
        return tilesDrawn
    }

    /**
     * A hunt's walk on OSM tiles (HuntReport): every step as a dot in its
     * own colour, S at the start, ★ at [strongest]. Indoors a walk spans a
     * few metres, so tiles of zoom 19 are scaled up to fit (up to 8×).
     */
    fun drawWalk(context: Context, canvas: Canvas, area: RectF, points: List<Triple<Double, Double, Int>>, strongest: Int?): Int {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(230, 239, 240) }
        canvas.drawRect(area, paint)
        if (points.isEmpty()) return 0
        val minLat = points.minOf { it.first }; val maxLat = points.maxOf { it.first }
        val minLng = points.minOf { it.second }; val maxLng = points.maxOf { it.second }
        val cLat = (minLat + maxLat) / 2; val cLng = (minLng + maxLng) / 2
        val zoom = 19
        val spanX = pixelX(maxLng, zoom) - pixelX(minLng, zoom)
        val spanY = pixelY(minLat, zoom) - pixelY(maxLat, zoom)
        val usableH = area.height() - 18f
        val scale = min(8.0, max(1.0, min((area.width() - 40) / max(spanX, 1.0), (usableH - 40) / max(spanY, 1.0))))
        val left = pixelX(cLng, zoom) - area.width() / 2 / scale
        val top = pixelY(cLat, zoom) - usableH / 2 / scale
        fun px(lng: Double) = area.left + ((pixelX(lng, zoom) - left) * scale).toFloat()
        fun py(lat: Double) = area.top + ((pixelY(lat, zoom) - top) * scale).toFloat()
        canvas.save()
        canvas.clipRect(area)
        var tilesDrawn = 0
        var allowNetwork = true
        val tileOnPage = (TILE_SIZE * scale).toFloat()
        for (tx in floor(left / TILE_SIZE).toInt()..floor((left + area.width() / scale) / TILE_SIZE).toInt()) {
            for (ty in floor(top / TILE_SIZE).toInt()..floor((top + usableH / scale) / TILE_SIZE).toInt()) {
                val tile = cachedTile(context, zoom, tx, ty, allowNetwork)
                allowNetwork = tile.networkAvailable
                val bitmap = tile.file?.let { BitmapFactory.decodeFile(it.absolutePath) } ?: continue
                val x = area.left + ((tx * TILE_SIZE - left) * scale).toFloat()
                val y = area.top + ((ty * TILE_SIZE - top) * scale).toFloat()
                canvas.drawBitmap(bitmap, null, RectF(x, y, x + tileOnPage, y + tileOnPage), paint)
                bitmap.recycle()
                tilesDrawn++
            }
        }
        paint.style = Paint.Style.STROKE; paint.strokeJoin = Paint.Join.ROUND
        val line = android.graphics.Path().apply {
            moveTo(px(points[0].second), py(points[0].first))
            points.drop(1).forEach { lineTo(px(it.second), py(it.first)) }
        }
        paint.color = Color.WHITE; paint.strokeWidth = 4f
        canvas.drawPath(line, paint)
        paint.color = Color.rgb(24, 43, 51); paint.strokeWidth = 1.6f
        canvas.drawPath(line, paint)
        paint.style = Paint.Style.FILL
        points.drop(1).forEach { (lat, lng, color) -> paint.color = color; canvas.drawCircle(px(lng), py(lat), 2.6f, paint) }
        fun mark(i: Int, text: String, color: Int) {
            val (lat, lng, _) = points[i]
            paint.style = Paint.Style.FILL; paint.color = Color.WHITE
            canvas.drawCircle(px(lng), py(lat), 7f, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.4f; paint.color = color
            canvas.drawCircle(px(lng), py(lat), 7f, paint)
            paint.style = Paint.Style.FILL; paint.textSize = 8f
            canvas.drawText(text, px(lng) - paint.measureText(text) / 2, py(lat) + 3f, paint)
        }
        mark(0, "S", Color.rgb(24, 43, 51))
        mark(points.size - 1, "E", Color.rgb(24, 43, 51))
        strongest?.let { mark(it, "★", Color.rgb(230, 81, 0)) }
        val mpp = metresPerPixel(cLat, zoom) / scale
        val metres = listOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0).lastOrNull { it / mpp <= area.width() / 4 } ?: 1.0
        paint.color = Color.rgb(24, 43, 51); paint.strokeWidth = 1.5f; paint.style = Paint.Style.STROKE
        canvas.drawLine(area.left + 10f, usableH + area.top - 8f, area.left + 10f + (metres / mpp).toFloat(), usableH + area.top - 8f, paint)
        paint.style = Paint.Style.FILL; paint.textSize = 8f
        canvas.drawText("%.0f m".format(metres), area.left + 14f + (metres / mpp).toFloat(), usableH + area.top - 5f, paint)
        legendBar(canvas, area, tilesDrawn, "walk from steps, lined up by hand  |  dots: signal per step", paint)
        canvas.restore()
        return tilesDrawn
    }

    private fun legendBar(canvas: Canvas, area: RectF, tilesDrawn: Int, legend: String, paint: Paint) {
        if (tilesDrawn == 0) {
            paint.color = Color.rgb(70, 91, 99)
            paint.textSize = 11f
            canvas.drawText("Map tiles unavailable offline; GPS overlay retained", area.left + 12f, area.top + 22f, paint)
        }
        paint.color = Color.WHITE
        canvas.drawRect(area.left, area.bottom - 18f, area.right, area.bottom, paint)
        paint.color = Color.rgb(35, 55, 60)
        paint.textSize = 9f
        canvas.drawText("© OpenStreetMap contributors  |  $legend", area.left + 5f, area.bottom - 5f, paint)
    }

    /**
     * The mission at a glance: the phone's route (receiver fixes, blue) and
     * each pinned device's estimate as a numbered marker with its
     * uncertainty ring, numbered like the report's positions table.
     */
    fun drawOverview(
        context: Context,
        canvas: Canvas,
        area: RectF,
        route: List<Pair<Double, Double>>,
        markers: List<MonitorReportContent.MapMarker>,
    ): Int {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(230, 239, 240) }
        canvas.drawRect(area, paint)
        val bounds = MonitorReportContent.bounds(route, markers) ?: return 0
        val zoom = zoomForSpan(bounds.centerLat, max(200.0, bounds.spanM * 1.3), area.width(), area.height() - 18f)
        val left = pixelX(bounds.centerLng, zoom) - area.width() / 2
        val top = pixelY(bounds.centerLat, zoom) - (area.height() - 18f) / 2
        fun px(lng: Double) = area.left + (pixelX(lng, zoom) - left).toFloat()
        fun py(lat: Double) = area.top + (pixelY(lat, zoom) - top).toFloat()
        canvas.save()
        canvas.clipRect(area)
        val tilesDrawn = drawTiles(context, canvas, area, left, top, zoom, paint)
        val path = MonitorReportContent.thinRoute(route)
        if (path.size > 1) {
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = 4.5f
            paint.color = Color.WHITE
            val line = android.graphics.Path().apply {
                moveTo(px(path[0].second), py(path[0].first))
                path.drop(1).forEach { lineTo(px(it.second), py(it.first)) }
            }
            canvas.drawPath(line, paint)
            paint.strokeWidth = 2.4f
            paint.color = Color.rgb(0, 94, 158)
            canvas.drawPath(line, paint)
            paint.style = Paint.Style.FILL
        }
        route.firstOrNull()?.let { (lat, lng) -> endpoint(canvas, px(lng), py(lat), Color.rgb(0, 94, 158), paint) }
        route.lastOrNull()?.takeIf { route.size > 1 }?.let { (lat, lng) -> endpoint(canvas, px(lng), py(lat), Color.rgb(24, 43, 51), paint) }
        markers.forEach { marker ->
            val x = px(marker.lng)
            val y = py(marker.lat)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f
            paint.color = Color.argb(200, 0, 125, 113)
            canvas.drawCircle(x, y, (marker.uncertaintyM / metresPerPixel(marker.lat, zoom)).toFloat().coerceAtLeast(10f), paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(x, y, 9.5f, paint)
            paint.color = Color.rgb(0, 110, 97)
            canvas.drawCircle(x, y, 8f, paint)
            paint.color = Color.WHITE
            paint.textSize = 8.5f
            paint.typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            val label = marker.number.toString()
            canvas.drawText(label, x - paint.measureText(label) / 2, y + 3f, paint)
            paint.typeface = android.graphics.Typeface.DEFAULT
        }
        legendBar(canvas, area, tilesDrawn, "blue: phone route (start ●, end ●)  |  numbers: pinned devices, ring = uncertainty", paint)
        canvas.restore()
        return tilesDrawn
    }

    private fun endpoint(canvas: Canvas, x: Float, y: Float, color: Int, paint: Paint) {
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(x, y, 5f, paint)
        paint.color = color
        canvas.drawCircle(x, y, 3.5f, paint)
    }
}

