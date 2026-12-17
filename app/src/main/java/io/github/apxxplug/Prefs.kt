package io.github.apxxplug

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.apxxplug.remote.Crypto
import io.github.apxxplug.remote.Names
import io.github.apxxplug.remote.Wire
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.ui.ACCENT_DEFAULT
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import org.json.JSONArray

/** Everything the app keeps. Reads and writes go straight to the preferences, so every instance sees the same values. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("apxxplug", Context.MODE_PRIVATE)

    private fun int(key: String, def: Int) = pref(key, { p.getInt(key, def) }) { putInt(key, it) }
    private fun bool(key: String, def: Boolean) = pref(key, { p.getBoolean(key, def) }) { putBoolean(key, it) }
    private fun str(key: String, def: String) = pref(key, { p.getString(key, null) ?: def }) { putString(key, it) }
    private fun <T> pref(key: String, get: () -> T, put: SharedPreferences.Editor.(T) -> Unit) = object : ReadWriteProperty<Any?, T> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = get()
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) = p.edit { put(value) }
    }

    /** Index into ControlService.TX_POWERS; higher = more range. */
    var txPower by int("txPower", Int.MAX_VALUE)
    /** "Your name": in the room, the public list and chat. Random once, stable. */
    var name: String
        get() = p.getString("name", null) ?: Names.random().also { name = it }
        set(v) = p.edit { putString("name", v) }
    var description by str("description", "")
    var pageUrl by str("pageUrl", "")
    /** Own MQTT servers; empty = the defaults. */
    var brokers: List<String>
        get() = (p.getString("brokers", "") ?: "").split('\n').filter(Wire::isBroker).take(Wire.MAX_SERVERS)
        set(v) = p.edit { putString("brokers", v.joinToString("\n")) }
    /** With own servers: be on the public list of the default servers too. */
    var alsoAnnounce by bool("alsoAnnounce", false)
    /** Room shown on the public list: anyone can join it. */
    var listedPublic by bool("public", false)
    /** 0 = no limit (the protocol's 32). */
    var maxControllers by int("maxControllers", 0)
    /** Owner hands over: own controls lock while someone remote or Intiface is in control. STOP stays. */
    var lockWhenControlled by bool("lock", false)
    var intifaceUrl by str("url", "ws://127.0.0.1:54817")

    // The owner's room: same key and signing key across restarts, so the link keeps working.
    var roomSigner by str("roomSign", "")
    /** `K`, base64url. */
    var roomKey by str("roomKey", "")
    /** `k` of an open room, "" with a password. */
    var roomLinkKey by str("roomLinkKey", "")

    var customPresets: List<PatternSpec>
        get() = try { JSONArray(p.getString("custom", "[]")).objects().map(PatternSpec::fromJson) } catch (_: Exception) { emptyList() }
        set(v) = p.edit { putString("custom", JSONArray(v.map { it.toJson() }).toString()) }

    fun shared(toy: String) = p.getBoolean("shared.$toy", true)
    fun setShared(toy: String, v: Boolean) = p.edit { putBoolean("shared.$toy", v) }
    /** Percent. */
    fun cap(toy: String) = p.getInt("cap.$toy", 100)
    fun setCap(toy: String, v: Int) = p.edit { putInt("cap.$toy", v) }
    fun floor(toy: String) = p.getInt("floor.$toy", 15)
    fun setFloor(toy: String, v: Int) = p.edit { putInt("floor.$toy", v) }

    // Screens.
    var tab by int("tab", 0)
    var theme by int("theme", 0)
    var accent by int("accent", ACCENT_DEFAULT)
    var askedPermission by bool("askedPerm", false)
    /** Toy screen per kind ("own" or "peer"): pad layout, falling power and its time. */
    fun mode(kind: String) = p.getInt("$kind.mode", 0)
    fun setMode(kind: String, v: Int) = p.edit { putInt("$kind.mode", v) }
    fun fall(kind: String) = p.getBoolean("$kind.fall", false)
    fun setFall(kind: String, v: Boolean) = p.edit { putBoolean("$kind.fall", v) }
    fun fallSeconds(kind: String) = p.getFloat("$kind.fallSec", 4f).toDouble()
    fun setFallSeconds(kind: String, v: Double) = p.edit { putFloat("$kind.fallSec", v.toFloat()) }

    /** Stable per-install address: Intiface keys saved device settings on it. */
    val deviceAddress: String
        get() = p.getString("address", null) ?: Crypto.random(6).joinToString("") { "%02X".format(it) }.also { p.edit { putString("address", it) } }
}
