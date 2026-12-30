package com.whyfi.app.usbmon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The enrollee state machine, driven end-to-end by an independent fake
 *  registrar through the three exchanges of the attack: probe (M4 — first
 *  half), half-known run (M6 — second half), full run (M8 — the PSK). */
class WpsEnrolleeTest {

    private val ourMac = "02:00:00:00:00:01".mac()
    private val apMac = "02:00:00:00:00:00".mac()

    private fun String.mac() = split(':').map { it.toInt(16).toByte() }.toByteArray()

    /** The AP side, written from the same spec reading. */
    private class FakeRegistrar(val ourMac: ByteArray, val apMac: ByteArray, val pin: String) {
        var rkp = WpsCrypto.dhKeyPair()
        var eapId = 1
        var keys: WpsCrypto.Keys? = null
        var z = ByteArray(192)
        var enrolleePub: ByteArray = ByteArray(192)

        fun request(op: Int, payload: ByteArray = ByteArray(0)): ByteArray =
            Wps.eapolEap(Wps.eapWsc(eapId++, op, payload, Wps.EAP_REQUEST))

        fun onM1(m1: ByteArray): ByteArray {
            val tlvs = Wps.parseTlvs(m1)!!
            val pke = tlvs[Wps.TLV_PUBLIC_KEY]!!
            z = WpsCrypto.dhSecret(rkp.privateKey, pke)
            keys = WpsCrypto.deriveKeys(
                macA = ourMac, macB = apMac,
                nonceA = tlvs[Wps.TLV_ENROLLEE_NONCE]!!, nonceB = ByteArray(16) { 3 },
                privateKey = java.math.BigInteger(1, rkp.privateKey), peerPub = pke,
                pubA = pke, pubB = rkp.publicKey,
            )
            return request(Wps.WSC_MSG, Wps.buildTlvs(mapOf(
                Wps.TLV_MSG_TYPE to byteArrayOf(Wps.MSG_TYPE_M2.toByte()),
                Wps.TLV_REGISTRAR_NONCE to ByteArray(16) { 3 },
                Wps.TLV_PUBLIC_KEY to rkp.publicKey,
            )))
        }

        fun m4(): ByteArray {
            val k = keys!!
            val rSNonce1 = ByteArray(16) { 11 }
            val rHash1 = WpsCrypto.hmac256(k.authKey, rSNonce1 + pin.substring(0, 4).toByteArray() +
                enrolleePub + rkp.publicKey + z)
            return request(Wps.WSC_MSG, Wps.buildTlvs(mapOf(
                Wps.TLV_MSG_TYPE to byteArrayOf(Wps.MSG_TYPE_M4.toByte()),
                Wps.TLV_R_HASH1 to rHash1,
                Wps.TLV_ENC_SETTINGS to WpsCrypto.wrapEncryptedSettings(k,
                    byteArrayOf(0x10, 0x3D.toByte(), 0, 16) + rSNonce1),
            )))
        }

        fun m6(): ByteArray {
            val k = keys!!
            val rSNonce2 = ByteArray(16) { 13 }
            val rHash2 = WpsCrypto.hmac256(k.authKey, rSNonce2 + pin.substring(4).toByteArray() +
                enrolleePub + rkp.publicKey + z)
            return request(Wps.WSC_MSG, Wps.buildTlvs(mapOf(
                Wps.TLV_MSG_TYPE to byteArrayOf(Wps.MSG_TYPE_M6.toByte()),
                Wps.TLV_R_HASH2 to rHash2,
                Wps.TLV_ENC_SETTINGS to WpsCrypto.wrapEncryptedSettings(k,
                    byteArrayOf(0x10, 0x3E.toByte(), 0, 16) + rSNonce2),
            )))
        }

        fun m8(): ByteArray {
            val k = keys!!
            val psk = "the-actual-wpa-psk".toByteArray()
            return request(Wps.WSC_MSG, Wps.buildTlvs(mapOf(
                Wps.TLV_MSG_TYPE to byteArrayOf(Wps.MSG_TYPE_M8.toByte()),
                Wps.TLV_ENC_SETTINGS to WpsCrypto.wrapEncryptedSettings(k,
                    byteArrayOf(0x10, 0x27, 0, psk.size.toByte()) + psk),
            )))
        }
    }

    /** Pumps one enrollee exchange to its non-Send conclusion. The AP is
     *  honest about the sequence: M2 after M1, M4 after M3, M6 after M5,
     *  M8 after M7. */
    private fun pump(ap: FakeRegistrar, enrollee: WpsEnrollee): WpsEnrollee.Step {
        var step: WpsEnrollee.Step = enrollee.start()
        var guard = 0
        while (guard++ < 40) {
            when (step) {
                is WpsEnrollee.Step.Send -> {
                    var reply: ByteArray? = null
                    var sawM1 = false
                    var sawM3 = false
                    var sawM5 = false
                    var sawM7 = false
                    for (f in step.frames) {
                        val eap = Wps.parseEapolEap(f) ?: continue
                        if (eap.type != Wps.EAP_EXPANDED) continue
                        val (op, payload) = Wps.parseWscExpanded(eap.data) ?: continue
                        if (op != Wps.WSC_MSG) continue
                        val tlvs = Wps.parseTlvs(payload)!!
                        when (tlvs[Wps.TLV_MSG_TYPE]?.get(0)?.toInt()) {
                            Wps.MSG_TYPE_M1 -> {
                                ap.enrolleePub = tlvs[Wps.TLV_PUBLIC_KEY]!!
                                reply = ap.onM1(payload); sawM1 = true
                            }
                            Wps.MSG_TYPE_M3 -> sawM3 = true
                            Wps.MSG_TYPE_M5 -> sawM5 = true
                            Wps.MSG_TYPE_M7 -> sawM7 = true
                        }
                    }
                    step = enrollee.onFrame(
                        when {
                            sawM1 -> reply!!
                            sawM3 -> ap.m4()
                            sawM5 -> ap.m6()
                            sawM7 -> ap.m8()
                            else -> ap.request(Wps.WSC_START)
                        },
                    )
                }
                else -> return step
            }
        }
        return step
    }

    @Test
    fun `three exchanges recover pin and psk`() {
        val ap = FakeRegistrar(ourMac, apMac, pin = "12345670")
        // Exchange 1: probe — M4 material, first half.
        val probe = pump(ap, WpsEnrollee(ourMac, apMac, "Magenta-AP"))
        assertTrue("probe done, was $probe", probe is WpsEnrollee.Step.ProbeDone)
        val material = (probe as WpsEnrollee.Step.ProbeDone).material
        val first = WpsPixie.recoverHalf(material, material.rHash1, material.rSNonce1)
        assertEquals("1234", first)

        // Exchange 2: first half known — M6 material, second half.
        ap.rkp = WpsCrypto.dhKeyPair()
        val half = pump(ap, WpsEnrollee(ourMac, apMac, "Magenta-AP", knownFirstHalf = first))
        assertTrue("pin done, was $half", half is WpsEnrollee.Step.PinDone)
        assertEquals("12345670", (half as WpsEnrollee.Step.PinDone).pin)

        // Exchange 3: full pin — M8, the network key.
        ap.rkp = WpsCrypto.dhKeyPair()
        val done = pump(ap, WpsEnrollee(ourMac, apMac, "Magenta-AP", knownPin = "12345670"))
        assertTrue("finished, was $done", done is WpsEnrollee.Step.Finished)
        assertEquals("the-actual-wpa-psk", (done as WpsEnrollee.Step.Finished).psk)
        assertEquals("12345670", done.pin)
    }
}
