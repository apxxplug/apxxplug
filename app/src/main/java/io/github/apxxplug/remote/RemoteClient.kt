package io.github.apxxplug.remote

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import io.github.apxxplug.R
import io.github.apxxplug.toy.PatternSpec
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * The controller side, the same thing the web page does: join someone's room and drive their toy,
 * or only browse the public list (apxxplug/v1/pub/<room>, plain JSON, retained, published by hosts that opted in).
 */
class RemoteClient(private val ctx: Context, private val main: Handler, private val changed: () -> Unit) {
    class Listing(val room: String, val key: String?, val title: String, val desc: String, val ts: Long)
    class Link(val room: String, val key: String?, val broker: String?)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    var status = ctx.getString(R.string.st_off); private set
    var wanted = false; private set
    var connected = false; private set
    /** null = only browsing the public list. */
    var room: RemoteLink.Room? = null; private set
    /** In a room or deriving its key (false while only browsing). */
    var joining = false; private set
    var info: JSONObject? = null; private set
    var state: JSONObject? = null; private set
    var presets = listOf<PatternSpec>(); private set
    var brokerUrl = ""; private set
    private val listings = HashMap<String, Listing>()

    private var brokers = RemoteLink.DEFAULT_BROKERS
    private var brokerIndex = 0
    private var retries = 0
    private var ws: WebSocket? = null
    private val me = "a" + RemoteLink.randomId(6)
    private var seq = 0L
    private var clockOffset = 0L
    private val pending = LinkedHashMap<String, JSONObject>() // latest command per type
    private var lastSend = 0L
    private var beats = 0
    private var joins = 0
    private val reconnect = Runnable { open() }
    private val flush = Runnable { val all = pending.values.toList(); pending.clear(); all.forEach(::send) }
    private val keepAlive = object : Runnable {
        override fun run() {
            if (room != null) send(JSONObject().put("type", "hello")) // host drops controllers silent for 20 s
            if (++beats % 4 == 0) ws?.send(Mqtt.PINGREQ.toByteString())
            main.postDelayed(this, 5000)
        }
    }

    fun browse() = start(null, RemoteLink.DEFAULT_BROKERS)

    /** PBKDF2 for a password room takes a moment: done off the main thread. */
    fun join(roomId: String, key: String?, password: String?, broker: String?) {
        stop()
        wanted = true
        joining = true
        val gen = joins // a newer join or stop wins over this one
        set(false, ctx.getString(R.string.st_key))
        Thread {
            val r = try { RemoteLink.roomFrom(roomId, key, if (key == null) password else null) } catch (e: Exception) { null }
            main.post {
                if (gen != joins) return@post
                if (r == null) { wanted = false; joining = false; set(false, ctx.getString(R.string.st_bad_link)); return@post }
                start(r, broker?.let { listOf(it) } ?: RemoteLink.DEFAULT_BROKERS)
            }
        }.start()
    }

    private fun start(r: RemoteLink.Room?, list: List<String>) {
        stop()
        room = r
        joining = r != null
        brokers = list
        brokerIndex = 0; retries = 0
        wanted = true
        open()
    }

    fun stop() {
        joins++
        wanted = false
        main.removeCallbacks(reconnect); main.removeCallbacks(keepAlive); main.removeCallbacks(flush)
        ws?.let { it.send(Mqtt.DISCONNECT.toByteString()); it.close(1000, null) }
        ws = null
        room = null; joining = false; info = null; state = null; presets = emptyList(); pending.clear()
        listings.clear()
        set(false, ctx.getString(R.string.st_off))
    }

    fun publicRooms(): List<Listing> {
        val now = System.currentTimeMillis()
        return listings.values.filter { kotlin.math.abs(now - it.ts) < RemoteLink.LISTING_MAX_AGE_MS }.sortedByDescending { it.ts }
    }

    fun send(cmd: JSONObject) {
        val r = room ?: return
        val socket = ws ?: return
        if (!connected) return
        cmd.put("id", me).put("seq", ++seq).put("ts", System.currentTimeMillis() + clockOffset)
        val t = RemoteLink.topic(r, "c")
        socket.send(Mqtt.publish(t, RemoteLink.seal(r, t, cmd), false).toByteString())
        lastSend = SystemClock.elapsedRealtime()
    }

    /** Slider streams: at most one burst per 80 ms, latest value per command type wins. */
    fun sendSoon(cmd: JSONObject) {
        pending[cmd.optString("type")] = cmd
        val wait = lastSend + 80 - SystemClock.elapsedRealtime()
        main.removeCallbacks(flush)
        if (wait <= 0) flush.run() else main.postDelayed(flush, wait)
    }

    fun stopToy() {
        pending.clear(); main.removeCallbacks(flush)
        send(JSONObject().put("type", "stop"))
    }

