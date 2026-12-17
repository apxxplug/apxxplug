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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.edit
import io.github.apxxplug.intiface.IntifaceLink
import io.github.apxxplug.remote.Envelope
import io.github.apxxplug.remote.RemoteClient
import io.github.apxxplug.remote.RemoteLink
import io.github.apxxplug.toy.Feature
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.Source
import io.github.apxxplug.toy.Toy
import io.github.apxxplug.toy.ToyRadio
import io.github.apxxplug.ui.MainActivity
import java.util.Base64
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owns the toys while the app is in use, screen on or off, and the links that drive them:
 * Intiface (targets the AP81), the owner's room ([remote]) and this phone as a controller of someone else's room ([peer]).
 */
class ControlService : Service(), RemoteLink.Host {
    inner class LocalBinder : Binder() {
        val service get() = this@ControlService
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var radio: ToyRadio
    lateinit var toys: List<Toy>; private set
    lateinit var intiface: IntifaceLink; private set
    lateinit var remote: RemoteLink; private set
    /** This phone as a controller of someone else's toys. */
    lateinit var peer: RemoteClient; private set
    private lateinit var wakeLock: PowerManager.WakeLock

    var listener: (() -> Unit)? = null
    /** Open screen closes itself here: a bound service does not stop while the screen holds it. */
    var onQuit: (() -> Unit)? = null

    var customPresets = listOf<PatternSpec>(); private set
    /** Built-in presets named in the phone's language; the names also go to remote controllers. */
    private lateinit var builtIn: List<PatternSpec>
    val presets get() = builtIn + customPresets

    // Settings, persisted.
    /** Index into [TX_POWERS]; higher = more range. Default highest. */
    var txPower = TX_POWERS.lastIndex; private set
    /** "Your name": in the room, the public list and chat. Random once, stable. */
    var name = ""; private set
    var description = ""; private set
    var pageUrl = ""; private set
    /** Own MQTT servers; empty = the defaults. */
    var brokers = listOf<String>(); private set
    /** With own servers: be on the public list of the default servers too. */
    var alsoAnnounce = false; private set
    /** Room shown on the public list: anyone can join it. */
    var listedPublic = false; private set
    /** 0 = any number of controllers. */
    var maxControllers = 0; private set
    /** Owner hands over: own controls lock while someone remote or Intiface is in control. STOP stays. */
    var lockWhenControlled = false; private set

    /** Phone has a network with internet; remote control needs it. */
    var online = true; private set
    val bluetoothOn get() = radio.bluetoothOn

    private var lastUiAt = 0L
    private var notified = ""
    private var lastNotify = 0L
    private var stopping = false
    private var quitAt = 0L
    private var wakeAt = 0L

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        builtIn = PatternSpec.PRESETS.zip(resources.getStringArray(R.array.preset_names)) { p, n -> p.copy(name = n) }
        val apxx = Toy("apxx", "APxx", "ap81", listOf(Feature(0, "vibrate", 100)), builtIn[0])
        toys = listOf(apxx)
        loadSettings()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "apxxplug:control")
            .apply { setReferenceCounted(false) }
        radio = ToyRadio(this, main, { apxx.sample()[0] }, { changed() }, { setOn(apxx, false) }, { apxx.floor })
        radio.txPower = TX_POWERS[txPower]
        apxx.driver = radio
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
        val net = getSystemService(ConnectivityManager::class.java)
        online = net.getNetworkCapabilities(net.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        net.registerDefaultNetworkCallback(netCallback, main)
        intiface = IntifaceLink(this, main, ::onIntifaceLevel) { changed() }
        remote = RemoteLink(this, main, this) { changed() }
        peer = RemoteClient(this, main, { name }) { changed() }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_control), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        main.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_QUIT -> quit()
            ACTION_STOP -> toys.forEach { setOn(it, false) }
            ACTION_ON -> toys.forEach { setOn(it, true) }
            else -> if (stopping) { main.removeCallbacks(finishQuit); stopping = false } // app reopened during quit: stay
        }
        return START_NOT_STICKY // after a crash do not come back on our own and drive the toy
    }

    override fun onBind(intent: Intent) = LocalBinder()

    fun toy(id: String) = toys.firstOrNull { it.id == id }

    /** UI and remote state refresh; drivers pace themselves. */
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            var moved = false
            var crossed = false // wake lock and published state must see 0 <-> on
            for (t in toys) {
                val before = t.percent
                t.sample()
                if (t.percent != before) { moved = true; crossed = crossed || (before == 0) != (t.percent == 0); t.driver.poke() }
            }
            if (crossed || (moved && now - lastUiAt > 50)) { lastUiAt = now; changed() }
            else if (now - lastUiAt > 500) { lastUiAt = now; listener?.invoke() }
            if (now - lastNotify > 1000) notifyNow()
            main.postDelayed(this, if (toys.all { it.percent == 0 }) 100 else 20) // idle: fewer wakeups, drivers are poked directly anyway
        }
    }

    // ---- control ----

    /** Own controls are locked (handed over); STOP and on/off always work. */
    fun locked(t: Toy) = lockWhenControlled && ((t.shared && remote.controllers > 0) || (t.source == Source.INTIFACE && intiface.connected))

    /** Off: nobody. Locked: nobody local. */
    private fun refused(t: Toy, from: Source) = !t.on || (from == Source.LOCAL && locked(t))

    private fun take(t: Toy, from: Source, by: String?) {
        if (from != Source.LOCAL && fallToy === t) endFall() // the owner's sinking ball must not take control back
        if (from != t.source) t.direct = null // per-feature output belongs to whoever set it: no other source runs on with it uncapped
        t.source = from
        t.by = by
    }

    fun setLevel(t: Toy, value: Int, from: Source = Source.LOCAL, by: String? = null) {
        if (refused(t, from)) return
        take(t, from, by)
        t.level = value.coerceIn(0, 100)
        t.direct = null
        changed(); t.driver.poke()
    }

    /** [restart] = play from the beginning; false when only tweaking parameters live. */
    fun selectPattern(t: Toy, p: PatternSpec, from: Source = Source.LOCAL, restart: Boolean = true, by: String? = null) {
        if (refused(t, from)) return
        take(t, from, by)
        t.pattern = p
        t.direct = null
        if (restart) t.restartPattern()
        changed(); t.driver.poke()
    }

    fun setSpeed(t: Toy, value: Double, from: Source = Source.LOCAL, by: String? = null) {
        if (refused(t, from)) return
        take(t, from, by)
        t.speed = (if (value.isFinite()) value else 1.0).coerceIn(0.1, 10.0) // remote input: NaN would crash the pattern clock
        changed()
    }

    fun stopToy(t: Toy) {
        if (fallToy === t) endFall()
        t.source = Source.LOCAL
        t.by = null
        t.level = 0
        t.direct = null
        t.sample()
        changed(); t.driver.poke()
    }

    /** Off = the owner's STOP: zero now and everyone ignored until the owner turns the toy on. */
    fun setOn(t: Toy, on: Boolean) {
        if (!on) stopToy(t)
        t.on = on
        t.driver.setOn(on)
        changed(); notifyNow()
    }

    // ---- sinking ball: here, not in the UI, so it keeps going with the screen off ----

    private var fallSet: ((Int) -> Unit)? = null
    /** Own toy the ball drives, null for a toy in someone else's room. */
    private var fallToy: Toy? = null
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

    /** Level sinks from [from] to 0 in [seconds], sent through [set] (own [toy], or one in a joined room). */
    fun startFall(from: Int, seconds: Double, toy: Toy?, set: (Int) -> Unit) {
        endFall()
        if (from <= 0 || seconds <= 0) return
        fallToy = toy
        fallSet = set; fallValue = from.toDouble(); fallPerSec = 100.0 / seconds
        fallAt = SystemClock.elapsedRealtime()
        main.postDelayed(fallStep, 50)
    }

    private fun endFall() {
        fallSet = null
        fallToy = null
        main.removeCallbacks(fallStep)
    }

    /** Stops the ball only if it drives [toy] (null = a toy in someone else's room). */
    fun cancelFall(toy: Toy?) { if (fallSet != null && fallToy === toy) endFall() }

    /** Validated = the system reached the internet through it (not a captive portal or a dead Wi-Fi). */
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val now = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (now != online) { online = now; changed() }
        }
        override fun onLost(network: Network) { online = false; changed() }
    }

    private fun notifyNow() {
        lastNotify = SystemClock.elapsedRealtime()
        val text = notifyText()
        if (text == notified) return
        notified = text
        getSystemService(NotificationManager::class.java).notify(1, notification())
    }

    private fun notifyText(): String {
        val top = toys.maxBy { it.percent }
        return when {
            toys.none { it.on } -> getString(R.string.notify_off)
            top.percent > 0 -> getString(R.string.notify_level, top.name, top.percent)
            else -> getString(R.string.notify_idle)
        }
    }

    // ---- patterns ----

    fun saveCustomPreset(p: PatternSpec) = storePresets(customPresets.filter { it.name != p.name } + p)

    fun deleteCustomPreset(name: String) = storePresets(customPresets.filter { it.name != name })

    private fun storePresets(list: List<PatternSpec>) {
        customPresets = list
        prefs.edit { putString("custom", RemoteLink.presetsJson(list).toString()) }
        changed(); remote.infoChanged()
    }

    // ---- settings ----

    fun setFloor(t: Toy, v: Int) { t.floor = v.coerceIn(0, 50); prefs.edit { putInt("floor.${t.id}", t.floor) }; t.driver.poke(); changed() }

    fun setTxPower(i: Int) {
        txPower = i.coerceIn(0, TX_POWERS.lastIndex)
        radio.txPower = TX_POWERS[txPower]
        prefs.edit { putInt("txPower", txPower) }; changed()
    }

    fun setName(v: String) {
        name = RemoteLink.chatName(v)
        prefs.edit { putString("name", name) }
        infoChanged()
    }

    fun setDescription(v: String) {
        description = v.take(2000)
        prefs.edit { putString("description", description) }
        infoChanged()
    }

    fun setPageUrl(v: String) { pageUrl = v.trim(); prefs.edit { putString("pageUrl", pageUrl) }; changed() }

    fun setShared(t: Toy, on: Boolean) {
        t.shared = on
        if (!on && t.source == Source.REMOTE) stopToy(t)
        prefs.edit { putBoolean("shared.${t.id}", on) }
        infoChanged(); remote.stateChanged()
    }

    fun setCap(t: Toy, v: Int) { t.cap = v.coerceIn(0, 100); prefs.edit { putInt("cap.${t.id}", t.cap) }; infoChanged() }

    fun setListedPublic(on: Boolean) {
        val announce = announceBrokers()
        listedPublic = on
        prefs.edit { putBoolean("public", on) }
        if (announceBrokers() != announce) restartRoom() // announce servers come and go with the listing
        else { remote.listingChanged(); changed() }
    }

    fun setMaxControllers(n: Int) {
        maxControllers = n.coerceIn(0, 20)
        prefs.edit { putInt("maxControllers", maxControllers) }
        changed(); remote.stateChanged()
    }

    fun setLock(on: Boolean) { lockWhenControlled = on; prefs.edit { putBoolean("lock", on) }; changed() }

    fun setBrokers(list: List<String>, announce: Boolean) {
        brokers = list.map { it.trim() }.filter(RemoteLink::isBroker).distinct().take(RemoteLink.MAX_SERVERS)
        alsoAnnounce = announce
        prefs.edit { putString("brokers", brokers.joinToString("\n")); putBoolean("alsoAnnounce", alsoAnnounce) }
        restartRoom()
        if (peer.wanted && !peer.joining) peer.browse(brokers) // the public list lives where our servers are
    }

    /** Info within a second, not on every fader step: each is a signed message to every broker. */
    private fun infoChanged() {
        remote.infoChanged()
        remote.listingChanged()
        changed()
    }

    /** Same room on a new broker list. */
    private fun restartRoom() {
        if (remote.wanted) remote.room?.let { remote.start(it, roomBrokers(), announceBrokers()) } else changed()
    }

    private fun roomBrokers() = brokers.ifEmpty { RemoteLink.DEFAULT_BROKERS }
    private fun announceBrokers() = if (brokers.isNotEmpty() && alsoAnnounce && listedPublic) RemoteLink.DEFAULT_BROKERS else emptyList()

    // ---- remote, owner side ----

    private val shared get() = toys.filter { it.shared }

    /** Start sharing. Keeps the saved room (same link) unless [fresh] or password changes. */
    fun startRemote(fresh: Boolean, password: String?) {
        shared.filter { it.source == Source.REMOTE }.forEach(::stopToy) // old controllers lose the room: do not leave their level running
        val gen = ++roomGen
        val owner = Envelope.load(prefs.getString("roomSign", null))?.takeIf { !fresh && it.roomId == prefs.getString("roomId", null) }
        val savedKey = Base64.getUrlDecoder().decode(prefs.getString("roomKey", ""))
        val linkKey = prefs.getString("roomLinkKey", null)
        // Empty password field: same room as before, with or without its password (the field is not kept).
        // Dropping a password takes "New link".
        if (owner != null && password == null) return remote.start(RemoteLink.Room(owner.roomId, savedKey, linkKey, owner), roomBrokers(), announceBrokers())
        Thread { // a password key takes PBKDF2 rounds: not on the main thread
            // Same password as last time: same room, the link people have keeps working.
            val same = owner != null && password != null && linkKey == null && RemoteLink.deriveKey(password, owner.roomId).contentEquals(savedKey)
            val room = if (same) RemoteLink.Room(owner.roomId, savedKey, null, owner) else RemoteLink.newRoom(password)
            main.post {
                if (gen != roomGen) return@post // stopped or restarted meanwhile
                prefs.edit {
                    putString("roomId", room.id); putString("roomSign", room.owner!!.save())
                    putString("roomKey", Base64.getUrlEncoder().withoutPadding().encodeToString(room.key))
                    putString("roomLinkKey", room.keyInLink)
                }
                remote.start(room, roomBrokers(), announceBrokers())
            }
        }.start()
    }

    private var roomGen = 0

    /** Sharing starts: shared toys that are off go on (at level 0), so controllers find them ready. Not on "New link". */
    fun turnOnShared() { if (radio.bluetoothOn) shared.filter { !it.on }.forEach { setOn(it, true) } }

    fun stopRemote() {
        roomGen++
        shared.filter { it.source == Source.REMOTE }.forEach(::stopToy)
        remote.stop()
    }

    fun shareLink(): String? = remote.room?.let { RemoteLink.link(pageUrl.ifEmpty { DEFAULT_PAGE }, it, brokers) }

    override fun maxControllers() = maxControllers

    override fun info(): JSONObject = JSONObject()
        .put("name", name).put("desc", description)
        .put("presets", RemoteLink.presetsJson(presets))
        .put("toys", JSONArray().apply { shared.forEach { put(it.infoJson()) } })

    override fun listing(): JSONObject? = if (!listedPublic) null else JSONObject()
        .put("name", name).put("desc", description.take(300))

    override fun state(): JSONObject = JSONObject()
        .put("toys", JSONArray().apply { shared.forEach { put(it.stateJson()) } })

    override fun onCommand(id: String, cmd: JSONObject) {
        for (t in targets(cmd, shared)) when (cmd.optString("type")) {
            "level" -> setLevel(t, cmd.optInt("level", 0), Source.REMOTE, id)
            "speed" -> setSpeed(t, cmd.optDouble("speed", 1.0), Source.REMOTE, id)
            "pattern" -> cmd.optJSONObject("pattern")?.let { selectPattern(t, PatternSpec.fromJson(it), Source.REMOTE, cmd.optBoolean("restart", true), id) }
            "out" -> if (!refused(t, Source.REMOTE)) { take(t, Source.REMOTE, id); t.applyOut(cmd.optJSONArray("values")); changed(); t.driver.poke() }
            "stop" -> if (t.on) stopToy(t) // a controller's stop is a level, not the owner's off
        }
    }

    override fun onControllersGone() {
        shared.filter { it.source == Source.REMOTE }.forEach(::stopToy)
    }

    override fun onControllerLeft(id: String) {
        shared.filter { it.source == Source.REMOTE && it.by == id }.forEach(::stopToy)
    }

    // ---- Intiface: drives the AP81 ----

    private fun onIntifaceLevel(value: Int) {
        val t = toys[0]
        if (value < 0) { // link lost: stop only if Intiface was in control
            if (t.source == Source.INTIFACE) stopToy(t)
            return
        }
        if (!t.on) return
        take(t, Source.INTIFACE, null)
        t.direct = doubleArrayOf(value / 100.0)
        changed(); t.driver.poke()
    }

    /** Every toy off, so "0" is on air before the drivers stop; then the service goes. */
    fun quit() {
        if (stopping) return
        stopping = true
        roomGen++ // a room still being made must not start after quit
        intiface.disconnect()
        remote.stop()
        peer.stop()
        toys.forEach { setOn(it, false) }
        quitAt = SystemClock.elapsedRealtime()
        main.postDelayed(finishQuit, 100)
    }

    private val finishQuit: Runnable = Runnable {
        if (toys.any { it.driver.active } && SystemClock.elapsedRealtime() - quitAt < 2500) {
            main.postDelayed(finishQuit, 50); return@Runnable
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        onQuit?.invoke()
        stopSelf()
    }

    private fun changed() {
        // Keep CPU awake only while something moves or a link may send: else let the phone sleep.
        val busy = intiface.wanted || remote.wanted || peer.wanted || toys.any { it.percent > 0 || it.level > 0 }
        // Timeout only as a safety net: renewed every hour while busy, so long sessions keep it.
        if (busy && (!wakeLock.isHeld || SystemClock.elapsedRealtime() - wakeAt > 3_600_000)) {
            wakeLock.acquire(4 * 60 * 60 * 1000L); wakeAt = SystemClock.elapsedRealtime()
        }
        if (!busy && wakeLock.isHeld) wakeLock.release()
        remote.stateChanged()
        listener?.invoke()
    }

    private fun loadSettings() {
        txPower = prefs.getInt("txPower", TX_POWERS.lastIndex).coerceIn(0, TX_POWERS.lastIndex)
        name = prefs.getString("name", null) ?: RemoteLink.randomName().also { prefs.edit { putString("name", it) } }
        description = prefs.getString("description", "") ?: ""
        pageUrl = prefs.getString("pageUrl", "") ?: ""
        brokers = prefs.getString("brokers", "")!!.split('\n').filter(RemoteLink::isBroker).take(RemoteLink.MAX_SERVERS)
        alsoAnnounce = prefs.getBoolean("alsoAnnounce", false)
        listedPublic = prefs.getBoolean("public", false)
        maxControllers = prefs.getInt("maxControllers", 0)
        lockWhenControlled = prefs.getBoolean("lock", false)
        for (t in toys) { t.shared = prefs.getBoolean("shared.${t.id}", true); t.cap = prefs.getInt("cap.${t.id}", 100); t.floor = prefs.getInt("floor.${t.id}", 15) }
        customPresets = try {
            val a = JSONArray(prefs.getString("custom", "[]"))
            (0 until a.length()).map { PatternSpec.fromJson(a.getJSONObject(it)) }
        } catch (_: Exception) { emptyList() }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val anyOn = toys.any { it.on }
        val toggle = PendingIntent.getService(
            this, 2, Intent(this, ControlService::class.java).setAction(if (anyOn) ACTION_STOP else ACTION_ON), PendingIntent.FLAG_IMMUTABLE
        )
        val quit = PendingIntent.getService(this, 1, Intent(this, ControlService::class.java).setAction(ACTION_QUIT), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setColor(0xFFEC407A.toInt())
            .setContentTitle(getString(R.string.app_name))
            .setContentText(notifyText())
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(if (anyOn) R.string.stop else R.string.turn_on), toggle).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.quit), quit).build())
            .build()
    }

    override fun onDestroy() {
        roomGen++ // a room still being made (PBKDF2 thread) must not start on a dead service
        main.removeCallbacksAndMessages(null)
        try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback) } catch (_: Exception) {}
        intiface.disconnect()
        remote.stop()
        peer.stop()
        toys.forEach { it.driver.release() }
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
        const val ACTION_ON = "io.github.apxxplug.ON"
        const val PREFS = "apxxplug"
        private var crashHandlerSet = false
        @Volatile private var crashRadio: ToyRadio? = null
        /** Controller page for people without the app; the app itself reads the same links. */
        const val DEFAULT_PAGE = "https://apxxplug.github.io/app"

        /** TX power per setting index, lowest to highest range. UI labels match this order. */
        val TX_POWERS = intArrayOf(
            AdvertisingSetParameters.TX_POWER_ULTRA_LOW,
            AdvertisingSetParameters.TX_POWER_LOW,
            AdvertisingSetParameters.TX_POWER_MEDIUM,
            // Android 17 lets apps ask for the hardware maximum; before that +1 dBm is the cap
            if (android.os.Build.VERSION.SDK_INT >= 37) AdvertisingSetParameters.TX_POWER_MAX_AVAILABLE
            else AdvertisingSetParameters.TX_POWER_HIGH,
        )

        /** Toys a command is for: its `toy`, or every shared toy for a `stop` without one. Unknown id: none. */
        fun targets(cmd: JSONObject, shared: List<Toy>): List<Toy> =
            if (!cmd.has("toy")) { if (cmd.optString("type") == "stop") shared else emptyList() }
            else shared.filter { it.id == cmd.optString("toy") }
    }
}
