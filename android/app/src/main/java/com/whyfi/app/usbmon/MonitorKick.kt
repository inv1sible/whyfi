package com.whyfi.app.usbmon

/**
 * ⚡ Active net ops (docs/net-ops-threats.md): which (AP, client) pair a
 * device row's ⚡ icon kicks — always available, no arm mode (user
 * 2026-12-22). Pure logic; the frames are built and sent natively
 * (whyfiusb.cpp kick()). Authorized engagements only — see DISCLAIMER.md.
 */
object MonitorKick {

    /** Empty [client] = whole BSS (broadcast deauth from that AP). */
    data class Target(val ap: String, val client: String) {
        val broadcast get() = client.isEmpty()
    }

    /** Who [row] kicks. An AP row kicks its whole BSS; a client row with a
     * known AP (data exchange or an association seen during the capture)
     * kicks that pair. A client with no known AP is still kickable when one
     * of its directed probes names an SSID that a beaconed AP announces
     * ([aps], user 2026-12-22: "need to deauthenticate also clients") — a
     * wrong guess is harmless (the client ignores deauths from a BSSID it
     * isn't with), so the inference only needs to be plausible, not certain. */
    fun target(
        row: Pair<SniffedDevices.Device, SniffedDevices.Guess>,
        aps: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>> = emptyList(),
    ): Target? {
        val (device, _) = row
        if (device.isAp) return Target(device.mac, "")
        val observed = device.bssids.firstOrNull() ?: run {
            // No exchange with any AP we carry data for: fall back to the
            // SSID the client itself asked for. An observed BSSID always wins.
            val inferred = aps.firstOrNull { (ap, _) ->
                ap.isAp && ap.ssid.isNotBlank() && ap.ssid in device.probed
            }?.first?.mac ?: return null
            return Target(inferred, device.mac)
        }
        return Target(observed, device.mac)
    }
}
