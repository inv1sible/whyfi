package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Test

/** Harvest decision logic: kick until the target pair's handshake is
 *  crackable, or give up (docs/superpowers/specs/2026-12-30-handshake-harvest-design.md). */
class MonitorHarvestTest {

    private val target = MonitorKick.Target("10:3c:59:c3:d3:48", "fe:ab:1c:4e:cc:e1")

    @Test
    fun `no eapol yet waits`() {
        assertEquals(MonitorHarvest.HarvestDecision.WAIT,
            MonitorHarvest.decide(target, null, elapsedMs = 5_000))
    }

    @Test
    fun `partial mask waits`() {
        assertEquals(MonitorHarvest.HarvestDecision.WAIT,
            MonitorHarvest.decide(target, SniffedDevices.HS_M1 or SniffedDevices.HS_M3, elapsedMs = 5_000))
    }

    @Test
    fun `m1 m2 is complete`() {
        assertEquals(MonitorHarvest.HarvestDecision.COMPLETE,
            MonitorHarvest.decide(target, SniffedDevices.HS_M1 or SniffedDevices.HS_M2, elapsedMs = 5_000))
    }

    @Test
    fun `m2 m3 is complete`() {
        assertEquals(MonitorHarvest.HarvestDecision.COMPLETE,
            MonitorHarvest.decide(target, SniffedDevices.HS_M2 or SniffedDevices.HS_M3, elapsedMs = 5_000))
    }

    @Test
    fun `deadline passes without progress`() {
        assertEquals(MonitorHarvest.HarvestDecision.TIMEOUT,
            MonitorHarvest.decide(target, null, elapsedMs = 31_000))
    }

    @Test
    fun `crackable at the last moment still completes`() {
        assertEquals(MonitorHarvest.HarvestDecision.COMPLETE,
            MonitorHarvest.decide(target, SniffedDevices.HS_M1 or SniffedDevices.HS_M2, elapsedMs = 29_000))
    }

    @Test
    fun `partial at the deadline still times out`() {
        assertEquals(MonitorHarvest.HarvestDecision.TIMEOUT,
            MonitorHarvest.decide(target, SniffedDevices.HS_M4, elapsedMs = 30_000))
    }
}
