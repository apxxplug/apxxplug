package io.github.apxxplug.ui

import android.content.ComponentName
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.apxxplug.BuildConfig
import io.github.apxxplug.ControlService
import io.github.apxxplug.R
import io.github.apxxplug.remote.Wire
import kotlin.math.roundToInt

const val REPO_URL = "https://github.com/apxxplug/apxxplug"
/** Device name Intiface knows the toy by: it maps this name to the omobo protocol. */
const val INTIFACE_ID = "APxxPlug"

@Composable
fun OptionsScreen(ui: Ui) = Page {
    val s = ui.s
    val act = ui.act
    PageTitle(stringResource(R.string.tab_options))
    BigButton(stringResource(R.string.quit_app), { s.quit(); act.finish() }, danger = true)

    Section(stringResource(R.string.range))
    Segments(stringArrayResource(R.array.tx_power).toList(), s.txPower, s::setTxPower)
    Help(stringResource(R.string.range_help))

    Section(stringResource(R.string.calibration))
    Help(stringResource(R.string.start_threshold_help))
    for (t in s.toys) LabeledSlider("${stringResource(R.string.start_threshold)} · ${t.name}", "${t.floor}%", t.floor / 50f, { s.setFloor(t, (it * 50).roundToInt()) }, steps = 49)

    Section(stringResource(R.string.intiface))
    Help(stringResource(R.string.intiface_help))
    var url by rememberSaveable { mutableStateOf(s.settings.intifaceUrl) }
    Field(url, { url = it }, stringResource(R.string.intiface_address), enabled = !s.intiface.wanted, keyboard = KeyboardType.Uri)
    TonalButton(stringResource(if (s.intiface.wanted) R.string.disconnect else R.string.connect), {
        if (s.intiface.wanted) s.intiface.disconnect()
        else {
            s.settings.intifaceUrl = url.trim()
            s.intiface.connect(url.trim(), INTIFACE_ID, s.settings.deviceAddress)
        }
    })
    Help(s.intiface.status)

    Collapsible(stringResource(R.string.connection)) { Connection(ui) }

    Section(stringResource(R.string.background))
    for (c in act.checks.filter { it.label != null }) CheckRow(stringResource(c.label!!), c.ok) {
        TextButton(c.fix) { Text(stringResource(c.fixLabel)) }
    }
    Vendor.current()?.let { v ->
        CheckRow(stringResource(R.string.autostart, v.label), null) {
            TextButton({ if (!v.open(act)) act.open(v.help) }) { Text(stringResource(R.string.open)) }
            TextButton({ act.open(v.help) }) { Text(stringResource(R.string.help)) }
        }
    }

    Section(stringResource(R.string.appearance))
    Segments(stringArrayResource(R.array.themes).toList(), act.themeMode, act::pickTheme)
    Accents(ui)

    Section(stringResource(R.string.about))
    Help("${stringResource(R.string.app_name)} ${BuildConfig.VERSION_NAME}")
    TonalButton(stringResource(R.string.source_code), { act.open(REPO_URL) }, icon = R.drawable.ic_open)
}

@Composable
private fun Connection(ui: Ui) {
    val s = ui.s
    val set = s.settings
    SavedField(set.pageUrl, s::setPageUrl, stringResource(R.string.page_url), placeholder = ControlService.DEFAULT_PAGE)
    Text(stringResource(R.string.mqtt_servers), style = MaterialTheme.typography.labelLarge)
    val brokers = set.brokers
    if (brokers.isEmpty()) Help(stringResource(R.string.servers_default))
    for (b in brokers) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(b, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        IconButton({ s.setBrokers(brokers - b, set.alsoAnnounce) }) { Ico(R.drawable.ic_close, stringResource(R.string.remove)) }
    }
    var add by rememberSaveable { mutableStateOf("") }
    if (brokers.size < Wire.MAX_SERVERS) Field(add, { add = it }, stringResource(R.string.add_server), placeholder = "wss://…/mqtt", keyboard = KeyboardType.Uri, trailing = {
        IconButton({
            val v = add.trim()
            if (!Wire.isBroker(v)) ui.act.toast(ui.str(R.string.bad_server))
            else { s.setBrokers(brokers + v, set.alsoAnnounce); add = "" }
        }) { Ico(R.drawable.ic_add, stringResource(R.string.add)) }
    })
    Help(stringResource(R.string.servers_help))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(set.alsoAnnounce, { s.setBrokers(brokers, it) }, enabled = brokers.isNotEmpty())
        Text(stringResource(R.string.also_announce), style = MaterialTheme.typography.bodyLarge)
    }
    Help(stringResource(R.string.also_announce_help))
}

