package io.github.apxxplug.remote

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The primitives of the room protocol (docs/PROTOCOL.md, Keys and Envelope). P-256 keys go on the wire as raw
 * uncompressed points (65 bytes) and signatures as raw r||s (64 bytes), like WebCrypto.
 */
object Crypto {
    val rng = SecureRandom()
    private val b64e = Base64.getUrlEncoder().withoutPadding()
    private val b64d = Base64.getUrlDecoder()
    private val curve: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }
    /** Padded plaintext sizes: a body takes the smallest that fits 2 + its length. */
    val BUCKETS = intArrayOf(256, 1024, 4096, 16384)

    fun random(n: Int) = ByteArray(n).also(rng::nextBytes)
    fun b64(b: ByteArray): String = b64e.encodeToString(b)
    /** Null when not base64url. */
    fun unb64(s: String): ByteArray? = try { b64d.decode(s) } catch (_: IllegalArgumentException) { null }
    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    /** HKDF-SHA256 (RFC 5869), up to 255 blocks. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        fun mac(key: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val prk = mac(salt).doFinal(ikm)
        var t = ByteArray(0)
        var out = ByteArray(0)
        var i = 1
        while (out.size < len) { t = mac(prk).doFinal(t + info + i++.toByte()); out += t }
        return out.copyOf(len)
    }

    fun pbkdf2(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val nfc = Normalizer.normalize(password, Normalizer.Form.NFC)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(nfc.toCharArray(), salt, iterations, 256)).encoded
    }

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun raw(key: PublicKey): ByteArray = (key as ECPublicKey).w.let { byteArrayOf(4) + fixed(it.affineX) + fixed(it.affineY) }

    /** A raw point, checked to be on the curve: an off-curve point given to ECDH can leak the private key. */
    fun publicKey(raw: ByteArray): PublicKey? {
        if (raw.size != 65 || raw[0].toInt() != 4) return null
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val p = (curve.curve.field as ECFieldFp).p
        if (x >= p || y >= p || y.multiply(y).subtract(x.pow(3).add(curve.curve.a.multiply(x)).add(curve.curve.b)).mod(p).signum() != 0) return null
        return try { KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), curve)) } catch (_: Exception) { null }
    }

    /** ECDH: the X coordinate of the shared point, 32 bytes (WebCrypto deriveBits 256). Null for a bad key. */
    fun ecdh(private: PrivateKey, peerRaw: ByteArray): ByteArray? {
        val peer = publicKey(peerRaw) ?: return null
        return try { KeyAgreement.getInstance("ECDH").apply { init(private); doPhase(peer, true) }.generateSecret() } catch (_: Exception) { null }
    }

    fun sign(private: PrivateKey, msg: ByteArray): ByteArray =
        derToRaw(Signature.getInstance("SHA256withECDSA").apply { initSign(private); update(msg) }.sign())

    fun verify(publicRaw: ByteArray, msg: ByteArray, sig: ByteArray): Boolean {
        if (sig.size != 64) return false
        val key = publicKey(publicRaw) ?: return false
        return try { Signature.getInstance("SHA256withECDSA").apply { initVerify(key); update(msg) }.verify(rawToDer(sig)) } catch (_: Exception) { false }
    }

    /** IV || AES-256-GCM(key, IV, AAD = topic, len || body || zeros up to the bucket). Null when the body is too big. */
    fun seal(key: ByteArray, topic: String, body: ByteArray, iv: ByteArray = random(12)): ByteArray? {
        val bucket = BUCKETS.firstOrNull { 2 + body.size <= it } ?: return null
        val p = ByteArray(bucket)
        p[0] = (body.size shr 8).toByte(); p[1] = body.size.toByte()
        body.copyInto(p, 2)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(topic.toByteArray())
        return iv + c.doFinal(p)
    }

    /** The body, or null: wrong size, wrong key or topic, tampered, or a length that does not fit. */
    fun open(key: ByteArray, topic: String, payload: ByteArray): ByteArray? {
        if (BUCKETS.none { payload.size == 12 + it + 16 }) return null
        val p = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, payload, 0, 12))
            c.updateAAD(topic.toByteArray())
            c.doFinal(payload, 12, payload.size - 12)
        } catch (_: Exception) { return null }
        val len = ((p[0].toInt() and 0xFF) shl 8) or (p[1].toInt() and 0xFF)
        return if (2 + len > p.size) null else p.copyOfRange(2, 2 + len)
    }

    private fun fixed(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    /** Java signs in DER, WebCrypto in raw r||s. */
    internal fun derToRaw(der: ByteArray): ByteArray {
        var i = 2
        if (der[1].toInt() and 0x80 != 0) i += der[1].toInt() and 0x7F
        val rLen = der[i + 1].toInt(); val r = der.copyOfRange(i + 2, i + 2 + rLen); i += 2 + rLen
        val sLen = der[i + 1].toInt(); val s = der.copyOfRange(i + 2, i + 2 + sLen)
        return fixed(BigInteger(1, r)) + fixed(BigInteger(1, s))
    }

    internal fun rawToDer(raw: ByteArray): ByteArray {
        fun int(b: ByteArray): ByteArray {
            val v = BigInteger(1, b).toByteArray() // minimal two's complement, leading 0 if the top bit is set
            return byteArrayOf(2, v.size.toByte()) + v
        }
        val body = int(raw.copyOfRange(0, 32)) + int(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}

/** An ECDSA P-256 key pair: the owner's room key, or a controller's key for one join. [id] = first 12 bytes of SHA-256(public key). */
class Signer(val private: PrivateKey, val publicRaw: ByteArray) {
    val id = idOf(publicRaw)

    fun sign(msg: ByteArray) = Crypto.sign(private, msg)

    /** Kept across restarts by the owner: same room, same link. */
    fun save(): String = Crypto.b64(private.encoded) + "." + Crypto.b64(publicRaw)

    companion object {
        fun new() = Crypto.newKeyPair().let { Signer(it.private, Crypto.raw(it.public)) }

        fun load(saved: String?): Signer? = try {
            val (priv, pub) = saved!!.split('.')
            Signer(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Crypto.unb64(priv))), Crypto.unb64(pub)!!)
        } catch (_: Exception) {
            null
        }

        fun idOf(publicRaw: ByteArray) = Crypto.b64(Crypto.sha256(publicRaw).copyOf(12))
    }
}
