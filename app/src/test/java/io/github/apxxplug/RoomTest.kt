package io.github.apxxplug

import io.github.apxxplug.remote.Bucket
import io.github.apxxplug.remote.Chat
import io.github.apxxplug.remote.ChatLine
import io.github.apxxplug.remote.Crypto
import io.github.apxxplug.remote.Guests
import io.github.apxxplug.remote.Link
import io.github.apxxplug.remote.Room
import io.github.apxxplug.remote.Signer
import io.github.apxxplug.remote.Wire
import io.github.apxxplug.toy.Feature
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.Shape
import io.github.apxxplug.toy.Source
import io.github.apxxplug.toy.Toy
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The room protocol: keys, envelope, links, the public list, and the owner's rules (docs/PROTOCOL.md). */
class RoomTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun newRoom() = Signer.new().let { Room.open(it.id, Crypto.b64(Crypto.random(32))) }

    @Test
    fun hkdfRfc5869Case1() {
        val okm = Crypto.hkdf(hex("0b".repeat(22)), hex("000102030405060708090a0b0c"), hex("f0f1f2f3f4f5f6f7f8f9"), 42)
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), okm)
    }

    @Test
    fun roomKeys() {
        val r = newRoom()
        assertEquals(16, r.o.length); assertEquals(16, r.c.length); assertNotEquals(r.o, r.c)
        assertFalse(r.o.contains('/') || r.c.contains('/'))
        assertArrayEquals(r.seal, Room.open(r.id, r.linkKey!!).seal) // same link, same keys and topics
        val pw = Room.password(r.id, "correct horse", 1000)
        assertNull(pw.linkKey)
        assertArrayEquals(pw.key, Room.password(r.id, "correct horse", 1000).key)
        assertNotEquals(Crypto.b64(pw.key), Crypto.b64(Room.password(r.id, "correct horsE", 1000).key))
        // NFC: a composed and a decomposed "ó" are the same password.
        assertArrayEquals(Room.password(r.id, "hóla1234", 1000).key, Room.password(r.id, "hóla1234", 1000).key)
    }

    @Test
    fun pairKeysAgree() {
        val runKey = Crypto.newKeyPair()
        val me = Signer.new() // one key per join: signs the hello, and ECDH
        val r = newRoom()
        val run = Crypto.b64(Crypto.random(12))
        val a = r.pairKey(run, Crypto.ecdh(me.private, Crypto.raw(runKey.public))!!)
        val b = r.pairKey(run, Crypto.ecdh(runKey.private, me.publicRaw)!!)
        assertArrayEquals(a, b)
        assertNotEquals(Crypto.b64(a), Crypto.b64(r.pairKey(Crypto.b64(Crypto.random(12)), Crypto.ecdh(me.private, Crypto.raw(runKey.public))!!)))
        val off = me.publicRaw.copyOf().also { it[64] = (it[64] + 1).toByte() } // not on the curve
        assertNull(Crypto.publicKey(off)); assertNull(Crypto.ecdh(runKey.private, off))
        assertNull(Crypto.publicKey(ByteArray(65))); assertNull(Crypto.publicKey(me.publicRaw.copyOf(64)))
    }

    @Test
    fun sealPadsToBuckets() {
        val key = Crypto.random(32)
        for ((len, size) in listOf(0 to 284, 254 to 284, 255 to 1052, 1022 to 1052, 1023 to 4124, 16382 to 16412)) {
            val body = ByteArray(len) { it.toByte() }
            val p = Crypto.seal(key, "t", body)!!
            assertEquals("len $len", size, p.size)
            assertArrayEquals(body, Crypto.open(key, "t", p))
        }
        assertNull(Crypto.seal(key, "t", ByteArray(16383))) // does not fit 16384
        val p = Crypto.seal(key, "t", "hi".toByteArray())!!
        assertNull(Crypto.open(key, "u", p)) // moved to another topic
        assertNull(Crypto.open(Crypto.random(32), "t", p)) // other key
        assertNull(Crypto.open(key, "t", p + 0)) // wrong size
        assertNull(Crypto.open(key, "t", p.copyOf(100)))
        assertNull(Crypto.open(key, "t", p.copyOf().also { it[20] = (it[20] + 1).toByte() })) // tampered
        // A length that does not fit its bucket.
        val iv = Crypto.random(12)
        val plain = ByteArray(256).also { it[0] = 1; it[1] = 0 } // len 256 > 254
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)); updateAAD("t".toByteArray()) }
        assertNull(Crypto.open(key, "t", iv + c.doFinal(plain)))
    }

    @Test
    fun signedBodies() {
        val o = Signer.new()
        val body = Wire.signed(o, "O", JSONObject().put("t", "info"))
        val s = Wire.openSigned("O", body)!!
        assertEquals(o.id, s.id); assertEquals("info", s.data.getString("t")); assertArrayEquals(o.publicRaw, s.pk)
        assertNull(Wire.openSigned("C", body)) // moved to another topic
        val j = JSONObject(String(body))
        assertNull(Wire.openSigned("O", JSONObject(j.toString()).put("d", """{"t":"state"}""").toString().toByteArray())) // forged data
        assertNull(Wire.openSigned("O", JSONObject(j.toString()).put("pk", Crypto.b64(Signer.new().publicRaw)).toString().toByteArray())) // borrowed key
        val back = Signer.load(o.save())!!
        assertEquals(o.id, Wire.openSigned("O", Wire.signed(back, "O", JSONObject()))!!.id)
        // Validly signed, but nested deeper than 8: dropped, no stack overflow.
        val deep = "{\"a\":".repeat(9) + "1" + "}".repeat(9)
        assertNull(Wire.openSigned("O", JSONObject().put("d", deep).put("pk", Crypto.b64(o.publicRaw))
            .put("sig", Crypto.b64(o.sign("O\n$deep".toByteArray()))).toString().toByteArray()))
        assertNull(Wire.parse("[".repeat(100_000)))
        assertNotNull(Wire.parse("{\"a\":\"[[[[[[[[[[[[\"}")) // brackets in strings do not count
        repeat(200) { n -> // r or s with a leading zero byte or the top bit set: both conversions keep the value
            val raw = ByteArray(64).also { java.util.Random(n.toLong()).nextBytes(it) }
            if (n % 3 == 0) raw[0] = 0; if (n % 5 == 0) raw[32] = 0
            assertArrayEquals(raw, Crypto.derToRaw(Crypto.rawToDer(raw)))
        }
    }

    @Test
    fun links() {
        val r = newRoom()
        val servers = listOf("wss://my.broker/mqtt", "ws://10.0.0.2:8080/mqtt?x=1&y=2")
        val url = Wire.link("https://x.example/app", r, servers)
        assertEquals(Link(r.id, r.linkKey, servers), Wire.parseLink(url)) // one b each, in order
        assertEquals(Link(r.id, r.linkKey, emptyList()), Wire.parseLink(Wire.link("https://x.example/app", r, emptyList())))
        // Any scheme or host: the custom scheme, someone's own frontend, or just the fragment.
        val frag = url.substringAfter('#')
        for (u in listOf("apxxplug://join#$frag", "https://my.frontend.example/play/index.html#$frag", "#$frag", "  $url\n"))
            assertEquals(u, r.id, Wire.parseLink(u)!!.room)
        val k = "k=${r.linkKey}"
        // One bad server fails the whole link (no silent fall back to the defaults), as do more than 8.
        assertNull(Wire.parseLink("#r=${r.id}&$k&b=wss%3A%2F%2Fa%2Fmqtt&b=http%3A%2F%2Fnope"))
        assertNull(Wire.parseLink("#r=${r.id}&$k&b=wss://a/\"x"))
        assertNull(Wire.parseLink("#r=${r.id}&$k" + "&b=wss://a".repeat(9)))
        // Exactly one of k and p.
        assertNull(Wire.parseLink("#r=${r.id}"))
        assertNull(Wire.parseLink("#r=${r.id}&$k&p"))
        assertNull(Wire.parseLink("#r=${r.id}&k=short"))
        assertNull(Wire.parseLink("#r=short&$k"))
        assertNull(Wire.parseLink("https://x.example/app"))
        assertNull(Wire.parseLink("#r=${r.id}&p&b=%zz")) // mangled escape: no crash
        val pw = Room.password(r.id, "hunter22", 1000)
        val pl = Wire.parseLink(Wire.link("https://x.example/", pw, listOf("wss://a/mqtt")))!!
        assertEquals(Link(r.id, null, listOf("wss://a/mqtt")), pl)
        assertTrue(Wire.link("https://x.example/", pw, emptyList()).endsWith("#r=${r.id}&p")) // no password check in the link
    }

    @Test
    fun publicList() {
        val o = Signer.new()
        val r = Room.open(o.id, Crypto.b64(Crypto.random(32)))
        val t = r.listTopic
        val now = 1_765_000_000L
        fun signed(d: JSONObject) = Wire.signed(o, t, d)
        val e = Wire.parseList(r.id, signed(Wire.entry(r, "Lunar", "desc", now, listOf("wss://a/mqtt"))), now)!!
        assertEquals(now, e.first); assertEquals("Lunar", e.second!!.name); assertEquals(Link(r.id, r.linkKey, listOf("wss://a/mqtt")), e.second!!.link)
        val pw = Room.password(o.id, "hunter22", 1000)
        val pe = Wire.parseList(r.id, Wire.signed(o, t, Wire.entry(pw, "P", "", now, emptyList())), now)!!.second!!
        assertNull(pe.link.key)
        assertEquals(now to null, Wire.parseList(r.id, signed(Wire.gone(now)), now))
        // Time window: 5 min ahead, 15 min back.
        assertNull(Wire.parseList(r.id, signed(Wire.gone(now + 301)), now))
        assertNull(Wire.parseList(r.id, signed(Wire.gone(now - 901)), now))
        // Exactly one of k and pw, servers checked, the right signer, under 2048 bytes.
        assertNull(Wire.parseList(r.id, signed(JSONObject().put("t", "entry").put("at", now).put("name", "x")), now))
        assertNull(Wire.parseList(r.id, signed(Wire.entry(r, "x", "", now, emptyList()).put("pw", true)), now))
        assertNull(Wire.parseList(r.id, signed(Wire.entry(r, "x", "", now, emptyList()).put("b", JSONArray().put("ftp://x"))), now))
        assertNull(Wire.parseList(r.id, signed(Wire.entry(r, "x", "", now, emptyList()).put("b", JSONArray().put(7))), now))
        assertNull(Wire.parseList(Signer.new().id, signed(Wire.gone(now)), now)) // someone else's entry under another id
        assertNull(Wire.parseList(r.id, signed(Wire.entry(r, "x", "d".repeat(1900), now, emptyList())), now))
        assertNull(Wire.parseList(r.id, "{\"t\":\"gone\"}".toByteArray(), now)) // unsigned
        assertNull(Wire.parseList("../x", signed(Wire.gone(now)), now))
    }

    @Test
    fun textRules() {
        assertEquals("hi there you", Wire.line("  hi\n\tthere\u0000 you "))
        assertEquals(300, Wire.line("x".repeat(999)).length)
        assertEquals(300, Wire.line("😀".repeat(999)).codePointCount(0, 600)) // code points, not UTF-16 units
        assertEquals("Ola", Wire.name(" O\u0007la "))
        assertEquals("a b", Wire.name("a \t  b"))
        assertEquals("Guest", Wire.name(" \n "))
        assertEquals(32, Wire.name("n".repeat(99)).length)
        assertEquals("Ola", Wire.unique("Ola", listOf("Ala")))
        assertEquals("Ola 2", Wire.unique("Ola", listOf("ola")))
        assertEquals("Ola 3", Wire.unique("Ola", listOf("OLA", "ola 2")))
        assertEquals(32, Wire.unique("n".repeat(32), listOf("n".repeat(32))).length)
        assertTrue(Wire.unique("n".repeat(32), listOf("n".repeat(32))).endsWith(" 2"))
    }

    @Test
    fun bucket() {
        val b = Bucket(1.0, 3.0)
        assertEquals(listOf(true, true, true, false), (1..4).map { b.take(1000) })
        assertFalse(b.take(1500)); assertTrue(b.take(2000)); assertFalse(b.take(2000))
        assertEquals(3, (1..5).count { b.take(60_000) }) // never more than the burst saved up
    }

    @Test
    fun admission() {
        val g = Guests { "Owner" }
        assertNotNull(g.hello("a", 1, "Ola", 1000, 2))
        assertNull(g.hello("b", 1, "Ela", 1500, 2)) // 1 join a second
        val b = g.hello("b", 2, "ola", 2000, 2)!!
        assertEquals("ola 2", b.name) // unique, ignoring case
        assertNull(g.hello("c", 1, "X", 5000, 2)) // full
        assertNull(g.hello("a", 1, "Ola", 5000, 2)) // replay: seq not above the last
        assertNotNull(g.hello("a", 2, "Ola", 5000, 2)) // present: refreshed, no join needed
        assertEquals("owner 2", g.hello("a", 3, "owner", 5000, 2)!!.name) // the owner's name is reserved
        val a = g.present("a")!!
        assertTrue(g.take(a, 4, 6000)); assertFalse(g.take(a, 4, 6000)); assertFalse(g.take(a, 3, 6000))
        assertEquals(listOf("a", "b"), g.dueJoins(7000).map { it.id }.sorted()) // present 5 s
        assertEquals(listOf("b"), g.timedOut(20_500).map { it.id }) // a was seen at 6000
        g.leave(b)
        assertNull(g.present("b")); assertNull(b.key)
        assertNull(g.hello("b", 2, "Ela", 30_000, 2)) // the table keeps its seq: no replay after leaving
        assertNotNull(g.hello("b", 3, "Ela", 30_000, 2)) // back in under the same id
        val many = Guests { "O" }
        for (i in 0 until Guests.MAX_IDS) { val x = many.hello("id$i", 1, "n", i * 1000L, 32)!!; many.leave(x) }
        assertNull(many.hello("new", 1, "n", 999_999_999, 32)) // 256 ids in a run: no new ones until the next run
        assertNotNull(many.hello("id0", 2, "n", 999_999_999, 32))
    }

    private fun toy(vararg out: String) = Toy("t", "t", "test", out.mapIndexed { i, o -> Feature(i, o, 100) }, PatternSpec())

    @Test
    fun setIsIdempotentAndCapped() {
        val t = toy("vibrate").apply { on = true; cap = 0.5; source = Source.REMOTE }
        val presets = PatternSpec.PRESETS
        t.applySet(JSONObject("""{"level":0.9,"speed":99}"""), presets)
        assertEquals(0.5, t.level, 0.0); assertEquals(10.0, t.speed, 0.0)
        t.applySet(JSONObject().put("pattern", PatternSpec(shape = Shape.SINE, period = 4.0).toJson()), presets)
        t.phase(1000); t.phase(3000) // 2 s played
        t.applySet(JSONObject().put("pattern", PatternSpec(shape = Shape.SINE, period = 2.0).toJson()), presets)
        assertEquals(20.0, t.phase(3000), 1e-9) // same shape: the phase goes on (speed 10)
        t.applySet(JSONObject("""{"preset":4}"""), presets) // SQUARE: another shape restarts
        assertEquals(Shape.SQUARE, t.pattern.shape); assertEquals(0.0, t.phase(3000), 0.0)
        t.applySet(JSONObject("""{"preset":99,"level":"NaN"}"""), presets) // unknown preset ignored, NaN level is 0
        assertEquals(Shape.SQUARE, t.pattern.shape); assertEquals(0.0, t.level, 0.0)
        // Direct mode: out values capped; lasts until a set without out that has level, pattern or preset.
        t.applySet(JSONObject("""{"out":[{"i":0,"v":1}]}"""), presets)
        assertArrayEquals(doubleArrayOf(0.5), t.direct, 0.0)
        t.applySet(JSONObject("""{"speed":1}"""), presets); assertNotNull(t.direct)
        t.applySet(JSONObject("""{"level":0}"""), presets); assertNull(t.direct)
    }

    @Test
    fun sampleClampsRemoteToCap() {
        val t = toy("vibrate", "rotate").apply { on = true; level = 1.0; cap = 0.4 }
        assertArrayEquals(doubleArrayOf(1.0, 1.0), t.sample(1000), 0.0) // the owner's own hand: no cap
        t.source = Source.REMOTE
        assertArrayEquals(doubleArrayOf(0.4, 0.4), t.sample(1100), 0.0)
        t.direct = doubleArrayOf(0.9, -0.9)
        assertArrayEquals(doubleArrayOf(0.4, -0.4), t.sample(1200), 0.0)
        t.on = false
        assertArrayEquals(doubleArrayOf(0.0, 0.0), t.sample(1300), 0.0)
    }

    @Test
    fun outCommand() {
        val t = toy("vibrate", "rotate", "position")
        t.applyOut(JSONArray("""[{"i":0,"v":0.5},{"i":1,"v":-2},{"i":2,"v":0.25,"ms":300}]"""))
        assertArrayEquals(doubleArrayOf(0.5, -1.0, 0.25), t.direct, 0.0) // rotate keeps its direction, clamped
        t.applyOut(JSONArray("""[{"i":0,"v":7},{"i":9,"v":1},{"i":1,"v":"NaN"},{"v":1},"x"]"""))
        assertArrayEquals(doubleArrayOf(1.0, -1.0, 0.25), t.direct, 0.0) // others keep their output
        t.applyOut(JSONArray("""[{"i":2,"v":-1}]""")); assertEquals(0.0, t.direct!![2], 0.0) // only rotate goes negative
        val gaps = Toy("g", "g", "test", listOf(Feature(3, "vibrate", 100), Feature(7, "rotate", 100)), PatternSpec())
        gaps.applyOut(JSONArray("""[{"i":7,"v":-0.5},{"i":0,"v":1}]""")) // by i, not by position
        assertArrayEquals(doubleArrayOf(0.0, -0.5), gaps.direct, 0.0)
        val st = t.apply { direct = doubleArrayOf(0.5, -0.25, 0.0) }.stateJson(0)
        assertEquals(-0.25, st.getJSONArray("out").getJSONObject(1).getDouble("v"), 0.0)
        assertEquals("[0,100]", t.infoJson().getJSONArray("features").getJSONObject(0).getJSONArray("range").toString())
    }

    @Test
    fun whoMayDrive() {
        val t = toy("vibrate").apply { on = true; shared = true }
        assertTrue(ControlService.mayDrive(t, Source.LOCAL, false))
        assertFalse(ControlService.mayDrive(t, Source.LOCAL, true)) // locked: not the owner's hand
        assertTrue(ControlService.mayDrive(t, Source.REMOTE, true))
        t.shared = false; assertFalse(ControlService.mayDrive(t, Source.REMOTE, false))
        t.on = false; assertFalse(ControlService.mayDrive(t, Source.INTIFACE, false)) // the STOP latch
        val u = toy("vibrate").apply { shared = true }
        assertFalse(ControlService.isLocked(false, u, 3, true))
        assertTrue(ControlService.isLocked(true, u, 1, false))
        assertFalse(ControlService.isLocked(true, u, 0, false))
        u.source = Source.INTIFACE
        assertTrue(ControlService.isLocked(true, u, 0, true)); assertFalse(ControlService.isLocked(true, u, 0, false))
    }

    @Test
    fun ownerDataIsSanitized() { // a broken or hostile owner app must not crash the controller (org.json reads bare NaN)
        val st = Wire.readState(JSONObject("""{"ctl":[{"id":"AAAAAAAAAAAAAAAA","name":"x\n","ack":3},{"id":"bad"}],"toys":[
            {"id":"a","level":NaN,"speed":Infinity,"ph":-3,"out":[{"i":0,"v":NaN},{"i":1,"v":-9}],"pattern":{"shape":"NOPE"}},{"id":""},{"id":"b","level":5,"speed":-1}]}"""), 0)
        assertEquals(1, st.ctl.size); assertEquals("x", st.ctl[0].name); assertEquals(3L, st.ctl[0].ack)
        assertEquals(2, st.toys.size) // empty id dropped
        val a = st.toys[0]
        assertEquals(0.0, a.level, 0.0); assertEquals(1.0, a.speed, 0.0); assertEquals(0.0, a.ph, 0.0)
        assertEquals(listOf(0.0, -1.0), a.out); assertEquals(Shape.CONSTANT, a.pattern.shape)
        assertEquals(1.0, st.toys[1].level, 0.0); assertEquals(0.1, st.toys[1].speed, 0.0)
        assertNull(Wire.readInfo(JSONObject().put("name", "n"))) // no ek: no info
        val info = Wire.readInfo(JSONObject().put("ek", "x").put("name", "n".repeat(99)).put("desc", "d".repeat(3000)).put("max", 900)
            .put("toys", JSONArray().put(JSONObject().put("id", "t").put("name", "x".repeat(99)).put("cap", 9))))!!
        assertEquals(32, info.name.length); assertEquals(300, info.desc.length); assertEquals(32, info.max)
        assertEquals(1.0, info.toys[0].cap, 0.0); assertEquals(32, info.toys[0].name.length)
    }

    @Test
    fun renderFollowsPhaseAnchor() {
        val st = Wire.readState(JSONObject().put("toys", JSONArray().put(JSONObject().put("id", "a").put("level", 0.5).put("speed", 2)
            .put("ph", 1.0).put("pattern", PatternSpec(shape = Shape.SAW_UP, period = 4.0).toJson()))), 10_000).toys[0]
        assertEquals(0.5 * 0.25, st.render(10_000), 1e-12)
        assertEquals(0.5 * 0.75, st.render(11_000), 1e-12) // 1 s at speed 2 = 2 s of pattern
    }

    @Test
    fun ownerTakesOverAtTheRealLevel() {
        // A controller under a 30 % limit, the toy's level left at 100 % from before: the owner goes on at 30 %, not 100 %.
        val t = toy("vibrate").apply { on = true; level = 1.0; cap = 0.3; source = Source.REMOTE; by = "c" }
        assertEquals(0.3, t.effectiveLevel, 0.0)
        t.takeBack()
        assertEquals(0.3, t.level, 0.0); assertEquals(Source.LOCAL, t.source); assertNull(t.by)
        // Intiface drove 40 % directly over a stale own level of 90 %: the owner goes on at 40 %.
        val i = toy("vibrate").apply { on = true; level = 0.9; source = Source.INTIFACE; direct = doubleArrayOf(0.4) }
        assertEquals(0.4, i.effectiveLevel, 0.0)
        i.takeBack()
        assertEquals(0.4, i.level, 0.0); assertNull(i.direct)
    }

    @Test
    fun chatClearResetsUnread() {
        val c = Chat()
        repeat(3) { c.add(ChatLine("a", "A", "hi", false)) }
        c.seen = 1
        c.clear()
        assertEquals(0, c.total - c.seen)
        c.add(ChatLine("a", "A", "hi", false))
        assertEquals(1, c.total - c.seen) // the next room counts from zero
    }
}
