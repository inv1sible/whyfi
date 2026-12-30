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
        "Starts/stops the kick — the icon spins while it runs."),
    COTRAVEL("👣", "Travelling with us",
        "Heard at two or more places while you moved — likely physically with you.",
        "Info mark."),
    HANDSHAKE("🔑", "WPA handshake",
        "Solid: a crackable four-way handshake is in the PCAP. Dimmed: only partial key traffic was heard. While a harvest runs the icon is a spinner.",
        "Dimmed starts/stops the harvest (spins while running); solid runs the lucky shot — the result dialog copies the password or the hashcat line. Works in replay too."),
    PIXIE("🪄", "Pixie-Dust eligible",
        "The AP advertises WPS and is not setup-locked — the WPS attack path exists. The attack itself is coming; this marks where it applies.",
        "Starts/stops the Pixie-Dust attack — spins while running; the result shows PIN and password."),
    THREAT("⚠", "Threat near us",
        "The sender crossed a passive warning threshold: deauth/disassociation flood, channel-switch activity, or part of a possible evil twin. An observation for review, not proof of attack. Ignored senders stay as dimmed rows.",
        "Opens the threat info dialog for this row."),
}
