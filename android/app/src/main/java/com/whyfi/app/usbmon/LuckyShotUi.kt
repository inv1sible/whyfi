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
    fun apKeyState(ap: SniffedDevices.Device, devices: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>): KeyState =
        apKeyState(devices.mapNotNull { (d, _) -> d.handshakes[ap.mac] })

    /** Per-CLIENT masks, boolean aggregation (review): a UNION of two
     *  partial captures must not synthesize "complete" — one client's M1
     *  plus another's M2 is not a crackable pair. COMPLETE only when a
     *  single mask is crackable. */
    fun apKeyState(masks: List<Int>): KeyState = when {
        masks.any { crackable(it) } -> KeyState.COMPLETE
        masks.any { it != 0 } -> KeyState.PARTIAL
        else -> KeyState.NONE
    }

    /** M1+M2 or M2+M3 of a SINGLE capture. */
    private fun crackable(mask: Int): Boolean =
        (mask and (SniffedDevices.HS_M1 or SniffedDevices.HS_M2)) == (SniffedDevices.HS_M1 or SniffedDevices.HS_M2) ||
            (mask and (SniffedDevices.HS_M2 or SniffedDevices.HS_M3)) == (SniffedDevices.HS_M2 or SniffedDevices.HS_M3)

    /** 🪄 APs where the Pixie-Dust attack path exists (WPS advertised and
     *  not setup-locked). The attack itself is phase 2 — this only marks. */
    fun pixieDustEligible(d: SniffedDevices.Device): Boolean =
        d.isAp && d.wps.isNotBlank() && d.wpsLocked == "no"

    /** The WPA3/SAE AP among [macs], if any — by AKM or the security line
     *  (the UF-HME bench: `RSN · SAE`). A WPA2-style offline crack can
     *  never verify against SAE (the PMK comes from the Dragonfly
     *  exchange), so the 🔑 tap says so UPFRONT — not only in the
     *  post-crack no-luck text (user 2026-12-31: "why don't I get a hint
     *  on WPA3 beforehand"). */
    fun saeAp(devices: List<SniffedDevices.Device>, macs: Collection<String>): SniffedDevices.Device? =
        devices.firstOrNull { d -> d.mac in macs && (d.akms.contains("SAE") || d.security.contains("SAE")) }

    /** 🧲 The karma salt (plan Task 7): a caught pair's AP is our FAKE
     *  BSSID — no device row, no beacon — so the client-keyed catch map is
     *  the only salt that works; the row/beacon chain follows it. A catch
     *  record for a different client never leaks in. */
    fun karmaSalt(clientMac: String, karmaSsids: Map<String, String>, rowSsid: String): String =
        karmaSsids[clientMac]?.takeIf { it.isNotBlank() } ?: rowSsid
}
