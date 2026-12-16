package com.whyfi.app.usbmon

import com.google.gson.Gson
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorLogIndexTest {
    private fun snapshotLine(at: Long, clock: Long, tsv: String) =
        // Same key order as MonitorMission.appendDeviceSnapshot writes.
        "{\"at_ms\":$at,\"clock_ms\":$clock,\"event\":\"devices_snapshot\",\"tsv\":${Gson().toJson(tsv)}}"

    @Test fun snapshotsAreIndexedAndReadBackOtherLinesPassThrough() {
        val log = Files.createTempFile("whyfi-index", ".jsonl").toFile()
        try {
            // Longer than the 64 KiB read buffer, with multi-byte characters and tabs/newlines escaped in JSON.
            val big = (1..3000).joinToString("\n") { "aa:bb:cc:00:%04d\t1\tCafé “Ünïcode”\t$it".format(it) }
            val small = "11:22:33:44:55:66\t2"
            val events = listOf("{\"event\":\"monitor_started\",\"at_ms\":1}", "{\"event\":\"favorite\",\"at_ms\":5,\"details\":\"x:true\"}")
            log.writeText(listOf(events[0], snapshotLine(3000, 300, big), snapshotLine(2000, 200, small), "",
                events[1], snapshotLine(0, 0, "dropped")).joinToString("\n"))  // no trailing newline

            val lines = mutableListOf<String>()
            val seen = mutableListOf<MonitorMission.DeviceSnapshot>()
            MonitorLogIndex.scan(log, { seen += it }) { lines += it }
            assertEquals(events, lines)
            assertEquals(listOf(3000L, 2000L, 0L), seen.map { it.atMs })
            assertEquals(listOf(300L, 200L, 0L), seen.map { it.clockMs })
            assertEquals(big, seen[0].tsv)
            assertEquals(small, seen[1].tsv)
            assertEquals("dropped", seen[2].tsv)

            val sorted = MonitorLogIndex.snapshots(log)
            assertEquals(listOf(2000L, 3000L), sorted.map { it.atMs })
            assertEquals(big, sorted[1].tsv)
        } finally { log.delete() }
    }

    @Test fun evidenceKeepsSnapshotTextInTheFile() {
        val log = Files.createTempFile("whyfi-index-evidence", ".jsonl").toFile()
        try {
            val device = listOf("00:11:22:33:44:55", 1, 3, 1, 0, 0, -60, 6, "Net", "", 0,
                "", "", "", "", 100, 200).joinToString("\t")
            log.writeText(snapshotLine(1000, 100, device) + "\n")
            val evidence = MonitorEvidence.read(log)
            // Rewriting the file shows the TSV is read on access, not held.
            log.writeText(snapshotLine(1000, 100, device.replace("Net", "New")) + "\n")
            assertEquals("New", evidence.inventoryAt().single().ssid)
            assertTrue(evidence.parsedSnapshots.single().second.isNotEmpty())
        } finally { log.delete() }
    }
}
