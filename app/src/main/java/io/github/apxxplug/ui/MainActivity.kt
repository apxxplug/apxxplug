package io.github.apxxplug.ui

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.apxxplug.ControlService
import io.github.apxxplug.R
import io.github.apxxplug.Prefs
import io.github.apxxplug.remote.Link
import io.github.apxxplug.remote.Signer
import io.github.apxxplug.remote.Wire

/** Tabs: own toys, share them, control someone else's, options. */
class MainActivity : ComponentActivity() {
    /** Something the user can fix. Not [ok]: [warning] above every tab with a [fix] button; [label] = row in Options. */
    class Check(@StringRes val warning: Int, @StringRes val fixLabel: Int, val ok: Boolean, @StringRes val label: Int? = null, val fix: () -> Unit)

    private val settings by lazy { Prefs(this) }
    private var service by mutableStateOf<ControlService?>(null)
    /** Bumped once per frame when the service changed: screens reading [Ui.s] recompose. */
    var version by mutableIntStateOf(0); private set
    var tab by mutableIntStateOf(0); private set
    var themeMode by mutableIntStateOf(THEME_SYSTEM); private set
    var accent by mutableIntStateOf(ACCENT_DEFAULT); private set
    var checks by mutableStateOf(emptyList<Check>()); private set
    /** A room that needs a password: the Control tab asks for it. */
    var askPassword by mutableStateOf<Link?>(null)
    private var pendingLink: Pair<Link, String?>? = null
    private var renderQueued = false
    private var checkedKey: String? = "-"

