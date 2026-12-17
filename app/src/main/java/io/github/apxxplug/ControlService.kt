package io.github.apxxplug

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import io.github.apxxplug.intiface.IntifaceLink
import io.github.apxxplug.remote.Crypto
import io.github.apxxplug.remote.Room
import io.github.apxxplug.remote.RoomGuest
import io.github.apxxplug.remote.RoomHost
import io.github.apxxplug.remote.Signer
import io.github.apxxplug.remote.Wire
import io.github.apxxplug.toy.Feature
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.Source
import io.github.apxxplug.toy.Toy
import io.github.apxxplug.toy.ToyRadio
import io.github.apxxplug.ui.ACCENT_DEFAULT
import io.github.apxxplug.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owns the toys while the app is in use, screen on or off, and the links that drive them:
 * Intiface (targets the AP81), the owner's room ([host]) and this phone as a controller of someone else's room ([guest]).
 */
class ControlService : Service(), RoomHost.Toys {
    inner class LocalBinder : Binder() {
        val service get() = this@ControlService
    }

    private val main = Handler(Looper.getMainLooper())
    lateinit var settings: Prefs; private set
    private lateinit var radio: ToyRadio
    lateinit var toys: List<Toy>; private set
    lateinit var intiface: IntifaceLink; private set
    lateinit var host: RoomHost; private set
    lateinit var guest: RoomGuest; private set
    val fall = Fall(main)
    private lateinit var wakeLock: PowerManager.WakeLock

    var listener: (() -> Unit)? = null
    /** Open screen closes itself here: a bound service does not stop while the screen holds it. */
    var onQuit: (() -> Unit)? = null

    var customPresets = listOf<PatternSpec>(); private set
    /** Built-in presets named in the phone's language; the names also go to remote controllers. */
    private lateinit var builtIn: List<PatternSpec>
    val presets get() = builtIn + customPresets
    /** Index into [TX_POWERS]; higher = more range. */
    val txPower get() = settings.txPower.coerceIn(0, TX_POWERS.lastIndex)

    /** Phone has a network with internet; remote control needs it. */
    var online = true; private set
    val bluetoothOn get() = radio.bluetoothOn

    private var lastUiAt = 0L
    private var notified = ""
    private var lastNotify = 0L
    private var stopping = false
    private var quitAt = 0L
    private var wakeAt = 0L
    private var roomGen = 0
    /** Destroyed: late callbacks must not take a wake lock. */
    private var dead = false

    override fun onCreate() {
        super.onCreate()
        settings = Prefs(this)
        builtIn = PatternSpec.PRESETS.zip(resources.getStringArray(R.array.preset_names)) { p, n -> p.copy(name = n) }
        customPresets = settings.customPresets
        val apxx = Toy("apxx", "APxx", "ap81", listOf(Feature(0, "vibrate", 100)), builtIn[0])
        toys = listOf(apxx)
        for (t in toys) { t.shared = settings.shared(t.id); t.cap = settings.cap(t.id) / 100.0; t.floor = settings.floor(t.id) }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "apxxplug:control")
            .apply { setReferenceCounted(false) }
        radio = ToyRadio(this, main, { apxx.sample(SystemClock.elapsedRealtime())[0] }, { changed() }, { setOn(apxx, false) }, { apxx.floor })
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
        intiface = IntifaceLink(this, main, ::onIntifaceLevel, ::onIntifaceLost) { changed() }
        host = RoomHost(this, main, this) { changed() }
        guest = RoomGuest(this, main, { settings.name }) { changed() }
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

    /**
     * Swiped away from recents. A room or Intiface goes on in the background, that is what the notification is for.
     * Without one the user is done: STOP everything and quit now, so "0" is on air before a phone maker's task killer
     * may end the process right after this call.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!intiface.wanted && !host.wanted && !guest.joining) quit()
        super.onTaskRemoved(rootIntent)
    }

    fun toy(id: String) = toys.firstOrNull { it.id == id }

    /** Back from the permission dialog or the app's settings. */
    fun permissionsChanged() = radio.recheck()

