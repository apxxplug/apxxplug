package io.github.apxxplug.remote

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import io.github.apxxplug.Backoff
import io.github.apxxplug.R
import io.github.apxxplug.http
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * One MQTT 3.1.1 connection over WebSocket that stays up: clean session, QoS 0, random client id, keep-alive 30 s.
 * Subscribes to [topics] on every connect, then calls [onUp]. Retained messages are dropped.
 * With several [urls] it moves on when one fails twice in a row ("this one again, then the next").
 * Everything runs on [main].
 */
class MqttSocket(
    private val ctx: Context,
    private val main: Handler,
    private val urls: List<String>,
    private val topics: List<String>,
    private val onUp: () -> Unit,
    private val onMessage: (topic: String, payload: ByteArray) -> Unit,
    private val changed: () -> Unit,
) {
    var up = false; private set
    var status = ""; private set
    private var index = 0
    val url get() = urls[index % urls.size]
    private var ws: WebSocket? = null
    private var reader = Mqtt.Reader()
    private val backoff = Backoff()
    private var wanted = false
    private val reconnect = Runnable { open() }
    /** Socket open but the broker never answered CONNECT. */
    private val noAck = Runnable { ws?.let { fail(it, ctx.getString(R.string.st_no_answer)) } }
    private val ping = object : Runnable {
        override fun run() { send(Mqtt.PINGREQ); main.postDelayed(this, 15_000) }
    }

    fun start() { wanted = true; open() }

    fun publish(topic: String, payload: ByteArray, retain: Boolean = false) = send(Mqtt.publish(topic, payload, retain))

    /** Leave this server now (the owner went silent on it): the backoff rule picks this one again or the next. */
    fun retry(why: String) { ws?.let { fail(it, why) } }

    /** The network is back: a socket that is not up connects again now, with a fresh backoff. */
    fun retryNow() {
        if (!wanted || up) return
        main.removeCallbacks(reconnect); main.removeCallbacks(noAck)
        ws?.cancel(); ws = null // its late callbacks no longer match
        backoff.reset()
        open()
    }

    fun close() {
        wanted = false
        main.removeCallbacks(reconnect); main.removeCallbacks(noAck); main.removeCallbacks(ping)
        ws?.let { it.send(Mqtt.DISCONNECT.toByteString()); it.close(1000, null) }
        ws = null
        up = false
    }

    private fun send(packet: ByteArray): Boolean = up && ws?.send(packet.toByteString()) == true

    private fun open() {
        if (!wanted) return
        val u = url
        reader = Mqtt.Reader() // a half packet from the old socket must not prefix the new stream
        status = ctx.getString(R.string.st_connecting, Wire.hostOf(u)); changed()
        val request = try {
            Request.Builder().url(u).header("Sec-WebSocket-Protocol", "mqtt").build()
        } catch (_: IllegalArgumentException) {
            return fail(null, ctx.getString(R.string.st_bad_server, Wire.hostOf(u)))
        }
        main.postDelayed(noAck, 15_000)
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(Mqtt.connect(Crypto.b64(Crypto.random(12)), 30).toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                main.post { if (ws === webSocket) reader.feed(data).forEach { onPacket(webSocket, it) } }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { fail(webSocket, ctx.getString(R.string.st_closed, code)) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post { fail(webSocket, t.message ?: t.javaClass.simpleName) }
            }
        })
    }

    private fun onPacket(socket: WebSocket, frame: ByteArray) {
        when (Mqtt.type(frame)) {
            2 -> { // CONNACK
                main.removeCallbacks(noAck)
                val code = Mqtt.connackCode(frame)
                if (code != 0) return fail(socket, ctx.getString(R.string.st_rejected, code))
                up = true
                status = ""
                backoff.up(SystemClock.elapsedRealtime())
                socket.send(Mqtt.subscribe(1, *topics.toTypedArray()).toByteString())
                main.removeCallbacks(ping); main.postDelayed(ping, 15_000)
                onUp()
                changed()
            }
            3 -> Mqtt.parsePublish(frame)?.takeIf { !it.retain }?.let { onMessage(it.topic, it.payload) }
        }
    }

    private fun fail(socket: WebSocket?, why: String) {
        if (socket != null && ws !== socket) return
        socket?.close(1000, null)
        ws = null
        up = false
        main.removeCallbacks(noAck); main.removeCallbacks(ping)
        if (!wanted) return
        val delay = backoff.next(SystemClock.elapsedRealtime())
        if (backoff.tries % 2 == 0) index++ // the 2nd, 4th … failure in a row: next server
        status = ctx.getString(R.string.st_retry, why, delay / 1000)
        main.postDelayed(reconnect, delay)
        changed()
    }
}
