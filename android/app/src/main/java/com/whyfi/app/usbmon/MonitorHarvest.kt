package com.whyfi.app.usbmon

/**
 * 🔑 Harvest (handshake harvest, docs/superpowers/specs/
 * 2026-12-30-handshake-harvest-design.md): pure decision logic for the
 * kick-and-catch loop — ⚡ kick the target pair, and the moment the
 * native mask says the 4-way is crackable (M1+M2 or M2+M3), stop kicking.
 * The service owns the kick and the polling; this only rules on one poll.
 * Authorized engagements only — see DISCLAIMER.md, same as ⚡.
 */
object MonitorHarvest {

    /** Harvest gives up after this long without a crackable pair. */
    const val DEFAULT_TIMEOUT_MS = 30_000L

    /** Live state for MonitorUiState.harvest: [result] null while the
     *  kick-and-catch loop runs, "complete" or "timeout" once it ends
     *  (sticky — the UI toasts each result once). */
    data class HarvestState(
        val ap: String,
        val client: String,
        val startedAtElapsedMs: Long,
        val result: String? = null,
    )

    enum class HarvestDecision { WAIT, COMPLETE, TIMEOUT }

    /** [mask] is the target pair's current native message mask, or null when
     *  no pairwise EAPOL-Key frame has been seen for it yet. */
    fun decide(
        target: MonitorKick.Target,
        mask: Int?,
        elapsedMs: Long,
        timeoutMs: Long = 30_000,
    ): HarvestDecision {
        // Same crackable rule as SniffedDevices.Device.hasCompleteHandshake.
        val crackable = mask != null && (
            (mask and (SniffedDevices.HS_M1 or SniffedDevices.HS_M2)) ==
                (SniffedDevices.HS_M1 or SniffedDevices.HS_M2) ||
                (mask and (SniffedDevices.HS_M2 or SniffedDevices.HS_M3)) ==
                    (SniffedDevices.HS_M2 or SniffedDevices.HS_M3)
            )
        if (crackable) return HarvestDecision.COMPLETE
        if (elapsedMs >= timeoutMs) return HarvestDecision.TIMEOUT
        return HarvestDecision.WAIT
    }
}
