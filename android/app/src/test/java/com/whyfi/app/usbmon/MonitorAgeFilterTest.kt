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
        assertTrue(MonitorAgeFilter.keep(heardAt(newest - 4 * 60_000L), newest, 5))
        assertFalse(MonitorAgeFilter.keep(heardAt(newest - 6 * 60_000L), newest, 5))
        // All is never filtered. A ★ favorite outside the window IS filtered
        // now (bench round 2026-12-22: a 4.5-day-old starred AP read as the
        // filter being broken — an explicit time window beats the pin).
        assertTrue(MonitorAgeFilter.keep(heardAt(0), newest, 0))
        assertFalse(MonitorAgeFilter.keep(heardAt(0), newest, 1))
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
    fun staleMacsFilterFavoritesTooWhenTheWindowSaysSo() {
        val min = 60_000L
        val rows = listOf(heard("aa:00:00:00:00:01", 30 * min), heard("aa:00:00:00:00:02", 20 * min), heard("aa:00:00:00:00:03", 10 * min))
        assertEquals(setOf("aa:00:00:00:00:03"), MonitorAgeFilter.staleMacs(rows, 15, favorites = setOf("aa:00:00:00:00:02")))
        assertEquals(setOf("aa:00:00:00:00:03"), MonitorAgeFilter.staleMacs(rows, 15, favorites = setOf("aa:00:00:00:00:03")))
        assertEquals(emptySet<String>(), MonitorAgeFilter.staleMacs(rows, 0, favorites = emptySet()))
    }

    @Test
    fun aDaysOldFavoriteWithAWallClockSpanIsStale() {
        // The exact bench case: a ★-pinned AP last heard 4.5 days ago.
        val now = System.currentTimeMillis()
        val fav = heard("dd:00:00:00:00:01", 42 * 60_000L)
        val spans = mapOf("dd:00:00:00:00:01" to MonitorSeenClock.Span(now - 5 * 24 * 60 * 60_000L, now - 4 * 24 * 60 * 60_000L))
        assertEquals(
            setOf("dd:00:00:00:00:01"),
            MonitorAgeFilter.staleMacs(listOf(fav), 60, favorites = setOf("dd:00:00:00:00:01"), spans = spans, nowWallMs = now),
        )
    }

    @Test
    fun aDaysOldDeviceWithAWallClockSpanIsStaleThoughItsCaptureClockLooksFresh() {
        // Bench report 2026-12-22: lastMs is ms since the capture's own start.
        // A device merged from an earlier session carries that run's clock —
        // a *larger* value than today's newest, so the old newest-minus-lastMs
        // went negative and days-old devices passed a < 1 min filter. The
        // wall-clock span (MonitorSeenClock) is the truth.
        val now = System.currentTimeMillis()
        val live = heard("bb:00:00:00:00:01", 10 * 60_000L)            // 10 min into today's capture
        val daysOld = heard("bb:00:00:00:00:02", 3 * 24 * 60 * 60_000L) // yesterday's capture clock
        val spans = mapOf(
            "bb:00:00:00:00:01" to MonitorSeenClock.Span(now - 2 * 60_000L, now - 60_000L),
            "bb:00:00:00:00:02" to MonitorSeenClock.Span(now - 3 * 24 * 60 * 60_000L, now - 3 * 24 * 60 * 60_000L),
        )
        assertEquals(
            setOf("bb:00:00:00:00:02"),
            MonitorAgeFilter.staleMacs(listOf(live, daysOld), 1, favorites = emptySet(), spans = spans, nowWallMs = now),
        )
    }

    @Test
    fun aFreshDeviceWithASpanIsKept() {
        val now = System.currentTimeMillis()
        val fresh = heard("bb:00:00:00:00:01", 5 * 60_000L)
        val spans = mapOf("bb:00:00:00:00:01" to MonitorSeenClock.Span(now - 30_000L, now - 5_000L))
        assertEquals(
            emptySet<String>(),
            MonitorAgeFilter.staleMacs(listOf(fresh), 1, favorites = emptySet(), spans = spans, nowWallMs = now),
        )
    }

    @Test
    fun aSpanlessDeviceFallsBackToTheCaptureClock() {
        // Devices no span covers (no signal reading, no snapshot) keep the
        // same-run comparison — the only clock they share with the rows.
        val min = 60_000L
        val rows = listOf(heard("cc:00:00:00:00:01", 30 * min), heard("cc:00:00:00:00:02", 10 * min))
        val spans = mapOf("cc:00:00:00:00:01" to MonitorSeenClock.Span(0, 0))
        assertEquals(
            setOf("cc:00:00:00:00:02"),
            MonitorAgeFilter.staleMacs(rows, 15, favorites = emptySet(), spans = spans, nowWallMs = 5 * min),
        )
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
