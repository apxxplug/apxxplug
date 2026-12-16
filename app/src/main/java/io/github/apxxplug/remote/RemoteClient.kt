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
 * or only browse the public list (apxxplug/v1/pub/<room>, plain JSON signed by the owner, sent by owners that opted in).
 */
class RemoteClient(private val ctx: Context, private val main: Handler, private val changed: () -> Unit) {
    /** [check] = key check of a password room (see RemoteLink.keyCheck). */
    class Listing(val room: String, val key: String?, val title: String, val desc: String, val ts: Long, val check: String? = null)
    class Link(val room: String, val key: String?, val broker: String?, val alsoDefaults: Boolean = false, val check: String? = null)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS) // a dead network fails the socket, so reconnect and stop-on-loss run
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
    val chat = Chat()
    var brokerUrl = ""; private set
    private val listings = HashMap<String, Listing>()

    private var brokers = RemoteLink.DEFAULT_BROKERS
    private var brokerIndex = 0
    private var retries = 0
    private var ws: WebSocket? = null
    private var reader = Mqtt.Reader()
    /** Something valid came from the owner on this connection. */
    private var heard = false
    /** Owner's time of the newest state: an older one is a replay. */
    private var lastNow = 0L
    /** The same for chat lines. */
    private var lastChatNow = 0L
    private var upSince = 0L
    /** New key for every join: commands are signed with it and our id is its hash, unlinkable across rooms. */
    private var signer = Envelope.newOwner()
    private var me = signer.roomId
    private var seq = 0L
    private var clockOffset = 0L
    /** No CONNACK in time: try again. */
    private val noAck = Runnable { ws?.let { failed(it, ctx.getString(R.string.st_no_answer)) } }
    /** Owner silent: it shows offline; with more brokers it may be on another one, so move on. */
    private val silence = Runnable {
        state = state?.put("online", false)
        if (brokers.size > 1) ws?.let { retries = 0; brokerIndex++; failed(it, ctx.getString(R.string.st_owner_elsewhere)) }
        else changed()
    }
    private val pending = LinkedHashMap<String, JSONObject>() // latest command per type
    private var lastSend = 0L
    private var beats = 0
    private var joins = 0
    private val reconnect = Runnable { open() }
    private val flush = Runnable { val all = pending.values.toList(); pending.clear(); all.forEach(::send) }
    private val keepAlive = object : Runnable {
        override fun run() {
            // Host drops controllers silent for 15 s. want: nothing from the owner yet, ask for info and state.
            if (room != null) send(JSONObject().put("type", "hello").put("want", !heard))
            if (++beats % 4 == 0) ws?.send(Mqtt.PINGREQ.toByteString())
            main.postDelayed(this, 5000)
        }
    }

    fun browse() = start(null, RemoteLink.DEFAULT_BROKERS)

    /** PBKDF2 for a password room takes a moment: done off the main thread. */
    fun join(roomId: String, key: String?, password: String?, broker: String?, alsoDefaults: Boolean = false, check: String? = null) {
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
                // Wrong password: stay on the room view (joining) so the error shows there, with Disconnect to go back.
                if (check != null && RemoteLink.keyCheck(r.key) != check) { wanted = false; set(false, ctx.getString(R.string.st_bad_key)); return@post }
                start(r, if (broker == null) RemoteLink.DEFAULT_BROKERS else listOf(broker) + (if (alsoDefaults) RemoteLink.DEFAULT_BROKERS else emptyList()))
            }
        }.start()
    }

    private fun start(r: RemoteLink.Room?, list: List<String>) {
        stop()
        room = r
        joining = r != null
        brokers = list
        brokerIndex = 0; retries = 0
        heard = false; lastNow = 0; lastChatNow = 0
        signer = Envelope.newOwner(); me = signer.roomId; seq = 0
        wanted = true
        open()
    }

    fun stop() {
        joins++
        wanted = false
        main.removeCallbacks(reconnect); main.removeCallbacks(keepAlive); main.removeCallbacks(flush)
        main.removeCallbacks(noAck); main.removeCallbacks(silence)
        if (room != null) send(JSONObject().put("type", "bye")) // host drops us at once instead of after 15-25 s
        ws?.let { it.send(Mqtt.DISCONNECT.toByteString()); it.close(1000, null) }
        ws = null
        room = null; joining = false; info = null; state = null; presets = emptyList(); pending.clear(); chat.clear()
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
        cmd.put("seq", ++seq).put("ts", System.currentTimeMillis() + clockOffset)
        val t = RemoteLink.topic(r, "c")
        socket.send(Mqtt.publish(t, RemoteLink.seal(r, t, Envelope.sign(signer, t, cmd)), false).toByteString())
        lastSend = SystemClock.elapsedRealtime()
    }

    /** Slider streams: at most one burst per 80 ms, latest value per command type wins. */
    fun sendSoon(cmd: JSONObject) {
        pending[cmd.optString("type")] = cmd
        val wait = lastSend + 80 - SystemClock.elapsedRealtime()
        main.removeCallbacks(flush)
        if (wait <= 0) flush.run() else main.postDelayed(flush, wait)
    }

    /** The owner paused everything with STOP, or the room is full and we are not in: controls are off. */
    val paused get() = state?.optBoolean("paused") == true
    val full: Boolean get() {
        val st = state ?: return false
        val slots = st.optInt("slots", 0)
        val inside = st.optJSONArray("in") ?: return false
        return slots > 0 && (0 until inside.length()).none { inside.optString(it) == me } && inside.length() >= slots
    }
    val canControl get() = connected && room != null && state?.optBoolean("online", true) != false && !paused && !full

    /** The owner answered and we are in: also while the toy is stopped, the talk goes on. */
    val canChat get() = connected && room != null && info != null && state?.optBoolean("online", true) != false && !full

    fun say(name: String, text: String): Boolean {
        val t = RemoteLink.chatText(text)
        if (t.isEmpty() || !canChat) return false
        send(JSONObject().put("type", "chat").put("name", RemoteLink.chatName(name)).put("text", t))
        return true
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
        if (paused) return ctx.getString(R.string.st_paused)
        if (full) return ctx.getString(R.string.st_full)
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
        reader = Mqtt.Reader()
        set(false, ctx.getString(R.string.st_connecting, RemoteLink.hostOf(brokerUrl)))
        main.removeCallbacks(noAck); main.postDelayed(noAck, RemoteLink.CONNECT_TIMEOUT_MS)
        val request = try {
            Request.Builder().url(brokerUrl).header("Sec-WebSocket-Protocol", "mqtt").build()
        } catch (e: IllegalArgumentException) {
            return failed(null, ctx.getString(R.string.st_bad_broker))
        }
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(Mqtt.connect(RemoteLink.randomId(12), 30).toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = bytes.toByteArray()
                main.post { if (ws === webSocket) reader.feed(frame).forEach { onFrame(webSocket, it) } }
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
                main.removeCallbacks(noAck)
                if (Mqtt.connackCode(frame) != 0) return failed(socket, ctx.getString(R.string.st_rejected, Mqtt.connackCode(frame)))
                if (r == null) {
                    socket.send(Mqtt.subscribe(1, RemoteLink.LOBBY + "+").toByteString())
                    socket.send(Mqtt.publish(RemoteLink.ASK, ByteArray(0), false).toByteString()) // listed owners answer
                } else {
                    socket.send(Mqtt.subscribe(2, RemoteLink.topic(r, "i"), RemoteLink.topic(r, "s"), RemoteLink.topic(r, "m")).toByteString())
                    heard = false // ask the owner again: maybe a new broker, maybe a new owner session
                    main.removeCallbacks(silence); main.postDelayed(silence, SILENCE_MS)
                }
                upSince = SystemClock.elapsedRealtime()
                set(true, ctx.getString(if (r == null) R.string.st_listing else R.string.st_waiting_owner))
                main.removeCallbacks(keepAlive); keepAlive.run()
            }
            3 -> {
                val p = Mqtt.parsePublish(frame) ?: return
                if (p.topic.startsWith(RemoteLink.LOBBY)) {
                    val id = p.topic.removePrefix(RemoteLink.LOBBY)
                    val l = parseListing(id, p.payload)
                    if (l != null && (id in listings || listings.size < MAX_LISTINGS)) listings[id] = l
                    else if (p.payload.isEmpty()) listings.remove(id) // junk does not remove an entry
                    return changed()
                }
                if (r == null) return
                // Anyone can write here: garbage, a fake or a replay is skipped, it never kicks us out.
                if (p.payload.size > MAX_OWNER_MESSAGE) return
                val data = RemoteLink.openSigned(r, p.topic, p.payload) ?: return
                when {
                    p.topic == RemoteLink.topic(r, "i") -> {
                        info = data
                        val a = data.optJSONArray("presets")
                        presets = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(PatternSpec::fromJson) }
                    }
                    p.topic == RemoteLink.topic(r, "s") -> {
                        val now = data.optLong("now")
                        // Older than the last one, or far from our clock: a replay of an old message.
                        // So a controller's clock must be within 10 minutes of the owner's (phones sync it anyway).
                        if (now <= lastNow || kotlin.math.abs(now - System.currentTimeMillis()) > MAX_CLOCK_GAP_MS) return
                        lastNow = now
                        state = data
                        clockOffset = now - System.currentTimeMillis()
                        main.removeCallbacks(silence); main.postDelayed(silence, SILENCE_MS)
                    }
                    p.topic == RemoteLink.topic(r, "m") -> {
                        val now = data.optLong("now")
                        if (now <= lastChatNow || kotlin.math.abs(now - System.currentTimeMillis()) > MAX_CLOCK_GAP_MS) return // replay
                        lastChatNow = now
                        val from = data.optString("from")
                        chat.add(ChatLine(from, RemoteLink.chatName(data.optString("name")), RemoteLink.chatText(data.optString("text")), mine = from == me))
                    }
                }
                heard = true
                changed()
            }
        }
    }

    private fun failed(socket: WebSocket?, why: String) {
        if (socket != null && ws !== socket) return
        socket?.close(1000, null)
        ws = null
        main.removeCallbacks(keepAlive); main.removeCallbacks(noAck); main.removeCallbacks(silence)
        if (!wanted) return
        if (upSince > 0 && SystemClock.elapsedRealtime() - upSince > RemoteLink.STABLE_MS) retries = 0 // a broker that drops us at once keeps backing off
        upSince = 0
        if (retries % 2 == 1) brokerIndex++ // a blip: try the same broker once more before the next one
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
        private val CHECK = Regex("[A-Za-z0-9_-]{8}")
        /** Owner sends state every 10 s while we are in: 25 s of nothing and it is gone. */
        const val SILENCE_MS = 25_000L
        const val MAX_CLOCK_GAP_MS = 600_000L
        const val MAX_OWNER_MESSAGE = 262_144
        const val MAX_LISTINGS = 300

        /** Accepts the full page link or just its "#r=..&k=.." part. */
        fun parseLink(text: String): Link? {
            val frag = text.trim().substringAfter('#', "")
            val m = try {
                frag.split('&').mapNotNull { kv ->
                    val i = kv.indexOf('=')
                    if (i <= 0) null else kv.substring(0, i) to URLDecoder.decode(kv.substring(i + 1), "UTF-8")
                }.toMap()
            } catch (e: IllegalArgumentException) { return null } // a stray % from a mangled link
            val r = m["r"]?.takeIf { ROOM_ID.matches(it) } ?: return null
            val k = m["k"]
            if (k != null && !KEY.matches(k)) return null
            return Link(r, k, m["b"]?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") }, m["d"] == "1", m["c"]?.takeIf { CHECK.matches(it) })
        }

        /** Public list entries come from anyone on the broker: owner signature checked, all fields validated. Empty = removed. */
        fun parseListing(roomId: String, payload: ByteArray): Listing? {
            if (!ROOM_ID.matches(roomId) || payload.isEmpty() || payload.size > 4096) return null
            return try {
                val j = Envelope.open(roomId, RemoteLink.LOBBY + roomId, JSONObject(String(payload, Charsets.UTF_8))) ?: return null
                val k = if (j.has("k")) j.getString("k").takeIf { KEY.matches(it) } ?: return null else null
                Listing(roomId, k, j.optString("title").take(80), j.optString("desc").take(300), j.optLong("ts"),
                    j.optString("c").takeIf { CHECK.matches(it) })
            } catch (e: Throwable) { // Throwable: deeply nested JSON overflows the stack
                null
            }
        }
    }
}
