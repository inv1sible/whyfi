package com.whyfi.app.usbmon

/**
 * SPIKE — JNI bindings to src/main/cpp/whyfiusb.cpp: a receive-only
 * monitor-mode probe for RTL8812AU-family USB sticks via devourer + libusb.
 * Throwaway feasibility code; not wired into scanning or uploads.
 */
object UsbMonitorNative {

    /** Null when the library loaded; otherwise why it didn't. */
    val loadError: String? = runCatching { System.loadLibrary("whyfiusb") }
        .exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }

    /** Blocks for the whole test. Returns "" on success, else the reason. */
    external fun run(fd: Int, lockDir: String, tracePath: String, pcapPath: String, channels: IntArray, dwellMs: Int, totalMs: Int): String

    external fun stop()

    /** Indexed by [Stat]. */
    external fun stats(): LongArray

    /** Flat [channel, frames, channel, frames, ...] for channels that saw any. */
    external fun perChannel(): LongArray

    /** Per-device TSV, parsed by [SniffedDevices.parse]. */
    external fun devices(): String

    /** Deauth/disassoc/CSA frames since the last call, one TSV line each
     * (`bootMs, kind, sender, target, reason, channel, rssi`; a CSA's
     * reason is the announced new channel), parsed by
     * [MonitorThreats.parse]. */
    external fun threatEvents(): String

    /** ⚡ Armed kick: [count] spoofed deauth (or disassoc) frames "from"
     * [apMac], to [clientMac] or its whole BSS when empty. Returns frames
     * sent, or -1 when no capture runs / TX never armed. Authorized
     * engagements only — DISCLAIMER.md. */
    external fun kick(apMac: String, clientMac: String, count: Int, disassoc: Boolean): Int

    /** ⚡ Continuous kick: deauth bursts and/or a spoofed CSA beacon train
     * every 250 ms "from" [apMac] to [clientMac] (empty = its whole BSS),
     * until [kickStop], a new [kickStart], or the capture ends (250 ms ticks
     * continuous, 100 ms aggressive, one burst for a one-shot). [mode] is
     * [MonitorKickMode.native] (0 deauth, 1 CSA, 2 both; anything else falls
     * back to deauth). Returns the channel the radio holds for the kick
     * (≥ 1), 0 when it runs unheld (AP channel unknown or not holdable,
     * deauth only), or negative on refusal: -1 no capture / TX never armed /
     * a bad AP MAC, -2 CSA with no usable announced channel or an SSID past the
     * 32-octet 802.11 limit. Authorized engagements only — DISCLAIMER.md. */
    external fun kickStart(apMac: String, clientMac: String, mode: Int, intensity: Int = 1): Int

    /** ⚡ Stops the running continuous kick (if any) and returns the frames it
     * sent — also when called after the capture ended; 0 when none was
     * running. */
    external fun kickStop(): Int

    /** ⚡ The frames the kick a new [kickStart] replaced had sent — read once
     * after a successful start (0 = nothing was replaced), for the replaced
     * kick's kick_stop event: the loop's counter is restarted from zero at
     * the same moment, so this is the only surviving copy. */
    external fun kickReplaced(): Int

    /** 🪄 Arm the WPS exchange: filter frames between [apMac] and [ourMac]
     *  (association + EAPOL-EAP, drained by [wpsEvents]) and hold [channel]
     *  (the kick hold's semantics). Returns 0 armed, -1 no capture / TX not
     *  armed / bad arguments. */
    external fun wpsArm(apMac: String, ourMac: String, channel: Int): Int

    /** 🪄 Disarm: clear the filter and the channel hold. */
    external fun wpsDisarm()

    /** 🪄 Inject one raw 802.11 frame of the exchange. 1 sent, 0 no
     *  capture/TX, -1 the radio refused. */
    external fun wpsSend(frame: ByteArray): Int

    /** 🪄 Frames since the last call: "type<TAB>hex" lines
     *  (auth/assoc/eapol). */
    external fun wpsEvents(): String

    /** 🧲 Arm the karma rogue AP: drain any client's directed probes, open
     *  auths, (re)assoc requests and EAPOL-to-[ourMac] (karmaEvents) and
     *  hold [channel] (the kick/wps hold's semantics). Wildcard peer —
     *  any client, unlike the wps arm's fixed pair. Returns 0 armed,
     *  -1 no capture / TX not armed / kick or wps active / bad arguments. */
    external fun karmaArm(ourMac: String, channel: Int): Int

    /** 🧲 Disarm: stop draining, release the hold. */
    external fun karmaDisarm()

    /** 🧲 Inject one raw 802.11 frame of the lure AND record it into the
     *  capture + 🔑 evidence (TX does not loop back over the air). 1 sent,
     *  0 no capture/TX/hold-channel gate (retry), -1 radio refused. */
    external fun karmaSend(frame: ByteArray): Int

    /** 🧲 Frames since the last call: "kind<TAB>hex" lines
     *  (probe|auth|assoc|eapol). */
    external fun karmaEvents(): String

    /** Hunt: buffer every frame [mac] sends and stay on [channel] (0 = keep
     * hopping). An empty [mac] ends the hunt. Works before and during a run. */
    external fun setHunt(mac: String, channel: Int)

    /** Hunt readings since the last call: flat [bootMs, rssi, chainA, chainB,
     * channel, ...]; -1000 = that antenna path had no signal. */
    external fun huntReadings(): LongArray

    /** Aim: per-antenna readings for a directional + omni antenna pair. On
     * 2.4 GHz the adapter then receives on one antenna at a time (switching
     * every 300 ms), so each reading carries only that antenna's value. */
    external fun setHuntSplit(on: Boolean)

    /** Hunt diagnostics since the last call, then reset: [cck frames, ofdm
     * frames, min/max decoded CCK dBm, decoded OFDM dBm, two reserved slots,
     * last rate code, reserved (-1), last raw path A, reserved (-1), antenna A readings,
     * min/max A, antenna B readings, min/max B, antenna switches, aim split on
     * (1/0), path now (-1 both, 0 A, 1 B), RX chains (-1 none running), paths
     * switchable (1/0)]; max -1000 = none. */
    external fun huntDiag(): LongArray

    /** RX chains of the running adapter (1, 2, …), -1 while none runs. */
    external fun rxChains(): Int

    /** Mirrors the Stat enum in whyfiusb.cpp — keep in sync. */
    enum class Stat {
        TOTAL, MGMT, CTRL, DATA, BEACON, PROBE_REQ, PROBE_RESP,
        PROBE_REQ_SOURCES, PROBE_REQ_LOCAL_ADMIN, PROBE_REQ_DIRECTED,
        CLIENTS_TO_AP, RSSI_MIN, RSSI_MAX, CURRENT_CHANNEL, STAGE, BAD_FCS_OR_SHORT,
        BEACON_CH_MATCH, BEACON_CH_OTHER, DEVICES, NO_RSSI, PCAP_BYTES, PCAP_TRUNCATED,
        EAPOL_KEY_FRAMES, BFI_VHT_FRAMES, BFI_HE_FRAMES, BFI_LINKS,
        HUNT_FRAMES, HUNT_WITH_RSSI,
        DEAUTH, DISASSOC, DEAUTH_BROADCAST, KICK_FRAMES, CSA,
    }

    /** Native STAGE values, for display. */
    val STAGES = listOf(
        "not started", "libusb init", "claiming interface", "creating radio",
        "bring-up (firmware, calibration, monitor mode)", "receiving and hopping", "stopping", "finished",
    )

    /** Upper bound of one capture session; it normally ends by Stop. The
     * PCAP stops growing at 200 MB (pcapTruncated) while counting goes on. */
    const val MAX_RUN_MS = 12 * 60 * 60 * 1000

    /** What to listen to and how long per channel. */
    enum class Mode(val label: String, val channels: IntArray, val dwellMs: Int) {
        SURVEY("All channels (survey)", DEFAULT_CHANNELS, 400),
        CLIENTS_24("Clients on 2.4 GHz (1/6/11, long dwell)", intArrayOf(1, 6, 11), 3_000),
    }

    /** 2.4 GHz channels 1–13 plus the listed 5 GHz 20 MHz channels
     * (including DFS). Receive only; this adapter has no 6 GHz radio. */
    val DEFAULT_CHANNELS = (1..13).toList().toIntArray() + intArrayOf(
        36, 40, 44, 48, 52, 56, 60, 64,
        100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140,
        149, 153, 157, 161, 165,
    )
}