    /** UI and remote state refresh; drivers pace themselves. */
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            var moved = guest.moving // a toy in the joined room plays: its level is drawn here
            var crossed = false // wake lock and published state must see 0 <-> on
            for (t in toys) {
                val before = t.percent
                t.sample(now)
                if (t.percent != before) { moved = true; crossed = crossed || (before == 0) != (t.percent == 0); t.driver.poke() }
            }
            if (crossed || (moved && now - lastUiAt > 50)) { lastUiAt = now; changed() }
            else if (now - lastUiAt > 500) { lastUiAt = now; listener?.invoke() }
            if (now - lastNotify > 1000) notifyNow()
            main.postDelayed(this, if (!moved && toys.all { it.percent == 0 }) 100 else 20) // idle: fewer wakeups, drivers are poked directly anyway
        }
    }

    // ---- control ----

    fun locked(t: Toy) = isLocked(settings.lockWhenControlled, t, host.guests.size, intiface.connected)

    private fun take(t: Toy, from: Source, by: String?) {
        if (from != Source.LOCAL && fall.toy === t) fall.end() // the owner's sinking ball must not take control back
        if (from == Source.LOCAL && t.source != Source.LOCAL) t.takeBack()
        if (from != t.source) t.direct = null // per-feature output belongs to whoever set it: no other source runs on with it uncapped
        t.source = from
        t.by = by
    }

    /** [change] on [t] by [from], unless it may not drive it now; then the toy and the screens hear of it. */
    private inline fun drive(t: Toy, from: Source, by: String?, change: () -> Unit) {
        if (!mayDrive(t, from, locked(t))) return
        take(t, from, by)
        change()
        changed(); t.driver.poke()
    }

    fun setLevel(t: Toy, value: Double, from: Source = Source.LOCAL, by: String? = null) =
        drive(t, from, by) { t.level = value.coerceIn(0.0, 1.0); t.direct = null }

    /** [restart] = play from the beginning; false when only tweaking parameters live. */
    fun selectPattern(t: Toy, p: PatternSpec, from: Source = Source.LOCAL, restart: Boolean = true, by: String? = null) =
        drive(t, from, by) { t.pattern = p; t.direct = null; if (restart) t.restartPattern() }

    fun setSpeed(t: Toy, value: Double) = drive(t, Source.LOCAL, null) { t.speed = value.coerceIn(0.1, 10.0) }

    fun stopToy(t: Toy) {
        if (fall.toy === t) fall.end()
        t.source = Source.LOCAL
        t.by = null
        t.level = 0.0
        t.direct = null
        t.sample(SystemClock.elapsedRealtime())
        changed(); t.driver.poke()
    }

    /** Remotely driven toys stop: those [by] one controller, or all of them. */
    private fun stopRemoteToys(by: String?) = toys.filter { it.source == Source.REMOTE && (by == null || it.by == by) }.forEach(::stopToy)

    /** Off = the owner's STOP: zero now and everyone ignored until the owner turns the toy on. */
    fun setOn(t: Toy, on: Boolean) {
        if (!on) stopToy(t)
        t.on = on
        t.driver.setOn(on)
        changed(); notifyNow()
    }

    /** Validated = the system reached the internet through it (not a captive portal or a dead Wi-Fi). */
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val now = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (now == online) return
            online = now
            if (now) { host.retryNow(); guest.retryNow(); intiface.retryNow() } // back online: no waiting out the backoff
            changed()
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

    // ---- settings ----

    fun saveCustomPreset(p: PatternSpec) = storePresets(customPresets.filter { it.name != p.name } + p)

    fun deleteCustomPreset(name: String) = storePresets(customPresets.filter { it.name != name })

    private fun storePresets(list: List<PatternSpec>) {
        customPresets = list
        settings.customPresets = list
        infoChanged()
    }

    fun setFloor(t: Toy, v: Int) { t.floor = v.coerceIn(0, 50); settings.setFloor(t.id, t.floor); t.driver.poke(); changed() }

    fun setTxPower(i: Int) {
        settings.txPower = i.coerceIn(0, TX_POWERS.lastIndex)
        radio.txPower = TX_POWERS[txPower]
        changed()
    }

    fun setName(v: String) { settings.name = Wire.name(v); infoChanged() }

    fun setDescription(v: String) { settings.description = Wire.cut(v, Wire.MAX_DESC); infoChanged() }

    fun setPageUrl(v: String) { settings.pageUrl = v.trim(); changed() }

    fun setShared(t: Toy, on: Boolean) {
        t.shared = on
        if (!on && t.source == Source.REMOTE) stopToy(t)
        settings.setShared(t.id, on)
        infoChanged()
    }

    /** [percent] 0..100. */
    fun setCap(t: Toy, percent: Int) {
        settings.setCap(t.id, percent.coerceIn(0, 100))
        t.cap = settings.cap(t.id) / 100.0
        if (t.source == Source.REMOTE) t.level = t.level.coerceAtMost(t.cap)
        infoChanged()
    }

    /** The list setting is part of the room: a new run. */
    fun setListedPublic(on: Boolean) { settings.listedPublic = on; restartRoom() }

    fun setMaxControllers(n: Int) { settings.maxControllers = n.coerceIn(0, Wire.MAX_CTL); infoChanged() }

    fun setLock(on: Boolean) { settings.lockWhenControlled = on; changed() }

    fun setBrokers(list: List<String>, announce: Boolean) {
        settings.brokers = list.map { it.trim() }.filter(Wire::isBroker).distinct().take(Wire.MAX_SERVERS)
        settings.alsoAnnounce = announce
        restartRoom()
        if (guest.wanted && !guest.joining) guest.browse(settings.brokers) // the public list lives where our servers are
    }

    private fun infoChanged() { host.infoChanged(); changed() }

    /** Same room, new run: servers or list settings changed. */
    private fun restartRoom() {
        val r = host.room
        val s = Signer.load(settings.roomSigner)
        if (host.wanted && r != null && s != null) startRoom(r, s) else changed()
    }

    private fun startRoom(r: Room, s: Signer) {
        val own = settings.brokers
        val announce = if (own.isNotEmpty() && settings.alsoAnnounce && settings.listedPublic) Wire.DEFAULT_BROKERS else emptyList()
        host.start(r, s, own.ifEmpty { Wire.DEFAULT_BROKERS }, announce, own, settings.listedPublic)
    }

    // ---- remote, owner side ----

    private val shared get() = toys.filter { it.shared }

    /** A password room's key is being made (PBKDF2, a second or two): no second start meanwhile. */
    var preparing = false; private set

    /**
     * Start sharing, or a new run. Keeps the saved room (same link) unless [fresh] or the password changes. Starting
     * from stopped turns the shared toys on (at level 0), so controllers find them ready.
     */
    fun startRemote(fresh: Boolean, password: String?) {
        if (preparing) return
        if (!host.wanted && bluetoothOn) shared.filter { !it.on }.forEach { setOn(it, true) }
        val gen = ++roomGen
        val saved = Signer.load(settings.roomSigner)?.takeIf { !fresh }
        val key = Crypto.unb64(settings.roomKey)?.takeIf { it.size == 32 }
        val linkKey = settings.roomLinkKey.ifEmpty { null }
        // Empty password field: same room as before, with or without its password (the field is not kept). Dropping a password takes "New link".
        if (saved != null && key != null && password == null) return startRoom(Room(saved.id, key, linkKey), saved)
        preparing = true; changed()
        Thread { // a password key takes PBKDF2 rounds: not on the main thread
            // Same password as last time: same room, the link people have keeps working.
            val same = if (saved != null && key != null && password != null && linkKey == null) Room.password(saved.id, password).takeIf { it.key.contentEquals(key) } else null
            val s = if (same != null) saved!! else Signer.new()
            val room = same ?: if (password != null) Room.password(s.id, password) else Room.open(s.id, Crypto.b64(Crypto.random(32)))
            main.post {
                if (gen != roomGen) return@post // stopped or restarted meanwhile
                preparing = false
                settings.roomSigner = s.save()
                settings.roomKey = Crypto.b64(room.key)
                settings.roomLinkKey = room.linkKey ?: ""
                startRoom(room, s)
            }
        }.start()
    }

    fun stopRemote() {
        roomGen++
        preparing = false
        host.stop()
    }

    fun shareLink(): String? = host.room?.let { Wire.link(settings.pageUrl.ifEmpty { DEFAULT_PAGE }, it, settings.brokers) }

    override fun info(): JSONObject = JSONObject()
        .put("name", settings.name).put("desc", settings.description)
        .put("max", settings.maxControllers.takeIf { it > 0 } ?: Wire.MAX_CTL)
        .put("presets", JSONArray(presets.take(Wire.MAX_PRESETS).map { it.toJson() }))
        .put("toys", JSONArray(shared.map { it.infoJson() }))

    override fun states(now: Long) = JSONArray(shared.map { it.stateJson(now) })

    override fun onSet(id: String, set: JSONObject) {
        val t = shared.firstOrNull { it.id == set.optString("toy") } ?: return
        if (set.optJSONObject("pattern")?.let(PatternSpec::known) == false) return
        drive(t, Source.REMOTE, id) { t.applySet(set, presets) }
    }

    override fun onLeft(id: String) = stopRemoteToys(id)

    override fun stopRemoteToys() = stopRemoteToys(null)

    // ---- Intiface: drives the AP81 ----

    private fun onIntifaceLevel(percent: Int) {
        val t = toys[0]
        if (!t.on) return
        take(t, Source.INTIFACE, null)
        t.direct = doubleArrayOf(percent / 100.0)
        changed(); t.driver.poke()
    }

    /** Link lost: stop only if Intiface was in control. */
    private fun onIntifaceLost() { toys.filter { it.source == Source.INTIFACE }.forEach(::stopToy) }

    /** Every toy off, so "0" is on air before the drivers stop; then the service goes. */
    fun quit() {
        if (stopping) return
        stopping = true
        roomGen++ // a room still being made must not start after quit
        intiface.disconnect()
        host.stop()
        guest.stop()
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
        if (dead) return
        // Keep CPU awake only while something moves or a link may send: else let the phone sleep.
        val busy = intiface.wanted || host.wanted || guest.wanted || toys.any { it.percent > 0 || it.level > 0 }
        // Timeout only as a safety net: renewed every hour while busy, so long sessions keep it.
        if (busy && (!wakeLock.isHeld || SystemClock.elapsedRealtime() - wakeAt > 3_600_000)) {
            wakeLock.acquire(4 * 60 * 60 * 1000L); wakeAt = SystemClock.elapsedRealtime()
        }
        if (!busy && wakeLock.isHeld) wakeLock.release()
        host.stateChanged()
        listener?.invoke()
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
            .setColor(ACCENT_DEFAULT)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(notifyText())
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(if (anyOn) R.string.stop else R.string.turn_on), toggle).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.quit), quit).build())
            .build()
    }

    override fun onDestroy() {
        dead = true
        roomGen++ // a room still being made (PBKDF2 thread) must not start on a dead service
        main.removeCallbacksAndMessages(null)
        try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback) } catch (_: Exception) {}
        intiface.disconnect()
        host.stop()
        guest.stop()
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
            if (Build.VERSION.SDK_INT >= 37) AdvertisingSetParameters.TX_POWER_MAX_AVAILABLE
            else AdvertisingSetParameters.TX_POWER_HIGH,
        )

        /** Own controls lock while handed over (the setting is on): someone is in the room and the toy is shared, or Intiface drives it. */
        fun isLocked(lockOn: Boolean, t: Toy, guests: Int, intifaceUp: Boolean) =
            lockOn && ((t.shared && guests > 0) || (t.source == Source.INTIFACE && intifaceUp))

        /** Off: nobody. Locked: nobody local. Remote: shared toys only. STOP and on/off are not driving: they always work. */
        fun mayDrive(t: Toy, from: Source, locked: Boolean) =
            t.on && !(from == Source.LOCAL && locked) && (from != Source.REMOTE || t.shared)
    }
}
