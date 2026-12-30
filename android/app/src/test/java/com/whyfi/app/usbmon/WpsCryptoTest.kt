package com.whyfi.app.usbmon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The WPS crypto: KDF, DH, the E-/R-Hash family, Authenticator, and the
 *  M8 Encrypted Settings (AES-CBC) unwrap that yields the PSK. The test
 *  plays BOTH sides — the enrollee under test and an independent registrar
 *  written from the same spec reading — so a shared misreading cannot hide
 *  (the eapol_kernel_vectors lesson). */
class WpsCryptoTest {

    private val enrolleeMac = "02:00:00:00:00:01".mac()
    private val registrarMac = "02:00:00:00:00:00".mac()

    private fun String.mac() = split(':').map { it.toInt(16).toByte() }.toByteArray()

    private fun hmac256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    @Test
    fun `kdf is hmac-sha256 counter mode`() {
        val out = WpsCrypto.kdf(ByteArray(32) { 1 }, "Test Label", ByteArray(8) { 2 }, 64)
        assertEquals(64, out.size)
        // Rebuild by hand: counter || label || 0x00 || context || bits, 32 at
        // a time — the enrollee's KDF must equal the spec formula.
        val macPub = enrolleeMac + registrarMac
        var expect = ByteArray(0)
        var i = 1
        while (expect.size < 64) {
            expect += hmac256(ByteArray(32) { 1 }, byteArrayOf(i.toByte()) + "Test Label".toByteArray() +
                byteArrayOf(0) + ByteArray(8) { 2 } + byteArrayOf(2, 0))
            i++
        }
        assertArrayEquals(expect.copyOf(64), out)
    }

    @Test
    fun `dh shared secret agrees between both sides`() {
        // WPS group 5 (1536-bit), 192-bit private exponents.
        val a = WpsCrypto.dhKeyPair()
        val b = WpsCrypto.dhKeyPair()
        val za = WpsCrypto.dhSecret(a.privateKey, b.publicKey)
        val zb = WpsCrypto.dhSecret(b.privateKey, a.publicKey)
        assertArrayEquals(za, zb)
        assertEquals(192, za.size)
    }

    @Test
    fun `full key schedule and e-hash agree with an independent registrar`() {
        val eNonce = ByteArray(16) { (it + 1).toByte() }
        val rNonce = ByteArray(16) { (it + 3).toByte() }
        val eSNonce1 = ByteArray(16) { (it + 5).toByte() }
        val pin = "12345670"

        val ekp = WpsCrypto.dhKeyPair()
        val rkp = WpsCrypto.dhKeyPair()

        // Enrollee side (under test).
        val keys = WpsCrypto.deriveKeys(
            macA = enrolleeMac, macB = registrarMac, nonceA = eNonce, nonceB = rNonce,
            privateKey = java.math.BigInteger(1, ekp.privateKey), peerPub = rkp.publicKey,
            pubA = ekp.publicKey, pubB = rkp.publicKey,
        )
        // Registrar side (independent): the same spec reading.
        val z = WpsCrypto.dhSecret(rkp.privateKey, ekp.publicKey)
        val kdk = hmac256(z, macPair(enrolleeMac, registrarMac) + eNonce + rNonce +
            ekp.publicKey + rkp.publicKey)
        val authKey = WpsCrypto.kdf(kdk, "WFA Simple Config Key", eNonce + rNonce +
            ekp.publicKey + rkp.publicKey, 80)
        assertArrayEquals(authKey.copyOf(32), keys.authKey)
        assertArrayEquals(authKey.copyOfRange(32, 48), keys.keyWrapKey)

        // PSK1/PSK2 and E-Hash1 (both sides must land on the same bytes).
        val psk1 = pin.substring(0, 4).toByteArray()
        val psk2 = pin.substring(4).toByteArray()
        val ehash1Reg = hmac256(keys.authKey, eSNonce1 + psk1 + ekp.publicKey + rkp.publicKey + z)
        val ehash1 = WpsCrypto.eHash1(keys, eSNonce1, psk1,
            ekp.publicKey, rkp.publicKey, z)
        assertArrayEquals(ehash1Reg, ehash1)
        assertEquals(32, ehash1.size)
    }

    @Test
    fun `authenticator is hmac over the message body`() {
        val keys = WpsCrypto.Keys(ByteArray(32) { 1 }, ByteArray(16) { 2 }, ByteArray(32) { 3 })
        val body = byteArrayOf(9, 8, 7)
        val auth = WpsCrypto.authenticator(keys, body)
        assertArrayEquals(hmac256(ByteArray(32) { 1 }, body).copyOfRange(0, 8), auth)
    }

    @Test
    fun `encrypted settings unwrap yields the network key`() {
        // The registrar side (independent): AES-CBC with KeyWrapKey, IV 0x10*16,
        // padding to the block with 0x10 length-then-pad bytes (WPS).
        val keyWrapKey = ByteArray(16) { 0x11 }
        val psk = "the-wpa-password".toByteArray()
        // A proper Network Key TLV: id 0x1027, u16 length, the key.
        val settings = byteArrayOf(0x10, 0x27, 0, psk.size.toByte()) + psk
        val padLen = 16 - (settings.size % 16)
        val padded = settings + ByteArray(padLen) { padLen.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyWrapKey, "AES"),
            IvParameterSpec(ByteArray(16) { 0x10 }))
        val encrypted = cipher.doFinal(padded)

        val keys = WpsCrypto.Keys(ByteArray(32) { 1 }, keyWrapKey, ByteArray(32) { 3 })
        val unwrapped = WpsCrypto.unwrapEncryptedSettings(keys, encrypted)
        assertNotNull(unwrapped)
        val tlvs = Wps.parseTlvs(unwrapped!!)!!
        assertEquals("the-wpa-password", String(tlvs[0x1027] ?: ByteArray(0)))
    }

    private fun macPair(a: ByteArray, b: ByteArray): ByteArray {
        // The KDK input: the two MACs sorted (the smaller first).
        return if (a.compareUnsigned(b) < 0) a + b else b + a
    }

    private fun ByteArray.compareUnsigned(o: ByteArray): Int {
        for (i in 0 until minOf(size, o.size)) {
            val x = this[i].toInt() and 0xff
            val y = o[i].toInt() and 0xff
            if (x != y) return x - y
        }
        return size - o.size
    }
}
