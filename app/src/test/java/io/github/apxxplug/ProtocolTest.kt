package io.github.apxxplug

import io.github.apxxplug.intiface.parseOmobo
import io.github.apxxplug.remote.Mqtt
import io.github.apxxplug.remote.RemoteClient
import io.github.apxxplug.remote.RemoteLink
import io.github.apxxplug.toy.*

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
    fun mqttCodec() {
        val pub = Mqtt.publish("apxxplug/v1/x/c", byteArrayOf(1, 2, 3), retain = true)
        assertEquals(0x31, pub[0].toInt() and 0xFF)
        val back = Mqtt.parsePublish(pub)!!
        assertEquals("apxxplug/v1/x/c", back.topic); assertArrayEquals(byteArrayOf(1, 2, 3), back.payload)
        val big = ByteArray(300) { it.toByte() } // two-byte remaining length
        assertArrayEquals(big, Mqtt.parsePublish(Mqtt.publish("t", big, false))!!.payload)
        assertEquals(0, Mqtt.connackCode(byteArrayOf(0x20, 2, 0, 0)))
        assertEquals(1, Mqtt.type(Mqtt.connect("id", 30, "w", byteArrayOf(9), true)))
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
        assertEquals(0, ControlService.scale(0, 15))
        assertEquals(16, ControlService.scale(1, 15))
        assertEquals(100, ControlService.scale(100, 15))
        assertEquals(58, ControlService.scale(50, 15))
        assertEquals(37, ControlService.scale(37, 0))
    }

    @Test
    fun linkAndListing() {
        val r = RemoteLink.newRoom(null)
        val url = RemoteLink.link("https://x.example/", r, "wss://my.broker/mqtt")
        val l = RemoteClient.parseLink(url)!!
        assertEquals(r.id, l.room); assertEquals(r.keyInLink, l.key); assertEquals("wss://my.broker/mqtt", l.broker)
        val pw = RemoteClient.parseLink("#r=${r.id}")!!
        assertNull(pw.key); assertNull(pw.broker)
        assertNull(RemoteClient.parseLink("https://x.example/"))
        assertNull(RemoteClient.parseLink("#r=${r.id}&k=short"))
        assertArrayEquals(r.key, RemoteLink.roomFrom(l.room, l.key, null).key)

        val ok = """{"title":"T","desc":"D","k":"${r.keyInLink}","ts":5}""".toByteArray()
        val e = RemoteClient.parseListing(r.id, ok)!!
        assertEquals("T", e.title); assertEquals(r.keyInLink, e.key); assertEquals(5L, e.ts)
        assertNull(RemoteClient.parseListing(r.id, """{"title":"pw"}""".toByteArray())!!.key)
        assertNull(RemoteClient.parseListing(r.id, ByteArray(0))) // removed
        assertNull(RemoteClient.parseListing(r.id, """{"k":"bad"}""".toByteArray()))
        assertNull(RemoteClient.parseListing("../x", ok))
        assertNull(RemoteClient.parseListing(r.id, "not json".toByteArray()))
    }

    /** Every language has every string, and the name arrays line up with the enums they label. */
    @Test
    fun translations() {
        fun read(dir: String): Pair<Set<String>, Map<String, Int>> {
            val xml = java.io.File("src/main/res/$dir/strings.xml").readText()
            val names = Regex("""<string name="(\w+)"(?! translatable)""").findAll(xml).map { it.groupValues[1] }.toSet()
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
    }
}
