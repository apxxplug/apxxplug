package io.github.apxxplug.remote

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import io.github.apxxplug.R
import io.github.apxxplug.toy.PatternSpec
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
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
 * Remote control over public MQTT brokers, no own server needed. The owner's phone is in the room on
 * every broker of its list at once, so a controller finds it whichever broker it reaches.
 * Announce brokers (the defaults, when the owner has own servers) only carry the public list entry.
 *
 * Topics apxxplug/v1/<room>/{i,s,c,m}:
 *   i = info (name, description, presets, toys with their features, now), signed by the owner
 *   s = live state (per toy: on, source, level, pattern, output), signed by the owner; sent on change and
 *       every 10 s while someone is in, so controllers can tell a silent owner is gone
 *   c = commands from controllers, each signed with a key the controller makes for this join
 *   m = chat, signed by the owner: its own lines and the ones controllers send as "chat" commands, so a
 *       line reaches every controller whichever broker it is on, and nobody can write in someone's name;
 *       also "joined" / "left" lines (event) when a controller comes or goes
 * Nothing is retained: the broker keeps no trace of a room. A controller asks with "hello" + want and
 * the owner answers with i and s; no owner, no answer, the controller waits.
 * Every payload is AES-256-GCM sealed with the room key, topic as associated data, so the broker sees
 * only noise. Key = random (in the link after #) or PBKDF2(password).
 * Commands carry sequence + host-clock time: replays are dropped. The controller id is the hash of its
 * signing key, so nobody can kick or block someone else by sending in their name.
 */
class RemoteLink(
    private val ctx: Context,
    private val main: Handler,
    private val host: Host,
    private val changed: () -> Unit,
) {
    interface Host {
        fun info(): JSONObject
        fun state(): JSONObject
        /** [id] = the controller that signed it. */
        fun onCommand(id: String, cmd: JSONObject)
        /** Public list entry (name, desc), or null when the owner did not opt in. */
        fun listing(): JSONObject?
        /** Nobody has been sending for a while while remote was in control. */
        fun onControllersGone()
        /** One controller left (bye or timeout): what it set must not keep running for the others. */
        fun onControllerLeft(id: String)
        /** 0 = no limit. */
        fun maxControllers(): Int
    }

    /** [owner] is set on the owner's side only: it signs info and state. */
    class Room(val id: String, val key: ByteArray, val keyInLink: String?, val owner: Envelope.Owner? = null)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS) // a dead network fails the socket, so reconnect and stop-on-loss run
        .build()

    var status = ""; private set
    /** Up on a room broker: controllers can reach us. */
    val connected get() = conns.any { it.up && it.inRoom }
    var wanted = false; private set
    var controllers = 0; private set
    var room: Room? = null; private set
    val chat = Chat()
    /** Accepted controllers, in order of arrival: with a limit, only these may send. */
    val accepted get() = lastSeen.keys.toList()

    private var conns = listOf<Conn>()
    /** Own servers, put in the list entry so viewers on other brokers join there. */
    private var brokers = DEFAULT_BROKERS
    private val lastSeq = HashMap<String, Long>()
    private val lastSeen = LinkedHashMap<String, Long>()
    /** Commands sealed before the room started are replays from an earlier run (lastSeq is memory only). */
    private var startedAt = 0L
    private val chatAt = HashMap<String, Long>()
    /** Chat name each controller last gave, for its join and leave lines. */
    private val names = HashMap<String, String>()
    private var lastStateSent = 0L
    /** Our entry is on the public list: only then an empty payload removes it (else it would show our id). */
    private var listed = false
    private var statePending = false
    private var ticks = 0
    private val tick = object : Runnable {
        override fun run() {
            conns.forEach { it.ping() }
            pruneControllers()
            if (controllers > 0) publishState() // heartbeat: silence means the owner is gone
            if (++ticks % 6 == 0) publishListing() // viewers hide entries older than 5 minutes
            main.postDelayed(this, 10_000)
        }
    }
    private val flushState = Runnable { publishState() }
    /** Answers to "want" and list requests, at most once a second each: anyone with the key can ask. */
    private val answerRoom = Limited { publishInfo(); publishState() }
    private val answerList = Limited { publishListing() }
    private val infoSoon = Limited { publishInfo() }

    private inner class Limited(val action: () -> Unit) : Runnable {
        private var last = 0L
        private var queued = false
        override fun run() { queued = false; last = SystemClock.elapsedRealtime(); action() }
        fun ask() {
            if (queued) return
            queued = true
            main.postDelayed(this, (last + 1000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        }
        fun cancel() { queued = false; main.removeCallbacks(this) }
    }

    /** In the room on every one of [brokers]; on [announce] only on the public list. */
    fun start(room: Room, brokers: List<String>, announce: List<String>) {
        if (this.room?.id != room.id) chat.clear() // same room (new broker list): the talk goes on
        stop()
        this.room = room
        this.brokers = brokers
        startedAt = System.currentTimeMillis()
        wanted = true
        conns = brokers.map { Conn(it, true) } + (announce - brokers.toSet()).map { Conn(it, false) }
        conns.forEach { it.open() }
        main.postDelayed(tick, 10_000)
        updateStatus()
    }

    /** Leave: controllers in the room see "offline" and wait, viewers drop the list entry. Nothing stays behind. */
    fun stop() {
        if (controllers > 0) host.onControllersGone() // a room restart drops everyone: their output must not keep running
        wanted = false
        main.removeCallbacks(tick); main.removeCallbacks(flushState); answerRoom.cancel(); answerList.cancel(); infoSoon.cancel()
        room?.let { r ->
            val offline = sealed(r, "s", JSONObject().put("online", false).put("now", now()))
            conns.forEach { c ->
                if (c.inRoom) c.send(Mqtt.publish(topic(r, "s"), offline, false))
                if (listed) c.send(Mqtt.publish(LOBBY + r.id, ByteArray(0), false))
            }
        }
        listed = false
        conns.forEach { it.close() }
        conns = emptyList()
        controllers = 0
        lastSeen.clear()
        names.clear()
        status = ""
        changed()
    }

    /** [now] lets controllers drop a replayed old info, like an old state. */
    fun publishInfo() = publish("i") { host.info().put("now", now()) }

    /** Owner writes as [name]: only with someone in, else nobody would read it. */
    fun say(name: String, text: String): Boolean {
        val t = chatText(text)
        if (t.isEmpty() || !connected || controllers == 0) return false
        relay("", name, t)
        return true
    }

    /** [from] = controller id, "" = the owner. [event] = join / leave instead of a text. */
    private fun relay(from: String, name: String, text: String, event: String? = null) {
        chat.add(ChatLine(from, name, text, mine = from.isEmpty(), event = event))
        publish("m") {
            JSONObject().put("from", from).put("name", name).put("now", now()).apply { if (event != null) put("event", event) else put("text", text) }
        }
        changed()
    }

    private fun left(id: String) { host.onControllerLeft(id); relay(id, names.remove(id) ?: "?", "", ChatLine.LEAVE) }

    /** Settings changed: info (and state) within a second, not on every fader step. */
    fun infoChanged() = infoSoon.ask()
    fun listingChanged() = answerList.ask()

    /** Owner's time, never going back (a clock set back would look like a replay to controllers). */
    private var lastNow = 0L
    private fun now(): Long { lastNow = maxOf(lastNow + 1, System.currentTimeMillis()); return lastNow }

    private fun publish(kind: String, data: () -> JSONObject) {
        val r = room ?: return
        if (!connected) return
        val blob = sealed(r, kind, data())
        conns.forEach { if (it.inRoom) it.send(Mqtt.publish(topic(r, kind), blob, false)) }
    }

    /**
     * Public list entry, plain JSON signed by the owner, sent when a viewer asks and every 60 s. Carries
     * the room key when there is no password, so anyone on the list can join, and the owner's own servers
     * (b) when it is not on the defaults. Empty payload removes it.
     * A crashed phone sends nothing more: viewers drop entries older than LISTING_MAX_AGE_MS.
     */
    fun publishListing() {
        val r = room ?: return
        val owner = r.owner ?: return
        if (conns.none { it.up }) return
        val t = LOBBY + r.id
        val l = host.listing()?.apply {
            put("ts", System.currentTimeMillis())
            if (r.keyInLink != null) put("k", r.keyInLink) else put("c", keyCheck(r.key))
            if (brokers != DEFAULT_BROKERS) put("b", JSONArray(brokers))
        }
        if (l == null && !listed) return // never listed: say nothing, the id stays unknown
        listed = l != null
        val blob = l?.let { Envelope.sign(owner, t, it).toString().toByteArray(Charsets.UTF_8) } ?: ByteArray(0)
        conns.forEach { it.send(Mqtt.publish(t, blob, false)) }
    }

    /** State changed: publish, at most ~6 per second, and only while someone is in (they ask with "want" when joining). */
    fun stateChanged() {
        if (!connected || controllers == 0) return
        val wait = lastStateSent + 150 - SystemClock.elapsedRealtime()
        if (wait <= 0) publishState()
        else if (!statePending) { statePending = true; main.postDelayed(flushState, wait) }
    }

    private fun publishState() {
        statePending = false
        lastStateSent = SystemClock.elapsedRealtime()
        publish("s") {
            host.state().put("online", true).put("now", now()).put("controllers", controllers)
                .apply { if (host.maxControllers() > 0) put("slots", host.maxControllers()).put("in", JSONArray(accepted)) }
        }
    }

    private fun sealed(r: Room, kind: String, data: JSONObject): ByteArray {
        val t = topic(r, kind)
        return seal(r, t, r.owner?.let { Envelope.sign(it, t, data) } ?: data)
    }

    /** One broker connection. Retries the same broker: the owner is on all of them anyway. [inRoom] = false: list entry only. */
    private inner class Conn(val url: String, val inRoom: Boolean) {
        var up = false
        private var ws: WebSocket? = null
        private var retries = 0
        private var upSince = 0L
        private var reader = Mqtt.Reader()
        private val reconnect = Runnable { open() }
        private val noAck = Runnable { ws?.let(::failed) } // socket open but the broker never answered CONNECT

        fun send(packet: ByteArray) { if (up) ws?.send(packet.toByteString()) }

        fun ping() = send(Mqtt.PINGREQ)

        fun open() {
            if (!wanted) return
            val r = room ?: return
            reader = Mqtt.Reader() // a half packet from the old socket must not prefix the new stream
            main.postDelayed(noAck, CONNECT_TIMEOUT_MS)
            val request = try {
                Request.Builder().url(url).header("Sec-WebSocket-Protocol", "mqtt").build()
            } catch (e: IllegalArgumentException) {
                status = ctx.getString(R.string.st_bad_server, hostOf(url)); changed(); return
            }
            ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    // No last will: it would carry an old time, and controllers tell a gone owner by silence anyway.
                    webSocket.send(Mqtt.connect(randomId(12), 30).toByteString())
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val data = bytes.toByteArray()
                    main.post { if (ws === webSocket) reader.feed(data).forEach { onPacket(webSocket, r, it) } }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    main.post { failed(webSocket) }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    main.post { failed(webSocket) }
                }
            })
        }

        private fun onPacket(socket: WebSocket, r: Room, frame: ByteArray) {
            when (Mqtt.type(frame)) {
                2 -> { // CONNACK
                    main.removeCallbacks(noAck)
                    if (Mqtt.connackCode(frame) != 0) return failed(socket)
                    up = true
                    upSince = SystemClock.elapsedRealtime()
                    if (inRoom) {
                        socket.send(Mqtt.subscribe(1, topic(r, "c"), ASK).toByteString())
                        // Clear anything retained on our room topics (a replay someone parked there). Not the list topic: that would show our id.
                        for (t in listOf(topic(r, "i"), topic(r, "s"))) socket.send(Mqtt.publish(t, ByteArray(0), true).toByteString())
                        publishInfo(); publishState() // controllers already waiting see us at once
                    } else socket.send(Mqtt.subscribe(1, ASK).toByteString())
                    publishListing()
                    updateStatus()
                }
                3 -> {
                    val p = Mqtt.parsePublish(frame) ?: return
                    when (p.topic) {
                        ASK -> if (host.listing() != null) answerList.ask()
                        topic(r, "c") -> if (p.payload.size <= MAX_COMMAND) open(r, p.topic, p.payload)
                            ?.let { Envelope.verify(p.topic, it) }?.let { (id, cmd) -> accept(id, cmd) }
                    }
                }
            }
        }

        private fun failed(socket: WebSocket) {
            if (ws !== socket) return
            socket.close(1000, null)
            main.removeCallbacks(noAck)
            ws = null
            up = false
            if (!wanted) return
            if (!connected && controllers > 0) { controllers = 0; lastSeen.clear(); host.onControllersGone() }
            if (upSince > 0 && SystemClock.elapsedRealtime() - upSince > STABLE_MS) retries = 0 // a broker that drops us at once keeps backing off
            upSince = 0
            val delay = (1000L shl retries.coerceAtMost(5)).coerceAtMost(30_000)
            retries++
            main.postDelayed(reconnect, delay)
            updateStatus()
        }

        fun close() {
            main.removeCallbacks(reconnect); main.removeCallbacks(noAck)
            ws?.let { it.send(Mqtt.DISCONNECT.toByteString()); it.close(1000, null) }
            ws = null
            up = false
        }
    }

    /** [id] = hash of the key that signed [cmd]. */
    private fun accept(id: String, cmd: JSONObject) {
        val seq = cmd.optLong("seq", -1)
        val ts = cmd.optLong("ts", 0)
        if (seq < 0) return
        // Before the time check: a controller with a wrong clock learns ours from the state we send.
        if (cmd.optBoolean("want")) answerRoom.ask()
        if (kotlin.math.abs(System.currentTimeMillis() - ts) > MAX_SKEW_MS) return // stale or replayed later
        if (ts < startedAt) return // recorded before this room run (controllers set ts by our clock, from the state)
        if (seq <= (lastSeq[id] ?: -1)) return // replay
        lastSeq[id] = seq
        if (lastSeq.size > 500) lastSeq.keys.firstOrNull { it !in lastSeen }?.let(lastSeq::remove) // every join is a new id
        if (cmd.optString("type") == "bye") { // controller left: forget it now, not after the timeout
            if (lastSeen.remove(id) != null) { left(id); controllersChanged() }
            return
        }
        val max = host.maxControllers().takeIf { it > 0 } ?: MAX_CONTROLLERS
        if (id !in lastSeen && lastSeen.size >= max) return // room full: wait for a free place
        if (cmd.has("name")) names[id] = chatName(cmd.optString("name"))
        val isNew = lastSeen.put(id, SystemClock.elapsedRealtime()) == null
        if (isNew) { relay(id, names[id] ?: "?", "", ChatLine.JOIN); controllersChanged() }
        when (cmd.optString("type")) {
            "hello" -> {}
            "chat" -> { // at most 3 lines a second each: the owner sends every line on to all brokers
                val t = chatText(cmd.optString("text"))
                val now = SystemClock.elapsedRealtime()
                if (t.isNotEmpty() && now - (chatAt[id] ?: 0) >= 300) { chatAt[id] = now; relay(id, chatName(cmd.optString("name")), t) }
            }
            else -> host.onCommand(id, cmd)
        }
    }

    private fun controllersChanged() {
        val before = controllers
        controllers = lastSeen.size
        if (controllers == 0 && before > 0) host.onControllersGone()
        changed(); stateChanged()
    }

    private fun pruneControllers() {
        val now = SystemClock.elapsedRealtime()
        val gone = lastSeen.filterValues { now - it > CONTROLLER_TIMEOUT_MS }.keys
        if (gone.isNotEmpty()) { gone.forEach { lastSeen.remove(it); left(it) }; controllersChanged() }
        chatAt.keys.retainAll(lastSeen.keys)
        names.keys.retainAll(lastSeen.keys)
    }

    private fun updateStatus() {
        val room = conns.filter { it.inRoom }
        status = when {
            room.any { it.up } -> ""
            room.isNotEmpty() -> ctx.getString(R.string.st_connecting, room.joinToString(", ") { hostOf(it.url) })
            else -> ""
        }
        changed()
    }

    companion object {
        val DEFAULT_BROKERS = listOf("wss://broker.hivemq.com:8884/mqtt", "wss://broker.emqx.io:8084/mqtt")
        const val MAX_SKEW_MS = 60_000L
        /** Controllers say hello every 5 s; pruned every 10 s, so gone after 15-25 s. */
        const val CONTROLLER_TIMEOUT_MS = 15_000L
        /** Without a limit set: fake ids from someone with the key cannot grow the list forever. */
        const val MAX_CONTROLLERS = 50
        const val MAX_COMMAND = 8192
        const val MAX_CHAT = 500
        const val CONNECT_TIMEOUT_MS = 15_000L
        /** Up this long: the next drop starts the backoff over. */
        const val STABLE_MS = 30_000L
        const val LOBBY = "apxxplug/v1/pub/"
        /** Viewers of the public list ask here; listed owners answer on LOBBY + id. */
        const val ASK = "apxxplug/v1/ask"
        const val LISTING_MAX_AGE_MS = 300_000L
        private val rng = SecureRandom()
        private val b64 = Base64.getUrlEncoder().withoutPadding()

        fun randomId(bytes: Int): String = b64.encodeToString(ByteArray(bytes).also { rng.nextBytes(it) })

        /** New identity: the room id is the hash of a fresh signing key. Slow with a password (PBKDF2). */
        fun newRoom(password: String?): Room {
            val owner = Envelope.newOwner()
            val r = roomFrom(owner.roomId, if (password.isNullOrEmpty()) randomId(32) else null, password)
            return Room(r.id, r.key, r.keyInLink, owner)
        }

        /** Exactly one of keyInLink / password. */
        fun roomFrom(id: String, keyInLink: String?, password: String?): Room {
            val key = if (keyInLink != null) Base64.getUrlDecoder().decode(keyInLink) else deriveKey(password ?: "", id)
            return Room(id, key, keyInLink)
        }

        fun deriveKey(password: String, roomId: String): ByteArray {
            val spec = PBEKeySpec(password.toCharArray(), "apxxplug:$roomId".toByteArray(), PBKDF2_ROUNDS, 256)
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        }

        const val PBKDF2_ROUNDS = 150_000

        fun topic(r: Room, kind: String) = "apxxplug/v1/${r.id}/$kind"

        fun seal(r: Room, topic: String, json: JSONObject): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(r.key, "AES"), GCMParameterSpec(128, iv))
            c.updateAAD(topic.toByteArray())
            return iv + c.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        }

        fun open(r: Room, topic: String, blob: ByteArray): JSONObject? = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(r.key, "AES"), GCMParameterSpec(128, blob, 0, 12))
            c.updateAAD(topic.toByteArray())
            JSONObject(String(c.doFinal(blob, 12, blob.size - 12), Charsets.UTF_8))
        } catch (e: Throwable) { // Throwable: deeply nested JSON overflows the stack
            null
        }

        /**
         * Password rooms: short check value of the key, in the link and the list entry, so a wrong password
         * shows at once. It allows offline guessing, but so does any message from the room; PBKDF2 slows both.
         */
        fun keyCheck(key: ByteArray): String =
            b64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest("apxxplug-check\n".toByteArray() + key).copyOf(6))

        /** Owner's info or state: decrypts and checks the owner signature. Null if either fails. */
        fun openSigned(r: Room, topic: String, blob: ByteArray): JSONObject? =
            open(r, topic, blob)?.let { Envelope.open(r.id, topic, it) }

        /** Link for controllers. Default brokers need nothing in the link; own servers go in as one b each, in order. */
        fun link(pageUrl: String, r: Room, brokers: List<String>): String = buildString {
            append(pageUrl).append("#r=").append(r.id)
            if (r.keyInLink != null) append("&k=").append(r.keyInLink) else append("&c=").append(keyCheck(r.key))
            for (b in brokers) append("&b=").append(java.net.URLEncoder.encode(b, "UTF-8"))
        }

        /** A server URL the app can use; the same rule as the web page. */
        fun isBroker(url: String) = BROKER.matches(url)
        private val BROKER = Regex("wss?://[^\\s#\"<>\\\\]{1,200}")
        /** Own servers in a link, list entry or the settings. */
        const val MAX_SERVERS = 8

        /** One line of text: no newlines or control characters from anyone. */
        fun chatText(s: String) = s.replace(Regex("[\\s\\p{Cc}]+"), " ").trim().take(MAX_CHAT)
        fun chatName(s: String) = chatText(s).take(32).ifEmpty { "?" }

        /** Controller's chat name until it sets its own. */
        fun randomName() = nameFor(randomId(3))

        /** "Swift Otter 42": same room, same name. */
        fun nameFor(roomId: String): String {
            val b = Base64.getUrlDecoder().decode(roomId)
            return "${ADJ[(b[0].toInt() and 0xFF) % ADJ.size]} ${NOUN[(b[1].toInt() and 0xFF) % NOUN.size]} ${10 + (b[2].toInt() and 0xFF) % 90}"
        }

        private val ADJ = ("Amber Brave Bright Bold Calm Clever Cosmic Crimson Curious Dancing Dizzy Dreamy Eager Electric Fancy Fierce " +
            "Fluffy Frosty Gentle Golden Happy Hidden Humble Jolly Lazy Lucky Lunar Mellow Merry Misty Moody Naughty " +
            "Neon Nimble Noble Pink Playful Proud Purple Quick Quiet Rapid Restless Royal Rusty Shy Silent Silky " +
            "Silver Sleepy Sly Smooth Sneaky Sparkly Spicy Stormy Sunny Sweet Swift Tender Velvet Wild Witty Zesty").split(" ")
        private val NOUN = ("Badger Bear Bee Bunny Cat Cherry Cloud Comet Coyote Crow Deer Dolphin Dragon Eagle Falcon Ferret " +
            "Finch Fox Gecko Hawk Hedgehog Heron Koala Lemur Leopard Lion Lynx Mango Meteor Mink Moth Mouse " +
            "Newt Otter Owl Panda Panther Parrot Peach Pebble Penguin Pixel Plum Puma Quokka Rabbit Raven Robin " +
            "Rocket Seal Shark Sparrow Squirrel Star Swan Tiger Toucan Turtle Viper Walrus Wasp Wolf Wombat").split(" ")

        fun presetsJson(list: List<PatternSpec>) = JSONArray().apply { list.forEach { put(it.toJson()) } }

        fun hostOf(url: String) = url.substringAfter("://").substringBefore('/').substringBefore(':')
    }
}

/** A chat line. [from] = controller id, "" = the owner. [event] = [JOIN] or [LEAVE]: a system line, no text. */
class ChatLine(val from: String, val name: String, val text: String, val mine: Boolean, val event: String? = null) {
    companion object {
        const val JOIN = "join"
        const val LEAVE = "leave"
    }
}

/** Chat of the current room, in memory only: nothing is kept, it is gone with the app. */
class Chat {
    val lines = ArrayDeque<ChatLine>()
    /** Text lines ever added, for unread counts (old lines drop off [lines]); join and leave lines do not count. */
    var total = 0; private set
    /** [total] when the chat was last open: kept here, so a new screen or rotation keeps the unread count. */
    var seen = 0
    fun add(l: ChatLine) { lines.addLast(l); if (l.event == null) total++; if (lines.size > 200) lines.removeFirst() }
    fun clear() = lines.clear()
    /** Name a controller last wrote under, to show who controls. */
    fun nameOf(id: String?) = id?.let { i -> lines.lastOrNull { it.from == i && it.name != "?" }?.name }
}
