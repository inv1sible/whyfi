package com.whyfi.app.usbmon

/**
 * "⚠ Threats" evil-twin topology rules (docs/net-ops-threats.md): the same
 * SSID beaconed by two BSSIDs, or one BSSID heard on two channels at once —
 * either sustained past [SUSTAIN_MS]. Pure logic, no Android types, like
 * [MonitorThreats]; the capture service feeds it the APs heard this poll.
 *
 * False positives are real (mesh systems legitimately share an SSID; an AP
 * switching channels briefly overlaps two): that is what the sustain window
 * and the ⊘ ignore list are for. A legitimate switch stops beaconing on the
 * old channel, so it never sustains.
 */
object MonitorEvilTwin {

    /** How long a condition must hold continuously before it is reported. */
    const val SUSTAIN_MS = 10_000L

    /** A sighting older than this no longer counts as current. Must cover the
     * slowest capture hop cycle plus poll jitter: the default survey visits
     * 36 channels at 400 ms dwell (≈ 14.5 s), so each AP is fed only about
     * once per cycle — with a shorter window the pair's condition would break
     * between feeds and the sustain clock would reset every cycle (final
     * review finding: far-apart twins would effectively never flag). The
     * accepted cost: a legitimate AP channel switch shows as a two-channels
     * twin for the last few seconds of the window — one notification and one
     * mission line, then it drops for good (see the unit test). */
    const val FRESH_MS = 20_000L

    enum class Kind(val label: String) { SAME_SSID("same ssid"), TWO_CHANNELS("two channels") }

    /** An AP heard this poll: [mac] is its BSSID, [channel] where it was
     * heard (its announced DS/HT channel, or the capture channel). */
    data class Sighting(val mac: String, val ssid: String, val channel: Int)

    data class Twin(
        val kind: Kind,
        val ssid: String,
        val bssids: List<String>,
        val channels: List<Int>,
        /** Boot ms the condition became true (and stayed true). */
        val firstMs: Long,
        /** Boot ms of the newest sighting involved. */
        val lastMs: Long,
    )

    /** Mission-log line body, e.g. "HomeNet on aa:…, 66:… · ch 6, 11". */
    fun summary(t: Twin): String =
        "${t.ssid} · ${t.bssids.joinToString(", ")} · ch ${t.channels.joinToString(", ")}"

    /** How long an evil-twin alert key must stay gone before its one-shot
     * re-arms: past the freshness window plus sustain, a reappearance is a
     * genuinely new episode, not the same finding flapping. */
    const val REARM_MS = FRESH_MS + SUSTAIN_MS

    /** One-shot alert re-arming for the capture service's poll loop: the
     * freshness window that covers the hop cycle also lets a legitimate
     * channel switch raise a transient two-channels twin, and that one-shot
     * key must not then mask a genuine twin appearing later in the same
     * mission. Returns alerted `evil_twin` keys safe to drop (their finding
     * has been gone longer than [REARM_MS]); tracks absence start times in
     * [goneSince], which the caller owns (cleared while present so flapping
     * never re-arms). Rate-threat keys are untouched: those stay one-shot
     * for the whole mission, by design. */
    fun rearm(alerted: Collection<String>, present: Set<String>, goneSince: MutableMap<String, Long>, nowBootMs: Long): List<String> {
        val drop = ArrayList<String>()
        for (key in alerted) {
            if (!key.startsWith("evil_twin ")) continue
            if (key in present) {
                goneSince.remove(key)
                continue
            }
            val since = goneSince.getOrPut(key) { nowBootMs }
            if (nowBootMs - since > REARM_MS) {
                goneSince.remove(key)
                drop += key
            }
        }
        return drop
    }

    /** Incremental; the capture service feeds it every poll. Thread-safe. */
    class Tracker {
        // ssid -> BSSID -> last seen (boot ms); blank SSIDs never enter.
        private val ssidAps = HashMap<String, HashMap<String, Long>>()
        // BSSID -> channel -> last seen; the two-channels rule.
        private val macChs = HashMap<String, HashMap<Int, Long>>()
        private val macSsid = HashMap<String, String>()
        // When each condition became true; removed the moment it stops.
        private val ssidSince = HashMap<String, Long>()
        private val macSince = HashMap<String, Long>()

