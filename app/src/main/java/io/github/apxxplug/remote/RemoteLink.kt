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
 * Remote control over a public MQTT broker, no own server needed.
 *
 * Phone and controllers meet in a room: topics apxxplug/v1/<room>/{i,s,c}.
 *   i = info (title, description, presets, cap), retained
 *   s = live state (level, output, pattern), retained
 *   c = commands from controllers
 * Every payload is AES-256-GCM sealed with the room key, topic as associated data, so the broker
 * (and anyone else on it) sees only noise. Key = random (sits in the link after #) or
 * PBKDF2(password). Commands carry the controller id + sequence + host-clock time: replays are dropped.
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
        fun onCommand(cmd: JSONObject)
        /** Public list entry (title, desc), or null when the owner did not opt in. */
        fun listing(): JSONObject?
        /** Nobody has been sending for a while while remote was in control. */
        fun onControllersGone()
    }

    class Room(val id: String, val key: ByteArray, val keyInLink: String?)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    var status = ctx.getString(R.string.st_off); private set
    var connected = false; private set
    var wanted = false; private set
    var controllers = 0; private set
    var room: Room? = null; private set
    var brokerUrl = ""; private set

    private var brokers = listOf<String>()
    private var brokerIndex = 0
    private var ws: WebSocket? = null
    private var retries = 0
    private var lastStateSent = 0L
    private var statePending = false
    private val lastSeq = HashMap<String, Long>()
    private val lastSeen = HashMap<String, Long>()
    private var pings = 0
    private val reconnect = Runnable { open() }
    private val ping = object : Runnable {
        override fun run() {
            ws?.send(Mqtt.PINGREQ.toByteString())
            pruneControllers()
            if (++pings % 6 == 0 && host.listing() != null) publishListing() // keep it fresh: viewers hide old entries
            main.postDelayed(this, 10_000)
        }
    }
    private val flushState = Runnable { publishState() }

    fun start(room: Room, brokers: List<String>) {
        stop()
        this.room = room
        this.brokers = brokers.ifEmpty { DEFAULT_BROKERS }
        brokerIndex = 0
        wanted = true
        retries = 0
        open()
    }

    /** Leave the room cleanly: retained info/state say "offline" so controllers see it at once. */
    fun stop() {
        wanted = false
        main.removeCallbacks(reconnect); main.removeCallbacks(ping); main.removeCallbacks(flushState)
        ws?.let { socket ->
            room?.let { r ->
                val offline = JSONObject().put("online", false)
                socket.send(Mqtt.publish(topic(r, "s"), seal(r, topic(r, "s"), offline), true).toByteString())
                socket.send(Mqtt.publish(LOBBY + r.id, ByteArray(0), true).toByteString()) // off the public list
            }
            socket.send(Mqtt.DISCONNECT.toByteString())
            socket.close(1000, null)
        }
        ws = null
        controllers = 0
        lastSeen.clear()
        set(false, ctx.getString(R.string.st_off))
    }

    /** Info changed (title, description, cap): republish retained. */
    fun publishInfo() {
        val r = room ?: return
        if (!connected) return
        ws?.send(Mqtt.publish(topic(r, "i"), seal(r, topic(r, "i"), host.info()), true).toByteString())
    }

    /**
     * Public list entry, plain JSON, retained. Carries the room key when there is no password, so anyone
     * on the list can join. Empty payload removes it. A crashed phone leaves it behind: viewers drop
     * entries older than LISTING_MAX_AGE_MS.
     */
    fun publishListing() {
        val r = room ?: return
        if (!connected) return
        val l = host.listing()?.apply { put("ts", System.currentTimeMillis()); r.keyInLink?.let { put("k", it) } }
        ws?.send(Mqtt.publish(LOBBY + r.id, l?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0), true).toByteString())
    }

    /** State changed: publish, at most ~6 per second. */
    fun stateChanged() {
        if (!connected) return
        val wait = lastStateSent + 150 - SystemClock.elapsedRealtime()
        if (wait <= 0) publishState()
        else if (!statePending) { statePending = true; main.postDelayed(flushState, wait) }
    }

    private fun publishState() {
        statePending = false
        val r = room ?: return
        if (!connected) return
        lastStateSent = SystemClock.elapsedRealtime()
        val s = host.state().put("online", true).put("now", System.currentTimeMillis()).put("controllers", controllers)
        ws?.send(Mqtt.publish(topic(r, "s"), seal(r, topic(r, "s"), s), true).toByteString())
    }

    private fun open() {
        if (!wanted) return
        val r = room ?: return
        brokerUrl = brokers[brokerIndex % brokers.size]
        set(false, ctx.getString(R.string.st_connecting, hostOf(brokerUrl)))
        val request = try {
            Request.Builder().url(brokerUrl).header("Sec-WebSocket-Protocol", "mqtt").build()
        } catch (e: IllegalArgumentException) {
            return failed(null, ctx.getString(R.string.st_bad_broker))
        }
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val clientId = "apxxh-" + randomId(8)
                val will = JSONObject().put("online", false)
                webSocket.send(Mqtt.connect(clientId, 30, topic(r, "s"), seal(r, topic(r, "s"), will), true).toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = bytes.toByteArray()
                main.post { if (ws === webSocket) onFrame(webSocket, r, frame) }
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

    private fun onFrame(socket: WebSocket, r: Room, frame: ByteArray) {
        when (Mqtt.type(frame)) {
            2 -> { // CONNACK
                if (Mqtt.connackCode(frame) != 0) return failed(socket, ctx.getString(R.string.st_rejected, Mqtt.connackCode(frame)))
                socket.send(Mqtt.subscribe(1, topic(r, "c")).toByteString())
                retries = 0
                set(true, ctx.getString(R.string.st_in_room, hostOf(brokerUrl)))
                publishInfo()
                publishState()
                publishListing()
                main.removeCallbacks(ping); main.postDelayed(ping, 10_000)
            }
            3 -> {
                val p = Mqtt.parsePublish(frame) ?: return
                if (p.topic != topic(r, "c")) return
                val cmd = open(r, p.topic, p.payload) ?: return // not for us or tampered
                accept(cmd)
            }
        }
    }

    private fun accept(cmd: JSONObject) {
        val id = cmd.optString("id").take(32)
        val seq = cmd.optLong("seq", -1)
        val ts = cmd.optLong("ts", 0)
        if (id.isEmpty() || seq < 0) return
        if (kotlin.math.abs(System.currentTimeMillis() - ts) > MAX_SKEW_MS) return // stale or replayed later
        if (seq <= (lastSeq[id] ?: -1)) return // replay
        lastSeq[id] = seq
        val isNew = lastSeen.put(id, SystemClock.elapsedRealtime()) == null
        if (isNew) { controllers = lastSeen.size; changed(); stateChanged() }
        if (cmd.optString("type") != "hello") host.onCommand(cmd)
    }

    private fun pruneControllers() {
        val now = SystemClock.elapsedRealtime()
        val before = lastSeen.size
        lastSeen.entries.removeAll { now - it.value > CONTROLLER_TIMEOUT_MS }
        if (lastSeen.size != before) {
            controllers = lastSeen.size
            if (controllers == 0) host.onControllersGone()
            changed(); stateChanged()
        }
    }

    private fun failed(socket: WebSocket?, why: String) {
        if (socket != null && ws !== socket) return
        ws = null
        main.removeCallbacks(ping)
        if (!wanted) return
        if (controllers > 0) { controllers = 0; lastSeen.clear(); host.onControllersGone() }
        brokerIndex++ // try next broker on the list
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
        val DEFAULT_BROKERS = listOf("wss://broker.hivemq.com:8884/mqtt", "wss://broker.emqx.io:8084/mqtt")
        const val MAX_SKEW_MS = 60_000L
        const val CONTROLLER_TIMEOUT_MS = 20_000L
        const val LOBBY = "apxxplug/v1/pub/"
        const val LISTING_MAX_AGE_MS = 300_000L
        private val rng = SecureRandom()
        private val b64 = Base64.getUrlEncoder().withoutPadding()

        fun randomId(bytes: Int): String = b64.encodeToString(ByteArray(bytes).also { rng.nextBytes(it) })

        fun newRoom(password: String?): Room {
            val id = randomId(12)
            return roomFrom(id, if (password.isNullOrEmpty()) randomId(32) else null, password)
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
        } catch (e: Exception) {
            null
        }

        /** Link for controllers. Broker goes in only when not the default one. */
        fun link(pageUrl: String, r: Room, broker: String): String = buildString {
            append(pageUrl).append("#r=").append(r.id)
            if (r.keyInLink != null) append("&k=").append(r.keyInLink)
            if (broker != DEFAULT_BROKERS[0]) append("&b=").append(java.net.URLEncoder.encode(broker, "UTF-8"))
        }

        fun presetsJson(list: List<PatternSpec>) = JSONArray().apply { list.forEach { put(it.toJson()) } }

        fun hostOf(url: String) = url.substringAfter("://").substringBefore('/').substringBefore(':')
    }
}
