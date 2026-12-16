package com.whyfi.app.usbmon

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile

/**
 * Reads a mission log without holding its device snapshots in memory.
 *
 * A devices_snapshot line is the whole device list as TSV, written every
 * 5 s: a long mission near thousands of devices has hundreds of MB of them.
 * [scan] only looks at the first bytes of such a line (at_ms, clock_ms and
 * the event name come before "tsv" in what [MonitorMission.appendDeviceSnapshot]
 * writes) and remembers where the line is; the TSV is read back from the
 * file when a caller asks for it. Every other line is passed on as text.
 */
internal object MonitorLogIndex {
    private const val PREFIX_BYTES = 256
    private const val SNAPSHOT_MARK = "\"event\":\"devices_snapshot\""
    private val AT_MS = Regex("\"at_ms\":(-?\\d+)")
    private val CLOCK_MS = Regex("\"clock_ms\":(-?\\d+)")

    fun scan(log: File, onSnapshot: (MonitorMission.DeviceSnapshot) -> Unit, onLine: (String) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        val line = ByteArrayOutputStream(1024)
        var position = 0L
        var lineStart = 0L
        var lineLength = 0
        var decided = false
        var snapshot = false

        fun decide() {
            decided = true
            snapshot = String(line.toByteArray(), 0, minOf(line.size(), PREFIX_BYTES), Charsets.UTF_8).contains(SNAPSHOT_MARK)
        }

        fun finish() {
            if (lineLength > 0) {
                if (!decided) decide()
                if (snapshot) indexed(log, lineStart, lineLength, line.toByteArray())?.let(onSnapshot)
                else onLine(line.toString(Charsets.UTF_8.name()))
            }
            line.reset()
            lineLength = 0
            decided = false
            snapshot = false
        }

        FileInputStream(log).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                var i = 0
                while (i < read) {
                    var j = i
                    while (j < read && buffer[j] != '\n'.code.toByte()) j++
                    // A snapshot keeps only its prefix; any other line is kept whole.
                    if (!snapshot) line.write(buffer, i, j - i)
                    lineLength += j - i
                    if (!decided && line.size() >= PREFIX_BYTES) decide()
                    if (j < read) {
                        finish()
                        lineStart = position + j + 1
                    }
                    i = j + 1
                }
                position += read
            }
        }
        finish()
    }

    /** Snapshots with a positive at_ms, oldest first, TSV left in the file. */
    fun snapshots(log: File): List<MonitorMission.DeviceSnapshot> {
        val out = mutableListOf<MonitorMission.DeviceSnapshot>()
        scan(log, { if (it.atMs > 0) out += it }, {})
        return out.sortedBy { it.atMs }
    }

    private fun indexed(log: File, offset: Long, length: Int, prefix: ByteArray): MonitorMission.DeviceSnapshot? {
        val head = String(prefix, 0, minOf(prefix.size, PREFIX_BYTES), Charsets.UTF_8)
        val at = AT_MS.find(head)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val clock = CLOCK_MS.find(head)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return MonitorMission.DeviceSnapshot(at, clock) { readTsv(log, offset, length) }
    }

    private fun readTsv(log: File, offset: Long, length: Int): String = runCatching {
        val bytes = ByteArray(length)
        RandomAccessFile(log, "r").use { it.seek(offset); it.readFully(bytes) }
        JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject.get("tsv")
            ?.takeUnless { it.isJsonNull }?.asString.orEmpty()
    }.getOrDefault("")
}
