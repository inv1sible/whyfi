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

    /** 🪄 APs where the Pixie-Dust attack path exists (WPS advertised and
     *  not setup-locked). The attack itself is phase 2 — this only marks. */
    fun pixieDustEligible(d: SniffedDevices.Device): Boolean =
        d.isAp && d.wps.isNotBlank() && d.wpsLocked != "yes"
}
