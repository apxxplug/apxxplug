package io.github.apxxplug.remote

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import org.json.JSONObject

/**
 * Owner signatures. Each room has its own ECDSA P-256 key pair and the room id is the hash of the public
 * key, so a new link is a new identity: two rooms of the same owner cannot be linked.
 *
 * Signed message: {"d": "<JSON text>", "pk": "<public key>", "sig": "<signature>"}, signature over
 * "<topic>\n<d>". A reader checks that the public key hashes to the room id, then the signature.
 * Everyone with the room key can still write to the topics, but nobody can pass for the owner.
 * The web page does the same with WebCrypto: raw 65-byte public key, raw 64-byte r||s signature.
 */
object Envelope {
    class Owner(val private: PrivateKey, val publicRaw: ByteArray) {
        val roomId get() = roomIdOf(publicRaw)
        /** Keep across restarts: same room, same link. */
        fun save(): String = b64.encodeToString(private.encoded) + "." + b64.encodeToString(publicRaw)
    }

    private val b64 = Base64.getUrlEncoder().withoutPadding()
    private val unb64 = Base64.getUrlDecoder()
    private val params: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun newOwner(): Owner {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val w = (kp.public as ECPublicKey).w
        return Owner(kp.private, byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY))
    }

    fun load(saved: String?): Owner? = try {
        val (priv, pub) = saved!!.split('.')
        Owner(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(unb64.decode(priv))), unb64.decode(pub))
    } catch (e: Exception) {
        null
    }

    /** First 12 bytes of SHA-256(public key), base64url: 16 characters. */
    fun roomIdOf(publicRaw: ByteArray): String =
        b64.encodeToString(MessageDigest.getInstance("SHA-256").digest(publicRaw).copyOf(12))

    fun sign(owner: Owner, topic: String, data: JSONObject): JSONObject {
        val d = data.toString()
        val s = Signature.getInstance("SHA256withECDSA").apply { initSign(owner.private); update("$topic\n$d".toByteArray()) }
        return JSONObject().put("d", d).put("pk", b64.encodeToString(owner.publicRaw)).put("sig", b64.encodeToString(derToRaw(s.sign())))
    }

    /** The data, or null when the message is not from the owner of [roomId]. */
    fun open(roomId: String, topic: String, msg: JSONObject): JSONObject? =
        verify(topic, msg)?.takeIf { it.first == roomId }?.second

    /**
     * Signer id (hash of the public key) and data, or null when the signature does not check. Controllers sign
     * their commands this way with a key made for each join, so nobody can send in their name (no fake "bye").
     */
    fun verify(topic: String, msg: JSONObject): Pair<String, JSONObject>? = try {
        val d = msg.getString("d")
        val pub = unb64.decode(msg.getString("pk"))
        val sig = unb64.decode(msg.getString("sig"))
        if (pub.size != 65 || pub[0].toInt() != 4 || sig.size != 64) null
        else {
            val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(
                ECPoint(BigInteger(1, pub.copyOfRange(1, 33)), BigInteger(1, pub.copyOfRange(33, 65))), params))
            val v = Signature.getInstance("SHA256withECDSA").apply { initVerify(key); update("$topic\n$d".toByteArray()) }
            if (v.verify(rawToDer(sig))) roomIdOf(pub) to JSONObject(d) else null
        }
    } catch (e: Throwable) { // Throwable: deeply nested JSON from anyone overflows the stack
        null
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
