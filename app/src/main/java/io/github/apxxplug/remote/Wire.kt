package io.github.apxxplug.remote

import io.github.apxxplug.num
import io.github.apxxplug.objects
import io.github.apxxplug.strings
import io.github.apxxplug.toy.PatternSpec
import java.net.URLDecoder
import kotlin.math.abs
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/** One room's keys and topics, derived from its id and `K` (docs/PROTOCOL.md, Keys). [linkKey] = `k` of an open room, null with a password. */
class Room(val id: String, val key: ByteArray, val linkKey: String?) {
    private val salt = Crypto.unb64(id)!!
    /** `EK`: owner messages and hellos. */
    val seal = Crypto.hkdf(key, salt, "apxxplug v1 seal".toByteArray(), 32)
    /** Topic O: owner to everyone. */
    val o = Crypto.b64(Crypto.hkdf(key, salt, "apxxplug v1 topic o".toByteArray(), 12))
    /** Topic C: controllers to the owner. */
    val c = Crypto.b64(Crypto.hkdf(key, salt, "apxxplug v1 topic c".toByteArray(), 12))
    val listTopic get() = Wire.LIST + id

    /** `PK` of one controller in [run], from the ECDH secret [z]. */
    fun pairKey(run: String, z: ByteArray) = Crypto.hkdf(z, salt + Crypto.unb64(run)!!, "apxxplug v1 pair".toByteArray(), 32)

    companion object {
        const val PBKDF2_ROUNDS = 600_000

        fun open(id: String, k: String) = Room(id, Crypto.unb64(k)!!, k)

        /** Slow (PBKDF2): not on the main thread. */
        fun password(id: String, password: String, rounds: Int = PBKDF2_ROUNDS) =
            Room(id, Crypto.pbkdf2(password, "apxxplug v1 pw".toByteArray() + Crypto.unb64(id)!!, rounds), null)
    }
}

/** A room link: [key] = `k` of an open room, null for a password room. [brokers] empty = the default servers. */
data class Link(val room: String, val key: String?, val brokers: List<String>)

/** A public list entry. */
class Listing(val link: Link, val name: String, val desc: String, val at: Long)

/** A toy as the owner's info describes it. */
class ToyInfo(val id: String, val name: String, val kind: String, val cap: Double)

class Info(val name: String, val desc: String, val ek: String, val max: Int, val presets: List<PatternSpec>, val toys: List<ToyInfo>)

/** A present controller: [ack] = seq of the last set or read the owner processed from it. */
class Ctl(val id: String, val name: String, val ack: Long)

/** A toy's state; [at] = when it came (elapsedRealtime), for local rendering. */
class ToyState(
    val id: String, val on: Boolean, val src: String, val by: String, val level: Double, val speed: Double,
    val pattern: PatternSpec, val ph: Double, val out: List<Double>, val at: Long,
) {
    /** Output 0..1 now, rendered from the pattern and its phase anchor like the owner plays it. */
    fun render(now: Long): Double = when {
        !on -> 0.0
        out.isNotEmpty() -> out.maxOf { abs(it) }
        else -> level * pattern.at(ph + speed * (now - at) / 1000.0)
    }
}

class State(val ctl: List<Ctl>, val toys: List<ToyState>)

/** Pure protocol code: signed bodies, links, the public list, text rules, and reading what the owner sends. */
object Wire {
    const val VERSION = 1
    const val LIST = "pl/1/"
    const val ASK = "pl/1/ask"
    val DEFAULT_BROKERS = listOf("wss://broker.hivemq.com:8884/mqtt", "wss://broker.emqx.io:8084/mqtt")
    /** Own servers in a link, list entry or the settings. */
    const val MAX_SERVERS = 8
    const val MAX_CHAT = 300
    const val MAX_NAME = 32
    const val MAX_DESC = 300
    /** Room limit and the most controllers in a state. */
    const val MAX_CTL = 32
    const val MAX_TOYS = 16
    const val MAX_PRESETS = 32
    /** Public list messages above this are dropped. */
    const val MAX_LIST_MESSAGE = 2048
    private val ID = Regex("[A-Za-z0-9_-]{16}")
    private val KEY = Regex("[A-Za-z0-9_-]{43}")
    private val TOY_ID = Regex("[A-Za-z0-9._-]{1,32}")
    private val BROKER = Regex("wss?://[^\\s#\"<>\\\\]{1,200}")

