package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lucky-shot candidate list: built-in words + user words (Settings) +
 *  SSID-derived mutations, deduped and PSK-length-safe. */
class LuckyShotWordlistTest {

    @Test
    fun `builtin user and ssid words all appear, deduped`() {
        val c = LuckyShotWordlist.candidates(
            builtin = listOf("12345678"),
            userWords = "abc\n\n12345678",
            ssid = "Cafe Hahn Cube 2",
        ).toList()
        assertTrue("12345678" in c)
        assertTrue("abc" in c)
        assertTrue("cafehahncube2" in c)     // lower, spaces and digit stripped
        assertTrue("CafeHahnCube2" in c)    // capitalized, no spaces
        assertEquals(c.size, c.toSet().size) // no duplicates
        assertFalse(c.any { it.isEmpty() || it.isBlank() })
    }

    @Test
    fun `ssid mutations carry year and two digit suffixes`() {
        val c = LuckyShotWordlist.candidates(emptyList(), "", "Cafe Hahn Cube 2").toList()
        assertTrue("cafehahncube22024" in c)
        assertTrue("CafeHahnCube2" in c)
        assertTrue("cafehahncube" in c)      // trailing digit stripped base
    }

    @Test
    fun `every candidate fits the wpa psk limit`() {
        val c = LuckyShotWordlist.candidates(
            builtin = emptyList(),
            userWords = "x".repeat(80) + "\n" + "y".repeat(63),
            ssid = "A Very Long SSID Name Indeed Yes It Is Long " + "z".repeat(30),
        ).toList()
        assertTrue("y".repeat(63) in c)
        assertTrue(c.all { it.length in 8..63 })
        // The 80-char user word and over-long SSID mutations are skipped.
        assertFalse("x".repeat(80) in c)
    }

    @Test
    fun `blank and duplicate user words are skipped`() {
        val c = LuckyShotWordlist.candidates(emptyList(), "abc\nabc\n   \n\nabc", "").toList()
        assertEquals(listOf("abc"), c)
    }
}
