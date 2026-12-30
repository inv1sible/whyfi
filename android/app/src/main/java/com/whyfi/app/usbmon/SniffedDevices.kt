package com.whyfi.app.usbmon

/**
 * SPIKE — devices heard by the USB monitor test (UsbMonitorNative.devices),
 * plus a heuristic guess at what each one is. Pure (no Android types) so it
 * is JVM-testable. Every guess carries its reasons; none is authoritative.
 */
object SniffedDevices {
    /** The bundled Fieldwatch signature catalog, set once it's loaded
     * (signatures/LocalSignatures). Null (tests, before loading): guesses
     * use the built-in vendor and name lists only. */
    @Volatile var catalog: com.whyfi.app.signatures.SignatureCatalog? = null

    /** Catalog fleet kinds that mean a camera, and ones that mean a smart-home device. */
    private val CATALOG_CAMERA_KINDS = setOf("CAMERA", "SURVEILLANCE")
    private val CATALOG_IOT_KINDS = setOf("HOME", "LOCK", "THERMOSTAT", "AUDIO", "SIGNAGE")
    private val fleetCache = object : LinkedHashMap<String, List<com.whyfi.app.signatures.SignatureCatalog.Fleet>>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<com.whyfi.app.signatures.SignatureCatalog.Fleet>>?) = size > 4096
    }

    /** Catalog fleets matching [d]: its MAC prefix (not for randomized MACs)
     * and its advertised names (SSID, WPS name/model). Pattern matches,
     * not identifications. */
    fun catalogFleets(d: Device, catalog: com.whyfi.app.signatures.SignatureCatalog?): List<com.whyfi.app.signatures.SignatureCatalog.Fleet> {
        catalog ?: return emptyList()
        val names = listOf(d.ssid, d.wpsName, d.wpsModel, d.wpsManufacturer).filter { it.isNotBlank() }.distinct()
        val key = "${catalog.version}|${d.mac}|${names.joinToString("|")}"
        synchronized(fleetCache) { fleetCache[key]?.let { return it } }
        val bssid = if (d.randomized) "" else d.mac
        val ids = LinkedHashSet<String>()
        (names.ifEmpty { listOf("") }).forEach { name ->
            com.whyfi.app.signatures.WifiMatcher.match(com.whyfi.app.signatures.WifiMatcher.parse(bssid, name, emptyList()), catalog)
                .forEach { ids += it.id }
        }
        val fleets = ids.mapNotNull { catalog.get(it) }
        synchronized(fleetCache) { fleetCache[key] = fleets }
        return fleets
    }


    const val ROLE_AP = 1
    const val ROLE_CLIENT = 2

    /** 4-way message mask bits (EapolKey.h's numbering — keep in sync). */
    const val HS_M1 = 1
    const val HS_M2 = 2
    const val HS_M3 = 4
    const val HS_M4 = 8

    data class Device(
        val mac: String,
        val roles: Int,
        val frames: Long,
        val probeRequests: Long,
        val bytesUp: Long,
        val bytesDown: Long,
        val bestRssi: Int?,
        val channels: List<Int>,
        val ssid: String,
        val probed: List<String>,
        val wildcardProbe: Boolean,
        val bssids: List<String>,
        val wpsName: String,
        val wpsManufacturer: String,
        val wpsModel: String,
        val firstMs: Long,
        val lastMs: Long,
        val lastRssi: Int? = null,
        val lastRssiBootMs: Long? = null,
        val lastRssiChannel: Int? = null,
        val wpsPrimaryType: String = "",
        val wpsModelNumber: String = "",
        val wpsSerial: String = "",
        val wpsConfigMethods: String = "",
        val wpsState: String = "",
        val wpsLocked: String = "",
        val security: String = "",
        val akms: String = "",
        val pairwiseCiphers: String = "",
        val groupCipher: String = "",
        val pmf: String = "",
        /** The AP's announced channel (DS Parameter Set / HT Operation
         * primary from its beacons); 0 = not announced. Adjacent-channel
         * bleed at 1 Mbps does not touch this — only the AP's own IE does. */
        val announcedChannel: Int = 0,
        /** WPA 4-way messages seen for this client, per AP MAC — a mask of
         *  [SniffedDevices.HS_M1]..[SniffedDevices.HS_M4] (handshake harvest;
         *  group-key frames never enter it). */
        val handshakes: Map<String, Int> = emptyMap(),
        /** PMKID an M1 carried, per AP MAC (hex, no separators). */
        val pmkids: Map<String, String> = emptyMap(),
    ) {
        val isAp get() = roles and ROLE_AP != 0
        val isClient get() = roles and ROLE_CLIENT != 0

        /** A pair we can crack offline: M1+M2 or M2+M3 of the 4-way. */
        val hasCompleteHandshake: Boolean
            get() = handshakes.values.any {
                (it and (HS_M1 or HS_M2)) == (HS_M1 or HS_M2) ||
                    (it and (HS_M2 or HS_M3)) == (HS_M2 or HS_M3)
            }

        /** EAPOL-Key traffic seen, but nothing crackable yet. */
        val hasPartialHandshake: Boolean
            get() = handshakes.isNotEmpty() && !hasCompleteHandshake

        /** Locally administered bit: shown as randomized MAC, not proof of a rotating physical device. */
        val randomized get() = mac.substring(0, 2).toInt(16) and 0x02 != 0
        val wps get() = listOf(wpsManufacturer, wpsModel, wpsName).filter { it.isNotBlank() }.distinct().joinToString(" · ")
        val securityDetails get() = listOf(
            security, akms.takeIf { it.isNotBlank() }?.let { "AKM $it" },
            pairwiseCiphers.takeIf { it.isNotBlank() }?.let { "pairwise $it" },
            groupCipher.takeIf { it.isNotBlank() }?.let { "group $it" },
            pmf.takeIf { it.isNotBlank() }?.let { "PMF $it" },
        ).filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")
        val wpsDetails get() = listOf(
            wps.takeIf { it.isNotBlank() },
            wpsPrimaryType.takeIf { it.isNotBlank() }?.let { "type $it" },
            wpsModelNumber.takeIf { it.isNotBlank() }?.let { "model #$it" },
            wpsSerial.takeIf { it.isNotBlank() }?.let { "serial $it" },
            wpsConfigMethods.takeIf { it.isNotBlank() }?.let { "config 0x$it" },
            wpsState.takeIf { it.isNotBlank() }?.let { "state $it" },
            wpsLocked.takeIf { it.isNotBlank() }?.let { "setup locked $it" },
        ).filterNotNull().joinToString(" · ")
        val securityAlerts: List<String> get() {
            if (!isAp) return emptyList()
            return buildList {
                if (security == "Open") add("Open Wi-Fi")
                if (security == "Protected (legacy/unknown)" || security.contains("WPA")) add("Legacy protection")
                if (pairwiseCiphers.contains("TKIP") || groupCipher.contains("TKIP") ||
                    pairwiseCiphers.contains("WEP") || groupCipher.contains("WEP")) add("Legacy cipher")
                if (pmf == "disabled" && security.contains("RSN")) add("PMF off")
                if (wpsDetails.isNotBlank()) {
                    add("WPS advertised")
                    if (wpsLocked == "no") add("WPS setup not locked")
                }
            }
        }
    }

    enum class Kind(val label: String) {
        ACCESS_POINT("Access point"),
        CAMERA("Camera?"),
        IOT("IoT / smart home?"),
        PHONE_LAPTOP("Phone / laptop?"),
        CLIENT("Other client"),
    }

    data class Guess(val kind: Kind, val vendor: String?, val reasons: List<String>)

    fun displayName(device: Device, guess: Guess): String =
        device.ssid.takeIf { it.isNotBlank() } ?: device.wpsName.takeIf { it.isNotBlank() }
            ?: guess.vendor?.takeIf { it.isNotBlank() } ?: if (device.randomized) "randomized MAC" else "unknown device"

    /** Parses the handshake-harvest "ap:mask" / "ap:pmkid" column value:
     *  comma-separated pairs, malformed entries skipped. Null when absent. */
    private fun <V> parseApMap(column: String?, parseValue: (String) -> V?): Map<String, V>? =
        column?.split(',')?.filter { it.isNotEmpty() }?.mapNotNull { entry ->
            val i = entry.lastIndexOf(':')
            if (i <= 0) return@mapNotNull null
            val v = parseValue(entry.substring(i + 1)) ?: return@mapNotNull null
            entry.substring(0, i) to v
        }?.toMap()

    /** Parses the native TSV export; malformed lines are skipped. */
    fun parse(tsv: String): List<Device> = tsv.lineSequence().mapNotNull { line ->
        val f = line.split('\t')
        if (f.size < 17) return@mapNotNull null
        runCatching {
            Device(
                mac = f[0], roles = f[1].toInt(), frames = f[2].toLong(), probeRequests = f[3].toLong(),
                bytesUp = f[4].toLong(), bytesDown = f[5].toLong(), bestRssi = f[6].toIntOrNull(),
                channels = f[7].split(',').mapNotNull { it.toIntOrNull() },
                ssid = f[8], probed = f[9].split('|').filter { it.isNotEmpty() }, wildcardProbe = f[10] == "1",
                bssids = f[11].split(',').filter { it.isNotEmpty() },
                wpsName = f[12], wpsManufacturer = f[13], wpsModel = f[14],
                firstMs = f[15].toLong(), lastMs = f[16].toLong(),
                lastRssi = f.getOrNull(17)?.toIntOrNull(),
                lastRssiBootMs = f.getOrNull(18)?.toLongOrNull()?.takeIf { it > 0 },
                lastRssiChannel = f.getOrNull(19)?.toIntOrNull()?.takeIf { it > 0 },
                wpsPrimaryType = f.getOrNull(20).orEmpty(),
                wpsModelNumber = f.getOrNull(21).orEmpty(),
                wpsSerial = f.getOrNull(22).orEmpty(),
                wpsConfigMethods = f.getOrNull(23).orEmpty(),
                wpsState = f.getOrNull(24).orEmpty(),
                wpsLocked = f.getOrNull(25).orEmpty(),
                security = f.getOrNull(26).orEmpty(),
                akms = f.getOrNull(27).orEmpty(),
                pairwiseCiphers = f.getOrNull(28).orEmpty(),
                groupCipher = f.getOrNull(29).orEmpty(),
                pmf = f.getOrNull(30).orEmpty(),
                // The AP's own channel claim (DS/HT IE from its beacons), as
                // opposed to [channels]/[lastRssiChannel], which a 1 Mbps
                // frame can bleed onto adjacent channels. 0 = not announced.
                announcedChannel = f.getOrNull(31)?.toIntOrNull() ?: 0,
                // Handshake harvest (whyfiusb.cpp appends these; old lines
                // carry neither): "ap:mask[,ap:mask]" and "ap:pmkidhex[,...]".
                handshakes = parseApMap(f.getOrNull(32)) { it.toIntOrNull() } ?: emptyMap(),
                pmkids = parseApMap(f.getOrNull(33)) { it } ?: emptyMap(),
            )
        }.getOrNull()
    }.toList()

    private val CAMERA_VENDORS = Regex(
        "hikvision|dahua|reolink|wyze|\\bring (llc|access)|\\barlo technolog(?:y|ies)|ezviz|uniview|amcrest|" +
            "blink by amazon|lorex|axis communications|hanwha|vivotek|mobotix|swann|netatmo|foscam|vstarcam|xiongmai",
        RegexOption.IGNORE_CASE,
    )
    private val IOT_VENDORS = Regex(
        "espressif|tuya|silicon laboratories|texas instruments|amazon technologies|amazon\\.com|sonos inc|" +
            "sonos, inc|signify|philips lighting|ecobee|roku|nest labs|bsh hausger|eq-3|ikea of sweden|" +
            "raspberry pi|belkin|lifx|nanoleaf|broadlink|chamberlain|shelly|allterco",
        RegexOption.IGNORE_CASE,
    )
    private val PHONE_LAPTOP_VENDORS = Regex(
        "^apple|samsung electronics|oneplus|huawei device|xiaomi|motorola mobility|intel corporat|" +
            "lite-on|azurewave|microsoft|fairphone|oppo|vivo mobile|honor device|google, inc",
        RegexOption.IGNORE_CASE,
    )
    private val CHIP_MAKERS = Regex("realtek|mediatek|hon hai|qualcomm|broadcom", RegexOption.IGNORE_CASE)
    private val CAMERA_WORDS = Regex("\\bcam|ipc|nvr|doorbell|hik|ezviz|reolink|imou|dahua|foscam|vstarcam|" +
        "\\btapo[ _-]*(?:cam(?:[ _-]|$)|c[0-9])|\\bse[ _-]?441p\\b", RegexOption.IGNORE_CASE)
    private val IOT_HOTSPOT = Regex(
        "^(esp[_-]|tuya|smartlife|smart life|shelly|sonoff|tasmota|hue|wled|ring setup|amazon-|wemo|ezviz_|hik-)",
        RegexOption.IGNORE_CASE,
    )

    /** Uploads at least this much and ~4× more than it downloads: video-like. */
    private const val STREAM_UP_BYTES = 256L * 1024

    fun guess(d: Device, vendorOf: (String) -> String?): Guess = guess(d, vendorOf, catalog)

    fun guess(d: Device, vendorOf: (String) -> String?, catalog: com.whyfi.app.signatures.SignatureCatalog?): Guess {
        val vendor = if (d.randomized) null else vendorOf(d.mac)
        val reasons = mutableListOf<String>()
        vendor?.let { reasons += "vendor: $it" }
        // Fieldwatch signature catalog (camera boards, Ring/Arlo/Tapo/eufy
        // setup names, …): a camera fleet decides, a smart-home one hints.
        val fleets = catalogFleets(d, catalog)
        val cameraFleet = fleets.firstOrNull { it.kind in CATALOG_CAMERA_KINDS }
        val iotFleet = fleets.firstOrNull { it.kind in CATALOG_IOT_KINDS }
        if (cameraFleet != null) {
            reasons += "Fieldwatch catalog: ${cameraFleet.name} (camera pattern)"
            return Guess(Kind.CAMERA, vendor ?: cameraFleet.name, reasons)
        }
        iotFleet?.let { reasons += "Fieldwatch catalog: ${it.name}" }
        if (d.wps.isNotEmpty()) reasons += "announces itself as: ${d.wps}"
        if (d.wpsPrimaryType.startsWith("4:")) {
            reasons += "WPS primary device type: camera"
            return Guess(Kind.CAMERA, vendor, reasons)
        }
        val identity = "${d.wps} ${d.wpsModelNumber} ${d.ssid}"
        val camera = (vendor != null && CAMERA_VENDORS.containsMatchIn(vendor)) || CAMERA_WORDS.containsMatchIn(identity)
        if (vendor != null && CAMERA_VENDORS.containsMatchIn(vendor)) reasons += "camera manufacturer identity"
        if (CAMERA_WORDS.containsMatchIn(identity)) reasons += "camera-specific advertised name/model"
        val streaming = d.bytesUp >= STREAM_UP_BYTES && d.bytesUp >= 4 * d.bytesDown
        if (streaming) reasons += "uploads continuously (${d.bytesUp / 1024} KB up / ${d.bytesDown / 1024} KB down)"
        val only24 = d.channels.isNotEmpty() && d.channels.all { it <= 14 }

        if (d.isAp && !d.isClient) {
            if (camera) return Guess(Kind.CAMERA, vendor, reasons)
            if (d.ssid.isNotEmpty() &&
                (IOT_HOTSPOT.containsMatchIn(d.ssid) || (vendor != null && IOT_VENDORS.containsMatchIn(vendor)) || iotFleet != null)) {
                reasons += "network name/vendor looks like a device's own setup hotspot"
                return Guess(Kind.IOT, vendor, reasons)
            }
            return Guess(Kind.ACCESS_POINT, vendor, reasons)
        }

        val iot = (vendor != null && IOT_VENDORS.containsMatchIn(vendor)) || iotFleet != null
        val chip = vendor != null && CHIP_MAKERS.containsMatchIn(vendor)
        if (chip) reasons += "Wi-Fi chip maker's address — typical for embedded devices"
        if (only24 && d.frames >= 20) reasons += "only seen on 2.4 GHz"
        // A client that keeps uploading (video-like) and isn't a phone or
        // laptop by vendor or randomized MAC: likely a camera, whatever chip
        // it uses (Tapo, for one, uses TP-Link's own addresses).
        val phoneVendor = vendor != null && PHONE_LAPTOP_VENDORS.containsMatchIn(vendor)
        if (camera || (streaming && (iot || chip || (!d.randomized && !phoneVendor)))) return Guess(Kind.CAMERA, vendor, reasons)
        if (iot) return Guess(Kind.IOT, vendor, reasons)
        if (d.randomized) {
            reasons += "randomized MAC — often used by phones and laptops; locally administered addresses can also be fixed"
            return Guess(Kind.PHONE_LAPTOP, null, reasons)
        }
        if (vendor != null && PHONE_LAPTOP_VENDORS.containsMatchIn(vendor)) return Guess(Kind.PHONE_LAPTOP, vendor, reasons)
        if (chip && only24 && !streaming) return Guess(Kind.IOT, vendor, reasons)
        return Guess(Kind.CLIENT, vendor, reasons)
    }

    /** "probing for X, Y" / "connected to …" — what a client was doing. */
    fun activity(d: Device): String {
        val parts = mutableListOf<String>()
        if (d.probeRequests > 0) {
            val names = d.probed.take(5).joinToString(", ") { "\"$it\"" }
            parts += when {
                names.isNotEmpty() -> "searching for $names" + if (d.probed.size > 5) " +${d.probed.size - 5}" else ""
                else -> "searching (any network)"
            }
        }
        if (d.bssids.isNotEmpty()) parts += "connected to ${d.bssids.size} AP" + if (d.bssids.size > 1) "s" else ""
        return parts.joinToString("; ")
    }
}
