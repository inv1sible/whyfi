package com.whyfi.app.usbmon

/**
 * Realtek **ZeroCD**: some Wi-Fi sticks enumerate first as a virtual
 * installer CD (USB id `0bda:1a2b`) and only re-enumerate as the NIC once
 * the host ejects the CD (devourer CLAUDE.md "ZeroCD trap"). On a PC that is
 * usb_modeswitch's job; on Android the app owns the fd and does it itself —
 * an SCSI START STOP UNIT eject over the stick's mass-storage interface, then
 * the device re-enumerates and shows up as its Wi-Fi id (e.g. `0bda:8812`).
 * Pure bytes and ids here; the bulk transfer lives in UsbZeroCdSwitcher.
 */
object UsbZeroCd {

    const val REALTEK_VENDOR = 0x0bda
    const val ZERO_CD_PRODUCT = 0x1a2b

    fun isZeroCd(vendorId: Int, productId: Int): Boolean =
        vendorId == REALTEK_VENDOR && productId == ZERO_CD_PRODUCT

    data class Device(val id: Int, val vendorId: Int, val productId: Int)

    /** A newly enumerated NIC, never an adapter that was already present.
     * TP-Link uses its own vendor ID after leaving Realtek's installer mode.
     * Ambiguous arrivals do not select an arbitrary device. */
    fun switchedDevice(cdId: Int, beforeIds: Set<Int>, attached: List<Device>): Device? {
        if (attached.any { it.id == cdId }) return null
        return attached.filter { it.id !in beforeIds && when (it.vendorId) {
            REALTEK_VENDOR -> it.productId in setOf(0x8812, 0x881a, 0x881b, 0x881c,
                0x0811, 0x0821, 0xa811, 0x8813, 0xb852, 0xb85a, 0xa85b, 0xb83a)
            0x35bc -> it.productId in setOf(0x0100, 0x0108)
            else -> false
        } }.singleOrNull()
    }

    /** 31-byte SCSI command block wrapper for START STOP UNIT with LOEJ=1
     * (eject), no data phase, host→device. The 13-byte CSW comes back on the
     * bulk-IN endpoint — [cswOk] checks it. */
    fun ejectCbw(tag: Int): ByteArray = ByteArray(31).also {
        it[0] = 0x55; it[1] = 0x53; it[2] = 0x42; it[3] = 0x43        // "USBC"
        it[4] = (tag and 0xFF).toByte(); it[5] = (tag shr 8 and 0xFF).toByte()
        it[6] = (tag shr 16 and 0xFF).toByte(); it[7] = (tag shr 24 and 0xFF).toByte()
        // bytes 8..11 = data length 0, 12 = flags (OUT), 13 = LUN 0
        it[14] = 6                                                    // CDB length
        it[15] = 0x1B                                                 // START STOP UNIT
        // bytes 16..18 = reserved / power condition 0
        it[19] = 0x02                                                 // LOEJ=1, START=0: eject
        // byte 20 = control 0; 21..30 = padding
    }

    /** TEST UNIT READY — sent first, its answer ignored: a freshly enumerated
     * mass-storage device answers the first command with CHECK CONDITION
     * (unit attention), so the real eject behind it would be judged on a
     * status byte it never got the chance to earn (bench report 2026-12-22:
     * "adapter refused the eject" on the first try). Same CBW shape as
     * [ejectCbw], CDB all zero. */
    fun unitReadyCbw(tag: Int): ByteArray = ejectCbw(tag).also {
        // TEST UNIT READY: opcode 0 and the whole CDB zero.
        for (i in 15..20) it[i] = 0
    }

    /** The 13-byte command status wrapper is the expected signature, the tag
     * we sent, and status 0 (good). A wrong tag or non-zero status means the
     * command did not take — say so rather than retry blindly. */
    fun cswOk(csw: ByteArray, tag: Int): Boolean {
        if (csw.size != 13) return false
        if (csw[0] != 0x55.toByte() || csw[1] != 0x53.toByte() ||
            csw[2] != 0x42.toByte() || csw[3] != 0x53.toByte()) return false           // "USBS"
        if (csw[4] != (tag and 0xFF).toByte() || csw[5] != (tag shr 8 and 0xFF).toByte() ||
            csw[6] != (tag shr 16 and 0xFF).toByte() || csw[7] != (tag shr 24 and 0xFF).toByte()) return false
        return csw[12] == 0.toByte()
    }
}
