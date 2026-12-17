package io.github.apxxplug.toy

import io.github.apxxplug.num
import io.github.apxxplug.r3
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor

/**
 * Toy has no built-in modes over radio: vendor app also plays waveforms itself.
 * A pattern = base wave (shape, period, low..high) x slow envelope + optional jitter.
 * Same JSON goes over the remote link; the web page has a JS copy of [PatternSpec.at].
 * Display names live in string resources (arrays shapes, envelopes, preset_names), in enum / list order.
 */
enum class Shape { CONSTANT, SINE, TRIANGLE, SQUARE, SAW_UP, SAW_DOWN, PULSE, HEARTBEAT, STAIRS, RANDOM_SMOOTH, RANDOM_STEP }

/** Slow change of the whole wave (`envelope` on the wire). */
enum class Swell { NONE, WAVE, BUILD, RANDOM }

data class PatternSpec(
    val name: String = "Constant",
    val shape: Shape = Shape.CONSTANT,
    /** Seconds per cycle of the base wave. */
    val period: Double = 2.0,
    /** Base wave swings between low and high, both 0..1 of the main slider. */
    val low: Double = 0.0,
    val high: Double = 1.0,
    /** On-fraction for SQUARE and PULSE. */
    val duty: Double = 0.5,
    val steps: Int = 4,
    val envelope: Swell = Swell.NONE,
    val envelopePeriod: Double = 30.0,
    /** How deep the envelope cuts: 0 = no effect, 1 = down to zero. */
    val depth: Double = 0.5,
    /** Random wobble added on top, 0..1. */
    val jitter: Double = 0.0,
) {
    /** 0..1 at time t seconds. */
    fun at(t: Double): Double {
        val p = if (period <= 0) 0.0 else frac(t / period)
        val base = when (shape) {
            Shape.CONSTANT -> 1.0
            Shape.SINE -> 0.5 - 0.5 * cos(2 * PI * p)
            Shape.TRIANGLE -> 1 - abs(2 * p - 1)
            Shape.SQUARE -> if (p < duty) 1.0 else 0.0
            Shape.SAW_UP -> p
            Shape.SAW_DOWN -> 1 - p
            Shape.PULSE -> if (p < duty * 0.5) 1.0 else 0.0
            Shape.HEARTBEAT -> gauss(p, 0.12, 0.05) + 0.7 * gauss(p, 0.36, 0.05)
            Shape.STAIRS -> (floor(p * steps.coerceAtLeast(1)) + 1) / steps.coerceAtLeast(1)
            Shape.RANDOM_SMOOTH -> smoothNoise(t / period.coerceAtLeast(0.05))
            Shape.RANDOM_STEP -> noise(floor(t / period.coerceAtLeast(0.05)).toInt())
        }.coerceIn(0.0, 1.0)
        val e = if (envelopePeriod <= 0) 1.0 else when (envelope) {
            Swell.NONE -> 1.0
            Swell.WAVE -> 1 - depth * (0.5 + 0.5 * cos(2 * PI * frac(t / envelopePeriod)))
            Swell.BUILD -> 1 - depth * (1 - frac(t / envelopePeriod))
            Swell.RANDOM -> 1 - depth * (1 - smoothNoise(t / envelopePeriod * 4 + 1000))
        }
        var v = (low + (high - low) * base) * e
        if (jitter > 0) v += jitter * 0.3 * (smoothNoise(t * 7 + 500) - 0.5) * 2
        return v.coerceIn(0.0, 1.0)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("shape", shape.name).put("period", r3(period))
        .put("low", r3(low)).put("high", r3(high)).put("duty", r3(duty)).put("steps", steps)
        .put("envelope", envelope.name).put("envelopePeriod", r3(envelopePeriod))
        .put("depth", r3(depth)).put("jitter", r3(jitter))

    companion object {
        /** Lenient, within the protocol's ranges: missing fields and unknown names fall back to defaults, numbers get clamped. */
        fun fromJson(j: JSONObject) = PatternSpec(
            name = io.github.apxxplug.remote.Wire.line(j.optString("name"), 32), // from controllers: shown to everyone
            shape = enumOr(j.optString("shape"), Shape.CONSTANT),
            period = j.num("period", 2.0).coerceIn(0.05, 600.0),
            low = j.num("low", 0.0).coerceIn(0.0, 1.0),
            high = j.num("high", 1.0).coerceIn(0.0, 1.0),
            duty = j.num("duty", 0.5).coerceIn(0.0, 1.0),
            steps = j.num("steps", 4.0).toInt().coerceIn(1, 32),
            envelope = enumOr(j.optString("envelope"), Swell.NONE),
            envelopePeriod = j.num("envelopePeriod", 30.0).coerceIn(0.05, 3600.0),
            depth = j.num("depth", 0.5).coerceIn(0.0, 1.0),
            jitter = j.num("jitter", 0.0).coerceIn(0.0, 1.0),
        )

        /** False when [j] names a shape or envelope this version does not know: the owner refuses it, a controller plays CONSTANT. */
        fun known(j: JSONObject) = (j.opt("shape") ?: "CONSTANT") in Shape.entries.map { it.name } &&
            (j.opt("envelope") ?: "NONE") in Swell.entries.map { it.name }

        private inline fun <reified E : Enum<E>> enumOr(name: String, default: E): E =
            enumValues<E>().firstOrNull { it.name == name } ?: default

        val PRESETS = listOf(
            PatternSpec(),
            PatternSpec("Wave", Shape.SINE, period = 4.0, low = 0.2),
            PatternSpec("Fast wave", Shape.SINE, period = 1.0, low = 0.3),
            PatternSpec("Breath", Shape.SINE, period = 8.0, low = 0.05),
            PatternSpec("Pulse", Shape.SQUARE, period = 1.0, duty = 0.5),
            PatternSpec("Tapping", Shape.PULSE, period = 0.6, duty = 0.4, low = 0.0),
            PatternSpec("Heartbeat", Shape.HEARTBEAT, period = 1.0, low = 0.1),
            PatternSpec("Stairs", Shape.STAIRS, period = 8.0, steps = 4),
            PatternSpec("Ramp", Shape.SAW_UP, period = 6.0, low = 0.1),
            PatternSpec("Zigzag", Shape.TRIANGLE, period = 2.0),
            PatternSpec("Random", Shape.RANDOM_STEP, period = 0.7, low = 0.2),
            PatternSpec("Drift", Shape.RANDOM_SMOOTH, period = 1.5, low = 0.1),
            PatternSpec("Tide", Shape.SINE, period = 2.0, low = 0.3, envelope = Swell.WAVE, envelopePeriod = 20.0, depth = 0.7),
            PatternSpec("Build-up", Shape.CONSTANT, envelope = Swell.BUILD, envelopePeriod = 60.0, depth = 0.85),
            PatternSpec("Tease", Shape.SINE, period = 1.5, low = 0.15, high = 0.45, envelope = Swell.RANDOM, envelopePeriod = 15.0, depth = 0.5, jitter = 0.3),
            PatternSpec("Storm", Shape.RANDOM_STEP, period = 0.25, low = 0.4, envelope = Swell.WAVE, envelopePeriod = 10.0, depth = 0.6),
            PatternSpec("Edge", Shape.SINE, period = 1.0, low = 0.6, envelope = Swell.BUILD, envelopePeriod = 40.0, depth = 1.0),
        )
    }
}

private fun frac(x: Double) = x - floor(x)

private fun gauss(x: Double, mu: Double, sigma: Double) = exp(-((x - mu) / sigma).let { it * it })

/** Deterministic hash noise 0..1: same step gives same value, no shared Random state. */
internal fun noise(step: Int): Double {
    var x = step * 0x9E3779B1.toInt()
    x = x xor (x ushr 15); x *= 0x85EBCA6B.toInt(); x = x xor (x ushr 13)
    return ((x ushr 8) and 0xFFFF) / 65535.0
}

/** Cosine-interpolated noise, continuous in t. */
internal fun smoothNoise(t: Double): Double {
    val i = floor(t).toInt()
    val f = t - i
    val w = 0.5 - 0.5 * cos(PI * f)
    return noise(i) * (1 - w) + noise(i + 1) * w
}
