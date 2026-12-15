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
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import io.github.apxxplug.intiface.IntifaceLink
import io.github.apxxplug.remote.Envelope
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
    /** Open screen closes itself here: a bound service does not stop while the screen holds it. */
    var onQuit: (() -> Unit)? = null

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
    /** Index into [TX_POWERS]; higher = more range. Default highest. */
    var txPower = TX_POWERS.lastIndex; private set
    var remoteCap = 100; private set
    var title = ""; private set
    var description = ""; private set
    var pageUrl = ""; private set
    var customBroker = ""; private set
    /** Room shown on the public list: anyone can join it. */
    var listedPublic = false; private set
    /** With a custom broker: be on the default brokers too. */
    var alsoDefaults = false; private set
    /** 0 = any number of controllers. */
    var maxControllers = 0; private set
    /** Owner hands over: app controls lock while someone remote or Intiface is in control. STOP stays. */
    var lockWhenControlled = false; private set

    /** Owner's STOP: everything is ignored until the owner resumes. A safeword, not a level. */
    var paused = false; private set
    /** Own controls are locked (handed over); STOP and resume always work. */
    val locked get() = lockWhenControlled && (remote.controllers > 0 || (source == Source.INTIFACE && intiface.connected))
    /** Phone has a network with internet; remote control needs it. */
    var online = true; private set

    private var patternClock = 0.0
    private var lastClockAt = 0L
    private var lastUiAt = 0L
    private var notifiedOutput = -1
    private var lastNotify = 0L
    private var stopping = false
    private var quitAt = 0L
    private var wakeAt = 0L

    val radioError get() = radio.error
    val advertising get() = radio.advertising

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        builtIn = PatternSpec.PRESETS.zip(resources.getStringArray(R.array.preset_names)) { p, name -> p.copy(name = name) }
        pattern = builtIn[0]
        loadSettings()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "apxxplug:control")
            .apply { setReferenceCounted(false) }
        radio = ToyRadio(this, main, ::currentOutput, { changed() }, ::onBluetoothOff)
        radio.txPower = TX_POWERS[txPower]
        crashRadio = radio
        // A crash must not leave the toy running: put "0" on air, give the stack a moment, then crash as usual.
        // Once per process: a new service instance only swaps the radio.
        if (!crashHandlerSet) {
            crashHandlerSet = true
            val crash = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                try { crashRadio?.sendZeroNow(); Thread.sleep(300) } catch (_: Throwable) {}
                crash?.uncaughtException(t, e)
            }
        }
        val net = getSystemService(android.net.ConnectivityManager::class.java)
        online = net.getNetworkCapabilities(net.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        net.registerDefaultNetworkCallback(netCallback, main)
        intiface = IntifaceLink(this, main, ::onIntifaceLevel) { changed() }
        remote = RemoteLink(this, main, this) { changed() }
        peer = RemoteClient(this, main) { changed() }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_control), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        lastClockAt = SystemClock.elapsedRealtime()
        radio.start()
        if (!radio.bluetoothOn) onBluetoothOff()
        main.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_QUIT) quit()
        else if (intent?.action == ACTION_STOP) ownerStop()
        else if (intent?.action == ACTION_RESUME) resume()
        else if (stopping) { main.removeCallbacks(finishQuit); stopping = false } // app reopened during quit: stay
        return START_NOT_STICKY // after a crash do not come back on our own and drive the toy
    }

    override fun onBind(intent: Intent) = LocalBinder()

    /** Level the toy should have now; radio calls this when a frame goes out. */
    private fun currentOutput(): Int {
        val now = SystemClock.elapsedRealtime()
        patternClock += (now - lastClockAt) / 1000.0 * speed
        if (!patternClock.isFinite()) patternClock = 0.0
        lastClockAt = now
        if (paused) return 0
        return when (source) {
            Source.INTIFACE -> scale(intifaceLevel, floor)
            // Cap on the output, so "limit 50%" means the toy never goes past 50%.
            Source.REMOTE -> scale((level * pattern.at(patternClock)).roundToInt(), floor).coerceAtMost(remoteCap)
            Source.LOCAL -> scale((level * pattern.at(patternClock)).roundToInt(), floor)
        }
    }

    /** UI and remote state refresh; radio paces itself. */
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val out = currentOutput()
            if (out != output) {
                val crossed = (out == 0) != (output == 0) // wake lock and published state must see 0 <-> on
                output = out
                radio.poke()
                if (crossed || now - lastUiAt > 50) { lastUiAt = now; changed() }
            } else if (now - lastUiAt > 500) {
                lastUiAt = now; listener?.invoke() // radio stats on screen
            }
            if (output != notifiedOutput && now - lastNotify > 1000) notifyNow()
            main.postDelayed(this, if (out == 0) 100 else 20) // idle: fewer wakeups, radio is poked directly anyway
        }
    }

    // ---- control, local UI ----

    /** Paused: nobody. Locked: nobody local. */
    private fun refused(from: Source) = paused || (from == Source.LOCAL && locked)

    fun setLevel(value: Int, from: Source = Source.LOCAL) {
        if (refused(from)) return
        if (from != Source.LOCAL && fallOwn) cancelFall() // the owner's sinking ball must not take control back
        source = from
        level = value.coerceIn(0, 100)
        changed(); radio.poke()
    }

    /** [restart] = play from the beginning; false when only tweaking parameters live. */
    fun selectPattern(p: PatternSpec, from: Source = Source.LOCAL, restart: Boolean = true) {
        if (refused(from)) return
        source = from
        pattern = p
        if (restart) patternClock = 0.0
        changed(); radio.poke()
    }

    fun setSpeed(value: Double, from: Source = Source.LOCAL) {
        if (refused(from)) return
        source = from
        speed = (if (value.isFinite()) value else 1.0).coerceIn(0.1, 10.0) // remote input: NaN would crash the pattern clock
        changed()
    }

    // ---- sinking ball: here, not in the UI, so it keeps going with the screen off ----

    private var fallSet: ((Int) -> Unit)? = null
    /** The ball drives this phone's toy (else a joined one). */
    private var fallOwn = false
    private var fallValue = 0.0
    private var fallPerSec = 0.0
    private var fallAt = 0L
    private val fallStep = object : Runnable {
        override fun run() {
            val set = fallSet ?: return
            val now = SystemClock.elapsedRealtime()
            fallValue = (fallValue - fallPerSec * (now - fallAt) / 1000.0).coerceAtLeast(0.0)
            fallAt = now
            set(fallValue.roundToInt())
            if (fallValue > 0) main.postDelayed(this, 50) else fallSet = null
        }
    }

    /** Level sinks from [from] to 0 in [seconds], sent through [set] (own toy or a joined one). */
    fun startFall(from: Int, seconds: Double, own: Boolean, set: (Int) -> Unit) {
        cancelFall()
        if (from <= 0 || seconds <= 0) return
        fallOwn = own
        fallSet = set; fallValue = from.toDouble(); fallPerSec = 100.0 / seconds
        fallAt = SystemClock.elapsedRealtime()
        main.postDelayed(fallStep, 50)
    }

    fun cancelFall() {
        fallSet = null
        main.removeCallbacks(fallStep)
    }

    fun cancelPeerFall() { if (fallSet != null && !fallOwn) cancelFall() }

    fun stopToy() {
        cancelFall()
        source = Source.LOCAL
        level = 0
        output = 0
        changed(); radio.poke()
    }

    /** Owner's STOP: zero now and ignore everyone until [resume]. */
    fun ownerStop() {
        stopToy()
        intifaceLevel = 0
        if (!paused) { paused = true; changed(); notifyNow() }
    }

    /**
     * Bluetooth off = STOP: nothing anyone sets meanwhile (a controller, Intiface) comes on when it is back,
     * the owner resumes by hand. Also when the app starts with Bluetooth off.
     */
    private fun onBluetoothOff() = ownerStop()

    /** Validated = the system reached the internet through it (not a captive portal or a dead Wi-Fi). */
    private val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
            val now = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (now != online) { online = now; changed() }
        }
        override fun onLost(network: android.net.Network) { online = false; changed() }
    }

    /** Only unlocks: someone has to act again, the old action does not come back. */
    fun resume() {
        if (!paused) return
        paused = false
        changed(); notifyNow()
    }

    private fun notifyNow() {
        notifiedOutput = output; lastNotify = SystemClock.elapsedRealtime()
        getSystemService(NotificationManager::class.java).notify(1, notification())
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

    fun updateSettings(floor: Int = this.floor, remoteCap: Int = this.remoteCap,
                       txPower: Int = this.txPower,
                       title: String = this.title, description: String = this.description,
                       pageUrl: String = this.pageUrl, customBroker: String = this.customBroker,
                       listedPublic: Boolean = this.listedPublic, alsoDefaults: Boolean = this.alsoDefaults,
                       maxControllers: Int = this.maxControllers, lockWhenControlled: Boolean = this.lockWhenControlled) {
        val infoChanged = title != this.title || description != this.description || remoteCap != this.remoteCap
        val listingChanged = listedPublic != this.listedPublic || (listedPublic && infoChanged)
        val brokersChanged = customBroker.trim() != this.customBroker || alsoDefaults != this.alsoDefaults
        val limitChanged = maxControllers != this.maxControllers
        this.listedPublic = listedPublic
        this.alsoDefaults = alsoDefaults
        this.maxControllers = maxControllers.coerceIn(0, 20)
        this.lockWhenControlled = lockWhenControlled
        this.floor = floor.coerceIn(0, 50)
        this.txPower = txPower.coerceIn(0, TX_POWERS.lastIndex)
        this.remoteCap = remoteCap.coerceIn(0, 100)
        this.title = title.take(80)
        this.description = description.take(2000)
        this.pageUrl = pageUrl.trim()
        this.customBroker = customBroker.trim()
        radio.txPower = TX_POWERS[this.txPower]
        prefs.edit().putInt("floor", this.floor).putInt("txPower", this.txPower).putInt("remoteCap", this.remoteCap)
            .putString("title", this.title).putString("description", this.description)
            .putString("pageUrl", this.pageUrl).putString("broker", this.customBroker)
            .putBoolean("public", this.listedPublic).putBoolean("alsoDefaults", this.alsoDefaults)
            .putInt("maxControllers", this.maxControllers).putBoolean("lock", this.lockWhenControlled).apply()
        // Throttled: a fader drag is many steps, each would be a signed message to every broker.
        if (infoChanged) remote.infoChanged()
        if (listingChanged) remote.listingChanged()
        if (brokersChanged && remote.wanted) remote.room?.let { remote.start(it, RemoteLink.brokers(this.customBroker, this.alsoDefaults)) } // same room, new broker list
        changed()
        if (limitChanged) remote.stateChanged()
    }

    // ---- remote ----

    /** Start sharing. Keeps the saved room (same link) unless [fresh] or password changes. */
    fun startRemote(fresh: Boolean, password: String?) {
        if (source == Source.REMOTE) stopToy() // old controllers lose the room: do not leave their level running
        val brokers = RemoteLink.brokers(customBroker, alsoDefaults)
        val gen = ++roomGen
        // Saved room only with its signing key: rooms from before 1.2 have none, they get a new link.
        val owner = Envelope.load(prefs.getString("roomSign", null))?.takeIf { !fresh && it.roomId == prefs.getString("roomId", null) }
        val savedKey = Base64.getUrlDecoder().decode(prefs.getString("roomKey", ""))
        val linkKey = prefs.getString("roomLinkKey", null)
        // Empty password field: same room as before, with or without its password (the field is not kept).
        // Dropping a password takes "New link".
        if (owner != null && password == null) return remote.start(RemoteLink.Room(owner.roomId, savedKey, linkKey, owner), brokers)
        Thread { // a password key takes PBKDF2 rounds: not on the main thread
            // Same password as last time: same room, the link people have keeps working.
            val same = owner != null && password != null && linkKey == null && RemoteLink.deriveKey(password, owner.roomId).contentEquals(savedKey)
            val room = if (same) RemoteLink.Room(owner!!.roomId, savedKey, null, owner) else RemoteLink.newRoom(password)
            main.post {
                if (gen != roomGen) return@post // stopped or restarted meanwhile
                prefs.edit().putString("roomId", room.id).putString("roomSign", room.owner!!.save())
                    .putString("roomKey", Base64.getUrlEncoder().withoutPadding().encodeToString(room.key))
                    .putString("roomLinkKey", room.keyInLink).apply()
                remote.start(room, brokers)
            }
        }.start()
    }

    private var roomGen = 0

    fun stopRemote() {
        roomGen++
        if (source == Source.REMOTE) stopToy()
        remote.stop()
    }

    fun shareLink(): String? {
        val r = remote.room ?: return null
        val page = pageUrl.ifEmpty { DEFAULT_PAGE }
        return RemoteLink.link(page, r, customBroker, alsoDefaults)
    }

    override fun maxControllers() = maxControllers

    /** No title set: a name made from the room id, so each new link gets a new one. */
    val shownTitle get() = title.ifBlank { remote.room?.let { RemoteLink.nameFor(it.id) } ?: "" }

    override fun info(): JSONObject = JSONObject()
        .put("title", shownTitle).put("desc", description).put("cap", remoteCap)
        .put("presets", RemoteLink.presetsJson(presets))

    override fun listing(): JSONObject? = if (!listedPublic) null else JSONObject()
        .put("title", shownTitle).put("desc", description.take(300))

    override fun state(): JSONObject = JSONObject()
        .put("level", level).put("out", output).put("speed", speed)
        .put("source", source.name.lowercase()).put("pattern", pattern.toJson()).put("paused", paused)

    override fun onCommand(cmd: JSONObject) {
        when (cmd.optString("type")) {
            "level" -> setLevel(cmd.optInt("level", 0), Source.REMOTE)
            "pattern" -> cmd.optJSONObject("pattern")?.let { selectPattern(PatternSpec.fromJson(it), Source.REMOTE, cmd.optBoolean("restart", true)) }
            "speed" -> setSpeed(cmd.optDouble("speed", 1.0), Source.REMOTE)
            "stop" -> if (!paused) stopToy() // a controller's stop is a level, not the owner's lock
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
        if (paused) return
        if (fallOwn) cancelFall()
        source = Source.INTIFACE
        intifaceLevel = value
        changed(); radio.poke()
    }

    /** Make sure "0" is on air before the advertising sets die with us. */
    fun quit() {
        if (stopping) return
        stopping = true
        roomGen++ // a room still being made must not start after quit
        intiface.disconnect()
        remote.stop()
        peer.stop()
        stopToy()
        quitAt = SystemClock.elapsedRealtime()
        main.postDelayed(finishQuit, 100)
    }

    /** Goes when "0" has been on air for a few frames (the toy may miss one), or after 2 s whatever happens. */
    private val finishQuit: Runnable = Runnable {
        val now = SystemClock.elapsedRealtime()
        val zero = radio.zeroOnAirSince
        if (radio.advertising && radio.bluetoothOn && (zero == 0L || now - zero < 300) && now - quitAt < 2000) {
            main.postDelayed(finishQuit, 50); return@Runnable
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        onQuit?.invoke()
        stopSelf()
    }

    private fun changed() {
        // Keep CPU awake only while something moves or a link may send: else let the phone sleep.
        val busy = intiface.wanted || remote.wanted || peer.wanted || output > 0 || level > 0
        // Timeout only as a safety net: renewed every hour while busy, so long sessions keep it.
        if (busy && (!wakeLock.isHeld || SystemClock.elapsedRealtime() - wakeAt > 3_600_000)) {
            wakeLock.acquire(4 * 60 * 60 * 1000L); wakeAt = SystemClock.elapsedRealtime()
        }
        if (!busy && wakeLock.isHeld) wakeLock.release()
        remote.stateChanged()
        listener?.invoke()
    }

    private fun loadSettings() {
        floor = prefs.getInt("floor", 15)
        txPower = prefs.getInt("txPower", TX_POWERS.lastIndex).coerceIn(0, TX_POWERS.lastIndex)
        remoteCap = prefs.getInt("remoteCap", 100)
        title = prefs.getString("title", "") ?: ""
        description = prefs.getString("description", "") ?: ""
        pageUrl = prefs.getString("pageUrl", "") ?: ""
        customBroker = prefs.getString("broker", "") ?: ""
        listedPublic = prefs.getBoolean("public", false)
        alsoDefaults = prefs.getBoolean("alsoDefaults", false)
        maxControllers = prefs.getInt("maxControllers", 0)
        lockWhenControlled = prefs.getBoolean("lock", false)
        customPresets = try {
            val a = JSONArray(prefs.getString("custom", "[]"))
            (0 until a.length()).map { PatternSpec.fromJson(a.getJSONObject(it)) }
        } catch (_: Exception) { emptyList() }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 2, Intent(this, ControlService::class.java).setAction(if (paused) ACTION_RESUME else ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val quit = PendingIntent.getService(
            this, 1, Intent(this, ControlService::class.java).setAction(ACTION_QUIT), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setColor(0xFFEC407A.toInt())
            .setContentTitle(getString(R.string.app_name))
            .setContentText(when {
                paused -> getString(R.string.notify_paused)
                output > 0 -> getString(R.string.notify_level, output, getString(source.label))
                else -> getString(R.string.notify_idle)
            })
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(if (paused) R.string.resume else R.string.notify_stop), stop).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.notify_quit), quit).build())
            .build()
    }

    override fun onDestroy() {
        roomGen++ // a room still being made (PBKDF2 thread) must not start on a dead service
        main.removeCallbacksAndMessages(null)
        try { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(netCallback) } catch (_: Exception) {}
        intiface.disconnect()
        remote.stop()
        peer.stop()
        radio.stop()
        if (wakeLock.isHeld) wakeLock.release()
        if (crashRadio === radio) crashRadio = null
        listener = null
        onQuit = null
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "control"
        const val ACTION_QUIT = "io.github.apxxplug.QUIT"
        const val ACTION_STOP = "io.github.apxxplug.STOP"
        const val ACTION_RESUME = "io.github.apxxplug.RESUME"
        const val PREFS = "apxxplug"
        private var crashHandlerSet = false
        @Volatile private var crashRadio: ToyRadio? = null
        /** Optional controller page for people without the app; the app itself reads the same links. */
        const val DEFAULT_PAGE = "https://apxxplug.github.io/"

        /** TX power per setting index, lowest to highest range. UI labels match this order. */
        val TX_POWERS = intArrayOf(
            AdvertisingSetParameters.TX_POWER_ULTRA_LOW,
            AdvertisingSetParameters.TX_POWER_LOW,
            AdvertisingSetParameters.TX_POWER_MEDIUM,
            // Android 17 lets apps ask for the hardware maximum; before that +1 dBm is the cap
            if (android.os.Build.VERSION.SDK_INT >= 37) AdvertisingSetParameters.TX_POWER_MAX_AVAILABLE
            else AdvertisingSetParameters.TX_POWER_HIGH,
        )

        /** 0 stays off; 1..100 spread over floor..100 so the whole slider is usable. */
        fun scale(level: Int, floor: Int): Int =
            if (level <= 0) 0 else floor + ((100 - floor) * level.coerceAtMost(100) + 50) / 100
    }
}
