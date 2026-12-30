package com.whyfi.app.usbmon

/**
 * 🔑/🪄 Net ops row marks for the handshake harvest (docs/superpowers/specs/
 * 2026-12-30-handshake-harvest-design.md). Pure logic — MonitorScreen draws
 * the glyphs, this decides what they mean.
 */
object LuckyShotUi {

    enum class KeyState { NONE, PARTIAL, COMPLETE }

    /** 🔑 state for a client row: complete (crackable pair captured, solid),
     *  partial (EAPOL-Key traffic seen, dimmed), or none. */
    fun keyState(d: SniffedDevices.Device): KeyState = when {
        d.hasCompleteHandshake -> KeyState.COMPLETE
        d.hasPartialHandshake -> KeyState.PARTIAL
        else -> KeyState.NONE
    }

    /** An AP's key state, aggregated from its clients' evidence (the
     *  native export carries pairs on the CLIENT row; the AP row shows the
     *  union so UF-HME's card/row carries the 🔑 its clients captured —
     *  the bench report). Tapping the AP's solid key runs the lucky shot
     *  (it filters by the AP's MAC); dimmed starts a BSS-wide harvest. */
    fun apKeyState(ap: SniffedDevices.Device, devices: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>): KeyState {
        // Per-client masks, then boolean aggregation (review): a UNION of
        // two partial captures must not synthesize "complete" — one client's
        // M1 plus another's M2 is not a crackable pair.
        var anyEvidence = false
        for ((d, _) in devices) {
            val mask = d.handshakes[ap.mac] ?: continue
            if (crackable(mask)) return KeyState.COMPLETE
            anyEvidence = true
        }
        return if (anyEvidence) KeyState.PARTIAL else KeyState.NONE
    }

    fun apKeyState(ap: SniffedDevices.Device, mask: Int): KeyState = when {
        crackable(mask) -> KeyState.COMPLETE
        mask != 0 -> KeyState.PARTIAL
        else -> KeyState.NONE
    }

    /** M1+M2 or M2+M3 of a SINGLE capture. */
    private fun crackable(mask: Int): Boolean =
        (mask and (SniffedDevices.HS_M1 or SniffedDevices.HS_M2)) == (SniffedDevices.HS_M1 or SniffedDevices.HS_M2) ||
            (mask and (SniffedDevices.HS_M2 or SniffedDevices.HS_M3)) == (SniffedDevices.HS_M2 or SniffedDevices.HS_M3)

    /** 🪄 APs where the Pixie-Dust attack path exists (WPS advertised and
     *  not setup-locked). The attack itself is phase 2 — this only marks. */
    fun pixieDustEligible(d: SniffedDevices.Device): Boolean =
        d.isAp && d.wps.isNotBlank() && d.wpsLocked != "yes"
}
