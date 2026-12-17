package io.github.apxxplug.remote

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import java.security.KeyPair
import org.json.JSONArray
import org.json.JSONObject

/**
 * The owner's side of a room (docs/PROTOCOL.md): in the room on every broker of its list at once, so a controller
 * finds it on whichever it reaches. Announce brokers (the defaults, when the owner has own servers) carry only the
 * public list. Each start is a new run with a new run key; nothing is sent until a controller says hello.
 */
class RoomHost(private val ctx: Context, private val main: Handler, private val toys: Toys, private val changed: () -> Unit) {
    /** The owner's toys and settings, as the room needs them. */
    interface Toys {
        /** name, desc, max, presets, toys of `info`. */
        fun info(): JSONObject
        /** One state per shared toy. */
        fun states(now: Long): JSONArray
        fun onSet(id: String, set: JSONObject)
        /** Controller [id] left: what it drives stops. */
        fun onLeft(id: String)
        /** Every remotely driven toy stops: nobody left, owner offline, room restart or stop. */
        fun stopRemoteToys()
    }

    var room: Room? = null; private set
    var wanted = false; private set
    val chat = Chat()
    /** Up on a room broker: controllers can reach us. */
    val connected get() = sockets.any { it.second && it.first.up }
    val status get() = if (connected) "" else sockets.firstOrNull { it.second }?.first?.status ?: ""
    val guests get() = table.present
    fun nameOf(id: String?) = id?.let { table.present(it)?.name }
    /** The list entry went out without the description: with it, it was over the size viewers take. */
    var descDropped = false; private set

    private var signer: Signer? = null
    private var ownServers = listOf<String>()
    private var listed = false
    /** Room sockets (true) and list-only sockets (false). */
    private var sockets = listOf<Pair<MqttSocket, Boolean>>()
    private var run = ""
    private var runKey: KeyPair? = null
    private var n = 0L
    private var table = Guests(::ownerName)
    private val roomChat = Bucket(5.0, 10.0)
    private val sigChecks = Bucket(20.0, 20.0)
    private var lastStateKey = ""
    private var lastStateAt = 0L
    private var statePending = false
    private var lastListAt = 0L
    private var lastAsk = 0L
    private var askQueued = false

