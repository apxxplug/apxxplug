package io.github.apxxplug.remote

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import io.github.apxxplug.R
import org.json.JSONObject

/**
 * The controller's side, the same thing the web page does (docs/PROTOCOL.md): join someone's room and drive their
 * toys, or only browse the public list. One broker at a time.
 */
class RoomGuest(private val ctx: Context, private val main: Handler, private val myName: () -> String, private val changed: () -> Unit) {
    /** Browsing the list or in a room. */
    var wanted = false; private set
    /** In a room or deriving its key (false while only browsing). */
    var joining = false; private set
    var room: Room? = null; private set
    /** Of the run we are in, or else of the run we try to join. */
    val info get() = shown?.info
    val state get() = shown?.state
    /** The last state of our run lists us: the controls work. */
    var inRoom = false; private set
    val chat = Chat()
    val connected get() = socket?.up == true
    val status get() = socket?.status?.takeIf { it.isNotEmpty() } ?: localStatus
    /** Our id in the room: the owner's state names it in `by` and `ctl`. */
    val id get() = signer.id
    val canChat get() = connected && inRoom && pk != null
    /** `PK` of the run we are in. */
    private val pk get() = confirmed?.let { runs[it]?.pk }
    private val shown get() = (confirmed ?: candidate)?.let(runs::get)

    private var localStatus = ""
    private var brokers = 0
    private var socket: MqttSocket? = null
    private var gen = 0
    /**
     * One key for every join: it signs our hellos and is our ECDH key for `PK`. Our id is its hash, unlinkable across
     * rooms and runs: a replay from an earlier run can never list it.
     */
    private var signer = Signer.new()
    private var seq = 0L
    /** Every run heard during this join (a few, newest last), each with its own freshness counter. */
    private val runs = LinkedHashMap<String, RunData>()
    /** The run a state confirmed we are in. Only a state of another run that lists us moves us on. */
    private var confirmed: String? = null
    /** The run whose info came last: hellos go there too until a state confirms it. */
    private var candidate: String? = null
    /** Runs confirmed and then superseded or closed: never joined again, so their replays fail. */
    private val left = HashSet<String>()
    private var wantNext = false
    private var closed = false
    private var outdated = false
    private var upAt = 0L
    private var heardAt = 0L
    private var lastHello = 0L
    private var lastSend = 0L
    private val pending = LinkedHashMap<String, Pending>()
    private val lists = HashMap<String, ListRecord>()

    /** One toy's wanted state, re-sent until the owner acks its latest send. */
    private class Pending(val fields: JSONObject, var changedAt: Long) {
        var seq = -1L
        var sentAt = 0L
        var dirty = true
    }

    private class RunData {
        var lastN = 0L
        var info: Info? = null
        var pk: ByteArray? = null
        var state: State? = null
    }

    private class ListRecord(val at: Long, val entry: Listing?, val heard: Long)

