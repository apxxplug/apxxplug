package io.github.apxxplug.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import io.github.apxxplug.BuildConfig
import io.github.apxxplug.ControlService
import io.github.apxxplug.R
import io.github.apxxplug.remote.Chat
import io.github.apxxplug.remote.RemoteClient
import io.github.apxxplug.remote.RemoteLink
import io.github.apxxplug.toy.Envelope
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.Shape
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Four tabs: my toy, share it, someone else's toy, settings.
 * My toy and someone else's toy use the same control panel, over a [Target].
 */
class MainActivity : Activity() {
    /** What a control panel drives: this phone's toy, or a remote one through [RemoteClient]. */
    private class Target(
        val level: (ControlService) -> Int,
        val speed: (ControlService) -> Double,
        val pattern: (ControlService) -> PatternSpec?,
        val presets: (ControlService) -> List<PatternSpec>,
        val setLevel: (ControlService, Int) -> Unit,
        val setSpeed: (ControlService, Double) -> Unit,
        val setPattern: (ControlService, PatternSpec, Boolean) -> Unit,
        val stop: (ControlService) -> Unit,
        val canSave: Boolean,
        /** Null when the controls may be used, else why not. */
        val blocked: (ControlService) -> String?,
    )

    private val own = Target(
        level = { it.level }, speed = { it.speed }, pattern = { it.pattern }, presets = { it.presets },
        setLevel = { s, v -> s.setLevel(v) }, setSpeed = { s, v -> s.setSpeed(v) },
        setPattern = { s, p, restart ->
            // A live tweak keeps whoever is in control in control, but it is still the owner's hand: the lock applies.
            val from = if (restart || s.source == ControlService.Source.INTIFACE) ControlService.Source.LOCAL else s.source
            if (!s.locked) s.selectPattern(p, from, restart)
        },
        stop = { if (it.paused) it.resume() else it.ownerStop() }, canSave = true,
        blocked = { s -> when { s.paused -> getString(R.string.paused_help); s.locked -> getString(R.string.locked_help); else -> null } },
    )

    private val peer = Target(
        level = { it.peer.state?.optInt("level") ?: 0 },
        speed = { it.peer.state?.optDouble("speed", 1.0) ?: 1.0 },
        pattern = { it.peer.state?.optJSONObject("pattern")?.let(PatternSpec::fromJson) },
        presets = { it.peer.presets },
        setLevel = { s, v -> s.peer.sendSoon(JSONObject().put("type", "level").put("level", v)) },
        setSpeed = { s, v -> s.peer.sendSoon(JSONObject().put("type", "speed").put("speed", v)) },
        setPattern = { s, p, restart -> s.peer.sendSoon(JSONObject().put("type", "pattern").put("pattern", p.toJson()).put("restart", restart)) },
        stop = { it.peer.stopToy() }, canSave = false,
        blocked = { s -> if (s.peer.canControl) null else s.peer.statusText() },
    )

    private var service: ControlService? = null
    private val prefs by lazy { getSharedPreferences(ControlService.PREFS, MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val renderers = mutableListOf<(ControlService) -> Unit>()
    private val pads = mutableListOf<Pad>()
    /** Set while code (not the user) fills fields, so their listeners do not echo back. */
    private var syncing = false
    private var renderQueued = false
    private var pendingJoin = false
    private var tab = 0
    private val pages = mutableListOf<View>()
    private val tabButtons = mutableListOf<TextView>()
    private lateinit var linkIn: EditText
    private lateinit var peerPw: EditText
    /** Problems the user can fix (permission, Bluetooth, internet, battery), shown above every tab. */
    private lateinit var warningBox: LinearLayout
    private var shownWarnings = ""
    private var warnedAt = 0L
    private var warnKey: String? = "-"

    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as ControlService.LocalBinder).service.also { it.listener = ::scheduleRender; it.onQuit = ::finish }
            showTab(tab)
            if (pendingJoin) { pendingJoin = false; joinFromField() }
            render()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        // Not on rotation or relaunch from recents: that would re-join a room the user already left.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) takeLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeLink(intent)
    }

    override fun onStart() {
        super.onStart()
        val missing = permissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startAndBind() else askPermissions(missing)
    }

    override fun onResume() {
        super.onResume()
        showWarnings(force = true) // back from system settings: things may be fixed now
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        if (requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) startAndBind()
        showWarnings(force = true)
    }

    private fun requiredPermissions() = permissions().filter { it != Manifest.permission.POST_NOTIFICATIONS }

    /** Android stops showing the dialog after the user said no twice: then only the app's settings page can grant it. */
    private fun askPermissions(missing: List<String>, byUser: Boolean = false) {
        if (byUser && prefs.getBoolean("askedPerm", false) && missing.none { shouldShowRequestPermissionRationale(it) }) return openAppSettings()
        prefs.edit().putBoolean("askedPerm", true).apply()
        requestPermissions(missing.toTypedArray(), 1)
    }

    private fun openAppSettings() =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