    private val scanner = registerForActivityResult(ScanContract()) { r -> r.contents?.let { takeText(it, quiet = false) } }
    private val permissionAsk = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        live?.permissionsChanged()
        updateChecks()
    }

    private var bound = false
    /** Bound right now. [service] stays for the screens while stopped, but it may be gone (quit from the notification): no work for it then. */
    private var connected = false
    private val live get() = service?.takeIf { connected }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = (binder as ControlService.LocalBinder).service
            s.listener = ::scheduleRender; s.onQuit = ::finish
            service = s
            connected = true
            s.permissionsChanged() // maybe granted in the app's settings meanwhile
            showTab(tab)
            pendingLink?.let { (l, pw) -> pendingLink = null; join(l, pw) }
            render()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            connected = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tab = settings.tab
        themeMode = settings.theme
        accent = settings.accent
        setContent {
            val s = service
            val ui = remember(s) { s?.let { Ui(it, this) } }
            val dark = isDark(themeMode)
            LaunchedEffect(dark) {
                val bars = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
                enableEdgeToEdge(bars, bars)
            }
            AppTheme(themeMode, accent) { App(this, ui) }
        }
        // Not on rotation or relaunch from recents: that would re-join a room the user already left.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) takeIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeIntent(intent)
    }

    /** Asks once by itself; after that the warning's button asks. Without Bluetooth the rest of the app works, only own toys do not. */
    override fun onStart() {
        super.onStart()
        startAndBind()
        val missing = permissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty() && !settings.askedPermission) askPermissions(missing)
    }

    override fun onResume() {
        super.onResume()
        updateChecks() // back from system settings: things may be fixed now
    }

    /** The service stays referenced: the screens keep their state (open toy, typed text) until we are back. */
    override fun onStop() {
        service?.let { s ->
            s.listener = null
            s.onQuit = null
            if (s.guest.wanted && !s.guest.joining) s.guest.stop() // only browsing the list: no need in background
        }
        if (bound) unbindService(connection) // also when stopped before the service connected
        bound = false
        connected = false // a link opened from now on waits for the next bind
        super.onStop()
    }

    /** Android 10-11 advertise with the install-time BLUETOOTH and BLUETOOTH_ADMIN: location is only for scanning, which the app never does. */
    private fun permissions() = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun requiredPermissions() = permissions().filter { it != Manifest.permission.POST_NOTIFICATIONS }

    /** Android stops showing the dialog after the user said no twice: then only the app's settings page can grant it. */
    private fun askPermissions(missing: List<String>, byUser: Boolean = false) {
        if (byUser && settings.askedPermission && missing.none { shouldShowRequestPermissionRationale(it) }) return openAppSettings()
        settings.askedPermission = true
        permissionAsk.launch(missing.toTypedArray())
    }

    private fun openAppSettings() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))

    private fun startAndBind() {
        if (bound) return
        val intent = Intent(this, ControlService::class.java)
        startForegroundService(intent)
        bound = bindService(intent, connection, 0)
    }

    /** Checked on every return to the app and when Bluetooth, network or sharing change. */
    private fun updateChecks() {
        val missing = requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val bt = getSystemService(BluetoothManager::class.java)?.adapter
        val s = service
        checks = listOf(
            Check(R.string.warn_permission, R.string.grant, missing.isEmpty()) { askPermissions(missing, byUser = true) },
            Check(R.string.radio_bt_off, R.string.turn_on, missing.isNotEmpty() || bt?.isEnabled != false) {
                try { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            },
            Check(R.string.warn_internet, R.string.settings, s == null || s.online || !(s.host.wanted || s.guest.wanted)) {
                startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            },
            Check(R.string.warn_battery, R.string.fix, getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName), R.string.battery_ok) {
                try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri())) }
                catch (_: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            },
            Check(R.string.warn_background, R.string.fix, !getSystemService(ActivityManager::class.java).isBackgroundRestricted, R.string.background_ok) {
                openAppSettings()
            },
            Check(R.string.warn_notifications, R.string.fix, getSystemService(NotificationManager::class.java).areNotificationsEnabled(), R.string.notifications_ok) {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            },
        )
    }

    fun showTab(i: Int) {
        tab = i
        settings.tab = i
        val s = live ?: return
        val p = s.guest
        if (i == TAB_CONTROL && !p.wanted) p.browse(s.settings.brokers)
        if (i != TAB_CONTROL && p.wanted && !p.joining) p.stop()
    }

    fun pickTheme(v: Int) { themeMode = v; settings.theme = v }
    fun pickAccent(v: Int) { accent = v; settings.accent = v }

    // ---- links ----

    /** A control link opened, shared or scanned: Control tab, then join. */
    private fun takeIntent(intent: Intent?) {
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT) ?: intent?.dataString ?: return
        if (takeText(text, quiet = true)) setIntent(Intent()) // used up
    }

    private fun takeText(text: String, quiet: Boolean): Boolean {
        val l = Wire.parseLink(text)
        if (l == null) { if (!quiet) toast(getString(R.string.not_link)); return false }
        showTab(TAB_CONTROL)
        join(l, null)
        return true
    }

    /** Joins at once with a key; a password room asks for the password first. */
    fun join(l: Link, password: String?) {
        val s = live ?: run { pendingLink = l to password; return }
        if (l.room == Signer.load(s.settings.roomSigner)?.id) { askPassword = null; toast(getString(R.string.own_room)); showTab(TAB_SHARE); return }
        if (l.key == null && password.isNullOrEmpty()) { askPassword = l; return }
        askPassword = null
        s.fall.cancel(null) // a ball still falling for the last room must not send to this one
        s.guest.join(l, password)
    }

    fun scan() = scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(getString(R.string.scan_prompt))
        .setBeepEnabled(false).setOrientationLocked(false))

    // ---- small helpers ----

    /** Service changes come many times per frame: draw once per frame. */
    private fun scheduleRender() {
        if (renderQueued) return
        renderQueued = true
        window.decorView.postOnAnimation { renderQueued = false; render() }
    }

    private var checkedAt = 0L

    private fun render() {
        val s = service ?: return
        // System calls only when Bluetooth, network or sharing changed, or once a second.
        val key = "${s.bluetoothOn}|${s.online}|${s.host.wanted}|${s.guest.wanted}"
        val now = SystemClock.elapsedRealtime()
        if (key != checkedKey || now - checkedAt > 1000) { checkedKey = key; checkedAt = now; updateChecks() }
        version++
    }

    fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show() // newer Android shows its own
    }

    fun share(text: String) =
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), getString(R.string.send_link)))

    fun open(url: String) = try { startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) } catch (_: Exception) {}
}
