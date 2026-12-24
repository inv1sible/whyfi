package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Realtek ZeroCD (0bda:1a2b): a Wi-Fi stick enumerating as a virtual
 * installer CD. The app-side mode switch ejects it (SCSI START STOP UNIT
 * over the mass-storage interface) so it re-enumerates as the NIC — the
 * Android equivalent of usb_modeswitch (devourer CLAUDE.md "ZeroCD trap",
 * bench reports 2026-12-22: "Realtek DISK" failed NetDevOpen). */
class UsbZeroCdTest {

    @Test
    fun recognizesTpLinkAfterTheInstallerDisappears() {
        val cd = UsbZeroCd.Device(1, 0x0bda, 0x1a2b)
        val wifi = UsbZeroCd.Device(2, 0x35bc, 0x0108)
        assertEquals(wifi, UsbZeroCd.switchedDevice(cd.id, setOf(cd.id), listOf(wifi)))
        assertEquals(null, UsbZeroCd.switchedDevice(cd.id, setOf(cd.id), listOf(cd, wifi)))
    }

    @Test
    fun doesNotMistakeExistingAdaptersOrOtherStorageForTheSwitchedStick() {
        val existing = UsbZeroCd.Device(2, 0x0bda, 0x8812)
        val storage = UsbZeroCd.Device(3, 0x1234, 0x5678)
        val ethernet = UsbZeroCd.Device(4, 0x0bda, 0x8153)
        assertEquals(null, UsbZeroCd.switchedDevice(1, setOf(1, 2), listOf(existing, storage, ethernet)))
    }

    @Test
    fun acceptsRealtekButRejectsAmbiguousArrivals() {
        val realtek = UsbZeroCd.Device(2, 0x0bda, 0x8812)
        val tplink = UsbZeroCd.Device(3, 0x35bc, 0x0108)
        assertEquals(realtek, UsbZeroCd.switchedDevice(1, setOf(1), listOf(realtek)))
        assertEquals(null, UsbZeroCd.switchedDevice(1, setOf(1), listOf(realtek, tplink)))
    }

    @Test
    fun recognizesTheZeroCdId() {
        assertTrue(UsbZeroCd.isZeroCd(0x0bda, 0x1a2b))
        assertFalse(UsbZeroCd.isZeroCd(0x0bda, 0x8812))   // the Wi-Fi id it becomes
        assertFalse(UsbZeroCd.isZeroCd(0xa69c, 0x5725))   // AIC, a different problem
    }

    @Test
    fun ejectCbwIsAValidScsiStartStopUnitWithLoEj() {
        val cbw = UsbZeroCd.ejectCbw(tag = 0x11223344)
        assertEquals(31, cbw.size)
        // CBW signature "USBC", then the tag little-endian, data length 0
        // (no data phase), flags OUT, LUN 0, CDB length 6.
        assertEquals(0x55, cbw[0].toInt() and 0xFF); assertEquals(0x53, cbw[1].toInt() and 0xFF)
        assertEquals(0x42, cbw[2].toInt() and 0xFF); assertEquals(0x43, cbw[3].toInt() and 0xFF)
        assertEquals(0x44, cbw[4].toInt() and 0xFF); assertEquals(0x33, cbw[5].toInt() and 0xFF)
        assertEquals(0x22, cbw[6].toInt() and 0xFF); assertEquals(0x11, cbw[7].toInt() and 0xFF)
        for (i in 8..11) assertEquals(0, cbw[i].toInt())
        assertEquals(0, cbw[12].toInt())          // flags: host→device
        assertEquals(0, cbw[13].toInt())         // LUN
        assertEquals(6, cbw[14].toInt())          // CDB length
        // CDB: START STOP UNIT (0x1B), LOEJ=1 (eject), START=0.
        assertEquals(0x1B, cbw[15].toInt() and 0xFF)
        assertEquals(0x02, cbw[19].toInt() and 0xFF)
        assertEquals(0x00, cbw[20].toInt() and 0xFF)
    }

    @Test
    fun unitReadyCbwIsATestUnitReady() {
        val cbw = UsbZeroCd.unitReadyCbw(tag = 0x0A0B0C0D)
        assertEquals(31, cbw.size)
        assertEquals(0x55, cbw[0].toInt() and 0xFF); assertEquals(0x53, cbw[1].toInt() and 0xFF)
        assertEquals(0x42, cbw[2].toInt() and 0xFF); assertEquals(0x43, cbw[3].toInt() and 0xFF)
        assertEquals(0x0D, cbw[4].toInt() and 0xFF); assertEquals(0x0C, cbw[5].toInt() and 0xFF)
        assertEquals(0x0B, cbw[6].toInt() and 0xFF); assertEquals(0x0A, cbw[7].toInt() and 0xFF)
        assertEquals(6, cbw[14].toInt())
        assertEquals(0x00, cbw[15].toInt())   // TEST UNIT READY — all-zero CDB
        for (i in 16..20) assertEquals(0, cbw[i].toInt())
    }

    @Test
    fun cswCheckAcceptsTagMatchAndGoodStatus() {
        val csw = byteArrayOf(0x55, 0x53, 0x42, 0x53, 1, 2, 3, 4, 0, 0, 0, 0, 0)
        assertTrue(UsbZeroCd.cswOk(csw, tag = 0x04030201))
        assertFalse(UsbZeroCd.cswOk(csw, tag = 0x11223344))   // wrong tag
        assertFalse(UsbZeroCd.cswOk(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1), tag = 0)) // bad signature/status
    }
}
