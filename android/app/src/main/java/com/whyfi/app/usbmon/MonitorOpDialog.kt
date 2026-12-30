package com.whyfi.app.usbmon

/**
 * The op confirmation/info dialog (UX round 2): every active net op starts
 * from a dialog that names it, warns that it transmits, says how long it
 * runs and how to stop it — a second click on the running op reopens the
 * same dialog as info, with the result once finished. Pure logic; the
 * AlertDialog around it lives in MonitorScreen.
 */
object MonitorOpDialog {

    enum class Kind { KICK, HARVEST, PIXIE }

    data class Content(val title: String, val lines: List<String>, val button: String?)

    /** [result] is the sticky harvest outcome ("complete"/"timeout"), or null. */
    fun content(
        kind: Kind,
        running: Boolean,
        result: String?,
        target: MonitorKick.Target,
        mode: MonitorKickMode,
        intensity: MonitorKickIntensity,
    ): Content = when (kind) {
        Kind.KICK -> {
            val who = if (target.broadcast) "every client of ${target.ap}" else "${target.client} from ${target.ap}"
            val duration = when (intensity) {
                MonitorKickIntensity.ONE_SHOT -> "one burst of frames, then stops by itself"
                MonitorKickIntensity.CONTINUOUS -> "continuous — mode ${mode.label}, until stopped"
                MonitorKickIntensity.AGGRESSIVE -> "aggressive — mode ${mode.label}, until stopped"
            }
            val base = listOf(
                "Active operation: this transmits on the air (authorized engagements only).",
                "Deauthenticates $who.",
                "Runs $duration.",
                "Tap ⚡ on the row again to reopen this dialog and stop it.",
            )
            Content(
                "⚡ Kick",
                if (running) base.dropLast(1) + "Running now — the ⚡ on the row is a spinner."
                else base,
                if (running) "Stop kick" else "Start kick",
            )
        }
        Kind.HARVEST -> {
            val base = listOf(
                "Active operation: this transmits on the air (authorized engagements only).",
                "Kicks ${target.client.ifEmpty { "a client" }} off ${target.ap} so it reconnects, and catches the full WPA handshake.",
                "Runs a continuous kick until the handshake is caught — at most 30 seconds.",
                "Tap the 🔑 on the row again to reopen this dialog and stop it early.",
            )
            val resultLines = when (result) {
                "complete" -> listOf("Result: handshake caught — the 🔑 turned solid. Try the lucky shot!")
                "timeout" -> listOf("Result: timed out after 30 seconds without a full handshake.")
                else -> emptyList()
            }
            Content(
                "🔑 Harvest",
                (if (running) base.dropLast(1) + "Running now." else base) + resultLines,
                when {
                    running -> "Stop harvest"
                    result != null -> null
                    else -> "Start harvest"
                },
            )
        }
        Kind.PIXIE -> Content(
            "🪄 Pixie-Dust",
            listOf(
                "This access point advertises WPS and is not setup-locked.",
                "The Pixie-Dust attack sends it a WPS exchange and tries to recover the WPS PIN offline.",
                "It transmits on the air (authorized engagements only) and takes up to about a minute per try.",
                "Not yet implemented — it ships in the next round. The 🪄 marks where it will apply.",
            ),
            null,
        )
    }
}
