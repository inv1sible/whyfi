package com.whyfi.app.usbmon

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorLocalizationTest {
    private val baseLat = 48.0
    private val baseLng = 11.0
    private fun sample(x: Double, y: Double, targetX: Double = 20.0, targetY: Double = 25.0,
                       rssiOverride: Int? = null, gpsAccuracy: Double = 3.0) = MonitorGeoSample(
        "00:11:22:33:44:55", 1_000, baseLat + y / 111_320.0,
        baseLng + x / (111_320.0 * cos(baseLat * PI / 180)), gpsAccuracy,
        rssiOverride ?: (-40 - 27 * log10(hypot(x - targetX, y - targetY).coerceAtLeast(1.5))).toInt(), 6,
    )

    @Test fun geographically_diverse_samples_estimate_a_known_stationary_target() {
        val points = listOf(sample(-40.0, -30.0), sample(40.0, -30.0), sample(-40.0, 50.0),
            sample(50.0, 50.0), sample(0.0, -50.0), sample(60.0, 0.0))
        val estimate = MonitorLocalization.estimate(points)!!
        val east = (estimate.lng - baseLng) * 111_320.0 * cos(baseLat * PI / 180)
        val north = (estimate.lat - baseLat) * 111_320.0
        assertTrue("error ${hypot(east - 20, north - 25)}m", hypot(east - 20, north - 25) < 30)
        assertEquals(6, estimate.spatialGroups)
        assertTrue(estimate.uncertaintyM >= 15)
        assertEquals(625, estimate.heat.size)
    }

    @Test fun repeated_packets_at_one_place_do_not_fabricate_geometry() {
        val estimate = MonitorLocalization.estimate(List(200) { sample(0.0, 0.0) })!!
        assertEquals(1, estimate.spatialGroups)
        assertTrue(estimate.provisional)
        assertTrue(estimate.uncertaintyM >= 100)
    }

    @Test fun coarse_assisted_location_still_gets_a_broad_provisional_estimate() {
        val coarse = MonitorLocalization.estimate(listOf(sample(0.0, 0.0, gpsAccuracy = 200.0)))!!
        assertTrue(coarse.provisional)
        assertTrue(coarse.uncertaintyM >= 400.0)
        val aged = MonitorLocalization.estimate(listOf(sample(0.0, 0.0, gpsAccuracy = 8.0)
            .copy(locationSource = "network", fixAgeMs = 40_000)))!!
        assertTrue(aged.uncertaintyM >= 176.0)
        val estimate = MonitorLocalization.estimate(listOf(sample(10.0, 20.0)))
        assertNotNull(estimate)
        assertTrue(estimate!!.advice.any { it.contains("separated") })
    }

    @Test fun collinear_route_keeps_an_estimate_and_recommends_sideways_sampling() {
        val estimate = MonitorLocalization.estimate(listOf(sample(-60.0, 0.0), sample(-20.0, 0.0),
            sample(20.0, 0.0), sample(60.0, 0.0)))!!
        assertTrue(estimate.provisional)
        assertTrue(estimate.advice.any { it.contains("side street") })
    }

    @Test fun one_bad_signal_reading_does_not_displace_the_estimate_far_from_target() {
        val points = listOf(sample(-40.0, -30.0), sample(40.0, -30.0), sample(-40.0, 50.0),
            sample(50.0, 50.0), sample(0.0, -50.0), sample(60.0, 0.0),
            sample(70.0, 60.0, rssiOverride = -25))
        val estimate = MonitorLocalization.estimate(points)!!
        val east = (estimate.lng - baseLng) * 111_320.0 * cos(baseLat * PI / 180)
        val north = (estimate.lat - baseLat) * 111_320.0
        assertTrue("error ${hypot(east - 20, north - 25)}m", hypot(east - 20, north - 25) < 55)
    }

    // ---- estimation methods (user, 2026-12-22: "can we test different
    // position estimation methods?") ----

    private val methodPoints = listOf(
        sample(-40.0, -30.0), sample(40.0, -30.0), sample(-40.0, 50.0),
        sample(50.0, 50.0), sample(0.0, -50.0), sample(60.0, 0.0))

    @Test fun the_centroid_method_returns_the_rssi_weighted_baseline() {
        val default = MonitorLocalization.estimate(methodPoints)!!
        val centroid = MonitorLocalization.estimate(methodPoints, MonitorLocalization.Method.WEIGHTED_CENTROID)!!
        assertEquals(default.baselineLat, centroid.lat, 1e-12)
        assertEquals(default.baselineLng, centroid.lng, 1e-12)
        assertTrue(centroid.heat.isEmpty())
    }

    @Test fun path_loss_exponents_move_the_estimate_differently() {
        val p20 = MonitorLocalization.estimate(methodPoints, MonitorLocalization.Method.PATH_LOSS_20)!!
        val p35 = MonitorLocalization.estimate(methodPoints, MonitorLocalization.Method.PATH_LOSS_35)!!
        // Same data, different slopes: the fitted position differs, and both
        // stay in the neighborhood — the 2.0 fit lands farther out because
        // the samples were generated at 2.7, which is exactly the mismatch
        // the selector makes visible.
        assertTrue(Math.abs(p20.lat - p35.lat) + Math.abs(p20.lng - p35.lng) > 1e-9)
        val d = { e: com.whyfi.app.usbmon.MonitorEstimate ->
            hypot((e.lng - baseLng) * 111_320.0 * cos(baseLat * PI / 180) - 20, (e.lat - baseLat) * 111_320.0 - 25) }
        assertTrue(d(p20) < 150 && d(p35) < 80)
    }

    @Test fun the_default_method_is_the_27_path_loss_fit() {
        val byDefault = MonitorLocalization.estimate(methodPoints)!!
        val byEnum = MonitorLocalization.estimate(methodPoints, MonitorLocalization.Method.PATH_LOSS_27)!!
        assertEquals(byDefault.lat, byEnum.lat, 0.0)
        assertEquals(byDefault.lng, byEnum.lng, 0.0)
    }
}
