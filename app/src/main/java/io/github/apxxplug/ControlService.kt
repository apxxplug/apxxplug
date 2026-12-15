package io.github.apxxplug

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import io.github.apxxplug.intiface.IntifaceLink
import io.github.apxxplug.remote.RemoteClient
import io.github.apxxplug.remote.RemoteLink
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.ToyRadio
import io.github.apxxplug.ui.MainActivity
import java.util.Base64
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owns the toy while the app is in use, screen on or off.
 * Wanted level = Intiface level, else slider x pattern(t) (capped for remote), then start-threshold scale.
 * Radio samples it when each frame goes out, so patterns stay smooth at any tick rate.
 */
class ControlService : Service(), RemoteLink.Host {
    inner class LocalBinder : Binder() {
        val service get() = this@ControlService
    }

    enum class Source(val label: Int) { LOCAL(R.string.src_local), INTIFACE(R.string.src_intiface), REMOTE(R.string.src_remote) }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var radio: ToyRadio
    lateinit var intiface: IntifaceLink; private set
    lateinit var remote: RemoteLink; private set
    /** This phone as a controller of someone else's toy. */
    lateinit var peer: RemoteClient; private set
    private lateinit var wakeLock: PowerManager.WakeLock

    var listener: (() -> Unit)? = null

    /** Main slider 0..100: plain level for a constant pattern, peak for others. */
    var level = 0; private set
    var pattern = PatternSpec(); private set
    var speed = 1.0; private set
    var source = Source.LOCAL; private set
    var intifaceLevel = 0; private set
    var output = 0; private set
    var customPresets = listOf<PatternSpec>(); private set
    /** Built-in presets named in the phone's language; the names also go to remote controllers. */
    private lateinit var builtIn: List<PatternSpec>
    val presets get() = builtIn + customPresets

    // Settings, persisted.
    /** Below ~15 % the motor only hums: slider 1 maps here, 100 stays 100. Calibration knob. */
    var floor = 15; private set
    var frameMs = 80; private set
    /** Index into [TX_POWERS]; higher = more range. Default highest. */
    var txPower = TX_POWERS.lastIndex; private set
    var remoteCap = 100; private set
    var title = ""; private set
    var description = ""; private set
    var pageUrl = ""; private set
    var customBroker = ""; private set
    /** Room shown on the public list: anyone can join it. */
    var listedPublic = false; private set

    private var patternClock = 0.0
    private var lastClockAt = 0L
    private var lastUiAt = 0L
    private var notifiedOutput = -1
    private var lastNotify = 0L
    private var stopping = false

