package io.github.apxxplug.intiface

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import io.github.apxxplug.Backoff
import io.github.apxxplug.R
import io.github.apxxplug.http
import java.util.concurrent.TimeUnit
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * Client for Intiface's "Device WebSocket Server" (default port 54817).
 * We present ourselves as a websocket device; Intiface user config maps our identifier to the
 * "omobo" protocol (one vibrator, 0..100), so Intiface sends us frames a1 04 04 01 <level> ff 55.
 */
class IntifaceLink(
    private val ctx: Context,
    private val main: Handler,
    /** Level 0..100 from Intiface. */
    private val onLevel: (Int) -> Unit,
    /** The link went down: the toy must not keep Intiface's last level. */
    private val onLost: () -> Unit,
    private val changed: () -> Unit,
) {
    // Intiface pings every 10 s, OkHttp answers pongs itself. A dead link fails the socket in ~10 s: the toy stops, reconnect runs.
    private val client = http.newBuilder().connectTimeout(5, TimeUnit.SECONDS).pingInterval(5, TimeUnit.SECONDS).build()

    var status = ctx.getString(R.string.st_disconnected); private set
    var connected = false; private set
    var wanted = false; private set

    private var ws: WebSocket? = null
    private var url = ""
    private var handshake = ""
    private val backoff = Backoff()
    private val reconnect = Runnable { open() }

    fun connect(url: String, identifier: String, address: String) {
        disconnect()
        this.url = url
        handshake = """{"identifier":"$identifier","address":"$address","version":0}"""
        wanted = true
        backoff.reset()
        open()
    }

    fun disconnect() {
        wanted = false
        main.removeCallbacks(reconnect)
        ws?.close(1000, null)
        ws = null
        setState(false, ctx.getString(R.string.st_disconnected))
    }

    /** The network is back: connect again now instead of waiting out the backoff. */
    fun retryNow() {
        if (!wanted || connected) return
        main.removeCallbacks(reconnect)
        ws?.cancel(); ws = null
        backoff.reset()
        open()
    }

    private fun open() {
        if (!wanted) return
        setState(false, ctx.getString(R.string.st_connecting, url))
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            wanted = false
            return setState(false, ctx.getString(R.string.st_bad_address, e.message))
        }
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(handshake)
                main.post { if (ws === webSocket) { backoff.up(SystemClock.elapsedRealtime()); setState(true, ctx.getString(R.string.st_intiface_ok)) } }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val level = parseOmobo(bytes.toByteArray()) ?: return
                main.post { if (ws === webSocket) onLevel(level) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
                lost(webSocket, ctx.getString(R.string.st_closed, code))

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                lost(webSocket, t.message ?: t.javaClass.simpleName)
        })
    }

    private fun lost(socket: WebSocket, why: String) {
        main.post { onLost(socket, why) }
    }

    private fun onLost(socket: WebSocket, why: String) {
        if (ws !== socket) return
        ws = null
        if (!wanted) return
        val delay = backoff.next(SystemClock.elapsedRealtime())
        setState(false, ctx.getString(R.string.st_retry, why, delay / 1000))
        main.postDelayed(reconnect, delay)
    }

    private fun setState(isConnected: Boolean, text: String) {
        val wasConnected = connected
        connected = isConnected
        status = text
        if (wasConnected && !isConnected) onLost()
        changed()
    }
}

/** Omobo vibrate frame from buttplug's omobo.rs: a1 04 04 01 <speed 0..100> ff 55. */
fun parseOmobo(b: ByteArray): Int? {
    if (b.size != 7) return null
    val head = byteArrayOf(0xA1.toByte(), 0x04, 0x04, 0x01)
    if (!b.copyOfRange(0, 4).contentEquals(head) || b[5] != 0xFF.toByte() || b[6] != 0x55.toByte()) return null
    return (b[4].toInt() and 0xFF).coerceIn(0, 100)
}
