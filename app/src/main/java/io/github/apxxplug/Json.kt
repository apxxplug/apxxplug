package io.github.apxxplug

import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject

/** The objects of an array, skipping anything else; empty for null. */
fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** The strings of an array, or null when anything else is in it. */
fun JSONArray.strings(): List<String>? = (0 until length()).map { opt(it) as? String ?: return null }

/** A finite number, else [default]: org.json reads "NaN" and "Infinity", which would pass coerceIn and crash roundToInt later. */
fun JSONObject.num(key: String, default: Double): Double = optDouble(key, default).let { if (it.isFinite()) it else default }

/** Senders round numbers to 3 decimals. */
fun r3(v: Double): Double = (v * 1000).roundToLong() / 1000.0
