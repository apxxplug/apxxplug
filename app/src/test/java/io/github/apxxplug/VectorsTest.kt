package io.github.apxxplug

import io.github.apxxplug.remote.Crypto
import io.github.apxxplug.remote.Room
import io.github.apxxplug.remote.Signer
import io.github.apxxplug.remote.Wire
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.Shape
import io.github.apxxplug.toy.Swell
import java.io.File
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-implementation vectors in docs/protocol-vectors.json, all from fixed keys and IVs, for the web page's
 * tools/vectors.mjs. Bytes are base64url unless a field ends in _hex. ECDSA is randomized, so signatures already in
 * the file are kept when they still verify. Fails when the file is out of date; APXX_WRITE_VECTORS=1 rewrites it.
 */
class VectorsTest {
    private val file = File("../docs/protocol-vectors.json")
    private val curve = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    private fun sha(s: String) = Crypto.sha256(s.toByteArray())
    private fun b64(b: ByteArray) = Crypto.b64(b)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** A key pair from a fixed scalar: test-only point multiplication (affine, not constant time). */
    private class Fixed(val d: BigInteger, val priv: java.security.PrivateKey, val pub: ByteArray)

    private fun fixed(label: String): Fixed {
        val d = BigInteger(1, sha(label)).mod(curve.order)
        val p = (curve.curve.field as ECFieldFp).p
        val a = curve.curve.a
        fun add(x1: BigInteger?, y1: BigInteger?, x2: BigInteger, y2: BigInteger): Pair<BigInteger, BigInteger> {
            if (x1 == null || y1 == null) return x2 to y2
            val l = if (x1 == x2 && y1 == y2) x1.pow(2).multiply(BigInteger.valueOf(3)).add(a).multiply(y1.shiftLeft(1).modInverse(p))
            else y2.subtract(y1).multiply(x2.subtract(x1).modInverse(p))
            val x3 = l.pow(2).subtract(x1).subtract(x2).mod(p)
            return x3 to l.multiply(x1.subtract(x3)).subtract(y1).mod(p)
        }
        var rx: BigInteger? = null; var ry: BigInteger? = null
        var qx = curve.generator.affineX; var qy = curve.generator.affineY
        for (i in 0 until d.bitLength()) {
            if (d.testBit(i)) add(rx, ry, qx, qy).let { rx = it.first; ry = it.second }
            add(qx, qy, qx, qy).let { qx = it.first; qy = it.second }
        }
        fun f(n: BigInteger) = n.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
        val priv = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(d, curve))
        return Fixed(d, priv, byteArrayOf(4) + f(rx!!) + f(ry!!))
    }

    /** A signed body: the one already in the file when it still verifies for the same data and key, else a new signature. */
    private fun signed(old: JSONObject?, topic: String, key: Fixed, d: String): String {
        old?.optJSONArray("signed").objects().forEach { c ->
            val body = c.optString("body")
            val j = Wire.parse(body) ?: return@forEach
            if (c.optString("topic") == topic && j.optString("d") == d && j.optString("pk") == b64(key.pub) &&
                Wire.openSigned(topic, body.toByteArray()) != null) return body
        }
        return "{\"d\":${JSONObject.quote(d)},\"pk\":\"${b64(key.pub)}\",\"sig\":\"${b64(Crypto.sign(key.priv, "$topic\n$d".toByteArray()))}\"}"
    }

    private fun json(v: Any?): String = when (v) {
        null -> "null"
        is String -> JSONObject.quote(v)
        is Map<*, *> -> v.entries.joinToString(", ", "{", "}") { "${json(it.key)}: ${json(it.value)}" }
        is List<*> -> v.joinToString(", ", "[", "]") { json(it) }
        else -> v.toString()
    }

    private fun build(old: JSONObject?): String {
        val owner = fixed("apxxplug vectors owner")
        val room = Signer.idOf(owner.pub)
        val k = b64(sha("apxxplug vectors k"))
        val r = Room.open(room, k)
        val runKey = fixed("apxxplug vectors run")
        val run = b64(sha("apxxplug vectors run id").copyOf(12))
        val me = fixed("apxxplug vectors controller")
        val meId = Signer.idOf(me.pub)
        val z = Crypto.ecdh(me.priv, runKey.pub)!!
        assertArrayEquals(z, Crypto.ecdh(runKey.priv, me.pub)) // both sides get the same secret
        val pk = r.pairKey(run, z)
        fun iv(n: Int) = sha("apxxplug vectors iv $n").copyOf(12)

        val info = """{"t":"info","run":"$run","n":1,"v":1,"caps":["chat","out"],"name":"Lunar Pixel 73","desc":"","ek":"${b64(runKey.pub)}","max":4,""" +
            """"presets":[],"toys":[{"id":"apxx","name":"APxx","kind":"ap81","cap":1,"features":[{"i":0,"out":"vibrate","steps":100,"range":[0,100]}],"inputs":[]}]}"""
        val signedInfo = signed(old, r.o, owner, info)
        val hello = """{"t":"hello","seq":1,"run":"$run","want":true,"name":"Ola"}"""
        val signedHello = signed(old, r.c, me, hello)
        val entry = """{"t":"entry","name":"Lunar Pixel 73","desc":"","at":1765000000,"k":"$k"}"""
        val signedEntry = signed(old, r.listTopic, owner, entry)
        val set = """{"t":"set","seq":2,"toy":"apxx","level":0.6,"speed":1,"preset":2}"""

        fun seal(key: ByteArray, topic: String, body: ByteArray, ivn: Int, asHex: Boolean = false): Map<String, Any?> {
            val payload = Crypto.seal(key, topic, body, iv(ivn))!!
            assertArrayEquals(body, Crypto.open(key, topic, payload))
            return linkedMapOf("key" to b64(key), "topic" to topic, "iv" to b64(iv(ivn)),
                (if (asHex) "body_hex" else "body") to (if (asHex) hex(body) else String(body)), "payload" to b64(payload))
        }
        val pwRoom = room
        val pw1 = "correct horse battery staple"
        val pw2 = "Zażółć gęślą"
        fun link(t: String, l: Map<String, Any?>?) = linkedMapOf("text" to t, "link" to l)
        fun lk(key: String?, b: List<String>) = linkedMapOf("r" to room, "k" to key, "pw" to (key == null), "b" to b)
        val bq = "wss%3A%2F%2Fmy.broker.example%3A8084%2Fmqtt"
        val links = listOf(
            link("https://apxxplug.github.io/app#r=$room&k=$k", lk(k, emptyList())),
            link("apxxplug://join#r=$room&p&b=$bq&b=ws%3A%2F%2F10.0.0.2%2Fmqtt", lk(null, listOf("wss://my.broker.example:8084/mqtt", "ws://10.0.0.2/mqtt"))),
            link("#r=$room&k=$k&b=$bq", lk(k, listOf("wss://my.broker.example:8084/mqtt"))),
            link("https://apxxplug.github.io/app#r=$room&k=$k&p", null),
            link("https://apxxplug.github.io/app#r=$room", null),
            link("https://apxxplug.github.io/app#r=$room&k=short", null),
            link("https://apxxplug.github.io/app#r=$room&p&b=http%3A%2F%2Fx", null),
            link("https://apxxplug.github.io/app#r=$room&p" + "&b=$bq".repeat(9), null),
        )
        for (c in links) { // the app reads them the same way
            val l = Wire.parseLink(c["text"] as String)
            val want = c["link"] as Map<*, *>?
            assertEquals(c["text"] as String, want?.let { listOf(it["r"], it["k"], it["b"]) }, l?.let { listOf(it.room, it.key, it.brokers) })
        }
        val patterns = listOf(
            PatternSpec(shape = Shape.SINE, period = 4.0, low = 0.2) to 1.3,
            PatternSpec(shape = Shape.SQUARE, period = 1.0, duty = 0.3) to 2.25,
            PatternSpec(shape = Shape.STAIRS, period = 8.0, steps = 4) to 5.0,
            PatternSpec(shape = Shape.HEARTBEAT, period = 1.0, low = 0.1) to 0.37,
            PatternSpec(shape = Shape.RANDOM_SMOOTH, period = 1.5, low = 0.1) to 7.77,
            PatternSpec(shape = Shape.RANDOM_STEP, period = 0.7) to 12.3,
            PatternSpec(shape = Shape.SINE, period = 1.5, low = 0.15, high = 0.45, envelope = Swell.RANDOM, envelopePeriod = 15.0, jitter = 0.3) to 42.5,
            PatternSpec(shape = Shape.TRIANGLE, period = 2.0, envelope = Swell.BUILD, envelopePeriod = 60.0, depth = 0.85) to 31.0,
        ).map { (p, t) ->
            val j = p.toJson()
            linkedMapOf("pattern" to linkedMapOf<String, Any?>(*listOf("name", "shape", "period", "low", "high", "duty", "steps", "envelope", "envelopePeriod", "depth", "jitter")
                .map { it to j.get(it) }.toTypedArray()), "t" to t, "v" to p.at(t))
        }
        val groups = linkedMapOf<String, List<Map<String, Any?>>>(
            "room_keys" to listOf(linkedMapOf("K" to k, "room" to room, "ek" to b64(r.seal), "O" to r.o, "C" to r.c)),
            "password" to listOf(
                linkedMapOf("password" to pw1, "room" to pwRoom, "K" to b64(Room.password(pwRoom, pw1).key), "rounds" to Room.PBKDF2_ROUNDS),
                linkedMapOf("password" to pw2, "room" to pwRoom, "K" to b64(Room.password(pwRoom, pw2, 1000).key), "rounds" to 1000),
            ),
            "pair" to listOf(linkedMapOf("d" to b64(me.d.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }),
                "pk" to b64(me.pub), "ek" to b64(runKey.pub), "room" to room, "run" to run, "PK" to b64(pk), "id" to meId)),
            "seal" to listOf(
                seal(r.seal, r.o, signedInfo.toByteArray(), 1),
                seal(pk, r.c, set.toByteArray(), 2),
                seal(r.seal, r.c, signedHello.toByteArray(), 3),
                seal(r.seal, r.o, ByteArray(254) { it.toByte() }, 4, asHex = true),
                seal(r.seal, r.o, ByteArray(255) { it.toByte() }, 5, asHex = true),
            ),
            "signed" to listOf(
                linkedMapOf("topic" to r.o, "body" to signedInfo, "id" to room),
                linkedMapOf("topic" to r.c, "body" to signedHello, "id" to meId),
                linkedMapOf("topic" to r.listTopic, "body" to signedEntry, "id" to room),
            ),
            "links" to links,
            "patterns" to patterns,
        )
        assertEquals(room, Wire.openSigned(r.o, signedInfo.toByteArray())!!.id)
        assertEquals(meId, Wire.openSigned(r.c, signedHello.toByteArray())!!.id)
        assertTrue(Wire.parseList(room, signedEntry.toByteArray(), 1765000000) != null)
        return groups.entries.joinToString(",\n", "{\n", "\n}\n") { (name, cases) ->
            "  ${json(name)}: [\n" + cases.joinToString(",\n") { "    " + json(it) } + "\n  ]"
        }
    }

    @Test
    fun vectorsFileIsCurrent() {
        val old = if (file.exists()) file.readText().replace("\r\n", "\n") else null
        val now = build(old?.let { JSONObject(it) })
        if (System.getenv("APXX_WRITE_VECTORS") == "1") { file.writeText(now); return }
        assertEquals("docs/protocol-vectors.json is out of date: run the tests with APXX_WRITE_VECTORS=1", old, now)
    }
}
