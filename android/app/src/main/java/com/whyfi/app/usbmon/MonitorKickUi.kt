package com.whyfi.app.usbmon

/**
 * ⚡ The continuous kick's UI rulings and texts (docs/net-ops-threats.md,
 * user decisions 2026-12-22): which mac a toast names, the toast per
 * kickStart's return code, and the mode chip's restart ruling — pure logic
 * so they stay testable; MonitorScreen only wires them to taps. Authorized
 * engagements only — see DISCLAIMER.md.
 */
object MonitorKickUi {

    /** The mac a kick toast names: the pair's client, or the AP itself
     * for a whole-BSS kick ([MonitorKick.Target.broadcast]). */
    fun toastMac(target: MonitorKick.Target): String = target.client.ifEmpty { target.ap }

    /** True when [rowMac] is an end of the running kick ([ap]/[client] —
     * a null [ap] = no kick runs): its ⚡ toggles the kick off, any other
     * row's replaces it (one active kick ever, user decision). */
    fun rowIsActive(ap: String?, client: String?, rowMac: String): Boolean =
        ap != null && (rowMac == ap || rowMac == client)

    /** The start toast per [code] — the service's kickStart contract:
     * ≥ 1 the held channel, 0 running unheld (AP channel unknown or not
     * holdable), -1 no capture / TX not armed, -2 CSA with no usable
     * channel (a hint, not a failure). */
    fun startToast(target: MonitorKick.Target, mode: MonitorKickMode, code: Int): String = when {
        code == -2 -> "CSA needs the AP's channel — deauth still works"
        code == -1 -> "Kick failed — adapter missing or TX not armed (start a capture)"
        code == 0 -> "⚡ Kicking ${toastMac(target)} — ${mode.label}, AP channel unknown or not holdable — hopping"
        code > 0 -> "⚡ Kicking ${toastMac(target)} — ${mode.label}, ch $code"
        // Defensive: anything else unreadable is today's failure text.
        else -> "Kick failed — adapter missing or TX not armed (start a capture)"
    }

    /** The stop toast after the kick sent [frames]. */
    fun stopToast(frames: Int): String = "⚡ Kick stopped ($frames frames)"

    /** The mode chip's ruling after a restart attempt (user decision): the
     * chip follows only a start that went live — a refused restart leaves
     * the old kick running, so the chip stays on [current]. */
    fun modeAfterRestart(current: MonitorKickMode, attempted: MonitorKickMode, code: Int): MonitorKickMode =
        if (code >= 0) attempted else current

    /** The Activity-cell note for a running kick: null when [ap] is null
     * (no kick); otherwise both ends of the kick carry mode and intensity
     * (user, 2026-12-23). */
    fun activityNote(ap: String?, client: String?, modeLabel: String, intensityLabel: String): String? =
        ap?.takeIf { it.isNotBlank() }?.let { "⚡ kicking ($modeLabel, $intensityLabel)" }
}
