package io.github.apxxplug.remote

import java.io.ByteArrayOutputStream

/**
 * Just enough MQTT 3.1.1 for rooms: CONNECT, SUBSCRIBE, PUBLISH QoS 0 (+ retain, to clear old retained data),
 * PINGREQ, DISCONNECT. Transport is a WebSocket ("mqtt" subprotocol). Public brokers (HiveMQ, EMQX)
 * send one packet per frame, others may pack several or split one: [Reader] handles both.
 * The web page has the same codec in JS.
 */
object Mqtt {
    /** [retain] = a stored message the broker hands to a new subscriber: rooms drop those. */
    class Publish(val topic: String, val payload: ByteArray, val retain: Boolean)

    fun connect(clientId: String, keepAliveS: Int): ByteArray {
        val body = ByteArrayOutputStream()
        body.str("MQTT"); body.write(4) // protocol level 3.1.1
        body.write(0x02) // clean session
        body.write(keepAliveS shr 8); body.write(keepAliveS and 0xFF)
        body.str(clientId)
        return packet(0x10, body.toByteArray())
    }

    fun subscribe(packetId: Int, vararg topics: String): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(packetId shr 8); body.write(packetId and 0xFF)
        for (t in topics) { body.str(t); body.write(0) } // QoS 0
        return packet(0x82, body.toByteArray())
    }

    /** Cuts the incoming byte stream into whole packets, whatever the frame boundaries. */
    class Reader {
        private var buf = ByteArray(0)

        fun feed(bytes: ByteArray): List<ByteArray> {
            buf += bytes
            val out = mutableListOf<ByteArray>()
            while (true) {
                var i = 1; var len = 0; var mul = 1
                while (true) {
                    if (i >= buf.size) return out // header not complete yet
                    val b = buf[i++].toInt() and 0xFF
                    len += (b and 0x7F) * mul; mul *= 128
                    if (b and 0x80 == 0) break
                    if (i > 4) { buf = ByteArray(0); return out } // broken length: drop the stream
                }
                if (len > MAX_PACKET) { buf = ByteArray(0); return out } // nothing of ours is this big: do not buffer it
                if (buf.size < i + len) return out
                out += buf.copyOfRange(0, i + len)
                buf = buf.copyOfRange(i + len, buf.size)
            }
        }
    }

    fun publish(topic: String, payload: ByteArray, retain: Boolean): ByteArray {
        val body = ByteArrayOutputStream()
        body.str(topic); body.write(payload)
        return packet(0x30 or (if (retain) 1 else 0), body.toByteArray())
    }

    /** Nothing of ours is near this (largest payload 16412 bytes): bigger packets are not buffered. */
    const val MAX_PACKET = 32_768
    val PINGREQ = byteArrayOf(0xC0.toByte(), 0)
    val DISCONNECT = byteArrayOf(0xE0.toByte(), 0)

    /** Packet type (high nibble) of a received frame, or -1. */
    fun type(frame: ByteArray) = if (frame.isEmpty()) -1 else (frame[0].toInt() and 0xF0) shr 4

    /** CONNACK return code, 0 = accepted. */
    fun connackCode(frame: ByteArray) = if (frame.size >= 4) frame[3].toInt() and 0xFF else -1

    fun parsePublish(frame: ByteArray): Publish? {
        if (type(frame) != 3) return null
        val qos = (frame[0].toInt() shr 1) and 3
        val retain = frame[0].toInt() and 1 == 1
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
        return Publish(topic, frame.copyOfRange(i, frame.size), retain)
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
