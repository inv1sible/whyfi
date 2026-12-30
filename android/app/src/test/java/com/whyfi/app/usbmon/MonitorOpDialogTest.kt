package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The op confirmation/info dialog's content (UX round 2): every active
 *  operation starts from a dialog that names it, warns, says how long it
 *  runs and how to stop it; a second click on the running op reopens it as
 *  info with the result. */
class MonitorOpDialogTest {

    private val target = MonitorKick.Target("10:3c:59:c3:d3:48", "fe:ab:1c:4e:cc:e1")
    private val bss = MonitorKick.Target("10:3c:59:c3:d3:48", "")

    @Test
    fun `kick start names op, care, duration and stop`() {
        val c = MonitorOpDialog.content(MonitorOpDialog.Kind.KICK, running = false, result = null,
            target = target, mode = MonitorKickMode.DEAUTH, intensity = MonitorKickIntensity.CONTINUOUS)
        assertEquals("⚡ Kick", c.title)
        assertTrue(c.lines.any { it.contains("active operation") || it.contains("Active operation") })
        assertTrue(c.lines.any { it.lowercase().contains("deauthenticat") })
        assertTrue(c.lines.any { it.contains("continuous") })
        assertTrue(c.lines.any { it.contains("stop") })
        assertEquals("Start kick", c.button)
    }

    @Test
    fun `kick one shot names its burst`() {
        val c = MonitorOpDialog.content(MonitorOpDialog.Kind.KICK, running = false, result = null,
            target = bss, mode = MonitorKickMode.BOTH, intensity = MonitorKickIntensity.ONE_SHOT)
        assertTrue(c.lines.any { it.contains("one burst") })
    }

    @Test
    fun `running kick shows stop instead of start`() {
        val c = MonitorOpDialog.content(MonitorOpDialog.Kind.KICK, running = true, result = null,
            target = target, mode = MonitorKickMode.DEAUTH, intensity = MonitorKickIntensity.CONTINUOUS)
        assertEquals("Stop kick", c.button)
    }

    @Test
    fun `harvest explains catch and timeout`() {
        val c = MonitorOpDialog.content(MonitorOpDialog.Kind.HARVEST, running = false, result = null,
            target = target, mode = MonitorKickMode.DEAUTH, intensity = MonitorKickIntensity.CONTINUOUS)
        assertEquals("🔑 Harvest", c.title)
        assertTrue(c.lines.any { it.contains("handshake") })
        assertTrue(c.lines.any { it.contains("30") })
        assertEquals("Start harvest", c.button)
    }

    @Test
    fun `harvest result is spoken and stops the button`() {
        val done = MonitorOpDialog.content(MonitorOpDialog.Kind.HARVEST, running = false, result = "complete",
            target = target, mode = MonitorKickMode.DEAUTH, intensity = MonitorKickIntensity.CONTINUOUS)
        assertTrue(done.lines.any { it.contains("caught") })
        assertNull(done.button)
        val to = MonitorOpDialog.content(MonitorOpDialog.Kind.HARVEST, running = false, result = "timeout",
            target = target, mode = MonitorKickMode.DEAUTH, intensity = MonitorKickIntensity.CONTINUOUS)
        assertTrue(to.lines.any { it.contains("timed out") })
    }

    @Test
    fun `pixie start names the attack and its bounds`() {
        val c = MonitorOpDialog.content(MonitorOpDialog.Kind.PIXIE, running = false, result = null,
            target = bss, mode = MonitorKickMode.DEAUTH, intensity = MonitorKickIntensity.CONTINUOUS)
        assertEquals("🪄 Pixie-Dust", c.title)
        assertTrue(c.lines.any { it.contains("WPS") })
        assertTrue(c.lines.any { it.contains("PIN") })
        assertTrue(c.lines.any { it.contains("active operation") || it.contains("Active operation") })
        assertTrue(c.lines.any { it.contains("stop") })
        assertEquals("Start Pixie-Dust", c.button)
    }

    @Test
    fun `pixie running shows stop and done loses the button`() {
        val c = MonitorOpDialog.content(MonitorOpDialog.Kind.PIXIE, running = true, result = null,
            target = bss, mode = MonitorKickMode.DEAUTH, intensity = MonitorKickIntensity.CONTINUOUS)
        assertEquals("Stop Pixie-Dust", c.button)
        val r = MonitorOpDialog.content(MonitorOpDialog.Kind.PIXIE, running = false, result = "done",
            target = bss, mode = MonitorKickMode.DEAUTH, intensity = MonitorKickIntensity.CONTINUOUS)
        assertNull(r.button)
    }

    @org.junit.Test
    fun `harvest result only shows for its own pair`() {
        val h = com.whyfi.app.scan.MonitorUiState(harvest =
            MonitorHarvest.HarvestState("aa:aa:aa:aa:aa:01", "ff:ff:ff:ff:ff:0f", 0, result = "complete"))
        assertNull(opResult(MonitorOpDialog.Kind.HARVEST, target, h))
        assertNull(opResult(MonitorOpDialog.Kind.KICK, target, h))
        val own = com.whyfi.app.scan.MonitorUiState(harvest =
            MonitorHarvest.HarvestState(target.ap, target.client, 0, result = "timeout"))
        assertEquals("timeout", opResult(MonitorOpDialog.Kind.HARVEST, target, own))
    }
}
