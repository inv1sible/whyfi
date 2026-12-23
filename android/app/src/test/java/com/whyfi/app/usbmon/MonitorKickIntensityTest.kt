package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Test

class MonitorKickIntensityTest {

    @Test
    fun nextCyclesThroughAllThreeLevelsAndWraps() {
        assertEquals(MonitorKickIntensity.CONTINUOUS, MonitorKickIntensity.ONE_SHOT.next())
        assertEquals(MonitorKickIntensity.AGGRESSIVE, MonitorKickIntensity.CONTINUOUS.next())
        assertEquals(MonitorKickIntensity.ONE_SHOT, MonitorKickIntensity.AGGRESSIVE.next())
    }

    @Test
    fun nativeIdsMatchTheNativeSideContract() {
        // whyfiusb.cpp reads 0/1/2 (one-shot / continuous / aggressive);
        // the JNI boundary depends on these staying in lockstep.
        assertEquals(0, MonitorKickIntensity.ONE_SHOT.native)
        assertEquals(1, MonitorKickIntensity.CONTINUOUS.native)
        assertEquals(2, MonitorKickIntensity.AGGRESSIVE.native)
    }

    @Test
    fun labelsMatchTheMenuChipText() {
        assertEquals("1x", MonitorKickIntensity.ONE_SHOT.label)
        assertEquals("continuous", MonitorKickIntensity.CONTINUOUS.label)
        assertEquals("aggressive", MonitorKickIntensity.AGGRESSIVE.label)
    }

    @Test
    fun fromNativeRoundTripsEveryValue() {
        for (level in MonitorKickIntensity.entries) {
            assertEquals(level, MonitorKickIntensity.fromNative(level.native))
        }
    }

    @Test
    fun fromNativeFallsBackToContinuousForUnknownIds() {
        // Continuous is today's behavior (v178): an unreadable id must not
        // change the pacing an existing caller expects.
        assertEquals(MonitorKickIntensity.CONTINUOUS, MonitorKickIntensity.fromNative(-1))
        assertEquals(MonitorKickIntensity.CONTINUOUS, MonitorKickIntensity.fromNative(3))
        assertEquals(MonitorKickIntensity.CONTINUOUS, MonitorKickIntensity.fromNative(Int.MAX_VALUE))
    }
}
