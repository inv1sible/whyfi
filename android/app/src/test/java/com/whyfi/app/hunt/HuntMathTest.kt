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
}