        /** Distinct AP BSSIDs currently tracked; after [twins], long-gone
         * ones are pruned (a 12 h capture must not keep every passing AP).
         * Reads [macSsid]: it must be pruned with the same discipline or it
         * alone would grow without bound (security review). */
        val apCount: Int get() = synchronized(this) { macSsid.size }

        /** Records [sightings] as heard at [nowBootMs] and re-evaluates the
         * sustain clocks. Blank SSIDs and channel 0 are skipped: a hidden
         * network twins with every other hidden network, saying nothing. */
        @Synchronized
        fun add(nowBootMs: Long, sightings: List<Sighting>) {
            for (s in sightings) {
                if (s.mac.isBlank() || s.ssid.isBlank() || s.channel <= 0) continue
                ssidAps.getOrPut(s.ssid) { HashMap() }[s.mac] = nowBootMs
                macChs.getOrPut(s.mac) { HashMap() }[s.channel] = nowBootMs
                macSsid[s.mac] = s.ssid
            }
            refresh(nowBootMs)
        }

        /** Prunes sightings gone stale as of [nowBootMs] and stops any
         * sustain clock whose condition no longer holds. Called after every
         * [add] and before every [twins] — the state must reflect `now`,
         * not the last poll (a 12 h capture with no APs left must not keep
         * reporting the pair from minute one). */
        private fun refresh(nowBootMs: Long) {
            val staleBefore = nowBootMs - FRESH_MS
            ssidAps.values.forEach { m -> m.entries.removeIf { it.value <= staleBefore } }
            ssidAps.entries.removeIf { it.value.isEmpty() }
            macChs.values.forEach { m -> m.entries.removeIf { it.value <= staleBefore } }
            macChs.entries.removeIf { it.value.isEmpty() }
            // Same discipline for the BSSID -> SSID memo: without this it
            // keeps every AP ever heard for the whole capture.
            macSsid.keys.retainAll { macChs.containsKey(it) }
            // Start or stop the sustain clocks.
            ssidSince.keys.retainAll { ssidAps[it]?.size ?: 0 >= 2 }
            for (ssid in ssidAps.keys) if (ssidAps[ssid]!!.size >= 2) ssidSince.putIfAbsent(ssid, nowBootMs)
            macSince.keys.retainAll { macChs[it]?.size ?: 0 >= 2 }
            for (mac in macChs.keys) if (macChs[mac]!!.size >= 2) macSince.putIfAbsent(mac, nowBootMs)
        }

        /** Sustained findings, newest first. [ignored] holds BSSIDs ⊘-ed in
         * the ⚠ table and `ssid:<name>` keys: a finding is hidden when any
         * BSSID it involves, or its SSID key, is ignored. */
        @Synchronized
        fun twins(nowBootMs: Long, ignored: Set<String> = emptySet()): List<Twin> {
            refresh(nowBootMs)
            val out = ArrayList<Twin>()
            for ((ssid, aps) in ssidAps) {
                if (aps.size < 2) continue
                val macs = aps.keys.sorted()
                if ("ssid:$ssid" in ignored || macs.any { it in ignored }) continue
                val since = ssidSince[ssid] ?: continue
                if (nowBootMs - since <= SUSTAIN_MS) continue
                out += Twin(
                    Kind.SAME_SSID, ssid, macs,
                    macs.flatMap { macChs[it]?.keys.orEmpty() }.distinct().sorted(),
                    since, aps.values.max(),
                )
            }
            for ((mac, chs) in macChs) {
                if (chs.size < 2) continue
                val ssid = macSsid[mac] ?: continue
                if (mac in ignored || "ssid:$ssid" in ignored) continue
                val since = macSince[mac] ?: continue
                if (nowBootMs - since <= SUSTAIN_MS) continue
                out += Twin(
                    Kind.TWO_CHANNELS, ssid, listOf(mac), chs.keys.sorted(),
                    since, chs.values.max(),
                )
            }
            return out.sortedWith(compareByDescending<Twin> { it.lastMs }.thenByDescending { it.firstMs })
        }
    }
}
