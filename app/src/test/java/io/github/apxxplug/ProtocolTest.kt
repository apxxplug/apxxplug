package io.github.apxxplug

import io.github.apxxplug.intiface.parseOmobo
import io.github.apxxplug.remote.Mqtt
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.Protocol
import io.github.apxxplug.toy.Shape
import io.github.apxxplug.toy.Swell
import io.github.apxxplug.toy.ToyRadio
import io.github.apxxplug.ui.logFrac
import io.github.apxxplug.ui.logOf
import io.github.apxxplug.ui.tempoFrac
import io.github.apxxplug.ui.tempoOf
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The toy's BLE protocol, patterns, MQTT framing and other pieces without a room. */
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
            assertArrayEquals("c=$counter l=$level", bridgePayload(counter, level), Protocol.vibrate(level, counter))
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
    fun vibrateClamps() = assertArrayEquals(Protocol.vibrate(100, 3), Protocol.vibrate(250, 3))

    @Test
    fun omobo() {
        fun f(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        assertEquals(42, parseOmobo(f(0xA1, 0x04, 0x04, 0x01, 42, 0xFF, 0x55)))
        assertEquals(0, parseOmobo(f(0xA1, 0x04, 0x04, 0x01, 0, 0xFF, 0x55)))
        assertNull(parseOmobo(f(0xA1, 0x04, 0x04, 0x02, 42, 0xFF, 0x55)))
        assertNull(parseOmobo(f(0xA1, 0x04)))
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
    fun presetsStayInRange() {
        for (p in PatternSpec.PRESETS + Shape.entries.map { PatternSpec(shape = it, envelope = Swell.RANDOM, jitter = 1.0) })
            for (i in 0..4000) {
                val v = p.at(i * 0.037)
                assertTrue("${p.name}/${p.shape} at $i = $v", v in 0.0..1.0)
            }
    }

    @Test
    fun patternShapes() {
        val sq = PatternSpec(shape = Shape.SQUARE, period = 1.0, duty = 0.25)
        assertEquals(1.0, sq.at(0.1), 0.0); assertEquals(0.0, sq.at(0.3), 0.0); assertEquals(1.0, sq.at(1.2), 0.0)
        assertEquals(0.0, PatternSpec(shape = Shape.SQUARE, duty = 0.0).at(0.5), 0.0)
        assertEquals(1.0, PatternSpec(shape = Shape.SQUARE, duty = 1.0).at(1.99), 0.0)
        val st = PatternSpec(shape = Shape.STAIRS, period = 4.0, steps = 4)
        assertEquals(listOf(0.25, 0.5, 0.75, 1.0), listOf(0.5, 1.5, 2.5, 3.5).map(st::at))
        val pl = PatternSpec(shape = Shape.SINE, period = 2.0, low = 0.2, high = 0.6)
        assertEquals(0.2, pl.at(0.0), 1e-12); assertEquals(0.6, pl.at(1.0), 1e-12)
        for (period in listOf(0.0, -3.0)) for (s in Shape.entries) { // period <= 0: phase 0, never NaN
            val v = PatternSpec(shape = s, period = period).at(7.3)
            assertTrue("$s $period = $v", v.isFinite() && v in 0.0..1.0)
        }
    }

    @Test
    fun patternJson() {
        for (p in PatternSpec.PRESETS) assertEquals(p, PatternSpec.fromJson(JSONObject(p.toJson().toString())))
        val bad = PatternSpec.fromJson(JSONObject("""{"shape":"NOPE","period":-5,"high":9,"steps":999,"envelopePeriod":1e9}"""))
        assertEquals(Shape.CONSTANT, bad.shape); assertEquals(0.05, bad.period, 0.0); assertEquals(1.0, bad.high, 0.0)
        assertEquals(32, bad.steps); assertEquals(3600.0, bad.envelopePeriod, 0.0)
        assertTrue(PatternSpec.known(JSONObject("""{"period":1}""")))
        assertTrue(!PatternSpec.known(JSONObject("""{"shape":"NOPE"}""")) && !PatternSpec.known(JSONObject("""{"envelope":"X"}""")))
        assertEquals(1.235, PatternSpec(period = 1.23456).toJson().getDouble("period"), 0.0) // 3 decimals on the wire
        // A remote controller must not be able to crash the owner's app.
        val nan = PatternSpec.fromJson(JSONObject("""{"period":"NaN","low":"NaN","high":"Infinity","duty":"NaN","depth":"NaN","jitter":"NaN","envelopePeriod":"NaN","steps":"NaN"}"""))
        for (t in listOf(0.0, 0.37, 5.0, 1234.5)) assertTrue(nan.at(t).isFinite())
        assertEquals(2.0, nan.period, 0.0)
    }

    @Test
    fun tempoMapRoundTrip() {
        assertEquals(1.0, tempoOf(0.5f), 1e-6)
        assertEquals(0.25, tempoOf(0f), 1e-9); assertEquals(4.0, tempoOf(1f), 1e-6)
        for (f in listOf(0f, 0.1f, 0.5f, 0.77f, 1f)) assertEquals(f, tempoFrac(tempoOf(f)), 1e-5f)
        assertEquals(0f, tempoFrac(0.01), 0f); assertEquals(1f, tempoFrac(99.0), 0f)
        for (f in listOf(0f, 0.3f, 1f)) assertEquals(f, logFrac(logOf(f, 1.0, 60.0), 1.0, 60.0), 1e-5f)
    }

    @Test
    fun mqttCodec() {
        val pub = Mqtt.publish("x/c", byteArrayOf(1, 2, 3), retain = true)
        assertEquals(0x31, pub[0].toInt() and 0xFF)
        val back = Mqtt.parsePublish(pub)!!
        assertEquals("x/c", back.topic); assertArrayEquals(byteArrayOf(1, 2, 3), back.payload); assertTrue(back.retain)
        val big = ByteArray(300) { it.toByte() } // two-byte remaining length
        val b2 = Mqtt.parsePublish(Mqtt.publish("t", big, false))!!
        assertArrayEquals(big, b2.payload); assertTrue(!b2.retain)
        assertEquals(0, Mqtt.connackCode(byteArrayOf(0x20, 2, 0, 0)))
        assertEquals(1, Mqtt.type(Mqtt.connect("id", 30)))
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
        // Oversize: a length over MAX_PACKET drops the stream instead of buffering it; the next packet reads fine.
        val huge = Mqtt.Reader()
        assertEquals(0, huge.feed(byteArrayOf(0x30, 0xFF.toByte(), 0xFF.toByte(), 0x7F)).size)
        assertEquals(1, huge.feed(a).size)
        // Broken length: five continuation bytes.
        val broken = Mqtt.Reader()
        assertEquals(0, broken.feed(byteArrayOf(0x30, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte())).size)
        assertEquals(1, broken.feed(a).size)
    }

    @Test
    fun backoff() {
        val b = Backoff()
        assertEquals(listOf(1000L, 2000, 4000, 8000, 16000, 30000, 30000), (1..7).map { b.next(0) })
        b.up(100_000); assertEquals(30_000L, b.next(110_000)) // up only 10 s: keeps backing off
        b.up(200_000); assertEquals(1000L, b.next(231_000)) // stable 31 s: starts over
        b.reset(); assertEquals(1000L, b.next(0))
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
        assertEquals(Swell.entries.size, enArrays["envelopes"])
        assertEquals(PatternSpec.PRESETS.size, enArrays["preset_names"])
        assertEquals(ControlService.TX_POWERS.size, enArrays["tx_power"])
    }
}
