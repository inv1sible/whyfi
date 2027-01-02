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

    /** 🔑 The network a row's key evidence belongs to (user 2027-01-02:
     *  "missing SSIDs to keys"). A caught client takes the lured network;
     *  otherwise the AP row's SSID of the first AP it has a complete pair
     *  with; the fake BSSID has no row, so only the catch map names it. */
    fun keySsid(
        device: SniffedDevices.Device,
        apSsids: Map<String, String>,
        karmaSsids: Map<String, String>,
    ): String {
        karmaSsids[device.mac]?.let { if (it.isNotBlank()) return it }
        return device.handshakes.entries
            .firstOrNull { crackable(it.value) }
            ?.let { apSsids[it.key] }?.orEmpty() ?: ""
    }

    /** 🧲 The karma salt (plan Task 7, security review round 9): the
     *  resolved SSID (row or beacon — anything non-blank) ALWAYS wins; the
     *  client-keyed catch map is the fallback for the fake BSSID, which has
     *  no row and no beacon. A real-AP pair whose AP row is absent but whose
     *  SSID resolved from beacons must never take a catch's SSID. */
    fun karmaSalt(clientMac: String, karmaSsids: Map<String, String>, rowSsid: String): String =
        rowSsid.ifBlank { karmaSsids[clientMac].orEmpty() }

    /** 🧲 The replay side of the salt chain. The log's JSON is DECODED
     *  first (AGENTS.md: Gson writes '=' inside strings as \u003d — never
     *  regex raw log bytes), then the details' escapeField-escaped SSID is
     *  unescaped. */
    fun replayKarmaSsids(lines: List<String>): Map<String, String> =
        replayKarmaSsids(lines.asSequence())

    /** The streaming form — mission logs reach 11 MB and are never
     *  materialized (security review 12). */
    fun replayKarmaSsids(lines: Sequence<String>): Map<String, String> =
        lines.mapNotNull { line ->
            if (!line.contains("\"event\":\"karma_client\"")) return@mapNotNull null
            val details = jsonStringField(line, "details") ?: return@mapNotNull null
            val mac = Regex("mac=([0-9a-f:]{17})").find(details)?.groupValues?.get(1) ?: return@mapNotNull null
            val ssid = Regex("ssid=([^ ]+)").find(details)?.groupValues?.get(1) ?: return@mapNotNull null
            mac to MonitorMission.unescapeField(ssid)
        }.toMap()

    /** A JSON string field from one log line, with the standard escapes
     *  decoded — pure, no org.json dependency in unit tests. */
    internal fun jsonStringField(line: String, field: String): String? {
        val key = "\"$field\":\""
        val start = line.indexOf(key)
        if (start < 0) return null
        val sb = StringBuilder()
        var i = start + key.length
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> return sb.toString()
                c == '\\' && i + 1 < line.length -> {
                    when (val e = line[i + 1]) {
                        'u' -> {
                            // Corrupt hex in a truncated line is a null, not
                            // a NumberFormatException (security review 10).
                            sb.append(runCatching { line.substring(i + 2, i + 6).toInt(16).toChar() }.getOrNull()
                                ?: return null)
                            i += 6
                        }
                        '"' -> { sb.append('"'); i += 2 }
                        '\\' -> { sb.append('\\'); i += 2 }
                        '/' -> { sb.append('/'); i += 2 }
                        'b' -> { sb.append('\b'); i += 2 }
                        'f' -> { sb.append(12.toChar()); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        else -> { sb.append(e); i += 2 }
                    }
                }
                else -> { sb.append(c); i += 1 }
            }
        }
        return null
    }
}
