package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Test

class MonitorKickModeTest {

    @Test
    fun nextCyclesThroughAllThreeModesAndWraps() {
        assertEquals(MonitorKickMode.CSA, MonitorKickMode.DEAUTH.next())
        assertEquals(MonitorKickMode.BOTH, MonitorKickMode.CSA.next())
        assertEquals(MonitorKickMode.DEAUTH, MonitorKickMode.BOTH.next())
    }

    @Test
    fun nativeIdsMatchTheNativeSideContract() {
        // whyfiusb.cpp reads 0/1/2; the whole JNI boundary depends on these
        // staying in lockstep (global constraint, continuous-kick plan).
        assertEquals(0, MonitorKickMode.DEAUTH.native)
        assertEquals(1, MonitorKickMode.CSA.native)
        assertEquals(2, MonitorKickMode.BOTH.native)
    }

    @Test
    fun fromNativeRoundTripsEveryValue() {
        for (mode in MonitorKickMode.entries) {
            assertEquals(mode, MonitorKickMode.fromNative(mode.native))
        }
    }

    @Test
    fun fromNativeFallsBackToDeauthForUnknownIds() {
        assertEquals(MonitorKickMode.DEAUTH, MonitorKickMode.fromNative(-1))
        assertEquals(MonitorKickMode.DEAUTH, MonitorKickMode.fromNative(3))
        assertEquals(MonitorKickMode.DEAUTH, MonitorKickMode.fromNative(Int.MAX_VALUE))
    }
}
