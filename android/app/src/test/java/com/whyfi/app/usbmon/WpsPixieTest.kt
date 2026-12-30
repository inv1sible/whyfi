package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger

/** The offline PIN recovery: brute the two halves against the registrar's
 *  R-Hash1/R-Hash2 (M4/M6) — the material the enrollee legitimately holds
 *  once M2's key schedule is derived. The registrar side here is written
 *  independently from the same spec text. */
class WpsPixieTest {

    private val enrolleeMac = "02:00:00:00:00:01".mac()
    private val registrarMac = "02:00:00:00:00:00".mac()
    private fun String.mac() = split(':').map { it.toInt(16).toByte() }.toByteArray()

    private fun registrarMaterial(pin: String): WpsPixie.Material {
        val eNonce = ByteArray(16) { (it + 1).toByte() }
        val rNonce = ByteArray(16) { (it + 3).toByte() }
        val ekp = WpsCrypto.dhKeyPair()
        val rkp = WpsCrypto.dhKeyPair()
        val keys = WpsCrypto.deriveKeys(
            macA = enrolleeMac, macB = registrarMac, nonceA = eNonce, nonceB = rNonce,
            privateKey = BigInteger(1, ekp.privateKey), peerPub = rkp.publicKey,
            pubA = ekp.publicKey, pubB = rkp.publicKey,
        )
        val z = WpsCrypto.dhSecret(rkp.privateKey, ekp.publicKey)
        // The registrar's hashes over the TRUE pin halves.
        val psk1 = pin.substring(0, 4)
        val psk2 = pin.substring(4)
        val rSNonce1 = ByteArray(16) { (it + 11).toByte() }
        val rSNonce2 = ByteArray(16) { (it + 13).toByte() }
        val rHash1 = WpsCrypto.hmac256(keys.authKey, rSNonce1 + psk1.toByteArray() +
            ekp.publicKey + rkp.publicKey + z)
        val rHash2 = WpsCrypto.hmac256(keys.authKey, rSNonce2 + psk2.toByteArray() +
            ekp.publicKey + rkp.publicKey + z)
        return WpsPixie.Material(
            keys = keys, pke = ekp.publicKey, pkr = rkp.publicKey, dhKey = z,
            rHash1 = rHash1, rHash2 = rHash2, rSNonce1 = rSNonce1, rSNonce2 = rSNonce2,
        )
    }

    @Test
    fun `recovers the pin from the registrar hashes`() {
        val pin = "12345670" // the classic valid one
        assertEquals(pin, WpsPixie.recoverPin(registrarMaterial(pin)))
    }

    @Test
    fun `recovers an arbitrary checksum-valid pin`() {
        // Checksum digit of 9911227 is 1 (Wps.pinChecksum).
        val pin = "99112271"
        assertEquals(pin, WpsPixie.recoverPin(registrarMaterial(pin)))
    }

    @Test
    fun `wrong material yields null not a wrong pin`() {
        val m = registrarMaterial("12345670")
        // Corrupt one hash: no candidate satisfies both halves.
        val bad = m.copy(rHash2 = m.rHash2.copyOf().also { it[0] = (it[0] + 1).toByte() })
        assertNull(WpsPixie.recoverPin(bad))
    }
}
