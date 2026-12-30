package com.whyfi.app.usbmon

/**
 * The Net ops ⓘ legend: what every leading icon in the device table means,
 * in the order the table renders them (MonitorScreen's NetOpsTable). The
 * ⓘ button in the Net ops start/stop bar shows this as a dialog.
 */
enum class MonitorIconLegend(val glyph: String, val title: String, val description: String, val tap: String) {
    MAP("map", "Track map",
        "A drawn map card (not an emoji). Shows this device's readings on the Track map.",
        "Opens the map focused on the device."),
    KICK("⚡", "Kick",
        "Actively deauthenticates the device — a whole BSS from an AP row, or the client↔AP pair. While its kick runs the icon is a spinner. Live captures only.",
        "Starts the kick (mode and intensity in the burger menu); tap again — or the spinner — to stop."),
    THREAT("⚠", "Threat near us",
        "The sender crossed a passive warning threshold: deauth/disassociation flood, channel-switch activity, or part of a possible evil twin. An observation for review, not proof of attack. Ignored senders stay as dimmed rows.",
        "Info mark."),
    COTRAVEL("👣", "Travelling with us",
        "Heard at two or more places while you moved — likely physically with you.",
        "Info mark."),
    HANDSHAKE("🔑", "WPA handshake",
        "Solid: a crackable four-way handshake is in the PCAP. Dimmed: only partial key traffic was heard.",
        "Solid runs the lucky shot (offline password try); dimmed harvests — kicks the client, catches the full handshake. Works in replay too."),
    PIXIE("🪄", "Pixie-Dust eligible",
        "The AP advertises WPS and is not setup-locked — the WPS attack path exists. The attack itself is coming; this marks where it applies.",
        "Info mark."),
}
