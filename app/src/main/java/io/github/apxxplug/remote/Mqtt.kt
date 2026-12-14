package io.github.apxxplug.remote

import java.io.ByteArrayOutputStream

/**
 * Just enough MQTT 3.1.1 for one room: CONNECT (+ last will), SUBSCRIBE, PUBLISH QoS 0 (+ retain),
 * PINGREQ, DISCONNECT. Transport is a WebSocket ("mqtt" subprotocol), one MQTT packet per frame:
 * public brokers (HiveMQ, EMQX) send it that way. The web page has the same codec in JS.
 */
object Mqtt {
    class Publish(val topic: String, val payload: ByteArray)

    fun connect(clientId: String, keepAliveS: Int, willTopic: String?, willPayload: ByteArray?, willRetain: Boolean): ByteArray {
        val body = ByteArrayOutputStream()
        body.str("MQTT"); body.write(4) // protocol level 3.1.1
        var flags = 0x02 // clean session
        if (willTopic != null) flags = flags or 0x04 or (if (willRetain) 0x20 else 0)
        body.write(flags)
        body.write(keepAliveS shr 8); body.write(keepAliveS and 0xFF)
        body.str(clientId)
        if (willTopic != null) { body.str(willTopic); body.bin(willPayload ?: ByteArray(0)) }
        return packet(0x10, body.toByteArray())
    }

    fun subscribe(packetId: Int, topic: String): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(packetId shr 8); body.write(packetId and 0xFF)
        body.str(topic); body.write(0) // QoS 0
        return packet(0x82, body.toByteArray())
    }

    fun publish(topic: String, payload: ByteArray, retain: Boolean): ByteArray {
        val body = ByteArrayOutputStream()
        body.str(topic); body.write(payload)
        return packet(0x30 or (if (retain) 1 else 0), body.toByteArray())
    }

    val PINGREQ = byteArrayOf(0xC0.toByte(), 0)
    val DISCONNECT = byteArrayOf(0xE0.toByte(), 0)

    /** Packet type (high nibble) of a received frame, or -1. */
    fun type(frame: ByteArray) = if (frame.isEmpty()) -1 else (frame[0].toInt() and 0xF0) shr 4

    /** CONNACK return code, 0 = accepted. */
    fun connackCode(frame: ByteArray) = if (frame.size >= 4) frame[3].toInt() and 0xFF else -1

    fun parsePublish(frame: ByteArray): Publish? {
        if (type(frame) != 3) return null
        val qos = (frame[0].toInt() shr 1) and 3
        var i = 1
        var len = 0; var mul = 1
        while (true) {
            if (i >= frame.size) return null
            val b = frame[i++].toInt() and 0xFF
            len += (b and 0x7F) * mul; mul *= 128
            if (b and 0x80 == 0) break
        }
        if (i + 2 > frame.size) return null
        val tl = ((frame[i].toInt() and 0xFF) shl 8) or (frame[i + 1].toInt() and 0xFF)
        i += 2
        if (i + tl > frame.size) return null
        val topic = String(frame, i, tl, Charsets.UTF_8)
        i += tl
        if (qos > 0) i += 2 // packet id; we only subscribe at QoS 0, kept for safety
        if (i > frame.size) return null
        return Publish(topic, frame.copyOfRange(i, frame.size))
    }

    private fun packet(header: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header)
        var len = body.size
        do {
            var b = len % 128; len /= 128
            if (len > 0) b = b or 0x80
            out.write(b)
        } while (len > 0)
        out.write(body)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.str(s: String) = bin(s.toByteArray(Charsets.UTF_8))

    private fun ByteArrayOutputStream.bin(b: ByteArray) {
        write(b.size shr 8); write(b.size and 0xFF); write(b)
    }
}
