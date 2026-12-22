package com.whyfi.app.usbmon

/**
 * ⚡ Active net ops (docs/net-ops-threats.md): which (AP, client) pair a
 * device row kicks when Kick mode is armed. Pure logic; the frames are
 * built and sent natively (whyfiusb.cpp kick()). Authorized engagements
 * only — see DISCLAIMER.md.
 */
object MonitorKick {

    /** Empty [client] = whole BSS (broadcast deauth from that AP). */
    data class Target(val ap: String, val client: String) {
        val broadcast get() = client.isEmpty()
    }

    fun target(row: Pair<SniffedDevices.Device, SniffedDevices.Guess>): Target? {
        val (device, _) = row
        if (device.isAp) return Target(device.mac, "")
        val ap = device.bssids.firstOrNull() ?: return null
        return Target(ap, device.mac)
    }
}