    private val flush = Runnable { pending.forEach { (toy, p) -> if (p.dirty) sendSet(toy, p) } }
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (room != null) {
                if (now - lastHello >= 5000) hello()
                pending.values.removeAll { now - it.changedAt > 15_000 } // a long-dead command never comes back
                pending.forEach { (toy, p) -> if (!p.dirty && now - p.sentAt >= 1000) sendSet(toy, p) }
                // Owner silent 25 s: with more servers, try this one again, then the next.
                if (connected && now - maxOf(heardAt, upAt) > 25_000 && brokers > 1) socket?.retry(ctx.getString(R.string.st_owner_elsewhere))
            }
            changed() // the timed problems ("owner offline") show without anything coming in
            main.postDelayed(this, 1000)
        }
    }

    /** The public list on [servers] (own servers, or the defaults when empty). */
    fun browse(servers: List<String>) {
        stop()
        wanted = true
        lateinit var s: MqttSocket
        s = MqttSocket(ctx, main, servers.ifEmpty { Wire.DEFAULT_BROKERS }, listOf(Wire.LIST + "+"),
            { s.publish(Wire.ASK, ByteArray(0)) }, ::onList, changed)
        socket = s
        s.start()
    }

    /** A password room derives its key first (PBKDF2), off the main thread. */
    fun join(link: Link, password: String?) {
        stop()
        wanted = true
        joining = true
        val g = gen // a newer join or stop wins over this one
        localStatus = ctx.getString(R.string.st_key); changed()
        Thread {
            val r = try { if (link.key != null) Room.open(link.room, link.key) else Room.password(link.room, password ?: "") } catch (_: Exception) { null }
            main.post {
                if (g != gen) return@post
                if (r == null) { localStatus = ctx.getString(R.string.st_bad_link); changed(); return@post }
                start(r, link.brokers.ifEmpty { Wire.DEFAULT_BROKERS })
            }
        }.start()
    }

    private fun start(r: Room, brokers: List<String>) {
        room = r
        this.brokers = brokers.size
        signer = Signer.new(); seq = 0
        socket = MqttSocket(ctx, main, brokers, listOf(r.o), ::onUp, ::onMessage, changed).also { it.start() }
        main.post(tick)
    }

    /** Leave: `bye` so the owner stops what we drive at once, then forget the keys. */
    fun stop() {
        gen++
        if (canChat) send(JSONObject().put("t", "bye"))
        socket?.close(); socket = null
        main.removeCallbacks(tick); main.removeCallbacks(flush)
        wanted = false; joining = false; room = null; inRoom = false
        runs.clear(); confirmed = null; candidate = null; left.clear(); wantNext = false; closed = false; outdated = false
        upAt = 0; heardAt = 0; lastHello = 0; localStatus = ""
        pending.clear(); chat.clear(); lists.clear()
        changed()
    }

    /** The network is back: reconnect now. */
    fun retryNow() { socket?.retryNow() }

    fun toyState(id: String) = state?.toys?.firstOrNull { it.id == id }
    fun nameOf(id: String) = state?.ctl?.firstOrNull { it.id == id }?.name
    /** Some toy plays here: the room screen redraws its level often while it shows. */
    val moving get() = state?.toys?.any { it.on && (it.level > 0 || it.out.any { v -> v != 0.0 }) } == true

    /** A change to one toy (level, speed, pattern): merged into its pending `set`, sent at most every 80 ms. */
    fun set(toy: String, change: JSONObject.() -> Unit) {
        if (!inRoom) return
        val now = SystemClock.elapsedRealtime()
        val p = pending.getOrPut(toy) { Pending(JSONObject(), now) }
        p.fields.change()
        p.changedAt = now; p.dirty = true
        main.removeCallbacks(flush)
        main.postDelayed(flush, (lastSend + 80 - now).coerceAtLeast(0))
    }

    fun say(text: String): Boolean {
        val t = Wire.line(text)
        if (t.isEmpty() || !canChat) return false
        return send(JSONObject().put("t", "chat").put("text", t)) > 0
    }

    /** Why the room cannot be used now, null when it can. */
    fun problem(): String? {
        val now = SystemClock.elapsedRealtime()
        val i = info
        return when {
            outdated -> ctx.getString(R.string.st_update)
            !connected -> status
            closed -> ctx.getString(R.string.st_owner_left)
            heardAt == 0L && now - upAt > 15_000 -> ctx.getString(R.string.st_owner_wrong)
            heardAt > 0 && now - heardAt > 25_000 -> ctx.getString(R.string.st_owner_offline)
            i == null || state == null -> ctx.getString(R.string.st_waiting_owner)
            !inRoom && (state?.ctl?.size ?: 0) >= i.max -> ctx.getString(R.string.st_full)
            !inRoom -> ctx.getString(R.string.st_waiting_owner)
            else -> null
        }
    }

    fun publicRooms(): List<Listing> {
        val now = SystemClock.elapsedRealtime()
        return lists.values.filter { it.entry != null && now - it.heard < 300_000 }.sortedByDescending { it.at }.mapNotNull { it.entry }
    }

    private fun onUp() {
        upAt = SystemClock.elapsedRealtime()
        hello()
        pending.forEach { (toy, p) -> sendSet(toy, p) } // right after every reconnect
    }

    private fun onList(topic: String, payload: ByteArray) {
        val id = topic.removePrefix(Wire.LIST)
        val (at, entry) = Wire.parseList(id, payload, System.currentTimeMillis() / 1000) ?: return
        val old = lists[id]
        if (old != null && (at < old.at || (at == old.at && old.entry == null))) return // the highest at wins, a tombstone over an equal entry
        if (old == null && lists.size >= MAX_LISTINGS) lists.remove(lists.minBy { it.value.at }.key)
        lists[id] = ListRecord(at, entry, SystemClock.elapsedRealtime())
        changed()
    }

    private fun onMessage(topic: String, payload: ByteArray) {
        val r = room ?: return
        if (topic != r.o) return
        val body = Crypto.open(r.seal, r.o, payload) ?: return
        val signed = Wire.openSigned(r.o, body) ?: return
        if (signed.id == r.id) onOwner(r, signed.data)
    }

    private fun onOwner(r: Room, d: JSONObject) {
        val run = (d.opt("run") as? String)?.takeIf(Wire::isId) ?: return
        val n = (d.opt("n") as? Number)?.toLong() ?: return
        if (run in left) return
        val rd = runs.getOrPut(run) { RunData() }
        if (runs.size > MAX_RUNS) runs.keys.firstOrNull { it != confirmed && it != candidate && it != run }?.let(runs::remove)
        if (n <= rd.lastN) return
        if (run == confirmed && n > rd.lastN + 1) wantNext = true
        rd.lastN = n
        heardAt = SystemClock.elapsedRealtime()
        val current = run == (confirmed ?: candidate)
        when (d.opt("t")) {
            "info" -> {
                if (d.optInt("v", -1) != Wire.VERSION) { outdated = true; socket?.close(); socket = null; return changed() }
                val i = Wire.readInfo(d) ?: return
                rd.info = i
                if (rd.pk == null) rd.pk = Crypto.unb64(i.ek)?.let { Crypto.ecdh(signer.private, it) }?.let { r.pairKey(run, it) }
                if (rd.pk != null && candidate != run) { candidate = run; closed = false; hello() } // try to join this run now
            }
            "state" -> {
                val st = Wire.readState(d, heardAt)
                rd.state = st
                val me = st.ctl.firstOrNull { it.id == id }
                if (me != null && rd.pk != null && run != confirmed) { // the owner started again and took us in: the old run is over
                    confirmed?.let { left += it; runs.remove(it) }
                    confirmed = run
                    closed = false
                    pending.clear()
                }
                if (run == confirmed) {
                    val was = inRoom
                    inRoom = me != null
                    if (was && !inRoom) pending.clear() // dropped: the owner stopped what we drove
                    // Only an ack of exactly the latest send proves it arrived: a later seq may have passed a lost one.
                    if (me != null) pending.values.removeAll { !it.dirty && it.seq == me.ack }
                }
            }
            "chat" -> {
                val text = Wire.line(d.optString("text"))
                val from = d.optString("from")
                if (current && text.isNotEmpty()) chat.add(ChatLine(from, Wire.name(d.optString("name")), text, mine = from == id))
            }
            "event" -> {
                val e = d.optString("e")
                if (current && (e == ChatLine.JOIN || e == ChatLine.LEAVE)) chat.add(ChatLine(d.optString("id"), Wire.name(d.optString("name")), "", false, e))
            }
            "close" -> if (current) {
                closed = true
                if (run == confirmed) left += run
                runs.remove(run)
                if (confirmed == run) confirmed = null
                if (candidate == run) candidate = null
                inRoom = false
                pending.clear()
            }
        }
        changed()
    }

    /**
     * Signed with our key, sealed with `EK`. Goes to our run and, while the owner may have started again, to the
     * run of the newest info; names a run only once we have its `ek`. Asks for info and state until we are in.
     */
    private fun hello() {
        val r = room ?: return
        val s = socket ?: return
        lastHello = SystemClock.elapsedRealtime()
        val targets = listOfNotNull(confirmed, candidate).distinct().filter { runs[it]?.pk != null }.ifEmpty { listOf("") }
        for (run in targets) {
            val d = JSONObject().put("t", "hello").put("seq", seq + 1).put("run", run)
                .put("want", info == null || !inRoom || wantNext || run != confirmed).put("name", Wire.name(myName()))
            val payload = Crypto.seal(r.seal, r.c, Wire.signed(signer, r.c, d)) ?: return
            if (s.publish(r.c, payload)) { seq++; wantNext = false }
        }
    }

    private fun sendSet(toy: String, p: Pending) {
        val s = send(JSONObject(p.fields.toString()).put("t", "set").put("toy", toy))
        if (s < 0) return
        p.seq = s; p.sentAt = SystemClock.elapsedRealtime(); p.dirty = false
    }

    /** Sealed with our pairwise key. The seq it went out with, or -1. */
    private fun send(d: JSONObject): Long {
        val r = room ?: return -1
        val key = pk ?: return -1
        val payload = Crypto.seal(key, r.c, d.put("seq", seq + 1).toString().toByteArray()) ?: return -1
        if (socket?.publish(r.c, payload) != true) return -1
        lastSend = SystemClock.elapsedRealtime()
        return ++seq
    }

    companion object {
        const val MAX_LISTINGS = 300
        /** Runs remembered at once: replays of older ones can bring them back, but never move us. */
        const val MAX_RUNS = 8
    }
}
