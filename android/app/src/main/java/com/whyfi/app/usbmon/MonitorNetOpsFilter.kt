package com.whyfi.app.usbmon

/**
 * Net ops' unified device list: which categories a row belongs to and which
 * rows a multi-select filter keeps (docs/superpowers notes 2026-12-22: the
 * category chips became one filter menu next to the search line — "cameras,
 * iot etc filter out all other items"). Pure logic, no Android types.
 *
 * A row is shown when **any** of its categories is selected (union), so a
 * threat-sending camera stays visible in a ⚠ focus (it is both a Camera and
 * a ⚠ Threats member), and un-checking Cameras alone cannot hide it. Marks
 * ([threatMacs] incl. evil-twin members, [coTravelMacs]) add their
 * categories on top of the device-type ones, mirroring the old tabs'
 * classification exactly.
 */
object MonitorNetOpsFilter {

    enum class Filter(val label: String) {
        ACCESS_POINTS("APs"), UNASSOCIATED("Unassociated"), IOT("IoT"), CAMERAS("Cameras"),
        PHONES_LAPTOPS("Phones / laptops"), CLIENTS("Other clients"),
        THREATS("⚠ Threats"), CO_TRAVEL("👣 With me"),
        /** 🧲 Clients the karma lure caught (user 2027-01-02). */
        KARMA_CAUGHT("🧲 Caught"),
        /** 🔑 Rows with crackable handshake evidence — caught clients and
         *  any complete 4-way, ours or overheard. */
        HANDSHAKES("🔑 Handshakes"),
    }

    val ALL: Set<Filter> = Filter.entries.toSet()

    /** Which filters [row] is a member of. Devices no rule classifies (a
     * probing-only station) fall into CLIENTS so they stay hideable instead
     * of always-visible. */
    fun categories(
        row: Pair<SniffedDevices.Device, SniffedDevices.Guess>,
        threatMacs: Set<String>,
        twinMacs: Set<String>,
        coTravelMacs: Set<String>,
        karmaCaughtMacs: Set<String> = emptySet(),
        keyMacs: Set<String> = emptySet(),
    ): Set<Filter> {
        val (device, guess) = row
        val out = LinkedHashSet<Filter>()
        if (device.isAp) out += Filter.ACCESS_POINTS
        if (device.isClient && device.probeRequests > 0 && device.bssids.isEmpty()) out += Filter.UNASSOCIATED
        when (guess.kind) {
            SniffedDevices.Kind.CAMERA -> out += Filter.CAMERAS
            SniffedDevices.Kind.IOT -> out += Filter.IOT
            SniffedDevices.Kind.PHONE_LAPTOP -> out += Filter.PHONES_LAPTOPS
            SniffedDevices.Kind.CLIENT -> if (device.isClient) out += Filter.CLIENTS
            SniffedDevices.Kind.ACCESS_POINT -> {}  // covered by isAp above
        }
        if (out.isEmpty()) out += Filter.CLIENTS
        if (device.mac in threatMacs || device.mac in twinMacs) out += Filter.THREATS
        if (device.mac in coTravelMacs) out += Filter.CO_TRAVEL
        if (device.mac in karmaCaughtMacs) out += Filter.KARMA_CAUGHT
        if (device.mac in keyMacs) out += Filter.HANDSHAKES
        return out
    }

    /** [rows] whose categories intersect [selected]; empty selection = empty
     * list (a focus, not a reset — the menu offers All for that). */
    fun keep(
        rows: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>,
        selected: Set<Filter>,
        threatMacs: Set<String>,
        twinMacs: Set<String>,
        coTravelMacs: Set<String>,
        karmaCaughtMacs: Set<String> = emptySet(),
        keyMacs: Set<String> = emptySet(),
    ): List<Pair<SniffedDevices.Device, SniffedDevices.Guess>> = rows.filter {
        categories(it, threatMacs, twinMacs, coTravelMacs, karmaCaughtMacs, keyMacs)
            .any { c -> c in selected }
    }

    /** The list's default order (what the old per-category tables did):
     * newest first, then strongest signal, then a stable MAC tiebreak —
     * a device heard seconds ago must not sit below thousands of stale
     * rows (final review). */
    fun defaultOrder(rows: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>): List<Pair<SniffedDevices.Device, SniffedDevices.Guess>> =
        rows.sortedWith(
            compareByDescending<Pair<SniffedDevices.Device, SniffedDevices.Guess>> { it.first.lastMs }
                .thenByDescending { it.first.bestRssi ?: -1000 }
                .thenBy { it.first.mac },
        )

    /** Net ops sort (UX round 2): the order-menu choices. NEWEST is the
     *  composite default; LATEST and STRONGEST are the explicit singles. */
    enum class Sort(val label: String) {
        NEWEST("Newest first"), LATEST("Latest"), STRONGEST("Strongest"),
    }

    /** The Order menu's sort, with favorites pinned above everything
     *  (stable within groups — the sort's own order survives under the pin). */
    fun ordered(
        rows: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>,
        sort: Sort = Sort.NEWEST,
        favorites: Set<String> = emptySet(),
    ): List<Pair<SniffedDevices.Device, SniffedDevices.Guess>> =
        pinFavorites(
            when (sort) {
                Sort.NEWEST -> defaultOrder(rows)
                Sort.LATEST -> rows.sortedWith(
                    compareByDescending<Pair<SniffedDevices.Device, SniffedDevices.Guess>> { it.first.lastMs }
                        .thenBy { it.first.mac },
                )
                Sort.STRONGEST -> rows.sortedWith(
                    compareByDescending<Pair<SniffedDevices.Device, SniffedDevices.Guess>> { it.first.bestRssi ?: -1000 }
                        .thenBy { it.first.mac },
                )
            },
            favorites,
        )

    /** Favorites to the top, stably — also over the matches-first order. */
    fun pinFavorites(
        rows: List<Pair<SniffedDevices.Device, SniffedDevices.Guess>>,
        favorites: Set<String>,
    ): List<Pair<SniffedDevices.Device, SniffedDevices.Guess>> =
        if (favorites.isEmpty()) rows
        else rows.sortedByDescending { it.first.mac in favorites }
}