    private val flushState = Runnable { statePending = false; sendState(false) }
    private val heartbeat = Runnable { if (table.present.isNotEmpty()) sendState(true) }
    private val answerRoom = Limited { publishInfo(); sendState(true) }
    private val infoSoon = Limited { if (table.present.isNotEmpty()) publishInfo() }
    private val offline = Runnable { offlinePending = false; toys.stopRemoteToys() }
    private val answerAsk = Runnable { askQueued = false; lastAsk = SystemClock.elapsedRealtime(); publishEntry() }
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            table.timedOut(now).forEach(::leave)
            for (g in table.dueJoins(now)) { g.joined = true; event(g, ChatLine.JOIN) }
            if (listed && now - lastListAt >= 60_000) publishEntry()
            main.postDelayed(this, 1000)
        }
    }

    /** At most once a second, the last ask wins. */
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

    /** New run of [room] on every one of [brokers]; on [announce] only on the public list. [own] = own servers, put in the list entry. */
    fun start(room: Room, signer: Signer, brokers: List<String>, announce: List<String>, own: List<String>, listed: Boolean) {
        if (this.room?.id != room.id) chat.clear() // same room (new settings): the talk goes on
        stop()
        this.room = room
        this.signer = signer
        this.ownServers = own
        this.listed = listed
        wanted = true
        run = Crypto.b64(Crypto.random(12))
        runKey = Crypto.newKeyPair()
        n = 0
        table = Guests(::ownerName)
        lastStateKey = ""
        val roomTopics = listOf(room.c) + (if (listed) listOf(Wire.ASK) else emptyList())
        sockets = brokers.map { socket(it, roomTopics, true) } + (announce - brokers.toSet()).map { socket(it, listOf(Wire.ASK), false) }
        sockets.forEach { it.first.start() }
        main.post(tick)
        changed()
    }

    private fun socket(url: String, topics: List<String>, inRoom: Boolean): Pair<MqttSocket, Boolean> {
        lateinit var s: MqttSocket
        s = MqttSocket(ctx, main, listOf(url), topics, { onUp(s, inRoom) }, ::onMessage, ::socketsChanged)
        return s to inRoom
    }

    /** Controllers see "Owner left" and wait, viewers drop the list entry. Nothing stays behind. */
    fun stop() {
        if (wanted) toys.stopRemoteToys()
        if (connected) publishO(JSONObject().put("t", "close"))
        if (listed) publishList(Wire.gone(unixNow().also { lastEntryAt = it + 1 })) // a restart's entry must be newer: a tombstone wins a tie
        wanted = false
        main.removeCallbacks(tick); main.removeCallbacks(flushState); main.removeCallbacks(heartbeat)
        main.removeCallbacks(offline); main.removeCallbacks(answerAsk); offlinePending = false
        answerRoom.cancel(); infoSoon.cancel()
        statePending = false; askQueued = false
        sockets.forEach { it.first.close() }
        sockets = emptyList()
        runKey = null // the run key goes with the run: past commands stay secret
        table = Guests(::ownerName)
        changed()
    }

    /** Owner writes: only with someone in, else nobody would read it. */
    fun say(text: String): Boolean {
        val t = Wire.line(text)
        if (t.isEmpty() || !connected || table.present.isEmpty()) return false
        relay("", ownerName(), t)
        return true
    }

    /** The network is back: reconnect now. */
    fun retryNow() = sockets.forEach { it.first.retryNow() }

    /** Info within a second, not on every fader step. */
    fun infoChanged() = infoSoon.ask()

    /** State changed: sent at most every 250 ms, only while someone is in and only when it differs. */
    fun stateChanged() {
        if (statePending || !connected || table.present.isEmpty()) return
        statePending = true
        main.postDelayed(flushState, (lastStateAt + 250 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
    }

    private fun ownerName() = Wire.name(toys.info().optString("name"))

    private fun unixNow() = maxOf(System.currentTimeMillis() / 1000, lastEntryAt).also { lastEntryAt = it }
    private var lastEntryAt = 0L

    private fun onUp(s: MqttSocket, inRoom: Boolean) {
        val r = room ?: return
        // Clear anything retained on our topics (a replay someone parked there). The list topic only when listed: else it would show our id.
        if (inRoom) { s.publish(r.o, ByteArray(0), true); s.publish(r.c, ByteArray(0), true) }
        if (listed) { s.publish(r.listTopic, ByteArray(0), true); entry()?.let { s.publish(r.listTopic, it) } }
    }

    private fun socketsChanged() {
        val down = wanted && !connected
        if (!down) { main.removeCallbacks(offline); offlinePending = false }
        else if (!offlinePending) { offlinePending = true; main.postDelayed(offline, 15_000) } // no broker for 15 s: remote toys stop
        changed()
    }
    private var offlinePending = false

    private fun onMessage(topic: String, payload: ByteArray) {
        val r = room ?: return
        when (topic) {
            Wire.ASK -> if (listed && !askQueued && SystemClock.elapsedRealtime() - lastAsk >= 10_000) {
                askQueued = true
                main.postDelayed(answerAsk, Crypto.rng.nextInt(2000).toLong())
            }
            r.c -> onCommand(r, payload)
        }
    }

    /** `EK` first (hello), then the pairwise key of each present controller. */
    private fun onCommand(r: Room, payload: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        val hello = Crypto.open(r.seal, r.c, payload)
        if (hello != null) {
            if (!sigChecks.take(now)) return
            val signed = Wire.openSigned(r.c, hello) ?: return
            if (signed.data.opt("t") == "hello") hello(r, signed, now)
            return
        }
        for (g in table.present) {
            val body = Crypto.open(g.key ?: continue, r.c, payload) ?: continue
            Wire.parse(body)?.let { command(g, it, now) }
            return
        }
    }

    /** The controller's one key per join signs its hellos and is its ECDH key for `PK`. */
    private fun hello(r: Room, signed: Wire.Signed, now: Long) {
        val id = signed.id
        val d = signed.data
        val seq = (d.opt("seq") as? Number)?.toLong() ?: return
        val run = d.opt("run") as? String ?: return
        if (d.optBoolean("want") || run != this.run) answerRoom.ask()
        if (run != this.run) return
        val z = Crypto.ecdh(runKey?.private ?: return, signed.pk) ?: return
        val before = table.present(id)?.name
        val max = toys.info().optInt("max", Wire.MAX_CTL)
        val g = table.hello(id, seq, Wire.name(d.optString("name")), now, max) ?: return
        g.key = r.pairKey(run, z)
        if (before != g.name) { changed(); stateChanged() }
    }

    private fun command(g: Guest, d: JSONObject, now: Long) {
        val seq = (d.opt("seq") as? Number)?.toLong() ?: return
        if (!table.take(g, seq, now)) return
        when (d.opt("t")) {
            "set" -> { toys.onSet(g.id, d); g.ack = seq; stateChanged() }
            // ponytail: no toy here has inputs, so a read only gets its ack; report `in` when a toy with inputs comes
            "read" -> { g.ack = seq; stateChanged() }
            "chat" -> {
                val t = Wire.line(d.optString("text"))
                if (t.isNotEmpty() && g.chat.take(now) && roomChat.take(now)) {
                    if (!g.joined) { g.joined = true; event(g, ChatLine.JOIN) } // whoever speaks is announced first, even before 5 s
                    relay(g.id, g.name, t)
                }
            }
            "bye" -> leave(g)
        }
    }

    private fun leave(g: Guest) {
        table.leave(g)
        toys.onLeft(g.id)
        if (g.joined) event(g, ChatLine.LEAVE)
        if (table.present.isEmpty()) toys.stopRemoteToys()
        changed(); stateChanged()
    }

    /** [from] = controller id, "" = the owner. */
    private fun relay(from: String, name: String, text: String) {
        chat.add(ChatLine(from, name, text, mine = from.isEmpty()))
        publishO(JSONObject().put("t", "chat").put("from", from).put("name", name).put("text", text))
        changed()
    }

    private fun event(g: Guest, e: String) {
        chat.add(ChatLine(g.id, g.name, "", mine = false, event = e))
        publishO(JSONObject().put("t", "event").put("e", e).put("id", g.id).put("name", g.name))
        changed()
    }

    private fun publishInfo() {
        val ek = runKey?.public ?: return
        publishO(toys.info().put("t", "info").put("v", Wire.VERSION).put("caps", JSONArray(listOf("chat", "out"))).put("ek", Crypto.b64(Crypto.raw(ek))))
    }

    private fun sendState(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val ctl = JSONArray(table.present.map { JSONObject().put("id", it.id).put("name", it.name).put("ack", it.ack) })
        val states = toys.states(now)
        // A playing pattern moves only `ph`: that alone is no change.
        val key = ctl.toString() + JSONArray(states.toString()).also { a -> (0 until a.length()).forEach { a.optJSONObject(it)?.remove("ph") } }
        if (!force && key == lastStateKey) return
        if (!publishO(JSONObject().put("t", "state").put("ctl", ctl).put("toys", states))) return
        lastStateKey = key
        lastStateAt = now
        main.removeCallbacks(heartbeat); main.postDelayed(heartbeat, 10_000)
    }

    /** Signed, sealed with `EK`, the same bytes and `n` on every room broker. */
    private fun publishO(data: JSONObject): Boolean {
        val r = room ?: return false
        val s = signer ?: return false
        if (!connected) return false
        data.put("run", run).put("n", ++n)
        val payload = Crypto.seal(r.seal, r.o, Wire.signed(s, r.o, data)) ?: return false
        sockets.forEach { if (it.second) it.first.publish(r.o, payload) }
        return true
    }

    /** The signed list entry; without the description when it would not fit the size viewers take. */
    private fun entry(): ByteArray? {
        val r = room ?: return null
        val s = signer ?: return null
        val info = toys.info()
        val at = unixNow()
        fun body(desc: String) = Wire.signed(s, r.listTopic, Wire.entry(r, ownerName(), desc, at, ownServers))
        val full = body(info.optString("desc")).takeIf { it.size <= Wire.MAX_LIST_MESSAGE }
        if (descDropped != (full == null)) { descDropped = full == null; changed() }
        return full ?: body("").takeIf { it.size <= Wire.MAX_LIST_MESSAGE }
    }

    private fun publishEntry() {
        lastListAt = SystemClock.elapsedRealtime()
        entry()?.let(::publishRaw)
    }

    private fun publishList(d: JSONObject) {
        val r = room ?: return
        publishRaw(Wire.signed(signer ?: return, r.listTopic, d))
    }

    private fun publishRaw(body: ByteArray) {
        val r = room ?: return
        sockets.forEach { it.first.publish(r.listTopic, body) }
    }
}
