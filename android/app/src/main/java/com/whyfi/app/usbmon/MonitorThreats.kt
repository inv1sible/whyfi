package com.whyfi.app.usbmon

/**
 * "⚠ Threats near us" (docs/net-ops-threats.md): folds deauth/disassoc
 * frames drained from the native capture into threats — a sender whose frame
 * rate inside a short window crosses a threshold, or a burst of broadcast
 * deauths (whole-BSS kick). Pure logic, no Android types, like
 * [MonitorCoTravel]; the capture service feeds it every poll.
 */
object MonitorThreats {

    /** Whole-BSS kick: deauth/disassoc to the broadcast address. */
    const val BROADCAST = "ff:ff:ff:ff:ff:ff"

    /** Group-addressed target (whole-BSS or multicast kick). Matches the
     * native isUnicast: the low bit of the first octet — a spoofed flood
     * aimed at e.g. 33:33:… must trip the broadcast threshold, not the
     * unicast one. */
    fun isBroadcast(target: String): Boolean {
        val first = target.substringBefore(':').toIntOrNull(16) ?: return false
        return (first and 1) == 1
    }

    /** Rate window; see docs/net-ops-threats.md ("tunable, start
     * conservative"): normal networks send a trickle, an attack dozens to
     * hundreds a second. */
    const val WINDOW_MS = 5_000L

    /** Unicast frames from one sender inside [WINDOW_MS] before a threat. */
    const val UNICAST_PER_WINDOW = 20

    /** Broadcast frames from one sender inside [WINDOW_MS] before a threat. */
    const val BROADCAST_PER_WINDOW = 3

    /** Channel-Switch Announcements from one sender inside [WINDOW_MS]
     * before a threat — herding clients off the channel (CSA abuse). Its
     * own threshold, above a legitimate switch countdown: an AP beacons CSA
     * at ~10/s for a couple of seconds, herding tools spam far more. */
    const val CSA_PER_WINDOW = 30

    enum class Kind(val label: String) {
        DEAUTH("deauth"), DISASSOC("disassoc"),

        /** Channel-Switch Announcement (beacon IE 37 or CSA action frame);
         * [Event.reason] carries the announced new channel. */
        CSA("csa"),
    }

    data class Event(
        val bootMs: Long,
        val kind: Kind,
        val sender: String,
        val target: String,
        val reason: Int,
        val channel: Int,
        val rssi: Int,
    )

    data class Threat(
        val kind: Kind,
        val sender: String,
        val target: String,
        val count: Int,
        val broadcast: Boolean,
        val firstMs: Long,
        val lastMs: Long,
        val channel: Int,
        val lastReason: Int,
    )

    /** Native TSV, one event per line:
     * `bootMs\tkind\tsender\ttarget\treason\tch\trssi`. Skips malformed
     * lines rather than throwing — a capture in progress must not die on one
     * bad frame. */
    fun parse(tsv: String): List<Event> {
        if (tsv.isEmpty()) return emptyList()
        val out = ArrayList<Event>()
        for (rawLine in tsv.lineSequence()) {
            val line = rawLine.trimEnd('\n', '\r')
            if (line.isEmpty()) continue
            val f = line.split('\t')
            if (f.size != 7) continue
            val kind = when (f[1]) { "deauth" -> Kind.DEAUTH; "disassoc" -> Kind.DISASSOC; "csa" -> Kind.CSA; else -> continue }
            val bootMs = f[0].toLongOrNull() ?: continue
            val reason = f[4].toIntOrNull() ?: continue
            val channel = f[5].toIntOrNull() ?: continue
            val rssi = f[6].toIntOrNull() ?: continue
            out += Event(bootMs, kind, f[2], f[3], reason, channel, rssi)
        }
        return out
    }

    /** Incremental; the capture service feeds it every poll. Thread-safe. */
    class Tracker {
        private data class Entry(val bootMs: Long, val target: String, val reason: Int, val channel: Int)

        private val entries = HashMap<String, MutableList<Entry>>()  // key: kind + '\t' + sender

        @Synchronized
        fun add(events: List<Event>) {
            for (e in events) {
                entries.getOrPut("${e.kind.name}\t${e.sender}") { mutableListOf() } +=
                    Entry(e.bootMs, e.target, e.reason, e.channel)
            }
        }

        /** Distinct (kind, sender) pairs currently tracked. Senders whose
         * window closed drop out in [threats] — a 12 h capture must not
         * accumulate one entry per random MAC forever. */
        val senderCount: Int get() = synchronized(this) { entries.size }

        /** Threats alive at [nowBootMs], most frames first. Senders in
         * [ignored] (⊘ in the table) are left out. */
        @Synchronized
        fun threats(nowBootMs: Long, ignored: Set<String> = emptySet()): List<Threat> {
            val out = ArrayList<Threat>()
            val ei = entries.entries.iterator()
            while (ei.hasNext()) {
                val (key, list) = ei.next()
                val tab = key.indexOf('\t')
                val kind = Kind.valueOf(key.substring(0, tab))
                val sender = key.substring(tab + 1)
                // Prune before the ignore gate: ⊘ hides a sender's threats,
                // it must not also pin its (possibly growing) list in memory.
                var lo = 0
                while (lo < list.size && list[lo].bootMs < nowBootMs - WINDOW_MS) lo++
                if (lo > 0) list.subList(0, lo).clear()
                if (list.isEmpty()) { ei.remove(); continue }
                if (sender in ignored) continue
                val uni = list.filter { !isBroadcast(it.target) }
                val bcast = list.filter { isBroadcast(it.target) }
                fun threat(sub: List<Entry>, broadcast: Boolean) = Threat(
                    kind, sender, sub.last().target, sub.size, broadcast,
                    sub.first().bootMs, sub.last().bootMs, sub.last().channel, sub.last().reason,
                )
                if (kind == Kind.CSA) {
                    // Own threshold over all frames: a CSA addresses the whole
                    // BSS, so the unicast/broadcast split does not apply.
                    if (list.size > CSA_PER_WINDOW) out += threat(list, broadcast = true)
                } else {
                    if (uni.size > UNICAST_PER_WINDOW) out += threat(uni, broadcast = false)
                    if (bcast.size >= BROADCAST_PER_WINDOW) out += threat(bcast, broadcast = true)
                }
            }
            return out.sortedWith(
                compareByDescending<Threat> { it.count }.thenByDescending { it.lastMs },
            )
        }
    }

    /** Mission-log line body for a flagged threat, e.g.
     * "deauths 25 in 5 s · ch 6" or "broadcast disassocs 4 in 5 s · ch 11".
     * CSA names the announced switch: "csas 35 in 5 s · ch 6 → 11". */
    fun summary(t: Threat): String = when (t.kind) {
        Kind.CSA -> "${t.kind.label}s ${t.count} in ${WINDOW_MS / 1000} s · ch ${t.channel} → ${t.lastReason}"
        else -> (if (t.broadcast) "broadcast " else "") + "${t.kind.label}s ${t.count} in ${WINDOW_MS / 1000} s · ch ${t.channel}" +
            " · reason ${t.lastReason}"
    }
}
