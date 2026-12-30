package com.whyfi.app.usbmon

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * WPS crypto (Pixie-Dust round): the key schedule around the DH shared
 * secret (KDK → AuthKey/KeyWrapKey/EMSK), the E-/R-Hash HMACs, the
 * 8-byte Authenticator, and the M8 Encrypted Settings unwrap that yields
 * the network key. Pure javax.crypto — pinned by WpsCryptoTest's
 * independent registrar side.
 */
object WpsCrypto {

    /** The WPS DH group (RFC 3526 group 5, 1536-bit MODP), generator 2. */
    val P = BigInteger(
        ("FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
            "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
            "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
            "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
            "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
            "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
            "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
            "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
            "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9" +
            "DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
            "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64").take(368) +
            "FFFFFFFFFFFFFFFF", 16)
    private const val G = 2
    private const val PRIVATE_BITS = 192
    private val random = SecureRandom()

    data class Keys(val authKey: ByteArray, val keyWrapKey: ByteArray, val emsk: ByteArray)

    // ---- DH ---------------------------------------------------------------

    data class DhKeyPair(val publicKey: ByteArray, val privateKey: ByteArray) {
        val publicKeyInt get() = BigInteger(1, publicKey)
        val privateKeyInt get() = BigInteger(1, privateKey)
    }

    fun dhKeyPair(): DhKeyPair {
        val priv = BigInteger(PRIVATE_BITS, random).setBit(PRIVATE_BITS - 1).setBit(0)
        val pub = BigInteger.valueOf(G.toLong()).modPow(priv, P)
        return DhKeyPair(pub.fixSize(192), priv.fixSize(24))
    }

    fun dhSecret(privateKey: ByteArray, peerPublic: ByteArray): ByteArray =
        dhSecret(BigInteger(1, privateKey), peerPublic)

    fun dhSecret(privateKey: BigInteger, peerPublic: ByteArray): ByteArray =
        BigInteger(1, peerPublic).modPow(privateKey, P).fixSize(192)

    /** Left-pad/trim to exactly [size] bytes, big-endian. */
    private fun BigInteger.fixSize(size: Int): ByteArray {
        val b = toByteArray()
        return when {
            b.size == size -> b
            b.size > size -> b.copyOfRange(b.size - size, b.size)
            else -> ByteArray(size - b.size) + b
        }
    }

    // ---- KDF / key schedule ------------------------------------------------

    /** HMAC-SHA256 counter KDF: counter || label || 0x00 || context || bitlen. */
    fun kdf(key: ByteArray, label: String, context: ByteArray, bytes: Int): ByteArray {
        var out = ByteArray(0)
        var i = 1
        val bits = bytes * 8
        while (out.size < bytes) {
            out += hmac256(key, byteArrayOf(i.toByte()) + label.toByteArray() + byteArrayOf(0) +
                context + byteArrayOf(((bits shr 8) and 0xff).toByte(), (bits and 0xff).toByte()))
            i++
        }
        return out.copyOf(bytes)
    }

    /** The WPS key schedule, shared by both roles. A = the ENROLLEE's
     *  material, B = the REGISTRAR's (that order is the KDF input's, so
     *  both sides derive the same keys); [privateKey] is the CALLER's own
     *  DH private exponent and [peerPub] the OTHER SIDE's public key. */
    fun deriveKeys(
        macA: ByteArray, macB: ByteArray, nonceA: ByteArray, nonceB: ByteArray,
        privateKey: BigInteger, peerPub: ByteArray, pubA: ByteArray, pubB: ByteArray,
    ): Keys {
        val z = dhSecret(privateKey, peerPub)
        val kdk = hmac256(z, sortedMacs(macA, macB) + nonceA + nonceB + pubA + pubB)
        val derived = kdf(kdk, "WFA Simple Config Key", nonceA + nonceB + pubA + pubB, 80)
        return Keys(derived.copyOf(32), derived.copyOfRange(32, 48), derived.copyOfRange(48, 80))
    }

    private fun sortedMacs(a: ByteArray, b: ByteArray): ByteArray =
        if (compareUnsigned(a, b) < 0) a + b else b + a

    // ---- hashes / authenticator ---------------------------------------------

    fun eHash1(keys: Keys, eSNonce1: ByteArray, psk1: ByteArray,
               ourPublic: ByteArray, peerPublic: ByteArray, z: ByteArray): ByteArray =
        hmac256(keys.authKey, eSNonce1 + psk1 + ourPublic + peerPublic + z)

    fun eHash2(keys: Keys, eSNonce2: ByteArray, psk2: ByteArray,
               ourPublic: ByteArray, peerPublic: ByteArray, z: ByteArray): ByteArray =
        hmac256(keys.authKey, eSNonce2 + psk2 + ourPublic + peerPublic + z)

    fun rHashVerify(keys: Keys, rHash: ByteArray, rSNonce: ByteArray, pskHalf: ByteArray,
                   ourPublic: ByteArray, peerPublic: ByteArray, z: ByteArray): Boolean =
        java.security.MessageDigest.isEqual(
            rHash, hmac256(keys.authKey, rSNonce + pskHalf + ourPublic + peerPublic + z))

    fun authenticator(keys: Keys, body: ByteArray): ByteArray =
        hmac256(keys.authKey, body).copyOf(8)

    /** The KeyWrapAuthenticator over decrypted content (before re-wrapping). */
    fun keyWrapAuth(keys: Keys, content: ByteArray): ByteArray =
        hmac256(keys.keyWrapKey, content).copyOf(8)

    // ---- M8 Encrypted Settings ------------------------------------------------

    /** AES-CBC decrypt (IV 0x10×16, WPS's chosen IV) → the settings TLVs. */
    fun unwrapEncryptedSettings(keys: Keys, encrypted: ByteArray): ByteArray? {
        if (encrypted.size % 16 != 0 || encrypted.isEmpty()) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.keyWrapKey, "AES"),
                IvParameterSpec(ByteArray(16) { 0x10 }))
            val plain = cipher.doFinal(encrypted)
            // WPS padding: the LAST byte says how many pad bytes there are
            // (hostapd's rule) — strip them, the rest is the TLV stream.
            val pad = plain.last().toInt() and 0xff
            if (pad <= 0 || pad >= plain.size) return@runCatching plain
            plain.copyOfRange(0, plain.size - pad)
        }.getOrNull()
    }

    fun wrapEncryptedSettings(keys: Keys, settings: ByteArray): ByteArray {
        val padLen = 16 - (settings.size % 16)
        val padded = settings + ByteArray(padLen) { (padLen - 1).toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.keyWrapKey, "AES"),
            IvParameterSpec(ByteArray(16) { 0x10 }))
        return cipher.doFinal(padded)
    }

    // ---- helpers ---------------------------------------------------------------

    fun hmac256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val x = a[i].toInt() and 0xff
            val y = b[i].toInt() and 0xff
            if (x != y) return x - y
        }
        return a.size - b.size
    }
}