    val radioError get() = radio.error
    val advertising get() = radio.advertising
    val lastGapMs get() = radio.lastGapMs

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        builtIn = PatternSpec.PRESETS.zip(resources.getStringArray(R.array.preset_names)) { p, name -> p.copy(name = name) }
        pattern = builtIn[0]
        loadSettings()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "apxxplug:control")
            .apply { setReferenceCounted(false) }
        radio = ToyRadio(this, main, ::currentOutput) { changed() }
        radio.frameMs = frameMs.toLong()
        radio.txPower = TX_POWERS[txPower]
        intiface = IntifaceLink(this, main, ::onIntifaceLevel) { changed() }
        remote = RemoteLink(this, main, this) { changed() }
        peer = RemoteClient(this, main) { changed() }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_control), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        lastClockAt = SystemClock.elapsedRealtime()
        radio.start()
        main.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_QUIT) quit()
        return START_NOT_STICKY // after a crash do not come back on our own and drive the toy
    }

    override fun onBind(intent: Intent) = LocalBinder()

    /** Level the toy should have now; radio calls this when a frame goes out. */
    private fun currentOutput(): Int {
        val now = SystemClock.elapsedRealtime()
        patternClock += (now - lastClockAt) / 1000.0 * speed
        lastClockAt = now
        val raw = when (source) {
            Source.INTIFACE -> intifaceLevel
            Source.REMOTE -> (minOf(level, remoteCap) * pattern.at(patternClock)).roundToInt()
            Source.LOCAL -> (level * pattern.at(patternClock)).roundToInt()
        }
        return scale(raw, floor)
    }

    /** UI and remote state refresh; radio paces itself. */
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val out = currentOutput()
            if (out != output) {
                output = out
                radio.poke()
                if (now - lastUiAt > 50) { lastUiAt = now; changed() }
            } else if (now - lastUiAt > 500) {
                lastUiAt = now; listener?.invoke() // radio stats on screen
            }
            if (output != notifiedOutput && now - lastNotify > 1000) {
                notifiedOutput = output; lastNotify = now
                getSystemService(NotificationManager::class.java).notify(1, notification())
            }
            main.postDelayed(this, 20)
        }
    }

    // ---- control, local UI ----

    fun setLevel(value: Int, from: Source = Source.LOCAL) {
        source = from
        level = value.coerceIn(0, 100)
        changed(); radio.poke()
    }

    /** [restart] = play from the beginning; false when only tweaking parameters live. */
    fun selectPattern(p: PatternSpec, from: Source = Source.LOCAL, restart: Boolean = true) {
        source = from
        pattern = p
        if (restart) patternClock = 0.0
        changed(); radio.poke()
    }

    fun setSpeed(value: Double, from: Source = Source.LOCAL) {
        source = from
        speed = value.coerceIn(0.1, 10.0)
        changed()
    }

    fun stopToy() {
        source = Source.LOCAL
        level = 0
        output = 0
        changed(); radio.poke()
    }

    fun saveCustomPreset(p: PatternSpec) {
        customPresets = customPresets.filter { it.name != p.name } + p
        prefs.edit().putString("custom", JSONArray().apply { customPresets.forEach { put(it.toJson()) } }.toString()).apply()
        changed(); remote.publishInfo()
    }

    fun deleteCustomPreset(name: String) {
        customPresets = customPresets.filter { it.name != name }
        prefs.edit().putString("custom", JSONArray().apply { customPresets.forEach { put(it.toJson()) } }.toString()).apply()
        changed(); remote.publishInfo()
    }

    fun updateSettings(floor: Int = this.floor, frameMs: Int = this.frameMs, remoteCap: Int = this.remoteCap,
                       txPower: Int = this.txPower,
                       title: String = this.title, description: String = this.description,
                       pageUrl: String = this.pageUrl, customBroker: String = this.customBroker,
                       listedPublic: Boolean = this.listedPublic) {
        val infoChanged = title != this.title || description != this.description || remoteCap != this.remoteCap
        val listingChanged = listedPublic != this.listedPublic || (listedPublic && infoChanged)
        this.listedPublic = listedPublic
        this.floor = floor.coerceIn(0, 50)
        this.frameMs = frameMs.coerceIn(30, 300)
        this.txPower = txPower.coerceIn(0, TX_POWERS.lastIndex)
        this.remoteCap = remoteCap.coerceIn(0, 100)
        this.title = title.take(80)
        this.description = description.take(2000)
        this.pageUrl = pageUrl.trim()
        this.customBroker = customBroker.trim()
        radio.frameMs = this.frameMs.toLong()
        radio.txPower = TX_POWERS[this.txPower]
        prefs.edit().putInt("floor", this.floor).putInt("frameMs", this.frameMs).putInt("txPower", this.txPower).putInt("remoteCap", this.remoteCap)
            .putString("title", this.title).putString("description", this.description)
            .putString("pageUrl", this.pageUrl).putString("broker", this.customBroker)
            .putBoolean("public", this.listedPublic).apply()
        if (infoChanged) remote.publishInfo()
        if (listingChanged) remote.publishListing()
        changed()
    }

    // ---- remote ----

    /** Start sharing. Keeps the saved room (same link) unless [fresh] or password changes. */
    fun startRemote(fresh: Boolean, password: String?) {
        val saved = prefs.getString("roomId", null)
        val room = if (!fresh && saved != null && password == null) {
            RemoteLink.Room(saved, Base64.getUrlDecoder().decode(prefs.getString("roomKey", "")), prefs.getString("roomLinkKey", null))
        } else {
            RemoteLink.newRoom(password).also {
                prefs.edit().putString("roomId", it.id)
                    .putString("roomKey", Base64.getUrlEncoder().withoutPadding().encodeToString(it.key))
                    .putString("roomLinkKey", it.keyInLink).apply()
            }
        }
        remote.start(room, if (customBroker.isNotEmpty()) listOf(customBroker) else RemoteLink.DEFAULT_BROKERS)
    }

    fun stopRemote() {
        if (source == Source.REMOTE) stopToy()
        remote.stop()
    }

    fun shareLink(): String? {
        val r = remote.room ?: return null
        val page = pageUrl.ifEmpty { DEFAULT_PAGE }
        return RemoteLink.link(page, r, remote.brokerUrl.ifEmpty { RemoteLink.DEFAULT_BROKERS[0] })
    }

    override fun info(): JSONObject = JSONObject()
        .put("title", title).put("desc", description).put("cap", remoteCap)
        .put("presets", RemoteLink.presetsJson(presets))

    override fun listing(): JSONObject? = if (!listedPublic) null else JSONObject()
        .put("title", title.ifBlank { "AP81" }).put("desc", description.take(300))

    override fun state(): JSONObject = JSONObject()
        .put("level", level).put("out", output).put("speed", speed)
        .put("source", source.name.lowercase()).put("pattern", pattern.toJson())

    override fun onCommand(cmd: JSONObject) {
        when (cmd.optString("type")) {
            "level" -> setLevel(cmd.optInt("level", 0), Source.REMOTE)
            "pattern" -> cmd.optJSONObject("pattern")?.let { selectPattern(PatternSpec.fromJson(it), Source.REMOTE, cmd.optBoolean("restart", true)) }
            "speed" -> setSpeed(cmd.optDouble("speed", 1.0), Source.REMOTE)
            "stop" -> stopToy()
        }
    }

    override fun onControllersGone() {
        if (source == Source.REMOTE) stopToy()
    }

    // ---- Intiface ----

    private fun onIntifaceLevel(value: Int) {
        if (value < 0) { // link lost: stop only if Intiface was in control
            if (source == Source.INTIFACE) stopToy()
            return
        }
        source = Source.INTIFACE
        intifaceLevel = value
        changed(); radio.poke()
    }

    /** Make sure "0" is on air before the advertising sets die with us. */
    fun quit() {
        if (stopping) return
        stopping = true
        intiface.disconnect()
        remote.stop()
        peer.stop()
        stopToy()
        main.postDelayed({
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }, 600)
    }

    private fun changed() {
        // Keep CPU awake only while something moves or a link may send: else let the phone sleep.
        val busy = intiface.wanted || remote.wanted || peer.wanted || output > 0 || level > 0
        if (busy && !wakeLock.isHeld) wakeLock.acquire(4 * 60 * 60 * 1000L)
        if (!busy && wakeLock.isHeld) wakeLock.release()
        remote.stateChanged()
        listener?.invoke()
    }

    private fun loadSettings() {
        floor = prefs.getInt("floor", 15)
        frameMs = prefs.getInt("frameMs", 80)
        txPower = prefs.getInt("txPower", TX_POWERS.lastIndex).coerceIn(0, TX_POWERS.lastIndex)
        remoteCap = prefs.getInt("remoteCap", 100)
        title = prefs.getString("title", "") ?: ""
        description = prefs.getString("description", "") ?: ""
        pageUrl = prefs.getString("pageUrl", "") ?: ""
        customBroker = prefs.getString("broker", "") ?: ""
        listedPublic = prefs.getBoolean("public", false)
        customPresets = try {
            val a = JSONArray(prefs.getString("custom", "[]"))
            (0 until a.length()).map { PatternSpec.fromJson(a.getJSONObject(it)) }
        } catch (_: Exception) { emptyList() }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val quit = PendingIntent.getService(
            this, 1, Intent(this, ControlService::class.java).setAction(ACTION_QUIT), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setColor(0xFFEC407A.toInt())
            .setContentTitle(getString(R.string.app_name))
            .setContentText(if (output > 0) getString(R.string.notify_level, output, getString(source.label)) else getString(R.string.notify_idle))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.notify_quit), quit).build())
            .build()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        intiface.disconnect()
        remote.stop()
        peer.stop()
        radio.stop()
        if (wakeLock.isHeld) wakeLock.release()
        listener = null
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "control"
        const val ACTION_QUIT = "io.github.apxxplug.QUIT"
        const val PREFS = "apxxplug"
        /** Optional controller page for people without the app; the app itself reads the same links. */
        const val DEFAULT_PAGE = "https://apxxplug.github.io/"

        /** TX power per setting index, lowest to highest range. UI labels match this order. */
        val TX_POWERS = intArrayOf(
            AdvertisingSetParameters.TX_POWER_ULTRA_LOW,
            AdvertisingSetParameters.TX_POWER_LOW,
            AdvertisingSetParameters.TX_POWER_MEDIUM,
            AdvertisingSetParameters.TX_POWER_HIGH,
        )

        /** 0 stays off; 1..100 spread over floor..100 so the whole slider is usable. */
        fun scale(level: Int, floor: Int): Int =
            if (level <= 0) 0 else floor + ((100 - floor) * level.coerceAtMost(100) + 50) / 100
    }
}
