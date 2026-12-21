package com.whyfi.app.hunt

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A saved hunt in the list: enough to show it without loading every sample. */
data class HuntSummary(
    val file: File,
    val label: String,
    val id: String,
    /** HuntSource.name: "Bluetooth" (phone) or "USB adapter". */
    val source: String,
    val startedWallMs: Long,
    val durationMs: Long,
    val steps: Int,
    val readings: Int,
    val aligned: Boolean,
)

/**
 * Hunts kept on the phone (user, 2026-12-21: "record the pedestrian dead
 * reckoning and let me adjust to the map afterwards"): one JSON file per
 * hunt under files/hunts, with its walk alignment. The newest
 * [MAX_HUNTS] are kept.
 */
object HuntStore {
    private const val MAX_HUNTS = 100
    private const val VERSION = 1

    private fun dir(context: Context) = File(context.filesDir, "hunts").apply { mkdirs() }

    fun fileFor(context: Context, record: HuntRecord): File =
        File(dir(context), "hunt-${record.startedWallMs}-${record.id.replace(Regex("[^A-Za-z0-9]"), "")}.json")

    @Synchronized
    fun save(context: Context, record: HuntRecord, walk: WalkAlignment?) {
        if (record.samples.isEmpty() && record.steps.isEmpty()) return
        val target = fileFor(context, record)
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(toJson(record, walk ?: load(target)?.second).toString())
        if (!tmp.renameTo(target)) { target.delete(); tmp.renameTo(target) }
        dir(context).listFiles { f -> f.name.endsWith(".json") }?.sortedByDescending { it.name }
            ?.drop(MAX_HUNTS)?.forEach { it.delete() }
    }

