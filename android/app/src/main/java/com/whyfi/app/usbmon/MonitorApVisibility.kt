package com.whyfi.app.usbmon

/** Keep APs with the same advertised SSID together; an unnamed AP uses its BSSID. */
internal object MonitorApVisibility {
    fun key(device: SniffedDevices.Device): String =
        device.ssid.takeIf { it.isNotBlank() }?.let { "ssid:$it" } ?: device.mac

    fun isHidden(device: SniffedDevices.Device, keys: Set<String>): Boolean =
        device.isAp && (key(device) in keys || device.mac.lowercase() in keys)

    /** Older missions stored BSSIDs, and an SSID may become known only after hiding an AP. */
    fun resolve(keys: Set<String>, devices: List<SniffedDevices.Device>): Set<String> {
        val aps = devices.filter { it.isAp }.associateBy { it.mac.lowercase() }
        return keys.mapTo(linkedSetOf()) { saved ->
            if (saved.startsWith("ssid:")) saved else aps[saved.lowercase()]?.let(::key) ?: saved.lowercase()
        }
    }

    /** The AP macs [keys] hide in [devices] — the mission PDF's exclusion
     * list (user, 2026-12-23: hidden APs belong to agencies and must not
     * pop up in a report). Resolves the keys against the inventory first,
     * so an ssid: key hides every matching BSSID and a legacy bare-BSSID
     * key upgrades to its whole SSID group once the name is known; only
     * APs ever hide. */
    fun hiddenMacs(keys: Set<String>, devices: List<SniffedDevices.Device>): Set<String> {
        val resolved = resolve(keys, devices)
        return devices.filter { it.isAp && isHidden(it, resolved) }.mapTo(linkedSetOf()) { it.mac }
    }

    /** The network names behind the resolved hide keys — a client's
     * probed-SSID list must not name an agency network either (review
     * 2026-12-23). */
    fun hiddenSsidLabels(keys: Set<String>, devices: List<SniffedDevices.Device>): Set<String> =
        resolve(keys, devices).filter { it.startsWith("ssid:") }.mapTo(linkedSetOf()) { it.removePrefix("ssid:") }

    /** A copy of [device] with its agency associations removed: hidden APs
     * out of [SniffedDevices.Device.bssids], hidden network names out of
     * [SniffedDevices.Device.probed]; everything else (mac, readings,
     * other associations) untouched. Applied to the PDF appendix so a
     * client row cannot leak an agency AP it talked to. */
    fun scrubDevice(device: SniffedDevices.Device, hiddenMacs: Set<String>, hiddenSsidLabels: Set<String>): SniffedDevices.Device {
        if (hiddenMacs.isEmpty() && hiddenSsidLabels.isEmpty()) return device
        val macs = hiddenMacs.mapTo(HashSet()) { it.lowercase() }
        return device.copy(
            bssids = device.bssids.filterNot { it.lowercase() in macs },
            probed = device.probed.filterNot { it in hiddenSsidLabels })
    }

    data class Group(val key: String, val label: String, val count: Int)

    fun groups(keys: Set<String>, devices: List<SniffedDevices.Device>): List<Group> =
        resolve(keys, devices).sorted().map { key ->
            val matches = devices.filter { isHidden(it, setOf(key)) }.distinctBy { it.mac }
            Group(key, if (key.startsWith("ssid:")) label(key) else
                matches.firstOrNull()?.ssid?.takeIf { it.isNotBlank() } ?: "SSID not recorded · $key", matches.size)
        }

    fun label(key: String): String = key.removePrefix("ssid:")
}
