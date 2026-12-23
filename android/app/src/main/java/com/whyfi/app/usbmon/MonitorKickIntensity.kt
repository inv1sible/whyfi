package com.whyfi.app.usbmon

/**
 * ⚡ How hard a continuous kick runs (user, 2026-12-23: "intensity that
 * cycles 1x, continuous, aggressive"). Pacing only — the v178 kick
 * machinery (channel hold, refusal gates, one active kick, audit events)
 * is identical at every level; only the tick cadence and the frames per
 * tick change. [native] crosses the JNI boundary: whyfiusb.cpp's
 * kickStart reads 0/1/2 — keep in lockstep.
 */
enum class MonitorKickIntensity(val label: String, val native: Int) {
    /** One burst per tap and the kick stops itself: 16 deauth frames
     * and/or one 5-beacon CSA train, no loop after that. */
    ONE_SHOT("1x", 0),

    /** Today's v178 behavior: a tick every 250 ms — 4 deauths and/or a
     * 5-beacon CSA train — until stopped, replaced, or the capture ends. */
    CONTINUOUS("continuous", 1),

    /** Both dimensions doubled: a tick every 100 ms, 8 deauths, a
     * 10-beacon CSA train (count 10→1). */
    AGGRESSIVE("aggressive", 2);

    fun next(): MonitorKickIntensity =
        MonitorKickIntensity.entries[(ordinal + 1) % MonitorKickIntensity.entries.size]

    companion object {
        fun fromNative(n: Int): MonitorKickIntensity =
            MonitorKickIntensity.entries.firstOrNull { it.native == n } ?: CONTINUOUS
    }
}
