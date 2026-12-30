package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Net ops ⓘ legend: every leading icon the table renders, explained. */
class MonitorIconLegendTest {

    @Test
    fun `covers every icon in render order`() {
        assertEquals(
            listOf("map", "⚡", "👣", "🔑", "🪄", "⚠"),
            MonitorIconLegend.entries.map { it.glyph },
        )
    }

    @Test
    fun `every entry explains itself and its tap action`() {
        for (e in MonitorIconLegend.entries) {
            assertTrue("glyph ${e.glyph} needs a title", e.title.isNotBlank())
            assertTrue("glyph ${e.glyph} needs a description", e.description.length > 20)
            assertTrue("glyph ${e.glyph} needs a tap action", e.tap.isNotBlank())
        }
    }

    @Test
    fun `key icon distinguishes solid and dimmed`() {
        val key = MonitorIconLegend.entries.first { it.glyph == "🔑" }
        val d = key.description.lowercase()
        assertTrue(d.contains("solid"))
        assertTrue(d.contains("dimmed"))
    }
}
