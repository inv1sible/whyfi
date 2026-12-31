package com.whyfi.app.usbmon

/**
 * 🧲 Karma row marks and result copy (plan Task 6,
 * docs/superpowers/specs/2026-12-31-karma-attack-design.md). Pure logic —
 * MonitorScreen draws, this decides. WPA2-PSK only: SAE nets never verify a
 * WPA2-style password (the same class [LuckyShotUi.saeAp] warns about).
 */
object KarmaUi {

    /** Can this row start the lure? Targeted mode needs the AP's SSID (what
     *  we answer as), its announced channel (where we hold) and no SAE;
     *  any-probe mode only needs the row to be an AP we can mimic. */
    fun eligible(device: SniffedDevices.Device, targeted: Boolean): Boolean {
        if (!device.isAp) return false
        val sae = device.akms.contains("SAE") || device.security.contains("SAE")
        if (sae) return false
        if (targeted) return device.ssid.isNotBlank() && device.announcedChannel > 0
        return true
    }

    /** The stop dialog's copy: the catch so far, and where it goes next. */
    fun resultText(state: com.whyfi.app.scan.KarmaState): String =
        if (state.pairs > 0)
            "Caught ${state.pairs} pair${if (state.pairs == 1) "" else "s"} from ${state.clients} client${if (state.clients == 1) "" else "s"} — tap 🔑 on the row to crack them."
        else "No client bit yet."
}