    fun isId(s: String) = ID.matches(s)
    fun isBroker(url: String) = BROKER.matches(url)
    fun hostOf(url: String) = url.substringAfter("://").substringBefore('/').substringBefore(':')

    // ---- text ----

    /** At most [n] code points. */
    fun cut(s: String, n: Int): String = if (s.codePointCount(0, s.length) <= n) s else s.substring(0, s.offsetByCodePoints(0, n))

    /** Chat text: one line, control characters and whitespace runs become one space; empty = nothing to send. */
    fun line(s: String, max: Int = MAX_CHAT) = cut(s.replace(Regex("[\\s\\p{Z}\\p{Cc}]+"), " ").trim(), max).trim()

    /** A name: control characters removed, whitespace runs one space, at most 32, empty becomes Guest. */
    fun name(s: String) = cut(s.replace(Regex("\\p{Cc}"), "").replace(Regex("[\\s\\p{Z}]+"), " ").trim(), MAX_NAME).trim().ifEmpty { "Guest" }

    /** [name], or with " 2", " 3" … when [taken] has it already, ignoring case. */
    fun unique(name: String, taken: Collection<String>): String {
        val used = taken.map { it.lowercase() }.toSet()
        if (name.lowercase() !in used) return name
        var k = 2
        while (true) {
            val suffix = " ${k++}"
            val n = cut(name, MAX_NAME - suffix.length).trimEnd() + suffix
            if (n.lowercase() !in used) return n
        }
    }

    // ---- JSON ----

