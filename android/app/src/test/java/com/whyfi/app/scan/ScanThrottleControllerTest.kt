package com.whyfi.app.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanThrottleControllerTest {
    @Test
    fun fifthScanInTheWindowWaits() {
        val t = ScanThrottleController()
        repeat(4) { assertTrue(t.canScanNow()); t.recordScanAttempt() }
        assertFalse(t.canScanNow())
        assertTrue(t.nextAllowedScanAtMs() > 0)
    }

    @Test
    fun throttlingOffInDeveloperOptionsLiftsTheLimit() {
        val t = ScanThrottleController(osThrottled = { false })
        repeat(10) { t.recordScanAttempt() }
        assertTrue(t.canScanNow())
        assertEquals(0L, t.nextAllowedScanAtMs())
        assertFalse(t.limited())
    }
}
