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

        fun m8(ourM7: ByteArray, pskText: String = "the-actual-wpa-psk"): ByteArray {
            val k = keys!!
            val psk = pskText.toByteArray()
            val body = Wps.buildTlvs(mapOf(
                Wps.TLV_MSG_TYPE to byteArrayOf(Wps.MSG_TYPE_M8.toByte()),
                Wps.TLV_ENC_SETTINGS to WpsCrypto.wrapEncryptedSettings(k,
                    byteArrayOf(0x10, 0x27, 0, psk.size.toByte()) + psk),
            ))
            // Authenticator over our M7 and the M8 body (no auth TLV in it).
            val auth = WpsCrypto.hmac256(k.authKey, ourM7 + body).copyOf(8)
            return request(Wps.WSC_MSG, body + Wps.buildTlvs(mapOf(
                Wps.TLV_AUTHENTICATOR to auth)))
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
                    var m7Raw: ByteArray? = null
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
                            Wps.MSG_TYPE_M7 -> { sawM7 = true; m7Raw = payload }
                        }
                    }
                    step = enrollee.onFrame(
                        when {
                            sawM1 -> reply!!
                            sawM3 -> ap.m4()
                            sawM5 -> ap.m6()
sawM7 -> ap.m8(m7Raw!!)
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

        // A rogue M8 (wrong authenticator) fails closed — the PSK is not
        // taken from an AP that cannot prove the exchange (review).
        val ap2 = FakeRegistrar(ourMac, apMac, pin = "12345670")
        var rogueStep: WpsEnrollee.Step = WpsEnrollee(ourMac, apMac, "Magenta-AP", knownPin = "12345670").start()
        // Drive to the M8 by hand with a bad authenticator.
        val e3 = WpsEnrollee(ourMac, apMac, "Magenta-AP", knownPin = "12345670")
        rogueStep = e3.start()
        var m1r: ByteArray? = null
        var m3r: ByteArray? = null
        var m5r: ByteArray? = null
        var m7r: ByteArray? = null
        var guard2 = 0
        while (rogueStep is WpsEnrollee.Step.Send && guard2++ < 40) {
            var reply: ByteArray? = null
            for (f in (rogueStep as WpsEnrollee.Step.Send).frames) {
                val eap = Wps.parseEapolEap(f) ?: continue
                if (eap.type != Wps.EAP_EXPANDED) continue
                val (op, payload) = Wps.parseWscExpanded(eap.data) ?: continue
                if (op != Wps.WSC_MSG) continue
                when (Wps.parseTlvs(payload)!![Wps.TLV_MSG_TYPE]?.get(0)?.toInt()) {
                    Wps.MSG_TYPE_M1 -> { ap2.enrolleePub = Wps.parseTlvs(payload)!![Wps.TLV_PUBLIC_KEY]!!; reply = ap2.onM1(payload); m1r = payload }
                    Wps.MSG_TYPE_M3 -> m3r = payload
                    Wps.MSG_TYPE_M5 -> m5r = payload
                    Wps.MSG_TYPE_M7 -> m7r = payload
                }
            }
            rogueStep = e3.onFrame(
                when {
                    m1r != null && m3r == null -> reply!!
                    m3r != null && m5r == null -> ap2.m4()
                    m5r != null && m7r == null -> ap2.m6()
                    m7r != null -> {
                        // The rogue M8: a lying PSK with a bad authenticator.
                        ap2.request(Wps.WSC_MSG, Wps.buildTlvs(mapOf(
                            Wps.TLV_MSG_TYPE to byteArrayOf(Wps.MSG_TYPE_M8.toByte()),
                            Wps.TLV_ENC_SETTINGS to WpsCrypto.wrapEncryptedSettings(ap2.keys!!,
                                byteArrayOf(0x10, 0x27, 0, 5) + "rogue".toByteArray()),
                            Wps.TLV_AUTHENTICATOR to ByteArray(8) { 7 },
                        )))
                    }
                    else -> ap2.request(Wps.WSC_START)
                },
            )
        }
        assertTrue("rogue M8 fails closed, was $rogueStep", rogueStep is WpsEnrollee.Step.Failed)

        // A lying M4 in the HALF-KNOWN run fails closed too (review): the
        // registrar that cannot prove the first half must not reach M6.
        val apLiar = FakeRegistrar(ourMac, apMac, pin = "99999995")
        val halfRun = WpsEnrollee(ourMac, apMac, "Magenta-AP", knownFirstHalf = "1234")
        var ls: WpsEnrollee.Step = halfRun.start()
        var l1: ByteArray? = null
        var l3: ByteArray? = null
        var guardL = 0
        while (ls is WpsEnrollee.Step.Send && guardL++ < 40) {
            var reply: ByteArray? = null
            for (f in (ls as WpsEnrollee.Step.Send).frames) {
                val eap = Wps.parseEapolEap(f) ?: continue
                if (eap.type != Wps.EAP_EXPANDED) continue
                val (op, payload) = Wps.parseWscExpanded(eap.data) ?: continue
                if (op != Wps.WSC_MSG) continue
                when (Wps.parseTlvs(payload)!![Wps.TLV_MSG_TYPE]?.get(0)?.toInt()) {
                    Wps.MSG_TYPE_M1 -> { apLiar.enrolleePub = Wps.parseTlvs(payload)!![Wps.TLV_PUBLIC_KEY]!!; reply = apLiar.onM1(payload); l1 = payload }
                    Wps.MSG_TYPE_M3 -> l3 = payload
                }
            }
            ls = halfRun.onFrame(
                when {
                    l3 != null -> apLiar.m4()   // hash over the LIAR's pin
                    l1 != null -> reply!!
                    else -> apLiar.request(Wps.WSC_START)
                },
            )
        }
        assertTrue("lying M4 fails closed in half-known run, was $ls", ls is WpsEnrollee.Step.Failed)

        // Out-of-order: a fresh enrollee ignores an unsolicited M8.
        val fresh = WpsEnrollee(ourMac, apMac, "Magenta-AP")
        fresh.start()
        val unsolicited = ap2.request(Wps.WSC_MSG, Wps.buildTlvs(mapOf(
            Wps.TLV_MSG_TYPE to byteArrayOf(Wps.MSG_TYPE_M8.toByte()),
            Wps.TLV_ENC_SETTINGS to ByteArray(16),
        )))
        val ooo = fresh.onFrame(unsolicited)
        assertTrue("out-of-order M8 not finished, was $ooo", ooo !is WpsEnrollee.Step.Finished)
    }
}