    /** JSON object text with nesting depth at most 8, else null (deep nesting overflows a recursive parser). */
    fun parse(text: String): JSONObject? {
        var depth = 0; var inString = false; var escape = false
        for (ch in text) {
            if (inString) { if (escape) escape = false else if (ch == '\\') escape = true else if (ch == '"') inString = false; continue }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> if (++depth > 8) return null
                '}', ']' -> depth--
            }
        }
        return try { JSONObject(text) } catch (_: Exception) { null }
    }

    fun parse(bytes: ByteArray) = parse(String(bytes, Charsets.UTF_8))

    /** `{"d", "pk", "sig"}`, signature over topic || 0x0A || d. */
    fun signed(signer: Signer, topic: String, data: JSONObject): ByteArray {
        val d = data.toString()
        return JSONObject().put("d", d).put("pk", Crypto.b64(signer.publicRaw))
            .put("sig", Crypto.b64(signer.sign("$topic\n$d".toByteArray()))).toString().toByteArray()
    }

    /** A signed body that checks: signer id, its public key, and the data. */
    class Signed(val id: String, val pk: ByteArray, val data: JSONObject)

    /** Null when anything does not check. */
    fun openSigned(topic: String, body: ByteArray): Signed? {
        val j = parse(body) ?: return null
        val d = j.opt("d") as? String ?: return null
        val pk = (j.opt("pk") as? String)?.let(Crypto::unb64) ?: return null
        val sig = (j.opt("sig") as? String)?.let(Crypto::unb64) ?: return null
        if (!Crypto.verify(pk, "$topic\n$d".toByteArray(), sig)) return null
        return Signed(Signer.idOf(pk), pk, parse(d) ?: return null)
    }

    // ---- links ----

    /** Link for controllers: `#r=&k=` or `#r=&p`, then the owner's own servers in order, one `b` each. */
    fun link(page: String, room: Room, brokers: List<String>): String = buildString {
        append(page).append("#r=").append(room.id)
        if (room.linkKey != null) append("&k=").append(room.linkKey) else append("&p")
        for (b in brokers) append("&b=").append(URLEncoder.encode(b, "UTF-8"))
    }

    /** Any text whose fragment is a room link, whatever the scheme and host, or just the fragment. */
    fun parseLink(text: String): Link? {
        val parts = text.trim().substringAfter('#', "").split('&')
        val m = try {
            parts.filter { '=' in it }.map { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        } catch (_: IllegalArgumentException) { return null } // a stray % from a mangled link
        val r = m.firstOrNull { it.first == "r" }?.second?.takeIf(::isId) ?: return null
        val k = m.firstOrNull { it.first == "k" }?.second
        val p = "p" in parts
        if (p == (k != null) || (k != null && !KEY.matches(k))) return null // exactly one of k and p
        // A bad server makes the whole link bad: falling back to the defaults would join somewhere else.
        val b = m.filter { it.first == "b" }.map { it.second }
        if (!servers(b)) return null
        return Link(r, k, b)
    }

    private fun servers(b: List<String>) = b.size <= MAX_SERVERS && b.all(::isBroker)

    // ---- public list ----

    /** Entry data: `k` for an open room, `pw` for a password room, `b` = own servers. */
    fun entry(room: Room, name: String, desc: String, at: Long, brokers: List<String>): JSONObject = JSONObject()
        .put("t", "entry").put("name", name).put("desc", desc).put("at", at)
        .apply { if (room.linkKey != null) put("k", room.linkKey) else put("pw", true) }
        .apply { if (brokers.isNotEmpty()) put("b", JSONArray(brokers)) }

    fun gone(at: Long): JSONObject = JSONObject().put("t", "gone").put("at", at)

    /**
     * A message on `pl/1/<room>`: its `at` and the entry, or null entry for a tombstone. Null when not a valid
     * entry or tombstone signed by the key of [room], or outside the time window around [nowS] (Unix seconds).
     */
    fun parseList(room: String, payload: ByteArray, nowS: Long): Pair<Long, Listing?>? {
        if (!isId(room) || payload.size > MAX_LIST_MESSAGE) return null
        val signed = openSigned(LIST + room, payload) ?: return null
        if (signed.id != room) return null
        val d = signed.data
        val at = d.opt("at") as? Number ?: return null
        val atS = at.toLong()
        if (atS > nowS + 300 || atS < nowS - 900) return null
        return when (d.optString("t")) {
            "gone" -> atS to null
            "entry" -> {
                val k = d.opt("k") as? String
                val pw = d.opt("pw") == true
                if (pw == d.has("k") || (!pw && (k == null || !KEY.matches(k)))) return null
                val b = if (d.has("b")) d.optJSONArray("b")?.strings() ?: return null else emptyList()
                if (!servers(b)) return null
                atS to Listing(Link(room, k, b), name(d.optString("name")), cut(d.optString("desc"), MAX_DESC), atS)
            }
            else -> null
        }
    }

    // ---- what the owner sends, read by controllers: all trimmed, a broken or hostile owner app must not crash us ----

    fun readInfo(d: JSONObject): Info? {
        val ek = d.opt("ek") as? String ?: return null
        val toys = d.optJSONArray("toys").objects().filter { TOY_ID.matches(it.optString("id")) }.take(MAX_TOYS).map {
            ToyInfo(it.getString("id"), cut(it.optString("name"), MAX_NAME), cut(it.optString("kind"), 32), it.num("cap", 1.0).coerceIn(0.0, 1.0))
        }
        val presets = d.optJSONArray("presets").objects().take(MAX_PRESETS).map(PatternSpec::fromJson)
        return Info(name(d.optString("name")), cut(d.optString("desc"), MAX_DESC), ek, d.optInt("max", MAX_CTL).coerceIn(1, MAX_CTL), presets, toys)
    }

    fun readState(d: JSONObject, now: Long): State {
        val ctl = d.optJSONArray("ctl").objects().take(MAX_CTL).filter { isId(it.optString("id")) }
            .map { Ctl(it.getString("id"), name(it.optString("name")), it.optLong("ack", -1)) }
        val toys = d.optJSONArray("toys").objects().filter { TOY_ID.matches(it.optString("id")) }.take(MAX_TOYS).map { t ->
            ToyState(
                t.getString("id"), t.optBoolean("on", true), t.optString("src"), t.optString("by"),
                t.num("level", 0.0).coerceIn(0.0, 1.0), t.num("speed", 1.0).coerceIn(0.1, 10.0),
                t.optJSONObject("pattern")?.let(PatternSpec::fromJson) ?: PatternSpec(), t.num("ph", 0.0).coerceAtLeast(0.0),
                t.optJSONArray("out").objects().take(MAX_TOYS).map { it.num("v", 0.0).coerceIn(-1.0, 1.0) },
                now,
            )
        }
        return State(ctl, toys)
    }
}