/** ✓ or ✗ (null = unknown), a label and the buttons that fix it. */
@Composable
private fun CheckRow(label: String, ok: Boolean?, buttons: @Composable () -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    when (ok) {
        true -> Ico(R.drawable.ic_ok, null, tint = MaterialTheme.colorScheme.primary)
        false -> Ico(R.drawable.ic_bad, null, tint = MaterialTheme.colorScheme.error)
        null -> Ico(R.drawable.ic_warning, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Text(label, Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyLarge)
    if (ok != true) buttons()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Accents(ui: Ui) {
    val act = ui.act
    val custom = act.accent != ACCENT_YOU && act.accent !in ACCENTS
    var picking by rememberSaveable { mutableStateOf(custom) }
    Text(stringResource(R.string.accent), style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (materialYou) Swatch(Brush.sweepGradient(listOf(ACCENT_DEFAULT, 0xFFFFA726.toInt(), 0xFF66BB6A.toInt(), 0xFF42A5F5.toInt(), 0xFFAB47BC.toInt(), ACCENT_DEFAULT).map { Color(it) }),
            act.accent == ACCENT_YOU, stringResource(R.string.material_you)) { picking = false; act.pickAccent(ACCENT_YOU) }
        val names = stringArrayResource(R.array.accent_names)
        ACCENTS.forEachIndexed { i, c -> Swatch(SolidColor(Color(c)), act.accent == c && !picking, names[i]) { picking = false; act.pickAccent(c) } }
        val own = if (custom) Color(act.accent) else MaterialTheme.colorScheme.surfaceContainerHighest
        Swatch(SolidColor(own), picking, stringResource(R.string.custom_color), R.drawable.ic_add) { picking = true }
    }
    if (picking) {
        val hsv = FloatArray(3).also { AndroidColor.colorToHSV(if (custom) act.accent else ACCENT_DEFAULT, it) }
        LabeledSlider(stringResource(R.string.hue), "${hsv[0].roundToInt()}°", hsv[0] / 360f, {
            act.pickAccent(Color.hsv(it * 359.9f, hsv[1].coerceAtLeast(0.2f), 0.9f).toArgb())
        })
        LabeledSlider(stringResource(R.string.saturation), "${(hsv[1] * 100).roundToInt()}%", hsv[1], {
            act.pickAccent(Color.hsv(hsv[0], it.coerceAtLeast(0.2f), 0.9f).toArgb())
        })
    }
}

@Composable
private fun Swatch(fill: Brush, selected: Boolean, description: String, @DrawableRes icon: Int? = null, onClick: () -> Unit) {
    val ring = if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent
    // 48 dp touch target, read out as "<color>, selected".
    Box(Modifier.size(48.dp).clip(CircleShape).selectable(selected, role = Role.RadioButton, onClick = onClick).semantics { contentDescription = description }
        .border(2.dp, ring, CircleShape).padding(4.dp).clip(CircleShape).background(fill), contentAlignment = Alignment.Center) {
        if (selected) Ico(R.drawable.ic_ok, null, Modifier.size(20.dp), Color.White)
        else if (icon != null) Ico(icon, null, Modifier.size(22.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Phone makers with their own app killer: the screen that lets the app start and stay, and dontkillmyapp.com. */
class Vendor(val label: String, private val slug: String, private val screens: List<String>) {
    val help get() = "https://dontkillmyapp.com/$slug"

    /** False when none of the known screens opens on this phone. */
    fun open(act: MainActivity): Boolean = screens.any { c ->
        try { act.startActivity(Intent().setComponent(ComponentName.unflattenFromString(c)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
        catch (_: Exception) { false }
    }

    companion object {
        private val ALL = mapOf(
            "xiaomi" to Vendor("Xiaomi", "xiaomi", listOf("com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity")),
            "huawei" to Vendor("Huawei", "huawei", listOf(
                "com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity",
                "com.huawei.systemmanager/.optimize.process.ProtectActivity")),
            "honor" to Vendor("Honor", "huawei", listOf(
                "com.hihonor.systemmanager/.startupmgr.ui.StartupNormalAppListActivity",
                "com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity")),
            "oppo" to Vendor("Oppo", "oppo", COLOROS),
            "realme" to Vendor("Realme", "realme", COLOROS),
            "oneplus" to Vendor("OnePlus", "oneplus", listOf("com.oneplus.security/.chainlaunch.view.ChainLaunchAppListActivity") + COLOROS),
            "vivo" to Vendor("Vivo", "vivo", listOf(
                "com.vivo.permissionmanager/.activity.BgStartUpManagerActivity",
                "com.iqoo.secure/.ui.phoneoptimize.AddWhiteListActivity")),
            "samsung" to Vendor("Samsung", "samsung", listOf(
                "com.samsung.android.lool/com.samsung.android.sm.battery.ui.BatteryActivity",
                "com.samsung.android.sm/.battery.ui.BatteryActivity")),
            "asus" to Vendor("Asus", "asus", listOf(
                "com.asus.mobilemanager/.autostart.AutoStartActivity",
                "com.asus.mobilemanager/.entry.FunctionActivity")),
            "letv" to Vendor("Letv", "", listOf("com.letv.android.letvsafe/.AutobootManageActivity")),
            "meizu" to Vendor("Meizu", "meizu", listOf("com.meizu.safe/.permission.SmartBGActivity")),
        )
        private val COLOROS get() = listOf(
            "com.coloros.safecenter/.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter/.startupapp.StartupAppListActivity",
            "com.oppo.safe/.permission.startup.StartupAppListActivity")

        fun current() = ALL[Build.MANUFACTURER.lowercase()]
    }
}
