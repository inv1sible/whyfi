package com.whyfi.app.hunt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HuntStoreTest {
    @Test
    fun savedHuntLoadsBackWithItsAlignment() {
        val dir = Files.createTempDirectory("hunts").toFile()
        val r = HuntRecord("Nespresso", "98:cd:ac:4c:67:8a", "Bluetooth", listOf("vendor: x"), 1_000L, 1_700_000_000_000L)
        r.readings = 42; r.headingRelative = true; r.startLat = 50.1; r.startLng = 8.6
        r.samples += HuntSample(1_000, -70f, 12f, null, 3f, true)
        r.samples += HuntSample(2_000, null, null, null, 0f, false)
        r.steps += HuntStep(1_500, 90f, -68f)
        r.steps += HuntStep(1_900, null, null)
        r.walks += HuntWalkRecord(1_200, 1_900, 6, 88f, -75f, -60f, "6 steps: +15 dB, warmer this way")
        r.rings += HuntRingShot(1_800, List(36) { if (it == 3) -55f else Float.NaN }, 30f, null, 90, false)
        r.event("Listening started", 1_100)
        val file = File(dir, "h.json")
        // save() goes through a Context; write the same JSON through the file API instead.
        val method = HuntStore::class.java.getDeclaredMethod("toJson", HuntRecord::class.java, WalkAlignment::class.java)
        method.isAccessible = true
        file.writeText(method.invoke(HuntStore, r, WalkAlignment(50.1, 8.6, 0, 33f, 0.65f)).toString())

        val (back, walk) = HuntStore.load(file)!!
        assertEquals("Nespresso", back.label)
        assertEquals(1_700_000_000_000L, back.wallAt(1_000))
        assertEquals(42, back.readings)
        assertTrue(back.headingRelative)
        assertEquals(2, back.samples.size)
        assertNull(back.samples[1].dbm)
        assertEquals(-70f, back.samples[0].dbm!!, 0.01f)
        assertNull(back.steps[1].headingDeg)
        assertEquals("6 steps: +15 dB, warmer this way", back.walks[0].note)
        assertEquals(-55f, back.rings[0].bins[3], 0.01f)
        assertTrue(back.rings[0].bins[0].isNaN())
        assertEquals("Listening started", back.events[0].text)
        assertEquals(33f, walk!!.turnDeg, 0.01f)
        assertEquals(0.65f, walk.stepM, 0.001f)

        HuntStore.saveAlignment(file, WalkAlignment(null, null, 0, -10f, 0.7f))
        val (_, again) = HuntStore.load(file)!!
        assertNull(again!!.anchorLat)
        assertEquals(-10f, again.turnDeg, 0.01f)
        dir.deleteRecursively()
    }
}