    /** Message, button label, fix. Checked again on every return to the app and at most once a second while it runs. */
    private fun warnings(): List<Triple<Int, Int, () -> Unit>> = buildList {
        val missing = requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val bt = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
        if (missing.isNotEmpty()) add(Triple(R.string.warn_perm, R.string.fix_grant) { askPermissions(missing, byUser = true) })
        else if (bt?.isEnabled == false) add(Triple(R.string.warn_bt_off, R.string.fix_bt) {
            try { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        })
        val s = service
        if (s != null && !s.online && (s.remote.wanted || s.peer.wanted))
            add(Triple(R.string.warn_net, R.string.fix_settings) { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) })
        if (getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted)
            add(Triple(R.string.warn_background, R.string.fix_settings) { openAppSettings() })
        if (!getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            add(Triple(R.string.warn_battery, R.string.fix_battery) {
                try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
                catch (_: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            })
        if (!getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled())
            add(Triple(R.string.warn_notify, R.string.fix_settings) {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            })
    }

    private fun showWarnings(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - warnedAt < 1000) return
        warnedAt = now
        val list = warnings()
        val sig = list.joinToString { "${it.first}" }
        if (sig == shownWarnings) return
        shownWarnings = sig
        warningBox.removeAllViews()
        for ((msg, label, fix) in list) warningBox.put(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = shape(FIELD); setPadding(dp(14), dp(8), dp(8), dp(8))
            addView(text(getString(msg), 14f, ORANGE), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(button(getString(label), ACC) { fix() }.apply { minHeight = dp(40); textSize = 14f },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        }, 6)
        warningBox.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    override fun onStop() {
        currentFocus?.clearFocus() // a field being edited saves now
        service?.let { s ->
            s.listener = null
            s.onQuit = null
            if (s.peer.wanted && !s.peer.joining) s.peer.stop() // only browsing the list: no need in background
        }
        if (bound) unbindService(connection) // also when stopped before the service connected
        bound = false
        service = null
        super.onStop()
    }

    private fun permissions() = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun startAndBind() {
        if (bound) return
        val intent = Intent(this, ControlService::class.java)
        startForegroundService(intent)
        bound = bindService(intent, connection, 0)
    }

    /** A control link opened or shared to the app goes to the Join tab and connects. */
    private fun takeLink(intent: Intent?) {
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT) ?: intent?.dataString ?: return
        if (RemoteClient.parseLink(text) == null) return
        setIntent(Intent()) // used up
        linkIn.setText(text.trim())
        showTab(2)
        if (service != null) joinFromField() else pendingJoin = true
    }

    private fun joinFromField() {
        val s = service ?: return
        val l = RemoteClient.parseLink(linkIn.text.toString()) ?: return toast(R.string.not_link)
        join(s, l.room, l.key, l.broker, l.alsoDefaults, l.check)
    }

    private fun join(s: ControlService, room: String, key: String?, broker: String?, alsoDefaults: Boolean = false, check: String? = null) {
        val pw = peerPw.text.toString()
        if (key == null && pw.isEmpty()) return toast(R.string.need_password)
        s.cancelPeerFall() // a ball still sinking for the last room must not send to this one
        s.peer.join(room, key, pw, broker, alsoDefaults, check)
    }

    // ---------------------------------------------------------------- layout

    private fun buildUi() {
        window.decorView.setBackgroundColor(BG)
        val pagesBox = FrameLayout(this)
        val bar = LinearLayout(this).apply { setBackgroundColor(CARD) }
        val builders = listOf<Pair<Int, (LinearLayout) -> Unit>>(
            R.string.tab_own to ::ownPage, R.string.tab_share to ::sharePage, R.string.tab_peer to ::peerPage, R.string.tab_settings to ::settingsPage,
        )
        builders.forEachIndexed { i, (name, build) ->
            val body = column().apply { setPadding(dp(16), dp(16), dp(16), dp(32)) }
            build(body)
            val page = ScrollView(this).apply { addView(body); isFillViewport = true }
            pages += page; pagesBox.addView(page)
            tabButtons += text(getString(name), 13f, MUTE, bold = true).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(16), 0, dp(16))
                setOnClickListener { showTab(i) }
            }.also { bar.addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
        }
        warningBox = column().apply { setPadding(dp(12), 0, dp(12), dp(6)); visibility = View.GONE }
        val root = column().apply {
            addView(warningBox)
            addView(pagesBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(chatPanel())
            addView(bar)
            setOnApplyWindowInsetsListener { v, insets -> // edge-to-edge since Android 15: keep clear of bars
                if (Build.VERSION.SDK_INT >= 30) {
                    val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    v.setPadding(b.left, b.top, b.right, b.bottom)
                } else @Suppress("DEPRECATION") { // Android 10: system window insets include the keyboard
                    v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
            isFocusableInTouchMode = true // text fields do not grab focus on start
        }
        setContentView(root)
        root.requestFocus()
        showTab(prefs.getInt("tab", 0))
    }

    private fun showTab(i: Int) {
        tab = i
        prefs.edit().putInt("tab", i).apply()
        pages.forEachIndexed { k, v -> v.visibility = if (k == i) View.VISIBLE else View.GONE }
        tabButtons.forEachIndexed { k, b -> b.setTextColor(if (k == i) ACC else MUTE) }
        val p = service?.peer ?: return
        if (i == 2 && !p.wanted) p.browse()
        if (i != 2 && p.wanted && !p.joining) p.stop()
        scheduleRender()
    }

    private fun ownPage(body: LinearLayout) {
        val status = text("", 14f, MUTE)
        val big = text("0%", 44f, INK, bold = true).apply { gravity = Gravity.END }
        val who = text("", 15f, INK)
        body.put(card().apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            addView(column().apply { put(status, 0); put(who, 4) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(big)
        }, 0)
        renderers += { s ->
            status.text = s.radioError ?: getString(if (s.advertising) R.string.radio_on else R.string.radio_wait)
            big.text = "${s.output}%"
            big.setTextColor(when (s.source) {
                ControlService.Source.LOCAL -> INK
                ControlService.Source.INTIFACE -> BLUE
                ControlService.Source.REMOTE -> ORANGE
            })
            val others = if (s.remote.connected && s.remote.controllers > 0) " · " + getString(R.string.people_n, s.remote.controllers) else ""
            who.text = getString(R.string.controlled_by, getString(s.source.label)) + others
        }
        controlPanel(body.put(column(), 0), own, "own")
    }

    private fun sharePage(body: LinearLayout) {
        body.put(text(getString(R.string.share_title), 22f, bold = true), 0)
        body.put(help(getString(R.string.share_help)))
        val title = field(getString(R.string.hint_title)).apply { setText(prefs.getString("title", "")) }
        val desc = field(getString(R.string.hint_desc), multiLine = true).apply { setText(prefs.getString("description", "")) }
        val password = field(getString(R.string.hint_password), password = true)
        val toggle = button(getString(R.string.share_start), ACC) {
            val s = service ?: return@button
            if (s.remote.wanted) return@button s.stopRemote()
            val pw = password.text.toString().ifEmpty { null }
            if (pw != null && pw.length < MIN_PASSWORD) return@button toast(getString(R.string.password_short, MIN_PASSWORD))
            s.updateSettings(title = title.text.toString(), description = desc.text.toString())
            s.startRemote(fresh = false, password = pw)
        }.apply { minHeight = dp(60) }
        body.put(toggle, 16)
        val status = help("")
        body.put(status)
        val link = text("", 13f, INK).apply { setTextIsSelectable(true) }
        val linkCard = card().apply {
            put(text(getString(R.string.link_label), 14f, MUTE), 0)
            put(link, 6)
            put(row(
                button(getString(R.string.copy)) { service?.shareLink()?.let { copy(it) } },
                button(getString(R.string.send)) { service?.shareLink()?.let { share(getString(R.string.share_text, it)) } },
                button(getString(R.string.new_link)) {
                    val s = service ?: return@button
                    val pw = password.text.toString().ifEmpty { null }
                    if (pw != null && pw.length < MIN_PASSWORD) return@button toast(getString(R.string.password_short, MIN_PASSWORD))
                    s.updateSettings(title = title.text.toString(), description = desc.text.toString())
                    s.startRemote(fresh = true, password = pw)
                    toast(R.string.new_link_done)
                },
            ))
        }
        body.put(linkCard)

        body.put(header(getString(R.string.what_others_see)))
        body.put(title); body.put(desc)
        saveWhenEdited(title) { s, v -> s.updateSettings(title = v) }
        saveWhenEdited(desc) { s, v -> s.updateSettings(description = v) }
        fader(body, getString(R.string.cap_label), 0.0, 100.0, fmt = { "${it.roundToInt()}%" }, get = { it.remoteCap.toDouble() },
            set = { s, v -> s.updateSettings(remoteCap = v.roundToInt()) })

        body.put(header(getString(R.string.access)))
        body.put(password)
        body.put(help(getString(R.string.password_help)))
        val listed = switch(getString(R.string.list_public)) { s, on ->
            val wasOpen = s.listedPublic && s.remote.wanted && s.remote.room?.keyInLink != null
            s.updateSettings(listedPublic = on)
            // The list carried the key: anyone may have kept it. Offer to shut them out.
            if (!on && wasOpen) android.app.AlertDialog.Builder(this)
                .setTitle(R.string.unlist_title).setMessage(R.string.unlist_msg)
                .setPositiveButton(R.string.new_link) { _, _ -> service?.let { it.startRemote(fresh = true, password = null); toast(R.string.new_link_done) } }
                .setNegativeButton(R.string.keep_link, null)
                .show()
        }
        body.put(listed, 12)
        body.put(help(getString(R.string.list_public_help)))
        val customOnly = help(getString(R.string.list_custom_only)).apply { setTextColor(ORANGE) }
        body.put(customOnly, 6)
        fader(body, getString(R.string.limit_label), 0.0, 10.0,
            fmt = { if (it.roundToInt() == 0) getString(R.string.limit_none) else "${it.roundToInt()}" },
            get = { it.maxControllers.toDouble() }, set = { s, v -> s.updateSettings(maxControllers = v.roundToInt()) })
        body.put(help(getString(R.string.limit_help)))
        val lock = switch(getString(R.string.lock_label)) { s, on -> s.updateSettings(lockWhenControlled = on) }
        body.put(lock, 12)
        body.put(help(getString(R.string.lock_help)))

        renderers += { s ->
            toggle.text = getString(if (s.remote.wanted) R.string.share_stop else R.string.share_start)
            tint(toggle, if (s.remote.wanted) FIELD else ACC)
            status.text = when {
                !s.remote.wanted -> getString(R.string.not_sharing)
                s.remote.connected -> getString(R.string.sharing_n, s.remote.controllers)
                else -> s.remote.status
            }
            linkCard.visibility = if (s.remote.wanted) View.VISIBLE else View.GONE
            link.text = s.shareLink() ?: ""
            if (listed.isChecked != s.listedPublic) listed.isChecked = s.listedPublic
            if (lock.isChecked != s.lockWhenControlled) lock.isChecked = s.lockWhenControlled
            title.hint = if (s.title.isBlank() && s.shownTitle.isNotEmpty()) s.shownTitle else getString(R.string.hint_title)
            customOnly.visibility = if (s.listedPublic && s.customBroker.isNotEmpty() && !s.alsoDefaults) View.VISIBLE else View.GONE
        }
    }

    private fun peerPage(body: LinearLayout) {
        val pick = column()
        pick.put(text(getString(R.string.peer_title), 22f, bold = true), 0)
        pick.put(help(getString(R.string.peer_help)))
        // Name for the chat of the room we join, random until the user sets one.
        val name = field(getString(R.string.chat_name)).apply { setText(chatName()) }
        name.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(e: Editable?) { prefs.edit().putString("chatName", e.toString()).apply() }
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
        })
        pick.put(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(button("🎲") { name.setText(RemoteLink.randomName()) }.apply { contentDescription = getString(R.string.chat_random) },
                LinearLayout.LayoutParams(dp(56), WRAP_CONTENT).apply { marginStart = dp(8) })
        }, 12)
        linkIn = field(getString(R.string.link_label))
        peerPw = field(getString(R.string.hint_peer_password), password = true)
        pick.put(linkIn, 12); pick.put(peerPw)
        pick.put(button(getString(R.string.connect), ACC) { joinFromField() }.apply { minHeight = dp(56) }, 12)
        pick.put(header(getString(R.string.public_list)))
        val listStatus = help("")
        val search = field(getString(R.string.search_hint))
        val list = column()
        pick.put(listStatus); pick.put(search); pick.put(list, 0)
        var shownList = ""
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) { shownList = "?"; scheduleRender() }
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
        })

