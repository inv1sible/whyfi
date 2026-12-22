package com.whyfi.app.hunt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HuntMathTest {
    private fun ring(f: (Float) -> Float) = FloatArray(HuntMath.BINS) { i -> f(i * HuntMath.BIN_DEG + 5f) }

    @Test fun singleSpikeIsIgnoredByTheMedian() {
        val s = HuntMath.smooth(null, listOf(-70, -71, -40, -70, -72))!!
        assertEquals(-70f, s, 0.01f)
    }

    @Test fun warmerAndColder() {
        val history = (0..60).map { t -> t * 100L to (-80f + t * 0.2f) }  // rising 2 dB/s
        val delta = HuntMath.trendDb(history, 6_000)!!
        assertTrue(delta > 2f)
        assertTrue(HuntMath.trendLabel(delta).startsWith("Warmer"))
        assertTrue(HuntMath.trendLabel(-5f).startsWith("Colder"))
        assertNull(HuntMath.trendDb(emptyList(), 6_000))
    }

    @Test fun bodyShadowPointsAwayFromTheNull() {
        // Device to the east (90°): with the back to it (facing 270°) the body
        // shadows it, 15 dB below everywhere else.
        val bins = ring { deg -> if (deg in 250f..290f) -80f else -65f }
        val d = HuntMath.direction(bins)
        assertNotNull(d.nullDeg)
        assertEquals(90f, d.bearingDeg!!, 15f)
    }

    @Test fun peakIsTheFallbackWithoutANull() {
        val bins = ring { deg -> if (deg in 170f..190f) -55f else -65f }
        val d = HuntMath.direction(bins)
        assertNull(d.nullDeg)
        assertEquals(180f, d.bearingDeg!!, 15f)
    }

    @Test fun halfACircleIsNotEnough() {
        val bins = FloatArray(HuntMath.BINS) { i -> if (i < 10) -60f else Float.NaN }
        val d = HuntMath.direction(bins)
        assertNull(d.bearingDeg)
        assertEquals(100, d.coverageDeg)
    }

    @Test fun flatRingGivesNoDirection() {
        assertNull(HuntMath.direction(ring { -70f }).bearingDeg)
    }

    @Test fun binsWrapAround() {
        assertEquals(0, HuntMath.bin(0.5f))
        assertEquals(0, HuntMath.bin(360.5f))
        assertEquals(HuntMath.BINS - 1, HuntMath.bin(-1f))
        assertEquals(9, HuntMath.bin(95f))
    }

    @Test
    fun aimIsDirectionalMinusOmniFromTheMedians() {
        assertNull(HuntMath.aimDb(emptyList(), listOf(-60)))
        // A single spike on either antenna does not move it.
        assertEquals(8f, HuntMath.aimDb(listOf(-52, -51, -20, -52, -53), listOf(-60, -60, -61, -90, -59))!!, 0.01f)
        assertEquals(-12f, HuntMath.aimDb(listOf(-72), listOf(-60))!!, 0.01f)
    }

    @Test
    fun aimDirectionPointsWhereTheAntennaGainedMost() {
        val bins = FloatArray(HuntMath.BINS) { Float.NaN }
        assertNull(HuntMath.aimDirection(bins).bearingDeg)
        // A quarter turn, 0..90°, beam peaking around 45°.
        for (i in 0..9) bins[i] = -8f
        bins[4] = 6f; bins[5] = 7f; bins[6] = 5f
        val d = HuntMath.aimDirection(bins)
        assertEquals(55f, d.bearingDeg!!, 2f)
        assertNull(d.nullDeg)
        // Flat everywhere: no answer.
        for (i in 0..9) bins[i] = 0f
        assertNull(HuntMath.aimDirection(bins).bearingDeg)
    }

    @Test
    fun aimLevelSpansPointingAwayToPointingAtIt() {
        assertEquals(0f, HuntMath.aimLevel(-15f), 0f)
        assertEquals(1f, HuntMath.aimLevel(12f), 0f)
        assertEquals(0.5f, HuntMath.aimLevel(-1f), 0.01f)
    }

    @Test
    fun pairedAimIsTheMedianOfPerFrameDifferences() {
        assertNull(HuntMath.aimDbPaired(emptyList()))
        assertEquals(6f, HuntMath.aimDbPaired(listOf(5f, 6f, 30f, 7f, -20f))!!, 0.01f)
    }

    @Test
    fun sectorMeanSettlesOnTheAverageNotTheLastFrame() {
        var m = Float.NaN
        var n = 0
        for (v in listOf(-40f, -60f, -40f, -60f, -40f, -60f)) { m = HuntMath.binMean(m, n, v); n++ }
        assertEquals(-50f, m, 1.5f)
    }

    @Test
    fun turnIsSignedAndLabelled() {
        assertEquals(40f, HuntMath.turn(130f, 90f), 0.01f)
        assertEquals(-20f, HuntMath.turn(350f, 10f), 0.01f)
        assertEquals("↑ straight ahead", HuntMath.turnLabel(5f))
        assertEquals("↻ turn 40° right", HuntMath.turnLabel(40f))
        assertEquals("↺ turn 20° left", HuntMath.turnLabel(-20f))
    }

    @Test
    fun aimArrowAveragesTheBeamNotTheSingleBestSector() {
        val bins = FloatArray(HuntMath.BINS) { 0f }
        // A broad beam 80°..120° with one lucky spike at 80°: the arrow sits in the beam's middle.
        for (i in 8..12) bins[i] = 6f
        bins[8] = 9f
        val d = HuntMath.aimDirection(bins)
        assertEquals(100f, d.bearingDeg!!, 8f)
        assertEquals(0f, HuntMath.aimCentre(bins), 0.01f)
    }

    @Test
    fun aimFindsASecondLobeAwayFromTheFirst() {
        val bins = FloatArray(HuntMath.BINS) { 0f }
        for (i in 8..10) bins[i] = 9f      // reflection off a wall, ~95°
        for (i in 26..28) bins[i] = 6f     // the device, ~275°
        val d = HuntMath.aimDirection(bins)
        assertEquals(95f, d.bearingDeg!!, 6f)
        assertEquals(275f, d.secondDeg!!, 11f)
        for (i in 26..28) bins[i] = 0f
        assertNull(HuntMath.aimDirection(bins).secondDeg)
    }

    @Test
    fun walkVerdictCallsOutAReflection() {
        assertEquals("8 steps toward the arrow: +5 dB, on track", HuntMath.walkVerdict(8, 5f, 100f, 90f))
        assert(HuntMath.walkVerdict(8, -4f, 80f, 90f).contains("reflection"))
        assertEquals("8 steps: +4 dB, warmer this way", HuntMath.walkVerdict(8, 4f, 270f, 90f))
        assertEquals(355f, HuntMath.meanDeg(listOf(340f, 10f))!!, 0.5f)
    }

    @Test
    fun stepDetectorCountsRisesOnce() {
        val d = StepDetector()
        val samples = listOf(0L to 0.2f, 20L to 2.5f, 40L to 3f, 60L to 0.3f, 100L to 2.6f, // second rise too soon
            400L to 0.2f, 420L to 2.8f, 460L to 0.1f)
        assertEquals(2, samples.count { (t, m) -> d.feed(t, m) })
    }

    @Test
    fun walkGradientPointsWhereWalksGotWarmer() {
        assertNull(HuntMath.walkGradient(emptyList()))
        // East +6 dB, north -2 dB (colder north): mostly east, a little south.
        val g = HuntMath.walkGradient(listOf(HuntWalk(0, 90f, 6f, 8), HuntWalk(1, 0f, -2f, 8)))!!
        assertEquals(108f, g.first, 1f)
        // A single colder walk points back the way you came.
        assertEquals(180f, HuntMath.walkGradient(listOf(HuntWalk(0, 0f, -8f, 6)))!!.first, 0.5f)
        assertNull(HuntMath.walkGradient(listOf(HuntWalk(0, 0f, 1f, 6))))
    }

    @Test
    fun pathPointsWalkSquare() {
        val steps = listOf(0f, 90f, 180f, 270f).flatMap { h -> List(10) { HuntStep(0, h, -60f) } }
        val p = HuntMath.pathPoints(steps, 0.7f)
        assertEquals(41, p.size)
        assertEquals(0f, p[10].x, 0.01f); assertEquals(7f, p[10].y, 0.01f)
        assertEquals(7f, p[20].x, 0.01f); assertEquals(7f, p[20].y, 0.01f)
        assertEquals(0f, p.last().x, 0.01f); assertEquals(0f, p.last().y, 0.01f)
    }

    @Test
    fun pathPointsStepWithoutHeadingStaysInPlace() {
        val p = HuntMath.pathPoints(listOf(HuntStep(0, null, null), HuntStep(1, 90f, -50f)), 1f)
        assertEquals(3, p.size)
        assertEquals(0f, p[1].x, 0.01f)
        assertEquals(1f, p.last().x, 0.01f)
    }

    @Test
    fun pathPointsTurn() {
        val p = HuntMath.pathPoints(List(10) { HuntStep(0, 0f, null) }, 1f, turnDeg = 90f)
        assertEquals(10f, p.last().x, 0.01f); assertEquals(0f, p.last().y, 0.01f)
    }

    @Test
    fun fitWalkTurnsAndScales() {
        // Walked 10 "steps" north; the tap says the end is 7 m east.
        val (turn, step) = HuntMath.fitWalk(0.0, 10.0, 7.0, 0.0)!!
        assertEquals(90f, turn, 0.01f)
        assertEquals(0.7f, step, 0.001f)
        // Too short to tell.
        assertNull(HuntMath.fitWalk(0.0, 1.0, 5.0, 0.0))
        // West of a northward walk: -90.
        assertEquals(-90f, HuntMath.fitWalk(0.0, 10.0, -7.0, 0.0)!!.first, 0.01f)
    }

    @Test
    fun metresRoundTrip() {
        val (lat, lng) = HuntMath.offset(50.0, 8.0, 30.0, -20.0)
        val (e, n) = HuntMath.metresBetween(50.0, 8.0, lat, lng)
        assertEquals(30.0, e, 0.01); assertEquals(-20.0, n, 0.01)
    }
}
