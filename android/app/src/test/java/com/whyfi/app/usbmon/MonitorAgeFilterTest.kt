package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorAgeFilterTest {
    private fun heardAt(lastMs: Long) = SniffedDevices.parse(
        listOf("aa:bb:cc:00:11:22", 2, 40, 0, 0, 0, "-60", "6", "", "", "0", "", "", "", "", 10, lastMs).joinToString("\t"),
    ).single()

    @Test
    fun keepsOnlyDevicesHeardWithinTheWindow() {
        val newest = 60 * 60_000L
        assertTrue(MonitorAgeFilter.keep(heardAt(newest - 4 * 60_000L), newest, 5, favorite = false))
        assertFalse(MonitorAgeFilter.keep(heardAt(newest - 6 * 60_000L), newest, 5, favorite = false))
        // All, and favorites, are never filtered.
        assertTrue(MonitorAgeFilter.keep(heardAt(0), newest, 0, favorite = false))
        assertTrue(MonitorAgeFilter.keep(heardAt(0), newest, 1, favorite = true))
    }

    @Test
    fun labels() {
        assertEquals("⏱ Seen: any time", MonitorAgeFilter.label(0))
        assertEquals("⏱ Seen ≤ 10 min", MonitorAgeFilter.label(10))
        assertEquals(listOf(0, MonitorAgeFilter.LATEST, 1, 2, 5, 10, 60), MonitorAgeFilter.OPTIONS)
    }
}

class MonitorAgeFilterStaleTest {
    private fun heard(mac: String, lastMs: Long) = SniffedDevices.parse(
        listOf(mac, 2, 40, 0, 0, 0, "-60", "6", "", "", "0", "", "", "", "", 10, lastMs).joinToString("\t"),
    ).single().let { it to SniffedDevices.guess(it) { null } }

    @Test
    fun staleMacsForTheMapKeepFavorites() {
        val min = 60_000L
        val rows = listOf(heard("aa:00:00:00:00:01", 30 * min), heard("aa:00:00:00:00:02", 20 * min), heard("aa:00:00:00:00:03", 10 * min))
        assertEquals(setOf("aa:00:00:00:00:03"), MonitorAgeFilter.staleMacs(rows, 15, favorites = emptySet()))
        assertEquals(emptySet<String>(), MonitorAgeFilter.staleMacs(rows, 15, favorites = setOf("aa:00:00:00:00:03")))
        assertEquals(emptySet<String>(), MonitorAgeFilter.staleMacs(rows, 0, favorites = emptySet()))
    }

    @org.junit.Test
    fun sliderStepsAndLabels() {
        val steps = MonitorAgeFilter.SLIDER_STEPS
        assertEquals(0, steps.last())
        assertEquals(steps.lastIndex, MonitorAgeFilter.sliderIndex(0))
        assertEquals(steps.indexOf(5), MonitorAgeFilter.sliderIndex(5))
        assertEquals(steps.indexOf(60), MonitorAgeFilter.sliderIndex(55))  // an old setting snaps to the nearest step
        assertEquals("5 min", MonitorAgeFilter.span(5))
        assertEquals("2 h", MonitorAgeFilter.span(120))
        assertEquals("7 d", MonitorAgeFilter.span(10080))
        assertEquals("all", MonitorAgeFilter.span(0))
        // Latest session is the left end.
        assertEquals(MonitorAgeFilter.LATEST, steps.first())
        assertEquals(0, MonitorAgeFilter.sliderIndex(MonitorAgeFilter.LATEST))
        assertEquals("latest", MonitorAgeFilter.span(MonitorAgeFilter.LATEST))
    }

    @org.junit.Test
    fun latestSessionSpansBackToTheFirstLongGap() {
        val min = 60_000L
        val t = 10_000 * min
        // 0, 10 and 25 min before the newest, then a 2 h gap.
        assertEquals(25, MonitorAgeFilter.sessionMinutes(listOf(t, t - 10 * min, t - 25 * min, t - 145 * min)))
        assertEquals(1, MonitorAgeFilter.sessionMinutes(listOf(t)))
        assertEquals(1, MonitorAgeFilter.sessionMinutes(emptyList()))
        assertEquals(5, MonitorAgeFilter.effectiveMinutes(5) { error("not needed") })
    }
}