    /** Only the alignment changed (the archive's map editor). */
    @Synchronized
    fun saveAlignment(file: File, walk: WalkAlignment) {
        val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return
        json.put("walk", walk.toJson())
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    fun list(context: Context): List<HuntSummary> =
        dir(context).listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedByDescending { it.name }.mapNotNull { f ->
            runCatching {
                val j = JSONObject(f.readText())
                HuntSummary(f, j.getString("label"), j.getString("id"), j.optString("source"), j.getLong("startedWallMs"),
                    j.optLong("durationMs"), j.getJSONArray("steps").length(), j.optInt("readings"),
                    j.optJSONObject("walk")?.has("anchorLat") == true)
            }.getOrNull()
        }

    fun load(file: File): Pair<HuntRecord, WalkAlignment?>? = runCatching {
        val j = JSONObject(file.readText())
        val details = j.optJSONArray("details")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
        val r = HuntRecord(j.getString("label"), j.getString("id"), j.optString("source"), details,
            j.getLong("startedMs"), j.getLong("startedWallMs"))
        r.readings = j.optInt("readings")
        r.antennas = if (j.has("antennas")) j.getInt("antennas") else null
        r.aimLabel = j.optString("aim", AimAntenna.OFF.label)
        r.headingRelative = j.optBoolean("headingRelative")
        if (j.has("startLat")) { r.startLat = j.getDouble("startLat"); r.startLng = j.getDouble("startLng") }
        fun JSONArray.f(i: Int): Float? = if (isNull(i)) null else getDouble(i).toFloat()
        j.getJSONArray("samples").let { a -> for (i in 0 until a.length()) { val e = a.getJSONArray(i)
            r.samples += HuntSample(e.getLong(0), e.f(1), e.f(2), e.f(3), e.f(4) ?: 0f, e.getInt(5) == 1) } }
        j.getJSONArray("steps").let { a -> for (i in 0 until a.length()) { val e = a.getJSONArray(i)
            r.steps += HuntStep(e.getLong(0), e.f(1), e.f(2)) } }
        j.getJSONArray("walks").let { a -> for (i in 0 until a.length()) { val e = a.getJSONObject(i)
            r.walks += HuntWalkRecord(e.getLong("startMs"), e.getLong("atMs"), e.getInt("steps"),
                if (e.has("headingDeg")) e.getDouble("headingDeg").toFloat() else null,
                e.getDouble("startDbm").toFloat(), e.getDouble("endDbm").toFloat(), e.getString("note")) } }
        j.getJSONArray("rings").let { a -> for (i in 0 until a.length()) { val e = a.getJSONObject(i)
            val bins = e.getJSONArray("bins")
            r.rings += HuntRingShot(e.getLong("atMs"), List(bins.length()) { k -> bins.f(k) ?: Float.NaN },
                if (e.has("bearingDeg")) e.getDouble("bearingDeg").toFloat() else null,
                if (e.has("secondDeg")) e.getDouble("secondDeg").toFloat() else null,
                e.getInt("coverageDeg"), e.getBoolean("aiming")) } }
        j.getJSONArray("events").let { a -> for (i in 0 until a.length()) { val e = a.getJSONArray(i)
            r.events += HuntEvent(e.getLong(0), e.getString(1)) } }
        r to j.optJSONObject("walk")?.let(WalkAlignment::fromJson)
    }.getOrNull()

    fun delete(file: File) { file.delete() }

    private fun Float?.j(): Any = this?.takeIf { !it.isNaN() }?.toDouble() ?: JSONObject.NULL

    private fun toJson(r: HuntRecord, walk: WalkAlignment?): JSONObject = JSONObject().apply {
        put("version", VERSION)
        put("label", r.label); put("id", r.id); put("source", r.sourceName)
        put("details", JSONArray(r.details))
        put("startedMs", r.startedMs); put("startedWallMs", r.startedWallMs)
        put("durationMs", (r.samples.lastOrNull()?.atMs ?: r.startedMs) - (r.samples.firstOrNull()?.atMs ?: r.startedMs))
        put("readings", r.readings)
        r.antennas?.let { put("antennas", it) }
        put("aim", r.aimLabel); put("headingRelative", r.headingRelative)
        r.startLat?.let { put("startLat", it); put("startLng", r.startLng) }
        put("samples", JSONArray().apply { r.samples.forEach { s ->
            put(JSONArray().put(s.atMs).put(s.dbm.j()).put(s.headingDeg.j()).put(s.aimDb.j()).put(s.perSecond.j()).put(if (s.heard) 1 else 0)) } })
        put("steps", JSONArray().apply { r.steps.forEach { s -> put(JSONArray().put(s.atMs).put(s.headingDeg.j()).put(s.dbm.j())) } })
        put("walks", JSONArray().apply { r.walks.forEach { w -> put(JSONObject().apply {
            put("startMs", w.startMs); put("atMs", w.atMs); put("steps", w.steps)
            w.headingDeg?.let { put("headingDeg", it.toDouble()) }
            put("startDbm", w.startDbm.toDouble()); put("endDbm", w.endDbm.toDouble()); put("note", w.note) }) } })
        put("rings", JSONArray().apply { r.rings.forEach { g -> put(JSONObject().apply {
            put("atMs", g.atMs); put("bins", JSONArray().apply { g.bins.forEach { put(it.j()) } })
            g.bearingDeg?.let { put("bearingDeg", it.toDouble()) }; g.secondDeg?.let { put("secondDeg", it.toDouble()) }
            put("coverageDeg", g.coverageDeg); put("aiming", g.aiming) }) } })
        put("events", JSONArray().apply { r.events.forEach { e -> put(JSONArray().put(e.atMs).put(e.text)) } })
        walk?.let { put("walk", it.toJson()) }
    }
}

/** How a walk lies on the map: pinned point, the step there, turn and step length. */
data class WalkAlignment(
    val anchorLat: Double?,
    val anchorLng: Double?,
    val anchorStep: Int,
    val turnDeg: Float,
    val stepM: Float,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        anchorLat?.let { put("anchorLat", it); put("anchorLng", anchorLng) }
        put("anchorStep", anchorStep); put("turnDeg", turnDeg.toDouble()); put("stepM", stepM.toDouble())
    }

    companion object {
        fun fromJson(j: JSONObject) = WalkAlignment(
            if (j.has("anchorLat")) j.getDouble("anchorLat") else null,
            if (j.has("anchorLng")) j.getDouble("anchorLng") else null,
            j.optInt("anchorStep"), j.optDouble("turnDeg", 0.0).toFloat(),
            j.optDouble("stepM", WalkMapState.DEFAULT_STEP_M.toDouble()).toFloat())
    }
}
