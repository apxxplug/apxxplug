package io.github.apxxplug.toy

import android.os.SystemClock
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/**
 * One output of a toy. [out] is a Buttplug v4 output type in snake_case (vibrate, rotate, oscillate, constrict,
 * temperature, led, position, hw_position_with_duration, spray), so a buttplug device maps 1:1.
 * [steps] = resolution: values are 0..1 (rotate -1..1), the driver quantizes.
 */
class Feature(val i: Int, val out: String, val steps: Int, val desc: String = "") {
    fun toJson(): JSONObject = JSONObject().put("i", i).put("out", out).put("steps", steps).put("desc", desc)
}

enum class Source { LOCAL, INTIFACE, REMOTE }

/** Hardware side of one toy. [ToyRadio] is the AP81 driver. */
interface ToyDriver {
    /** Sending to the toy right now. */
    val active: Boolean
    /** Why the toy gets nothing, null when fine. */
    val error: String?
    /** On: send [Toy.sample]. Off: make sure 0 arrived, then go quiet. */
    fun setOn(on: Boolean)
    /** Wanted output may have changed: send soon. */
    fun poke()
    /** Service ends: 0 out, everything released. */
    fun release()
}

/**
 * Control state of one toy: who drives it and with what. Output = direct per-feature values (Intiface,
 * remote `out`) or else level x pattern(t), the same on every feature; remote control is capped at [cap].
 */
class Toy(val id: String, val name: String, val kind: String, val features: List<Feature>, firstPattern: PatternSpec) {
    lateinit var driver: ToyDriver

    /** Off = the owner's STOP: output 0, every source ignored until the owner turns it on. Off at start: opening the toy turns it on. */
    var on = false
    /** Main slider 0..100: plain level for a constant pattern, peak for others. */
    var level = 0
    var speed = 1.0
    var pattern = firstPattern
    var source = Source.LOCAL
    /** Controller id while [source] is REMOTE. */
    var by: String? = null
    /** Per-feature output that overrides the pattern until the next level or pattern. */
    var direct: DoubleArray? = null
    /** Offered to people in the owner's room. */
    var shared = true
    /** Power limit 0..100 for remote control. */
    var cap = 100
    /** Start threshold 0..50: below it the motor only hums, so output 1 % maps here and 100 stays 100. Differs per toy. */
    var floor = 15
    /** Last sampled output per feature, 0..1. */
    var out = DoubleArray(features.size); private set

    private var clock = 0.0
    private var clockAt = 0L

    fun restartPattern() { clock = 0.0 }

    /** Output per feature now; the driver calls this when a frame goes out, so patterns stay smooth. */
    fun sample(): DoubleArray {
        val now = SystemClock.elapsedRealtime()
        if (clockAt > 0) clock += (now - clockAt) / 1000.0 * speed
        if (!clock.isFinite()) clock = 0.0
        clockAt = now
        val limit = if (source == Source.REMOTE) cap / 100.0 else 1.0
        val d = direct
        val p = level / 100.0 * pattern.at(clock)
        out = DoubleArray(features.size) { i ->
            if (!on) 0.0 else (d?.getOrNull(i) ?: p).coerceIn(-limit, limit)
        }
        return out
    }

    /** Highest output in percent, for status lines. */
    val percent get() = Math.round((out.maxOfOrNull { abs(it) } ?: 0.0) * 100).toInt()

    /**
     * `out` command, buttplug style: `[{"i": 0, "v": 0.5, "ms": 300}]`. Features not named keep their output.
     * Unknown indexes and non-numbers are skipped; false when nothing was valid.
     */
    fun applyOut(values: JSONArray?): Boolean {
        val next = (direct ?: out).copyOf()
        var any = false
        for (k in 0 until (values?.length() ?: 0)) {
            val o = values!!.optJSONObject(k) ?: continue
            val n = features.indexOfFirst { it.i == o.optInt("i", -1) }.takeIf { it >= 0 } ?: continue
            val v = o.optDouble("v", Double.NaN).takeIf { it.isFinite() } ?: continue
            next[n] = v.coerceIn(if (features[n].out == "rotate") -1.0 else 0.0, 1.0)
            any = true
        }
        if (any) direct = next
        return any
    }

    fun infoJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("kind", kind).put("cap", cap)
        .put("features", JSONArray().apply { features.forEach { put(it.toJson()) } }).put("inputs", JSONArray())

    fun stateJson(): JSONObject = JSONObject().put("id", id).put("on", on).put("source", source.name.lowercase())
        .put("level", level).put("speed", speed).put("pattern", pattern.toJson())
        .put("out", JSONArray().apply { out.forEach { put(Math.round(it * 1000) / 1000.0) } })
        .put("inputs", JSONObject())
        .apply { if (source == Source.REMOTE) put("by", by) }
}
