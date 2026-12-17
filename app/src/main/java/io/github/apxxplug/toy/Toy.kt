package io.github.apxxplug.toy

import io.github.apxxplug.num
import io.github.apxxplug.objects
import io.github.apxxplug.r3
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * One output of a toy. [out] is a Buttplug v4 output type in snake_case (vibrate, rotate, oscillate, constrict,
 * temperature, led, position, hw_position_with_duration, spray), so a buttplug device maps 1:1.
 * [steps] = resolution: values are 0..1 (rotate -1..1), the driver quantizes; the native range is 0..[steps].
 */
class Feature(val i: Int, val out: String, val steps: Int) {
    fun toJson(): JSONObject = JSONObject().put("i", i).put("out", out).put("steps", steps).put("range", JSONArray(listOf(0, steps)))
}

enum class Source { LOCAL, INTIFACE, REMOTE }

/**
 * Control state of one toy: who drives it and with what. Output = direct per-feature values (Intiface,
 * remote `out`) or else level x pattern(t), the same on every feature; remote control is capped at [cap].
 */
class Toy(val id: String, val name: String, val kind: String, val features: List<Feature>, firstPattern: PatternSpec) {
    lateinit var driver: ToyRadio

    /** Off = the owner's STOP: output 0, every source ignored until the owner turns it on. Off at start: opening the toy turns it on. */
    var on = false
    /** Main level 0..1: plain level for a constant pattern, peak for others. */
    var level = 0.0
    var speed = 1.0
    var pattern = firstPattern
    var source = Source.LOCAL
    /** Controller id while [source] is REMOTE. */
    var by: String? = null
    /** Per-feature output that overrides the pattern until the next level or pattern. */
    var direct: DoubleArray? = null
    /** Offered to people in the owner's room. */
    var shared = true
    /** Power limit 0..1 for remote control. */
    var cap = 1.0
    /** Start threshold 0..50 %: below it the motor only hums, so output 1 % maps here and 100 stays 100. Differs per toy. */
    var floor = 15
    /** Last sampled output per feature, 0..1. */
    var out = DoubleArray(features.size); private set

    /** Pattern time in seconds, advanced by [speed]. */
    private var clock = 0.0
    private var clockAt = 0L

    fun restartPattern() { clock = 0.0 }

    /** Pattern time at [now] (ms, monotonic): `ph` in the state. */
    fun phase(now: Long): Double {
        if (clockAt > 0) clock += (now - clockAt) / 1000.0 * speed
        if (!clock.isFinite()) clock = 0.0
        clockAt = now
        return clock
    }

    /** Output per feature at [now]; the driver calls this when a frame goes out, so patterns stay smooth. */
    fun sample(now: Long): DoubleArray {
        val t = phase(now)
        val limit = if (source == Source.REMOTE) cap else 1.0
        val d = direct
        val p = level * pattern.at(t)
        out = DoubleArray(features.size) { i -> if (!on) 0.0 else (d?.getOrNull(i) ?: p).coerceIn(-limit, limit) }
        return out
    }

    /** The level the toy really runs at: Intiface's or a controller's direct output, or the level under the power limit. */
    val effectiveLevel get() = direct?.maxOfOrNull { abs(it) } ?: if (source == Source.REMOTE) level.coerceAtMost(cap) else level

    /** The owner takes over: go on from what the toy really does, never jump above it to a level a limit or Intiface held back. */
    fun takeBack() {
        level = effectiveLevel
        direct = null
        source = Source.LOCAL
        by = null
    }

    /** Highest output in percent, for status lines. */
    val percent get() = ((out.maxOfOrNull { abs(it) } ?: 0.0) * 100).roundToInt()

    /**
     * A controller's `set`, already allowed: everything clamped to [cap]. The phase restarts only for another shape,
     * so live tweaks and re-sends change nothing. False (nothing changed) for a pattern this version does not know.
     */
    fun applySet(set: JSONObject, presets: List<PatternSpec>): Boolean {
        val pj = set.optJSONObject("pattern")
        if (pj != null && !PatternSpec.known(pj)) return false
        val p = pj?.let(PatternSpec::fromJson) ?: if (set.has("preset")) presets.getOrNull(set.optInt("preset", -1)) else null
        if (p != null) { if (p.shape != pattern.shape) restartPattern(); pattern = p }
        if (set.has("level")) level = set.num("level", 0.0).coerceIn(0.0, cap)
        if (set.has("speed")) speed = set.num("speed", speed).coerceIn(0.1, 10.0)
        val o = set.optJSONArray("out")
        if (o != null) applyOut(o, cap)
        else if (set.has("level") || set.has("pattern") || set.has("preset")) direct = null
        return true
    }

    /**
     * `out`, buttplug style: `[{"i": 0, "v": 0.5, "ms": 300}]`. Features not named keep their output.
     * Unknown indexes and non-numbers are skipped.
     */
    fun applyOut(values: JSONArray?, limit: Double = 1.0) {
        val next = (direct ?: out).copyOf()
        var any = false
        for (o in values.objects()) {
            val n = features.indexOfFirst { it.i == o.optInt("i", -1) }.takeIf { it >= 0 } ?: continue
            val v = o.optDouble("v", Double.NaN).takeIf { it.isFinite() } ?: continue
            next[n] = v.coerceIn(if (features[n].out == "rotate") -limit else 0.0, limit)
            any = true
        }
        if (any) direct = next
    }

    fun infoJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("kind", kind).put("cap", r3(cap))
        .put("features", JSONArray(features.map { it.toJson() })).put("inputs", JSONArray())

    fun stateJson(now: Long): JSONObject = JSONObject().put("id", id).put("on", on).put("src", source.name.lowercase())
        .put("level", r3(level)).put("speed", r3(speed)).put("pattern", pattern.toJson()).put("ph", r3(phase(now)))
        .put("in", JSONObject())
        .apply { if (source == Source.REMOTE) put("by", by) }
        .apply { direct?.let { d -> put("out", JSONArray(features.indices.map { JSONObject().put("i", features[it].i).put("v", r3(d.getOrElse(it) { 0.0 })) })) } }
}
