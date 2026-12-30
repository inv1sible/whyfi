package com.whyfi.app.usbmon

/**
 * 🔑 Lucky-shot candidate list (docs/superpowers/specs/
 * 2026-12-30-handshake-harvest-design.md): built-in asset words + the
 * user's words (Settings, newline-joined) + SSID-derived mutations in the
 * wifite2 spirit — the SSID itself, stripped and capitalized, with year
 * and two-digit suffixes. Pure JVM; the asset loading lives with the UI.
 */
object LuckyShotWordlist {

    /** All candidates, in try order: builtin first (most likely hits), then
     *  user words, then SSID mutations. Deduped; blanks and anything over
     *  the 63-char PSK limit skipped. */
    fun candidates(builtin: List<String>, userWords: String, ssid: String): Sequence<String> =
        (builtin.asSequence() + userWords(userWords) + ssidMutations(ssid))
            .filter { it.isNotEmpty() && it.length <= 63 }
            .distinct()

    internal fun userWords(userWords: String): Sequence<String> =
        userWords.split('\n').asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /** SSID-derived guesses: raw/lower/no-space/capitalized forms, their
     *  trailing-digit-stripped variants, and each with a year suffix. */
    internal fun ssidMutations(ssid: String): Sequence<String> {
        val bases = ssidBases(ssid)
        return bases.asSequence().flatMap { b ->
            sequenceOf(b) + (2000..2027).asSequence().map { b + it }
        }
    }

    private fun ssidBases(ssid: String): List<String> {
        val s = ssid.trim()
        if (s.isEmpty()) return emptyList()
        val noSpace = s.replace(" ", "")
        val lower = s.lowercase()
        val lowerNoSpace = lower.replace(" ", "")
        val caps = s.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .joinToString("") { w -> w.replaceFirstChar { it.uppercase() } }
        val bases = linkedSetOf(s, lower, noSpace, lowerNoSpace, caps)
        // Trailing-digit-stripped variants (…cube2 -> …cube) for the
        // common "<name><number>" SSID with the number as password suffix.
        for (b in bases.toList()) {
            val stripped = b.trimEnd { it.isDigit() }.trim()
            if (stripped.isNotEmpty() && stripped != b) bases.add(stripped)
        }
        return bases.toList()
    }
}