        val room = column()
        val title = text("", 22f, bold = true)
        val desc = text("", 15f, MUTE)
        val status = text("", 14f, MUTE)
        val big = text("–", 44f, bold = true).apply { gravity = Gravity.END }
        room.put(card().apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            addView(column().apply { put(title, 0); put(desc, 4); put(status, 6) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(big)
        }, 0)
        val controls = column()
        controlPanel(controls, peer, "peer")
        room.put(controls, 0)
        room.put(button(getString(R.string.disconnect)) { service?.let { it.cancelPeerFall(); it.peer.stop(); it.peer.browse() } }, 16)
        body.put(pick, 0); body.put(room, 0)

        renderers += { s ->
            val p = s.peer
            pick.visibility = if (p.joining) View.GONE else View.VISIBLE
            room.visibility = if (p.joining) View.VISIBLE else View.GONE
            controls.visibility = if (p.info != null) View.VISIBLE else View.GONE
            title.text = p.info?.optString("title")?.ifBlank { null } ?: getString(if (p.info == null) R.string.connecting else R.string.toy)
            desc.text = p.info?.optString("desc") ?: ""
            desc.visibility = if (desc.text.isNullOrBlank()) View.GONE else View.VISIBLE
            status.text = p.statusText()
            val st = p.state
            big.text = if (st == null || !st.optBoolean("online", true)) "–" else "${st.optInt("out")}%"

            val all = if (p.wanted && !p.joining) p.publicRooms() else emptyList()
            val q = search.text.toString().trim()
            val rooms = if (q.isEmpty()) all else all.filter { it.title.contains(q, true) || it.desc.contains(q, true) }
                listStatus.text = when {
                !p.connected -> p.status
                all.isEmpty() -> getString(R.string.list_empty)
                else -> getString(R.string.list_n, all.size)
            }
            val sig = rooms.joinToString("|") { it.room + it.title + it.desc + it.key }
            if (sig != shownList) {
                shownList = sig
                list.removeAllViews()
                for (l in rooms) list.put(card().apply {
                    put(text(l.title.ifBlank { getString(R.string.toy) }, 18f, bold = true), 0)
                    if (l.desc.isNotBlank()) put(text(l.desc, 14f, MUTE), 4)
                    // Owners are on all default brokers: join through the default list, whichever is up.
                    put(button(getString(if (l.key != null) R.string.control else R.string.control_pw), ACC) { service?.let { join(it, l.room, l.key, null, check = l.check) } })
                })
            }
        }
    }

