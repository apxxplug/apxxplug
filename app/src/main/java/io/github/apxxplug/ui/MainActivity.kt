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
import io.github.apxxplug.remote.RemoteClient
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
    )

    private val own = Target(
        level = { it.level }, speed = { it.speed }, pattern = { it.pattern }, presets = { it.presets },
        setLevel = { s, v -> s.setLevel(v) }, setSpeed = { s, v -> s.setSpeed(v) },
        setPattern = { s, p, restart ->
            val from = if (restart || s.source == ControlService.Source.INTIFACE) ControlService.Source.LOCAL else s.source
            s.selectPattern(p, from, restart)
        },
        stop = { it.stopToy() }, canSave = true,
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

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as ControlService.LocalBinder).service.also { it.listener = ::scheduleRender }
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
        takeLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeLink(intent)
    }

    override fun onStart() {
        super.onStart()
        val missing = permissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startAndBind() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        val required = permissions().filter { it != Manifest.permission.POST_NOTIFICATIONS }
        if (required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) startAndBind()
        else toast(R.string.need_bt)
    }

    override fun onStop() {
        service?.let { s ->
            s.listener = null
            if (s.peer.wanted && !s.peer.joining) s.peer.stop() // only browsing the list: no need in background
            unbindService(connection)
        }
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
        if (service != null) return
        val intent = Intent(this, ControlService::class.java)
        startForegroundService(intent)
        bindService(intent, connection, 0)
    }

    /** A control link opened or shared to the app goes to the Join tab and connects. */
    private fun takeLink(intent: Intent?) {
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT) ?: intent?.dataString ?: return
        if (RemoteClient.parseLink(text) == null) return
        linkIn.setText(text.trim())
        showTab(2)
        if (service != null) joinFromField() else pendingJoin = true
    }

    private fun joinFromField() {
        val s = service ?: return
        val l = RemoteClient.parseLink(linkIn.text.toString()) ?: return toast(R.string.not_link)
        join(s, l.room, l.key, l.broker)
    }

    private fun join(s: ControlService, room: String, key: String?, broker: String?) {
        val pw = peerPw.text.toString()
        if (key == null && pw.isEmpty()) return toast(R.string.need_password)
        s.peer.join(room, key, pw, broker)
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
        val root = column().apply {
            addView(pagesBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(bar)
            setOnApplyWindowInsetsListener { v, insets -> // edge-to-edge since Android 15: keep clear of bars
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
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
        controlPanel(body, own, "own")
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
            s.updateSettings(title = title.text.toString(), description = desc.text.toString())
            s.startRemote(fresh = false, password = password.text.toString().ifEmpty { null })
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
                    s.updateSettings(title = title.text.toString(), description = desc.text.toString())
                    s.startRemote(fresh = true, password = password.text.toString().ifEmpty { null })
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
        val listed = Switch(this).apply {
            text = getString(R.string.list_public); textSize = 16f; setTextColor(INK)
            setOnCheckedChangeListener { _, on -> if (!syncing) service?.updateSettings(listedPublic = on) }
        }
        body.put(listed, 12)
        body.put(help(getString(R.string.list_public_help)))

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
        }
    }

    private fun peerPage(body: LinearLayout) {
        val pick = column()
        pick.put(text(getString(R.string.peer_title), 22f, bold = true), 0)
        pick.put(help(getString(R.string.peer_help)))
        linkIn = field(getString(R.string.link_label))
        peerPw = field(getString(R.string.hint_peer_password), password = true)
        pick.put(linkIn, 12); pick.put(peerPw)
        pick.put(button(getString(R.string.connect), ACC) { joinFromField() }.apply { minHeight = dp(56) }, 12)
        pick.put(header(getString(R.string.public_list)))
        val listStatus = help("")
        val list = column()
        pick.put(listStatus); pick.put(list, 0)
        var shownList = ""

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
        room.put(button(getString(R.string.disconnect)) { service?.peer?.let { it.stop(); it.browse() } }, 16)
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

            val rooms = if (p.wanted && !p.joining) p.publicRooms() else emptyList()
            listStatus.text = when {
                !p.connected -> p.status
                rooms.isEmpty() -> getString(R.string.list_empty)
                else -> getString(R.string.list_n, rooms.size)
            }
            val sig = rooms.joinToString("|") { it.room + it.title + it.desc + it.key }
            if (sig != shownList) {
                shownList = sig
                list.removeAllViews()
                val broker = p.brokerUrl
                for (l in rooms) list.put(card().apply {
                    put(text(l.title.ifBlank { getString(R.string.toy) }, 18f, bold = true), 0)
                    if (l.desc.isNotBlank()) put(text(l.desc, 14f, MUTE), 4)
                    put(button(getString(if (l.key != null) R.string.control else R.string.control_pw), ACC) { service?.let { join(it, l.room, l.key, broker) } })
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
        fader(body, getString(R.string.frame), 30.0, 200.0, fmt = { "${it.roundToInt()} ms" }, get = { it.frameMs.toDouble() },
            set = { s, v -> s.updateSettings(frameMs = v.roundToInt()) })
        body.put(help(getString(R.string.frame_help)))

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
        saveWhenEdited(broker) { s, v -> s.updateSettings(customBroker = v) }

        body.put(header(getString(R.string.phone)))
        body.put(button(getString(R.string.battery)) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) })
        body.put(help(getString(R.string.battery_help)))
        body.put(button(getString(R.string.quit), RED) { service?.quit(); finish() }, 16)

        body.put(header(getString(R.string.about)))
        body.put(help("${getString(R.string.app_name)} ${BuildConfig.VERSION_NAME}"))
        body.put(button(getString(R.string.source_code)) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL))) })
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
            pads.forEach { it.cancelFall() }
            service?.let(t.stop)
        }.apply { textSize = 26f; minHeight = dp(72) }
        body.put(stop, 14)

        chips(body, 2, { listOf(getString(R.string.ball_stays), getString(R.string.ball_falls)) }, { if (fall) 1 else 0 }) { i ->
            fall = i == 1; prefs.edit().putBoolean("$key.fall", fall).apply()
        }
        val fallBox = column()
        fader(fallBox, getString(R.string.fall_time), 1.0, 60.0, log = true, fmt = { "%.1f s".format(it) }, get = { fallSec },
            set = { _, v -> fallSec = v; prefs.edit().putFloat("$key.fallSec", v.toFloat()).apply() })
        body.put(fallBox, 0)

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
                b.pad.fallPerSec = if (fall && (b.xAxis == 1 || b.yAxis == 1)) (1 / fallSec).toFloat() else 0f
                b.pad.show(v(b.xAxis), v(b.yAxis))
            }
        }

        body.put(header(getString(R.string.pattern)))
        chips(body, 3, { s -> t.presets(s).map { it.name } }, { s -> t.presets(s).indexOfFirst { it.name == t.pattern(s)?.name } }) { i ->
            service?.let { s -> t.presets(s).getOrNull(i)?.let { t.setPattern(s, it, true) } }
        }
        patternEditor(body, t)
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
        val s = service ?: return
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
        const val IDENTIFIER = "AP81"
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
    }
}
