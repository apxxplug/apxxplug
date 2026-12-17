package io.github.apxxplug

import io.github.apxxplug.intiface.parseOmobo
import io.github.apxxplug.remote.Mqtt
import io.github.apxxplug.remote.Envelope as E
import io.github.apxxplug.remote.RemoteClient
import io.github.apxxplug.remote.RemoteLink
import io.github.apxxplug.toy.*

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    /** Independent implementation from S0nna/XmomentBridge (DeviceProtocol.payload), tested on a real AP69. */
    private fun bridgePayload(counter: Int, speed: Int): ByteArray {
        val p = ByteArray(17)
        p[0] = 0x4a; p[1] = 0x54; p[2] = 0xaa.toByte(); p[3] = 0xff.toByte()
        p[4] = (counter xor 0x97).toByte()
        p[5] = (0x33 xor 0x97).toByte()
        p[6] = (speed xor 0x97).toByte()
        p[7] = (speed xor 0x97).toByte()
        for (i in 8 until 16) p[i] = 0x97.toByte()
        for (i in 3 until 16) p[16] = (p[16] + p[i]).toByte()
        return p
    }

    @Test
    fun vibrateMatchesBridgeForEveryCounterAndLevel() {
        for (counter in 0..255) for (level in 0..100) {
            assertArrayEquals("c=$counter l=$level", bridgePayload(counter, level), Protocol.vibrate(level, counter = counter))
        }
    }

    @Test
    fun knownFrame() {
        // power off, broadcast, counter 1: key 0x97
        val hex = Protocol.payload(0xFF, 1, Protocol.CMD_POWER_OFF).joinToString(" ") { "%02X".format(it) }
        assertEquals("4A 54 AA FF 96 B6 97 97 97 97 97 97 97 97 97 97 31", hex)
    }

    @Test
    fun addressedFrameUsesAddressKey() {
        val p = Protocol.payload(0x05, 0, Protocol.CMD_BATTERY)
        val key = 0x05 xor 0x68
        assertEquals(0x05, p[3].toInt() and 0xFF)
        assertEquals(Protocol.CMD_BATTERY xor key, p[5].toInt() and 0xFF)
    }

    @Test
    fun vibrateClamps() {
        assertArrayEquals(Protocol.vibrate(100, counter = 3), Protocol.vibrate(250, counter = 3))
    }

    @Test
    fun omobo() {
        fun f(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        assertEquals(42, parseOmobo(f(0xA1, 0x04, 0x04, 0x01, 42, 0xFF, 0x55)))
        assertEquals(0, parseOmobo(f(0xA1, 0x04, 0x04, 0x01, 0, 0xFF, 0x55)))
        assertNull(parseOmobo(f(0xA1, 0x04, 0x04, 0x02, 42, 0xFF, 0x55)))
        assertNull(parseOmobo(f(0xA1, 0x04)))
    }

    @Test
    fun presetsStayInRange() {
        for (p in PatternSpec.PRESETS + Shape.entries.map { PatternSpec(shape = it, envelope = Envelope.RANDOM, jitter = 1.0) })
            for (i in 0..4000) {
                val v = p.at(i * 0.037)
                assertTrue("${p.name}/${p.shape} at $i = $v", v in 0.0..1.0)
            }
    }

    @Test
    fun patternJsonRoundTrip() {
        for (p in PatternSpec.PRESETS) assertEquals(p, PatternSpec.fromJson(org.json.JSONObject(p.toJson().toString())))
        val bad = PatternSpec.fromJson(org.json.JSONObject("""{"shape":"NOPE","period":-5,"high":9,"steps":999}"""))
        assertEquals(Shape.CONSTANT, bad.shape); assertEquals(0.1, bad.period, 0.0); assertEquals(1.0, bad.high, 0.0); assertEquals(20, bad.steps)
    }

    @Test
    fun patternJsonRejectsNaN() { // a remote controller must not be able to crash the owner's app
        val p = PatternSpec.fromJson(org.json.JSONObject("""{"period":"NaN","low":"NaN","high":"Infinity","duty":"NaN","depth":"NaN","jitter":"NaN","envelopePeriod":"NaN"}"""))
        for (t in listOf(0.0, 0.37, 5.0, 1234.5)) assertTrue(p.at(t).isFinite())
        assertEquals(2.0, p.period, 0.0)
    }

    @Test
    fun mqttCodec() {
        val pub = Mqtt.publish("apxxplug/v1/x/c", byteArrayOf(1, 2, 3), retain = true)
        assertEquals(0x31, pub[0].toInt() and 0xFF)
        val back = Mqtt.parsePublish(pub)!!
        assertEquals("apxxplug/v1/x/c", back.topic); assertArrayEquals(byteArrayOf(1, 2, 3), back.payload)
        val big = ByteArray(300) { it.toByte() } // two-byte remaining length
        assertArrayEquals(big, Mqtt.parsePublish(Mqtt.publish("t", big, false))!!.payload)
        assertEquals(0, Mqtt.connackCode(byteArrayOf(0x20, 2, 0, 0)))
        assertEquals(1, Mqtt.type(Mqtt.connect("id", 30)))
    }

    @Test
    fun sealOpen() {
        val r = RemoteLink.newRoom(null)
        val t = RemoteLink.topic(r, "c")
        val blob = RemoteLink.seal(r, t, org.json.JSONObject().put("type", "stop"))
        assertEquals("stop", RemoteLink.open(r, t, blob)!!.getString("type"))
        assertNull(RemoteLink.open(r, RemoteLink.topic(r, "s"), blob)) // moved to another topic
        assertNull(RemoteLink.open(RemoteLink.newRoom(null), t, blob)) // other key
        blob[20] = (blob[20] + 1).toByte()
        assertNull(RemoteLink.open(r, t, blob)) // tampered
        val pw = RemoteLink.roomFrom("room1", null, "hunter2")
        assertArrayEquals(pw.key, RemoteLink.deriveKey("hunter2", "room1"))
    }

    @Test
    fun floorScale() {
        assertEquals(0, ToyRadio.scale(0, 15))
        assertEquals(16, ToyRadio.scale(1, 15))
        assertEquals(100, ToyRadio.scale(100, 15))
        assertEquals(58, ToyRadio.scale(50, 15))
        assertEquals(37, ToyRadio.scale(37, 0))
    }

    @Test
    fun links() {
        val r = RemoteLink.newRoom(null)
        val servers = listOf("wss://my.broker/mqtt", "ws://10.0.0.2:8080/mqtt?x=1&y=2")
        val url = RemoteLink.link("https://x.example/app", r, servers)
        val l = RemoteClient.parseLink(url)!!
        assertEquals(r.id, l.room); assertEquals(r.keyInLink, l.key); assertEquals(servers, l.brokers) // one b each, in order
        assertArrayEquals(r.key, RemoteLink.roomFrom(l.room, l.key, null).key)
        assertEquals(emptyList<String>(), RemoteClient.parseLink(RemoteLink.link("https://x.example/app", r, emptyList()))!!.brokers)
        // Any scheme or host: the custom scheme, someone's own frontend, or just the fragment.
        val frag = url.substringAfter('#')
        for (u in listOf("apxxplug://join#$frag", "https://my.frontend.example/play/index.html#$frag", "#$frag", "  $url\n"))
            assertEquals(u, r.id, RemoteClient.parseLink(u)!!.room)
        val k = "k=${r.keyInLink}"
        assertEquals(listOf("wss://a/mqtt"), RemoteClient.parseLink("#r=${r.id}&$k&b=wss%3A%2F%2Fa%2Fmqtt")!!.brokers)
        // One bad server fails the whole link (no silent fall back to the defaults), as do more than 8.
        assertNull(RemoteClient.parseLink("#r=${r.id}&$k&b=wss%3A%2F%2Fa%2Fmqtt&b=http%3A%2F%2Fnope"))
        assertNull(RemoteClient.parseLink("#r=${r.id}&$k&b=wss://a/\"x"))
        assertNull(RemoteClient.parseLink("#r=${r.id}&$k" + "&b=wss://a".repeat(9)))
        // Exactly one of k and c.
        assertNull(RemoteClient.parseLink("#r=${r.id}"))
        assertNull(RemoteClient.parseLink("#r=${r.id}&$k&c=abcdefgh"))
        assertNull(RemoteClient.parseLink("#r=${r.id}&c=short"))
        assertNull(RemoteClient.parseLink("https://x.example/app"))
        assertNull(RemoteClient.parseLink("#r=${r.id}&k=short"))
        assertNull(RemoteClient.parseLink("#r=${r.id}&b=%zz")) // mangled escape: no crash
        val pr = RemoteLink.roomFrom(r.id, null, "hunter22")
        val pl = RemoteClient.parseLink(RemoteLink.link("https://x.example/", pr, emptyList()))!!
        assertNull(pl.key); assertEquals(RemoteLink.keyCheck(pr.key), pl.check)
        assertNotEquals(pl.check, RemoteLink.keyCheck(RemoteLink.deriveKey("hunter23", r.id))) // wrong password shows
    }

    @Test
    fun listing() {
        val r = RemoteLink.newRoom(null)
        val t = RemoteLink.LOBBY + r.id
        fun signed(j: String) = E.sign(r.owner!!, t, org.json.JSONObject(j)).toString().toByteArray()
        val k = "\"k\":\"${r.keyInLink}\""
        val ok = signed("""{"name":"T","desc":"D",$k,"ts":5,"b":["wss://a/mqtt","ws://b"]}""")
        val e = RemoteClient.parseListing(r.id, ok)!!
        assertEquals("T", e.name); assertEquals("D", e.desc); assertEquals(r.keyInLink, e.key); assertEquals(5L, e.ts)
        assertEquals(listOf("wss://a/mqtt", "ws://b"), e.brokers)
        assertTrue(RemoteClient.parseListing(r.id, signed("""{"name":"x",$k}"""))!!.brokers.isEmpty())
        assertEquals("N".repeat(80), RemoteClient.parseListing(r.id, signed("""{"name":"${"N".repeat(99)}",$k}"""))!!.name)
        assertNull(RemoteClient.parseListing(r.id, signed("""{"name":"x",$k,"b":["wss://a/mqtt","ftp://x"]}"""))) // junk server
        assertNull(RemoteClient.parseListing(r.id, signed("""{"name":"x",$k,"b":[7]}""")))
        assertNull(RemoteClient.parseListing(r.id, signed("""{"name":"neither"}""")))
        assertNull(RemoteClient.parseListing(r.id, signed("""{"name":"both",$k,"c":"abcdefgh"}""")))
        assertNull(RemoteClient.parseListing(r.id, ByteArray(0))) // removed
        assertNull(RemoteClient.parseListing(r.id, signed("""{"k":"bad"}""")))
        assertNull(RemoteClient.parseListing(r.id, """{"name":"unsigned"}""".toByteArray()))
        assertNull(RemoteClient.parseListing(RemoteLink.newRoom(null).id, ok)) // someone else's entry under another id
        assertNull(RemoteClient.parseListing("../x", ok))
        assertNull(RemoteClient.parseListing(r.id, "not json".toByteArray()))
        assertEquals("abcdefgh", RemoteClient.parseListing(r.id, signed("""{"name":"pw","c":"abcdefgh"}"""))!!.check)
        assertNull(RemoteClient.parseListing(r.id, ("[".repeat(100_000)).toByteArray())) // too deep / too big: ignored, no crash
        assertNull(RemoteLink.open(r, t, RemoteLink.seal(r, t, org.json.JSONObject().put("x", 1)).also { it[20] = 0 }))
    }

    private fun toy(id: String, vararg out: String) =
        Toy(id, id, "test", out.mapIndexed { i, o -> Feature(i, o, 100) }, PatternSpec())

    @Test
    fun commandTargets() {
        val a = toy("a", "vibrate"); val b = toy("b", "vibrate")
        fun cmd(j: String) = org.json.JSONObject(j)
        assertEquals(listOf(a), ControlService.targets(cmd("""{"type":"level","toy":"a","level":5}"""), listOf(a, b)))
        assertEquals(listOf(a, b), ControlService.targets(cmd("""{"type":"stop"}"""), listOf(a, b))) // stop without toy = all
        assertEquals(listOf(b), ControlService.targets(cmd("""{"type":"stop","toy":"b"}"""), listOf(a, b)))
        assertTrue(ControlService.targets(cmd("""{"type":"level","level":5}"""), listOf(a, b)).isEmpty()) // only stop may omit toy
        assertTrue(ControlService.targets(cmd("""{"type":"level","toy":"c"}"""), listOf(a, b)).isEmpty()) // not shared or unknown
    }

    @Test
    fun outCommand() {
        val t = toy("t", "vibrate", "rotate", "position")
        fun out(j: String) = t.applyOut(org.json.JSONArray(j))
        assertTrue(out("""[{"i":0,"v":0.5},{"i":1,"v":-2},{"i":2,"v":0.25,"ms":300}]"""))
        assertArrayEquals(doubleArrayOf(0.5, -1.0, 0.25), t.direct, 0.0) // rotate keeps its direction, clamped
        assertTrue(out("""[{"i":0,"v":7},{"i":9,"v":1},{"i":1,"v":"NaN"},{"v":1},"x"]"""))
        assertArrayEquals(doubleArrayOf(1.0, -1.0, 0.25), t.direct, 0.0) // others keep their output
        assertTrue(out("""[{"i":2,"v":-1}]""")); assertEquals(0.0, t.direct!![2], 0.0) // only rotate goes negative
        val before = t.direct!!.copyOf()
        assertTrue(!out("""[{"i":5,"v":1}]""") && !out("[]") && !t.applyOut(null))
        assertArrayEquals(before, t.direct, 0.0)
        val gaps = Toy("g", "g", "test", listOf(Feature(3, "vibrate", 100), Feature(7, "rotate", 100)), PatternSpec())
        assertTrue(gaps.applyOut(org.json.JSONArray("""[{"i":7,"v":-0.5},{"i":0,"v":1}]"""))) // by i, not by position
        assertArrayEquals(doubleArrayOf(0.0, -0.5), gaps.direct, 0.0)
        val info = t.infoJson()
        assertEquals("rotate", info.getJSONArray("features").getJSONObject(1).getString("out"))
        assertEquals(100, info.getInt("cap"))
    }

    @Test
    fun ownerDataIsSanitized() { // a broken or hostile owner app must not crash the controller (org.json reads bare NaN)
        val st = RemoteClient.readState(org.json.JSONObject("""{"online":true,"toys":[
            {"id":"a","level":NaN,"speed":Infinity,"out":[NaN,0.5,-9,"x"]},{"id":""},{"id":"b","level":500,"speed":-1}]}"""))
        val toys = st.getJSONArray("toys")
        assertEquals(2, toys.length()) // empty id dropped
        val a = toys.getJSONObject(0)
        assertEquals(0, a.getInt("level")); assertEquals(1.0, a.getDouble("speed"), 0.0)
        assertEquals("[0.5,-1]", a.getJSONArray("out").toString())
        assertEquals(100, toys.getJSONObject(1).getInt("level")); assertEquals(0.1, toys.getJSONObject(1).getDouble("speed"), 0.0)
        assertTrue(st.getBoolean("online"))
        val info = RemoteClient.readInfo(org.json.JSONObject().put("name", "n".repeat(99)).put("desc", "d".repeat(3000))
            .put("toys", org.json.JSONArray().put(org.json.JSONObject().put("id", "t").put("name", "x".repeat(99)).put("cap", 900))))
        assertEquals(80, info.getString("name").length); assertEquals(2000, info.getString("desc").length)
        val t = info.getJSONArray("toys").getJSONObject(0)
        assertEquals(80, t.getString("name").length); assertEquals(100, t.getInt("cap"))
    }

    @Test
    fun signatures() {
        val o = E.newOwner()
        val msg = E.sign(o, "a/s", org.json.JSONObject().put("level", 7))
        assertEquals(7, E.open(o.roomId, "a/s", msg)!!.getInt("level"))
        assertNull(E.open(o.roomId, "a/i", msg)) // moved to another topic
        assertNull(E.open(E.newOwner().roomId, "a/s", msg)) // key does not match the room
        val forged = org.json.JSONObject(msg.toString()).put("d", """{"level":100}""")
        assertNull(E.open(o.roomId, "a/s", forged))
        val back = E.load(o.save())!!
        assertEquals(o.roomId, back.roomId)
        assertEquals(7, E.open(o.roomId, "a/s", E.sign(back, "a/s", org.json.JSONObject().put("level", 7)))!!.getInt("level"))
        assertEquals(16, o.roomId.length)
        // Controllers: the id comes from the key, so nobody can sign as someone else.
        val (id, data) = E.verify("a/c", E.sign(o, "a/c", org.json.JSONObject().put("type", "bye")))!!
        assertEquals(o.roomId, id); assertEquals("bye", data.getString("type"))
        val other = E.sign(E.newOwner(), "a/c", org.json.JSONObject().put("type", "bye"))
        assertNotEquals(o.roomId, E.verify("a/c", other)!!.first)
        assertNull(E.verify("a/c", org.json.JSONObject(other.toString()).put("pk", msg.getString("pk")))) // borrowed key, own signature
        val d = "{\"a\":".repeat(200_000) // validly signed, but nested deep enough to overflow a recursive parser
        val sig = java.security.Signature.getInstance("SHA256withECDSA").apply { initSign(o.private); update("a/s\n$d".toByteArray()) }.sign()
        val deep = org.json.JSONObject().put("d", d).put("pk", msg.getString("pk"))
            .put("sig", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(E.derToRaw(sig)))
        assertNull(E.verify("a/s", deep))
        repeat(200) { n -> // r or s with a leading zero byte or the top bit set: both conversions keep the value
            val raw = ByteArray(64).also { java.util.Random(n.toLong()).nextBytes(it) }
            if (n % 3 == 0) raw[0] = 0; if (n % 5 == 0) raw[32] = 0
            assertArrayEquals(raw, E.derToRaw(E.rawToDer(raw)))
        }
    }

    @Test
    fun generatedName() {
        val id = RemoteLink.newRoom(null).id
        assertEquals(RemoteLink.nameFor(id), RemoteLink.nameFor(id))
        assertTrue(Regex("""[A-Z][a-z]+ [A-Z][a-z]+ \d\d""").matches(RemoteLink.nameFor(id)))
    }

    @Test
    fun mqttReader() {
        val a = Mqtt.publish("t", "one".toByteArray(), false)
        val b = Mqtt.publish("t", ByteArray(300), true) // two-byte length
        val r = Mqtt.Reader()
        val both = a + b
        assertEquals(0, r.feed(both.copyOfRange(0, 1)).size)
        val first = r.feed(both.copyOfRange(1, a.size + 2))
        assertEquals(1, first.size); assertArrayEquals(a, first[0])
        val rest = r.feed(both.copyOfRange(a.size + 2, both.size))
        assertEquals(1, rest.size); assertArrayEquals(b, rest[0])
        assertEquals(2, Mqtt.Reader().feed(both).size)
    }

    /** Every language has every string, and the name arrays line up with the enums they label. */
    @Test
    fun translations() {
        fun read(dir: String): Pair<Set<String>, Map<String, Int>> {
            val xml = java.io.File("src/main/res/$dir/strings.xml").readText()
            val names = Regex("""<(string|plurals) name="(\w+)"(?! translatable)""").findAll(xml).map { it.groupValues[2] }.toSet()
            val arrays = Regex("""<string-array name="(\w+)">(.*?)</string-array>""", RegexOption.DOT_MATCHES_ALL).findAll(xml)
                .associate { it.groupValues[1] to Regex("<item>").findAll(it.groupValues[2]).count() }
            return names to arrays
        }
        val (en, enArrays) = read("values")
        val (pl, plArrays) = read("values-pl")
        assertEquals(en, pl)
        assertEquals(enArrays, plArrays)
        assertEquals(Shape.entries.size, enArrays["shapes"])
        assertEquals(Envelope.entries.size, enArrays["envelopes"])
        assertEquals(PatternSpec.PRESETS.size, enArrays["preset_names"])
        assertEquals(ControlService.TX_POWERS.size, enArrays["tx_power"])
    }

    @Test
    fun chatTextIsOneCleanLine() {
        assertEquals("hi there you", RemoteLink.chatText("  hi\n\tthere\u0000 you "))
        assertEquals(RemoteLink.MAX_CHAT, RemoteLink.chatText("x".repeat(9999)).length)
        assertEquals("?", RemoteLink.chatName(" \n "))
        assertEquals(32, RemoteLink.chatName("n".repeat(99)).length)
        assertEquals(3, RemoteLink.randomName().split(' ').size)
    }

    @Test
    fun chatJoinLeave() {
        fun line(j: String) = RemoteClient.chatLine(org.json.JSONObject(j), "me")
        val join = line("""{"from":"x","name":"Fox\n1","event":"join","now":1}""")!!
        assertEquals("join", join.event); assertEquals("Fox 1", join.name); assertEquals("", join.text)
        assertEquals("leave", line("""{"from":"x","name":"Fox","event":"leave"}""")!!.event)
        assertNull(line("""{"from":"x","name":"Fox","event":"kick"}""")) // unknown event: ignored
        assertNull(line("""{"from":"x","event":5}"""))
        val text = line("""{"from":"me","name":"A","text":"hi"}""")!!
        assertNull(text.event); assertTrue(text.mine); assertEquals("hi", text.text)
        val chat = io.github.apxxplug.remote.Chat()
        chat.add(join); chat.add(text)
        assertEquals(1, chat.total) // join and leave lines are not unread
        assertEquals(2, chat.lines.size)
    }
}
