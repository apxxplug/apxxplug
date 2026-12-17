package io.github.apxxplug.remote

/** Token bucket: [rate] per second, at most [burst] saved up. Times in ms. */
class Bucket(private val rate: Double, private val burst: Double) {
    private var tokens = burst
    private var at = Long.MIN_VALUE

    fun take(now: Long): Boolean {
        if (at != Long.MIN_VALUE) tokens = minOf(burst, tokens + (now - at) / 1000.0 * rate)
        at = now
        if (tokens < 1) return false
        tokens -= 1
        return true
    }
}

/** A controller the owner admitted in this run. Never forgotten until the run ends, so its old seq cannot be replayed. */
class Guest(val id: String) {
    /** Last seq taken from it. */
    var seq = -1L
    /** Seq of the last set or read processed: `ack` in the state. */
    var ack = -1L
    var present = false
    var name = ""
    /** `PK`, while present. */
    var key: ByteArray? = null
    /** Present since, and last valid message (ms). */
    var since = 0L
    var seen = 0L
    /** The join line went out, so its leave line goes out too. */
    var joined = false
    val chat = Bucket(1.0, 3.0)
}

/** The owner's table of controllers for one run: admission, replay and presence rules (docs/PROTOCOL.md). Pure, times in ms. */
class Guests(private val ownerName: () -> String) {
    private val all = LinkedHashMap<String, Guest>()
    private val joins = Bucket(1.0, 1.0)
    val present get() = all.values.filter { it.present }

    fun present(id: String) = all[id]?.takeIf { it.present }

    /**
     * A hello for the current run. A present id is refreshed (and may rename). A new or gone one is admitted only under
     * [max] present, [MAX_IDS] ids and 1 join a second. Null = ignored (replay, full, too fast): it retries in 5 s.
     */
    fun hello(id: String, seq: Long, name: String, now: Long, max: Int): Guest? {
        val known = all[id]
        if (known != null && seq <= known.seq) return null
        if (known?.present != true) {
            if (present.size >= max || (known == null && all.size >= MAX_IDS) || !joins.take(now)) return null
        }
        val g = known ?: Guest(id).also { all[id] = it }
        g.seq = seq
        g.seen = now
        if (!g.present) { g.present = true; g.since = now; g.joined = false }
        g.name = Wire.unique(name, present.filter { it !== g }.map { it.name } + ownerName())
        return g
    }

    /** A message other than hello from present [g]: false for a replay. */
    fun take(g: Guest, seq: Long, now: Long): Boolean {
        if (seq <= g.seq) return false
        g.seq = seq
        g.seen = now
        return true
    }

    fun leave(g: Guest) { g.present = false; g.key = null }

    fun timedOut(now: Long) = present.filter { now - it.seen > TIMEOUT_MS }

    /** Present 5 s and not announced yet: short visits make no lines. */
    fun dueJoins(now: Long) = present.filter { !it.joined && now - it.since >= JOIN_AFTER_MS }

    companion object {
        const val MAX_IDS = 256
        const val TIMEOUT_MS = 15_000L
        const val JOIN_AFTER_MS = 5_000L
    }
}