    fun statusText(): String {
        if (!connected) return status
        if (room == null) return ctx.getString(R.string.st_public_n, publicRooms().size)
        val st = state ?: return status
        if (!st.optBoolean("online", true)) return ctx.getString(R.string.st_owner_offline)
        val who = when (st.optString("source")) {
            "local" -> ctx.getString(R.string.who_owner)
            "intiface" -> "Intiface"
            "remote" -> ctx.getString(R.string.who_remote)
            else -> "?"
        }
        val cap = info?.optInt("cap", 100)?.takeIf { it < 100 }?.let { " · " + ctx.getString(R.string.st_cap, it) } ?: ""
        return ctx.getString(R.string.st_joined, who, st.optInt("controllers")) + cap
    }

    private fun open() {
        if (!wanted) return
        brokerUrl = brokers[brokerIndex % brokers.size]
        set(false, ctx.getString(R.string.st_connecting, RemoteLink.hostOf(brokerUrl)))
        val request = try {
            Request.Builder().url(brokerUrl).header("Sec-WebSocket-Protocol", "mqtt").build()
        } catch (e: IllegalArgumentException) {
            return failed(null, ctx.getString(R.string.st_bad_broker))
        }
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(Mqtt.connect(me + RemoteLink.randomId(3), 30, null, null, false).toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = bytes.toByteArray()
                main.post { if (ws === webSocket) onFrame(webSocket, frame) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { failed(webSocket, ctx.getString(R.string.st_closed, code)) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post { failed(webSocket, t.message ?: t.javaClass.simpleName) }
            }
        })
    }

    private fun onFrame(socket: WebSocket, frame: ByteArray) {
        val r = room
        when (Mqtt.type(frame)) {
            2 -> {
                if (Mqtt.connackCode(frame) != 0) return failed(socket, ctx.getString(R.string.st_rejected, Mqtt.connackCode(frame)))
                if (r == null) socket.send(Mqtt.subscribe(1, RemoteLink.LOBBY + "+").toByteString())
                else {
                    socket.send(Mqtt.subscribe(2, RemoteLink.topic(r, "i")).toByteString())
                    socket.send(Mqtt.subscribe(3, RemoteLink.topic(r, "s")).toByteString())
                }
                retries = 0
                set(true, ctx.getString(if (r == null) R.string.st_listing else R.string.st_waiting_owner))
                main.removeCallbacks(keepAlive); keepAlive.run()
            }
            3 -> {
                val p = Mqtt.parsePublish(frame) ?: return
                if (p.topic.startsWith(RemoteLink.LOBBY)) {
                    val id = p.topic.removePrefix(RemoteLink.LOBBY)
                    val l = parseListing(id, p.payload)
                    if (l == null) listings.remove(id) else listings[id] = l
                    return changed()
                }
                if (r == null) return
                val data = RemoteLink.open(r, p.topic, p.payload)
                when {
                    data == null -> if (p.topic.endsWith("/i")) set(true, ctx.getString(R.string.st_bad_key))
                    p.topic == RemoteLink.topic(r, "i") -> {
                        info = data
                        val a = data.optJSONArray("presets")
                        presets = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(PatternSpec::fromJson) }
                    }
                    p.topic == RemoteLink.topic(r, "s") -> {
                        state = data
                        if (data.has("now")) clockOffset = data.optLong("now") - System.currentTimeMillis()
                    }
                }
                changed()
            }
        }
    }

    private fun failed(socket: WebSocket?, why: String) {
        if (socket != null && ws !== socket) return
        ws = null
        main.removeCallbacks(keepAlive)
        if (!wanted) return
        brokerIndex++
        val delay = (1000L shl retries.coerceAtMost(5)).coerceAtMost(30_000)
        retries++
        set(false, ctx.getString(R.string.st_retry, why, delay / 1000))
        main.postDelayed(reconnect, delay)
    }

    private fun set(isConnected: Boolean, text: String) {
        connected = isConnected
        status = text
        changed()
    }

    companion object {
        private val ROOM_ID = Regex("[A-Za-z0-9_-]{16}")
        private val KEY = Regex("[A-Za-z0-9_-]{43}")

        /** Accepts the full page link or just its "#r=..&k=.." part. */
        fun parseLink(text: String): Link? {
            val frag = text.trim().substringAfter('#', "")
            val m = frag.split('&').mapNotNull { kv ->
                val i = kv.indexOf('=')
                if (i <= 0) null else kv.substring(0, i) to URLDecoder.decode(kv.substring(i + 1), "UTF-8")
            }.toMap()
            val r = m["r"]?.takeIf { ROOM_ID.matches(it) } ?: return null
            val k = m["k"]
            if (k != null && !KEY.matches(k)) return null
            return Link(r, k, m["b"]?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") })
        }

        /** Public list entries come from anyone on the broker: validate everything. Empty payload = removed. */
        fun parseListing(roomId: String, payload: ByteArray): Listing? {
            if (!ROOM_ID.matches(roomId) || payload.isEmpty()) return null
            return try {
                val j = JSONObject(String(payload, Charsets.UTF_8))
                val k = if (j.has("k")) j.getString("k").takeIf { KEY.matches(it) } ?: return null else null
                Listing(roomId, k, j.optString("title").take(80), j.optString("desc").take(300), j.optLong("ts"))
            } catch (e: Exception) {
                null
            }
        }
    }
}
