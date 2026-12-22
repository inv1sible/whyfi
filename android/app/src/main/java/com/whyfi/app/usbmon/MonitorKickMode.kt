package com.whyfi.app.usbmon

/**
 * ⚡ Which frames a kick sends (continuous kick, 2026-12-22). The single
 * source of the three modes on both sides of the JNI boundary: [native] is
 * the id whyfiusb.cpp's kick() expects (0/1/2) — they must stay in
 * lockstep, never renumber or insert, only append.
 */
enum class MonitorKickMode(val label: String, val native: Int) {
    DEAUTH("deauth", 0),
    CSA("CSA", 1),
    BOTH("both", 2),
    ;

    /** The mode the ⚡ chip cycles to next: DEAUTH → CSA → BOTH → DEAUTH. */
    fun next(): MonitorKickMode = entries[(ordinal + 1) % entries.size]

    companion object {
        /** Native → Kotlin. Unknown ids (a stale pairing across an app
         * upgrade) fall back to DEAUTH, the safest single mode. */
        fun fromNative(n: Int): MonitorKickMode =
            entries.firstOrNull { it.native == n } ?: DEAUTH
    }
}
