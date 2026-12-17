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
import org.json.JSONArray
import org.json.JSONObject

/**
 * The controller side, the same thing the web page does: join someone's room and drive their toys,
 * or only browse the public list (apxxplug/v1/pub/<room>, plain JSON signed by the owner, sent by owners that opted in).
 */
/** [myName] = our chat name, sent in every hello so the owner can say who joined and left. */
class RemoteClient(private val ctx: Context, private val main: Handler, private val myName: () -> String, private val changed: () -> Unit) {
    /** [check] = key check of a password room (see RemoteLink.keyCheck), [brokers] = the owner's own servers. */
    class Listing(val room: String, val key: String?, val name: String, val desc: String, val ts: Long, val check: String?, val brokers: List<String>)
    /** [brokers] empty = the default servers. */
    class Link(val room: String, val key: String?, val brokers: List<String>, val check: String?)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS) // a dead network fails the socket, so reconnect and stop-on-loss run
        .build()

    var status = ""; private set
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
    private var brokerUrl = ""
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
    /** The same for info and chat lines. */
    private var lastInfoNow = 0L
    private var lastChatNow = 0L
    /** The owner's signed state came, but its time is far from ours: this phone's clock is off. */
    private var clockWrong = false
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
    private val pending = LinkedHashMap<String, JSONObject>() // latest command per type and toy
    private var lastSend = 0L
    private var beats = 0
    private var joins = 0
    private val reconnect = Runnable { open() }
    private val flush = Runnable { val all = pending.values.toList(); pending.clear(); all.forEach(::send) }
    private val keepAlive = object : Runnable {
        override fun run() {
            // Host drops controllers silent for 15 s. want: nothing from the owner yet, ask for info and state.
            if (room != null) send(JSONObject().put("type", "hello").put("want", !heard || info == null).put("name", RemoteLink.chatName(myName())))
            if (++beats % 4 == 0) ws?.send(Mqtt.PINGREQ.toByteString())
            main.postDelayed(this, 5000)
        }
    }

    /** The public list on [servers] (own servers, or the defaults when empty). */
    fun browse(servers: List<String>) = start(null, servers.ifEmpty { RemoteLink.DEFAULT_BROKERS })

    /** PBKDF2 for a password room takes a moment: done off the main thread. [brokers] tried in order, empty = defaults. */
    fun join(roomId: String, key: String?, password: String?, brokers: List<String>, check: String?) {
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
                start(r, brokers.ifEmpty { RemoteLink.DEFAULT_BROKERS })
            }
        }.start()
    }

    private fun start(r: RemoteLink.Room?, list: List<String>) {
        stop()
        room = r
        joining = r != null
        brokers = list
        brokerIndex = 0; retries = 0
        heard = false; lastNow = 0; lastInfoNow = 0; lastChatNow = 0; clockWrong = false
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
        set(false, "")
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

    /** Slider streams: at most one burst per 80 ms, latest value per command type and toy wins. */
    fun sendSoon(cmd: JSONObject) {
        pending[cmd.optString("type") + "/" + cmd.optString("toy")] = cmd
        val wait = lastSend + 80 - SystemClock.elapsedRealtime()
        main.removeCallbacks(flush)
        if (wait <= 0) flush.run() else main.postDelayed(flush, wait)
    }

    /** This phone's id in the room: the owner's state names it in `by`. */
    val id get() = me

    /** Toys of the room, in the owner's order: info (name, kind, cap, features). */
    val toys: List<JSONObject> get() = objects(info?.optJSONArray("toys"))

    /** Live state of a toy (on, source, by, level, speed, pattern, out). */
    fun toyState(id: String) = objects(state?.optJSONArray("toys")).firstOrNull { it.optString("id") == id }

    val online get() = state?.optBoolean("online", true) != false

    /** The room is full and we are not in: controls are off. */
    val full: Boolean get() {
        val st = state ?: return false
        val slots = st.optInt("slots", 0)
        val inside = st.optJSONArray("in") ?: return false
        return slots > 0 && (0 until inside.length()).none { inside.optString(it) == me } && inside.length() >= slots
    }
    /** The owner answered and we are in: also while a toy is off, the talk goes on. */
    val canChat get() = connected && room != null && info != null && online && !full

    fun say(name: String, text: String): Boolean {
        val t = RemoteLink.chatText(text)
        if (t.isEmpty() || !canChat) return false
        send(JSONObject().put("type", "chat").put("name", RemoteLink.chatName(name)).put("text", t))
        return true
    }

    fun stopToy(toy: String) {
        pending.keys.removeAll { it.endsWith("/$toy") }
        send(JSONObject().put("type", "stop").put("toy", toy))
    }

    /** Why the room cannot be used now, null when it can. */
    fun problem(): String? = when {
        !connected -> status
        clockWrong -> ctx.getString(R.string.st_clock)
        state == null -> status
        !online -> ctx.getString(R.string.st_owner_offline)
        full -> ctx.getString(R.string.st_full)
        else -> null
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
            return failed(null, ctx.getString(R.string.st_bad_server, RemoteLink.hostOf(brokerUrl)))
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
                set(true, if (r == null) "" else ctx.getString(R.string.st_waiting_owner))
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
                // Older than the last one, or far from our clock: a replay of an old message.
                // So a controller's clock must be within 10 minutes of the owner's (phones sync it anyway).
                val now = data.optLong("now")
                val far = kotlin.math.abs(now - System.currentTimeMillis()) > MAX_CLOCK_GAP_MS
                when {
                    p.topic == RemoteLink.topic(r, "i") -> {
                        if (now <= lastInfoNow || far) return
                        lastInfoNow = now
                        info = readInfo(data)
                        presets = objects(info?.optJSONArray("presets")).map(PatternSpec::fromJson)
                    }
                    p.topic == RemoteLink.topic(r, "s") -> {
                        if (now <= lastNow) return
                        if (clockWrong != far) { clockWrong = far; changed() }
                        if (far) return
                        lastNow = now
                        state = readState(data)
                        clockOffset = now - System.currentTimeMillis()
                        main.removeCallbacks(silence); main.postDelayed(silence, SILENCE_MS)
                    }
                    p.topic == RemoteLink.topic(r, "m") -> {
                        if (now <= lastChatNow || far) return
                        lastChatNow = now
                        chatLine(data, me)?.let(chat::add)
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
        const val MAX_TOYS = 32

        private fun List<Pair<String, String>>.value(key: String) = firstOrNull { it.first == key }?.second

        private fun objects(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }

        /** A chat line from the owner's `m`; null for an event this version does not know. */
        fun chatLine(d: JSONObject, me: String): ChatLine? {
            val from = d.optString("from")
            val event = d.opt("event")?.let { it as? String ?: return null }
            if (event != null && event != ChatLine.JOIN && event != ChatLine.LEAVE) return null
            return ChatLine(from, RemoteLink.chatName(d.optString("name")), if (event == null) RemoteLink.chatText(d.optString("text")) else "",
                mine = from == me, event = event)
        }

        /** Toys with a usable id, at most [MAX_TOYS]. */
        private fun toys(d: JSONObject) = objects(d.optJSONArray("toys"))
            .filter { (it.opt("id") as? String)?.length in 1..64 }.take(MAX_TOYS)

        /** A number from the owner: NaN and infinity (org.json reads them) become [default], then clamped. */
        private fun JSONObject.num(key: String, default: Double, min: Double, max: Double) =
            optDouble(key, default).let { if (it.isFinite()) it else default }.coerceIn(min, max)

        /**
         * Owner's info, trimmed like the web page does: texts cut to size, a sane cap, at most 32 toys.
         * Signed by the owner, but a broken or hostile owner app must not crash or flood us.
         */
        fun readInfo(d: JSONObject): JSONObject = JSONObject()
            .put("name", d.optString("name").take(80)).put("desc", d.optString("desc").take(2000))
            .put("presets", JSONArray(objects(d.optJSONArray("presets")).take(64)))
            .put("toys", JSONArray(toys(d).map { t ->
                JSONObject().put("id", t.getString("id")).put("name", t.optString("name").take(80)).put("kind", t.optString("kind").take(32))
                    .put("cap", t.num("cap", 100.0, 0.0, 100.0).toInt()).put("features", t.optJSONArray("features") ?: JSONArray())
            }))

        /** Owner's state with every toy's numbers made finite and in range: level 0..100, speed 0.1..10, out -1..1. */
        fun readState(d: JSONObject): JSONObject = d.put("toys", JSONArray(toys(d).map { t ->
            val out = t.optJSONArray("out")
            JSONObject().put("id", t.getString("id")).put("on", t.optBoolean("on", true))
                .put("source", t.optString("source")).put("by", t.optString("by"))
                .put("level", t.num("level", 0.0, 0.0, 100.0).toInt()).put("speed", t.num("speed", 1.0, 0.1, 10.0))
                .put("pattern", t.optJSONObject("pattern"))
                .put("out", JSONArray((0 until (out?.length() ?: 0)).map { out!!.optDouble(it) }.filter { it.isFinite() }.map { it.coerceIn(-1.0, 1.0) }))
        }))

        /** Any link whose fragment is a room ("#r=..&k=.."), whatever the scheme and host, or just the fragment. */
        fun parseLink(text: String): Link? {
            val frag = text.trim().substringAfter('#', "")
            val m = try {
                frag.split('&').mapNotNull { kv ->
                    val i = kv.indexOf('=')
                    if (i <= 0) null else kv.substring(0, i) to URLDecoder.decode(kv.substring(i + 1), "UTF-8")
                }
            } catch (e: IllegalArgumentException) { return null } // a stray % from a mangled link
            val r = m.value("r")?.takeIf { ROOM_ID.matches(it) } ?: return null
            val k = m.value("k")
            val c = m.value("c")
            if (!keyOrCheck(k, c)) return null
            // A bad server makes the whole link bad: falling back to the defaults would join somewhere else.
            val b = m.filter { it.first == "b" }.map { it.second }
            if (!servers(b)) return null
            return Link(r, k, b, c)
        }

        /** Exactly one of a room key (no password) or a password check, each well formed. */
        private fun keyOrCheck(k: String?, c: String?) =
            if (k != null) c == null && KEY.matches(k) else c != null && CHECK.matches(c)

        private fun servers(b: List<String>) = b.size <= RemoteLink.MAX_SERVERS && b.all(RemoteLink::isBroker)

        /** Public list entries come from anyone on the broker: owner signature checked, all fields validated. Empty = removed. */
        fun parseListing(roomId: String, payload: ByteArray): Listing? {
            if (!ROOM_ID.matches(roomId) || payload.isEmpty() || payload.size > 4096) return null
            return try {
                val j = Envelope.open(roomId, RemoteLink.LOBBY + roomId, JSONObject(String(payload, Charsets.UTF_8))) ?: return null
                val k = j.opt("k") as? String
                val c = j.opt("c") as? String
                if (!keyOrCheck(k, c) || (j.has("k") && k == null) || (j.has("c") && c == null)) return null
                val b = j.optJSONArray("b")?.let { a -> (0 until a.length()).map { a.opt(it) as? String ?: return null } } ?: emptyList()
                if (!servers(b)) return null
                Listing(roomId, k, RemoteLink.chatText(j.optString("name")).take(80).ifEmpty { "?" }, j.optString("desc").take(300), j.optLong("ts"), c, b)
            } catch (e: Throwable) { // Throwable: deeply nested JSON overflows the stack
                null
            }
        }
    }
}