    private fun settingsPage(body: LinearLayout) {
        body.put(text(getString(R.string.tab_settings), 22f, bold = true), 0)

        body.put(header("Intiface (buttplug.io)"))
        body.put(help(getString(R.string.intiface_help)))
        val url = field("ws://127.0.0.1:54817").apply { setText(prefs.getString("url", "ws://127.0.0.1:54817")) }
        body.put(url)
        val connect = button(getString(R.string.intiface_connect)) {
            val s = service ?: return@button
            if (s.intiface.wanted) return@button s.intiface.disconnect()
            prefs.edit().putString("url", url.text.toString().trim()).apply()
            s.intiface.connect(url.text.toString().trim(), IDENTIFIER, deviceAddress())
        }
        body.put(connect)
        val itfStatus = help("")
        body.put(itfStatus)
        renderers += { s ->
            connect.text = getString(if (s.intiface.wanted) R.string.intiface_disconnect else R.string.intiface_connect)
            itfStatus.text = s.intiface.status
        }

        body.put(header(getString(R.string.calibration)))
        fader(body, getString(R.string.floor), 0.0, 50.0, fmt = { "${it.roundToInt()}%" }, get = { it.floor.toDouble() },
            set = { s, v -> s.updateSettings(floor = v.roundToInt()) })
        body.put(help(getString(R.string.floor_help)))

        body.put(header(getString(R.string.range_title)))
        chips(body, 4, { resources.getStringArray(R.array.tx_power).toList() }, { it.txPower }) { i ->
            service?.updateSettings(txPower = i)
        }
        body.put(help(getString(R.string.range_help)))

        body.put(header(getString(R.string.internet_adv)))
        body.put(help(getString(R.string.internet_help)))
        val page = field(ControlService.DEFAULT_PAGE).apply { setText(prefs.getString("pageUrl", "")) }
        val broker = field(getString(R.string.hint_broker)).apply { setText(prefs.getString("broker", "")) }
        body.put(page); body.put(broker)
        saveWhenEdited(page) { s, v -> s.updateSettings(pageUrl = v) }
        // Broker: only when done typing (keyboard "done" or leaving the field), each change reconnects the room.
        val saveBroker = {
            val v = broker.text.toString().trim()
            if (v.isNotEmpty() && !Regex("wss?://[^\\s/]+.*").matches(v)) toast(R.string.st_bad_broker)
            else service?.updateSettings(customBroker = v)
            Unit
        }
        broker.setOnFocusChangeListener { _, has -> if (!has) saveBroker() }
        broker.setOnEditorActionListener { _, _, _ -> saveBroker(); broker.clearFocus(); false }
        val defaults = switch(getString(R.string.also_defaults)) { s, on -> s.updateSettings(alsoDefaults = on) }
        val defaultsHelp = help(getString(R.string.also_defaults_help))
        body.put(defaults, 12); body.put(defaultsHelp)
        renderers += { s ->
            if (defaults.isChecked != s.alsoDefaults) defaults.isChecked = s.alsoDefaults
            val show = if (s.customBroker.isEmpty()) View.GONE else View.VISIBLE
            defaults.visibility = show; defaultsHelp.visibility = show
        }

        body.put(header(getString(R.string.phone)))
        body.put(button(getString(R.string.battery)) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) })
        body.put(help(getString(R.string.battery_help)))
        body.put(button(getString(R.string.quit), RED) { service?.quit(); finish() }, 16)

        body.put(header(getString(R.string.about)))
        body.put(help("${getString(R.string.app_name)} ${BuildConfig.VERSION_NAME}"))
        body.put(button(getString(R.string.source_code)) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL))) })
    }

    // ---------------------------------------------------------------- chat

    private var chatOpen = false
    /** Lines seen per chat (owner's room, joined room), for the unread badge. */
    private val chatSeen = HashMap<Chat, Int>()

    private fun chatName() = prefs.getString("chatName", null)?.takeIf { it.isNotBlank() }
        ?: RemoteLink.randomName().also { prefs.edit().putString("chatName", it).apply() }

    /**
     * Bar above the tabs while sharing or in someone's room: last line and unread count, tap to open.
     * On the Join tab it is the joined room's chat, elsewhere the own room's (when both are on).
     */
    private fun chatPanel(): LinearLayout {
        val title = text(getString(R.string.chat), 15f, INK, bold = true)
        val last = text("", 14f, MUTE).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val badge = text("", 12f, INK, bold = true).apply {
            gravity = Gravity.CENTER; minWidth = dp(22); setPadding(dp(6), dp(1), dp(6), dp(1))
            background = GradientDrawable().apply { setColor(ACC); cornerRadius = dp(11).toFloat() }
        }
        val arrow = text("▴", 15f, MUTE)
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(title)
            addView(last, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(10); marginEnd = dp(8) })
            addView(badge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(10) })
            addView(arrow)
        }
        val lines = column().apply { setPadding(dp(12), dp(4), dp(12), dp(8)) }
        val scroll = ScrollView(this).apply { addView(lines) }
        val input = field(getString(R.string.chat_hint)).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            filters = arrayOf(android.text.InputFilter.LengthFilter(RemoteLink.MAX_CHAT))
        }
        val send = button("➤", ACC) {}.apply { contentDescription = getString(R.string.send) }
        val body = column().apply {
            visibility = View.GONE
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, dp(230)))
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(12), dp(10))
                addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(send, LinearLayout.LayoutParams(dp(56), WRAP_CONTENT).apply { marginStart = dp(8) })
            })
        }
        val panel = column().apply { setBackgroundColor(CARD); visibility = View.GONE; addView(head); addView(body) }
        // Thin line between the panel and the page above.
        panel.background = GradientDrawable().apply { setColor(CARD); setStroke(1, FIELD) }

        /** The joined room's chat on the Join tab, else the own room's: null = no chat now. */
        fun peerChat(s: ControlService) = s.peer.joining && s.peer.room != null && (tab == 2 || !s.remote.wanted)
        fun current(s: ControlService): Chat? = when {
            peerChat(s) -> s.peer.chat
            s.remote.wanted -> s.remote.chat
            else -> null
        }
        val say = {
            service?.let { s ->
                val ok = if (peerChat(s)) s.peer.say(chatName(), input.text.toString())
                    else s.remote.say(s.shownTitle, input.text.toString())
                if (ok) input.setText("")
            }
            Unit
        }
        send.setOnClickListener { say() }
        input.setOnEditorActionListener { _, _, _ -> say(); true } // keep the keyboard up for the next line
        head.setOnClickListener {
            chatOpen = !chatOpen
            if (!chatOpen) {
                input.clearFocus()
                getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
            }
            scheduleRender()
        }

        var shown: Chat? = null
        var shownTotal = -1
        renderers += { s ->
            val c = current(s)
            panel.visibility = if (c == null) View.GONE else View.VISIBLE
            if (c != null) {
                body.visibility = if (chatOpen) View.VISIBLE else View.GONE
                arrow.text = if (chatOpen) "▾" else "▴"
                if (chatOpen) chatSeen[c] = c.total
                val unread = c.total - (chatSeen[c] ?: 0)
                badge.text = "$unread"
                badge.visibility = if (unread > 0) View.VISIBLE else View.GONE
                val l = c.lines.lastOrNull()
                last.text = if (l == null) getString(R.string.chat_empty_short) else "${if (l.mine) getString(R.string.chat_you) else l.name}: ${l.text}"
                // Owner: only with someone to read it. Controller: only when the owner is there.
                val why = if (peerChat(s)) { if (s.peer.canChat) null else s.peer.statusText() }
                    else if (!s.remote.connected || s.remote.controllers == 0) getString(R.string.chat_wait) else null
                input.isEnabled = why == null; send.isEnabled = why == null
                send.alpha = if (why == null) 1f else 0.35f
                input.hint = why ?: getString(R.string.chat_hint)
                if (c !== shown || c.total != shownTotal) {
                    shown = c; shownTotal = c.total
                    lines.removeAllViews()
                    if (c.lines.isEmpty()) lines.put(help(getString(R.string.chat_empty)).apply { gravity = Gravity.CENTER }, 12)
                    for (line in c.lines) lines.put(chatBubble(line), 6).apply {
                        (layoutParams as LinearLayout.LayoutParams).apply { width = WRAP_CONTENT; gravity = if (line.mine) Gravity.END else Gravity.START }
                    }
                    scroll.post { scroll.scrollTo(0, lines.height) }
                }
            }
        }
        return panel
    }

    private fun chatBubble(l: io.github.apxxplug.remote.ChatLine) = TextView(this).apply {
        val color = when {
            l.mine -> INK
            l.from.isEmpty() -> ACC // the owner
            else -> NAME_COLORS[Math.floorMod(l.from.hashCode(), NAME_COLORS.size)]
        }
        text = if (l.mine) l.text else android.text.SpannableStringBuilder().apply {
            append(l.name, android.text.style.ForegroundColorSpan(color), 0)
            setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, length, 0)
            append("\n").append(l.text)
        }
        textSize = 15f; setTextColor(INK); setTextIsSelectable(true)
        maxWidth = (resources.displayMetrics.widthPixels * 0.8).roundToInt()
        background = shape(if (l.mine) 0xFF5A2440.toInt() else FIELD)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    // ---------------------------------------------------------------- control panel

    private fun controlPanel(body: LinearLayout, t: Target, key: String) {
        var mode = prefs.getInt("$key.mode", 0)
        var fall = prefs.getBoolean("$key.fall", false)
        var fallSec = prefs.getFloat("$key.fallSec", 4f).toDouble()
        val tempoOf = { f: Float -> 0.25 * 16.0.pow(f.toDouble()) } // 0.25x .. 4x, middle = 1x
        val pct = { f: Float -> "${(f * 100).roundToInt()}%" }
        val spd = { f: Float -> "%.2fx".format(tempoOf(f)) }

        chips(body, 4, { resources.getStringArray(R.array.modes).toList() }, { mode }) { i -> mode = i; prefs.edit().putInt("$key.mode", i).apply() }

        // One Pad per control; axis 1 = power, 2 = tempo, 0 = unused.
        class Bind(val pad: Pad, val xAxis: Int, val yAxis: Int)
        val binds = mutableListOf<Bind>()
        fun pad(m: Int, xAxis: Int, yAxis: Int, label: (Float, Float) -> String) =
            Pad(this, m, label).also { binds += Bind(it, xAxis, yAxis); pads += it }

        val sliders = column().apply {
            put(pad(Pad.H, 1, 0) { x, _ -> getString(R.string.power_label, pct(x)) }, 8, 68)
            put(pad(Pad.H, 2, 0) { x, _ -> getString(R.string.tempo_label, spd(x)) }, 12, 68)
        }
        val vertical = LinearLayout(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(pad(Pad.V, 0, 1) { _, y -> getString(R.string.power_label, pct(y)) }, LinearLayout.LayoutParams(dp(100), dp(340)).apply { marginEnd = dp(40) })
            addView(pad(Pad.V, 0, 2) { _, y -> getString(R.string.tempo_label, spd(y)) }, LinearLayout.LayoutParams(dp(100), dp(340)))
        }
        val ball = column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(pad(Pad.V, 0, 1) { _, y -> pct(y) }, LinearLayout.LayoutParams(dp(100), dp(340)))
            put(pad(Pad.H, 2, 0) { x, _ -> getString(R.string.tempo_label, spd(x)) }, 12, 60)
        }
        val xy = column().apply {
            put(pad(Pad.XY, 2, 1) { x, y -> getString(R.string.power_tempo, pct(y), spd(x)) }, 8, 340)
            put(help(getString(R.string.xy_help)), 6)
        }
        val boxes = listOf(sliders, vertical, ball, xy)
        boxes.forEach { body.put(it, 10) }

        val stop = button(getString(R.string.stop), RED) {
            service?.let { it.cancelFall(); t.stop(it) }
        }.apply { textSize = 26f; minHeight = dp(72) }
        val why = help("").apply { gravity = Gravity.CENTER }
        body.put(why, 10)
        body.put(stop, 6)

        chips(body, 2, { listOf(getString(R.string.ball_stays), getString(R.string.ball_falls)) }, { if (fall) 1 else 0 }) { i ->
            fall = i == 1; prefs.edit().putBoolean("$key.fall", fall).apply()
            service?.let { s -> if (fall) s.startFall(t.level(s), fallSec, t === own) { v -> t.setLevel(s, v) } else s.cancelFall() } // a resting ball sinks at once
        }
        val fallBox = column()
        fader(fallBox, getString(R.string.fall_time), 1.0, 60.0, log = true, fmt = { "%.1f s".format(it) }, get = { fallSec },
            set = { _, v -> fallSec = v; prefs.edit().putFloat("$key.fallSec", v.toFloat()).apply() })
        body.put(fallBox, 0)

        for (b in binds) if (b.xAxis == 1 || b.yAxis == 1) {
            b.pad.onPress = { service?.cancelFall() }
            // From where the finger left the ball: a joined toy's state lags behind it.
            b.pad.onRelease = { service?.let { s ->
                val from = ((if (b.yAxis == 1) b.pad.vy else b.pad.vx) * 100).roundToInt()
                if (fall) s.startFall(from, fallSec, t === own) { v -> t.setLevel(s, v) }
            } }
        }
        for (b in binds) b.pad.onChange = { x, y ->
            service?.let { s ->
                for ((axis, v) in listOf(b.xAxis to x, b.yAxis to y)) when (axis) {
                    1 -> t.setLevel(s, (v * 100).roundToInt())
                    2 -> t.setSpeed(s, tempoOf(v))
                }
            }
        }
        renderers += { s ->
            boxes.forEachIndexed { i, v -> v.visibility = if (i == mode) View.VISIBLE else View.GONE }
            fallBox.visibility = if (fall) View.VISIBLE else View.GONE
            val power = t.level(s) / 100f
            val tempo = (ln(t.speed(s) / 0.25) / ln(16.0)).toFloat().coerceIn(0f, 1f)
            for (b in binds) {
                fun v(axis: Int) = when (axis) { 1 -> power; 2 -> tempo; else -> 0f }
                b.pad.sinks = fall && (b.xAxis == 1 || b.yAxis == 1)
                b.pad.show(v(b.xAxis), v(b.yAxis))
            }
        }

        body.put(header(getString(R.string.pattern)))
        chips(body, 3, { s -> t.presets(s).map { it.name } }, { s -> t.presets(s).indexOfFirst { it.name == t.pattern(s)?.name } }) { i ->
            service?.let { s -> t.presets(s).getOrNull(i)?.let { t.setPattern(s, it, true) } }
        }
        patternEditor(body, t)

        // Stopped or handed over: everything but STOP greys out. The service refuses anyway; this only shows it.
        renderers += { s ->
            val reason = t.blocked(s)
            why.text = reason ?: ""
            why.visibility = if (reason == null) View.GONE else View.VISIBLE
            val resume = t === own && s.paused
            stop.text = getString(if (resume) R.string.resume else R.string.stop)
            tint(stop, if (resume) ORANGE else RED)
            for (i in 0 until body.childCount) body.getChildAt(i).let { if (it !== stop && it !== why) enable(it, reason == null) }
        }
    }

    private fun enable(v: View, on: Boolean) {
        v.alpha = if (on) 1f else 0.35f
        fun walk(x: View) { x.isEnabled = on; if (x is android.view.ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i)) }
        walk(v)
    }

    private fun patternEditor(body: LinearLayout, t: Target) {
        val ed = column().apply { visibility = View.GONE }
        val label = getString(R.string.customize)
        val toggle = button("$label  ▾") {}
        toggle.setOnClickListener {
            val show = ed.visibility != View.VISIBLE
            ed.visibility = if (show) View.VISIBLE else View.GONE
            toggle.text = if (show) "$label  ▴" else "$label  ▾"
        }
        body.put(toggle, 12); body.put(ed, 0)

        /** Any change marks the pattern as modified ("*") and keeps it playing from where it is. */
        fun tweak(s: ControlService, change: (PatternSpec) -> PatternSpec) {
            val p = t.pattern(s) ?: return
            val name = p.name.removeSuffix("*") + "*"
            t.setPattern(s, change(p).copy(name = name), false)
        }
        fun pat(s: ControlService) = t.pattern(s)

        ed.put(text(getString(R.string.shape), 14f, MUTE), 12)
        chips(ed, 3, { resources.getStringArray(R.array.shapes).toList() }, { s -> pat(s)?.shape?.ordinal ?: -1 }) { i -> service?.let { s -> tweak(s) { it.copy(shape = Shape.entries[i]) } } }
        fader(ed, getString(R.string.period), 0.1, 30.0, log = true, fmt = { "%.2f s".format(it) }, get = { pat(it)?.period }, set = { s, v -> tweak(s) { it.copy(period = v) } })
        fader(ed, getString(R.string.low), 0.0, 1.0, fmt = { "${(it * 100).roundToInt()}%" }, get = { pat(it)?.low }, set = { s, v -> tweak(s) { it.copy(low = v) } })
        fader(ed, getString(R.string.high), 0.0, 1.0, fmt = { "${(it * 100).roundToInt()}%" }, get = { pat(it)?.high }, set = { s, v -> tweak(s) { it.copy(high = v) } })
        fader(ed, getString(R.string.duty), 0.02, 0.98, fmt = { "${(it * 100).roundToInt()}%" }, get = { pat(it)?.duty }, set = { s, v -> tweak(s) { it.copy(duty = v) } })
        fader(ed, getString(R.string.steps), 1.0, 12.0, fmt = { "${it.roundToInt()}" }, get = { pat(it)?.steps?.toDouble() }, set = { s, v -> tweak(s) { it.copy(steps = v.roundToInt()) } })
        ed.put(text(getString(R.string.envelope_title), 14f, MUTE), 14)
        chips(ed, 2, { resources.getStringArray(R.array.envelopes).toList() }, { s -> pat(s)?.envelope?.ordinal ?: -1 }) { i -> service?.let { s -> tweak(s) { it.copy(envelope = Envelope.entries[i]) } } }
        fader(ed, getString(R.string.envelope_period), 2.0, 300.0, log = true, fmt = { "%.0f s".format(it) }, get = { pat(it)?.envelopePeriod }, set = { s, v -> tweak(s) { it.copy(envelopePeriod = v) } })
        fader(ed, getString(R.string.envelope_depth), 0.0, 1.0, fmt = { "${(it * 100).roundToInt()}%" }, get = { pat(it)?.depth }, set = { s, v -> tweak(s) { it.copy(depth = v) } })
        fader(ed, getString(R.string.jitter), 0.0, 1.0, fmt = { "${(it * 100).roundToInt()}%" }, get = { pat(it)?.jitter }, set = { s, v -> tweak(s) { it.copy(jitter = v) } })
        if (!t.canSave) return
        val name = field(getString(R.string.hint_custom_name))
        ed.put(name, 14)
        ed.put(row(
            button(getString(R.string.save_custom)) {
                val s = service ?: return@button
                val n = name.text.toString().trim().ifEmpty { getString(R.string.custom_n, s.customPresets.size + 1) }
                s.saveCustomPreset(s.pattern.copy(name = n))
                s.selectPattern(s.pattern.copy(name = n), s.source, restart = false)
                toast(getString(R.string.saved, n))
            },
            button(getString(R.string.delete_custom)) {
                val s = service ?: return@button
                if (s.customPresets.any { it.name == s.pattern.name }) s.deleteCustomPreset(s.pattern.name)
                else toast(R.string.pick_custom_first)
            },
        ))
    }

    // ---------------------------------------------------------------- small widgets

    /** Labeled horizontal Pad over [min, max], optionally logarithmic. */
    private fun fader(
        parent: LinearLayout, name: String, min: Double, max: Double, log: Boolean = false,
        fmt: (Double) -> String, get: (ControlService) -> Double?, set: (ControlService, Double) -> Unit,
    ) {
        fun value(f: Float) = if (log) min * (max / min).pow(f.toDouble()) else min + f * (max - min)
        fun frac(v: Double) = (if (log) ln(v.coerceIn(min, max) / min) / ln(max / min) else (v - min) / (max - min)).toFloat().coerceIn(0f, 1f)
        val pad = Pad(this, Pad.H) { x, _ -> "$name: ${fmt(value(x))}" }
        pad.onChange = { x, _ -> service?.let { set(it, value(x)) } }
        parent.put(pad, 10, 52)
        renderers += { s -> get(s)?.let { pad.show(frac(it), 0f) } }
    }

    /** Grid of choice buttons; the selected one is highlighted. Labels may change (presets). */
    private fun chips(parent: LinearLayout, cols: Int, labels: (ControlService) -> List<String>, selected: (ControlService) -> Int, pick: (Int) -> Unit) {
        val grid = GridLayout(this).apply { columnCount = cols }
        parent.put(grid, 8)
        var shown = emptyList<String>()
        renderers += { s ->
            val now = labels(s)
            if (now != shown) {
                shown = now
                grid.removeAllViews()
                now.forEachIndexed { i, l ->
                    // One line, text shrinks to fit: a wrapped label would make its row taller than the rest.
                    val b = button(l) { pick(i); scheduleRender() }.apply {
                        maxLines = 1
                        setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, TypedValue.COMPLEX_UNIT_SP)
                    }
                    grid.addView(b, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED, GridLayout.TOP), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                        width = 0; height = dp(48); setMargins(dp(3), dp(3), dp(3), dp(3))
                    })
                }
            }
            val sel = selected(s)
            for (i in 0 until grid.childCount) tint(grid.getChildAt(i), if (i == sel) ACC else FIELD)
        }
    }

    private fun switch(label: String, set: (ControlService, Boolean) -> Unit) = Switch(this).apply {
        text = label; textSize = 16f; setTextColor(INK)
        setOnCheckedChangeListener { _, on -> if (!syncing) service?.let { set(it, on) } }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun <V : View> LinearLayout.put(v: V, top: Int = 10, heightDp: Int = 0): V {
        addView(v, LinearLayout.LayoutParams(MATCH_PARENT, if (heightDp > 0) dp(heightDp) else WRAP_CONTENT).apply { topMargin = dp(top) })
        return v
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        views.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(8) }) }
    }

    private fun shape(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(14).toFloat() }

    private fun card() = column().apply { background = shape(CARD); setPadding(dp(16), dp(14), dp(16), dp(16)) }

    private fun text(s: String, size: Float = 16f, color: Int = INK, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun help(s: String) = text(s, 13f, MUTE)

    private fun header(s: String) = text(s, 18f, INK, bold = true).apply { setPadding(0, dp(18), 0, 0) }

    private fun button(label: String, color: Int = FIELD, onClick: () -> Unit) = text(label, 16f, INK, bold = true).apply {
        gravity = Gravity.CENTER; minHeight = dp(52); setPadding(dp(12), dp(8), dp(12), dp(8))
        tint(this, color)
        setOnClickListener { onClick() }
    }

    private fun tint(v: View, color: Int) {
        if (v.tag == color) return
        v.tag = color
        v.background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape(color), null)
    }

    private fun field(hint: String, password: Boolean = false, multiLine: Boolean = false) = EditText(this).apply {
        this.hint = hint; textSize = 16f; setTextColor(INK); setHintTextColor(MUTE)
        background = shape(FIELD); setPadding(dp(14), dp(12), dp(14), dp(12))
        when {
            password -> { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; typeface = Typeface.DEFAULT }
            multiLine -> { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; minLines = 2 }
            else -> setSingleLine()
        }
    }

    /** Save a text field a moment after the user stops typing. */
    private fun saveWhenEdited(e: EditText, save: (ControlService, String) -> Unit) {
        val r = Runnable { service?.let { save(it, e.text.toString()) } }
        e.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { if (!syncing) { main.removeCallbacks(r); main.postDelayed(r, 700) } }
        })
    }

    /** Service changes come many times per frame: draw once per frame. */
    private fun scheduleRender() {
        if (renderQueued) return
        renderQueued = true
        window.decorView.postOnAnimation { renderQueued = false; render() }
    }

    private fun render() {
        val s = service
        // Binder calls: only when Bluetooth, network or sharing changed (resume and permission results force it).
        val key = s?.let { "${it.radioError}|${it.online}|${it.remote.wanted}|${it.peer.wanted}" }
        if (key != warnKey) { warnKey = key; showWarnings(force = true) }
        if (s == null) return
        syncing = true
        try { renderers.forEach { it(s) } } finally { syncing = false }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun toast(id: Int) = toast(getString(id))

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    private fun share(text: String) =
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), getString(R.string.send_link)))

    /** Stable per-install address: Intiface keys saved device settings on it. */
    private fun deviceAddress(): String = prefs.getString("address", null) ?: buildString {
        val r = java.security.SecureRandom()
        repeat(12) { append("0123456789ABCDEF"[r.nextInt(16)]) }
    }.also { prefs.edit().putString("address", it).apply() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    companion object {
        /** Device name Intiface knows the toy by: set the same name in Intiface's websocket device config. */
        const val IDENTIFIER = "APxxPlug" // Intiface matches this name to the omobo protocol
        /** Room id and ciphertext are public on the broker, so a short password falls to offline guessing. */
        const val MIN_PASSWORD = 8
        const val REPO_URL = "https://github.com/apxxplug/apxxplug"
        const val BG = 0xFF141216.toInt()
        const val CARD = 0xFF1F1C22.toInt()
        const val FIELD = 0xFF2B2630.toInt()
        const val INK = 0xFFF3EEF5.toInt()
        const val MUTE = 0xFFA59CAB.toInt()
        const val ACC = 0xFFEC407A.toInt()
        const val RED = 0xFFC62828.toInt()
        const val BLUE = 0xFF64B5F6.toInt()
        const val ORANGE = 0xFFFFA726.toInt()
        /** Controller names in chat, by id: the same person keeps a color, look-alike names differ. */
        val NAME_COLORS = intArrayOf(0xFF64B5F6.toInt(), 0xFF81C784.toInt(), 0xFFFFB74D.toInt(), 0xFFBA68C8.toInt(), 0xFF4DD0E1.toInt(), 0xFFFFF176.toInt())
    }
}
