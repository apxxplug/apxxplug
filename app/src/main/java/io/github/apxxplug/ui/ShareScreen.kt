package io.github.apxxplug.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.apxxplug.R
import io.github.apxxplug.remote.Wire
import kotlin.math.roundToInt

/** Room id and ciphertext are public on the broker, so a short password falls to offline guessing. */
const val MIN_PASSWORD = 8

@Composable
fun ShareScreen(ui: Ui) = Page {
    val s = ui.s
    val r = s.host
    val set = s.settings
    val password = rememberTextFieldState()
    /** Password of the running share: a different one takes the next link. */
    var sharedWith by rememberSaveable { mutableStateOf("") }
    var unlistAsk by remember { mutableStateOf(false) }

    /** Null = keep the saved room's password. False when the password is too short. */
    fun start(fresh: Boolean): Boolean {
        val pw = password.text.toString().ifEmpty { null }
        if (pw != null && pw.codePointCount(0, pw.length) < MIN_PASSWORD) { ui.act.toast(ui.act.resources.getQuantityString(R.plurals.password_short, MIN_PASSWORD, MIN_PASSWORD)); return false }
        s.startRemote(fresh, pw)
        sharedWith = password.text.toString()
        return true
    }
    fun newLink() { if (start(true)) ui.act.toast(ui.str(R.string.new_link_done)) }

    PageTitle(stringResource(R.string.tab_share))
    BigButton(stringResource(if (r.wanted) R.string.share_stop else R.string.share_start), { if (r.wanted) s.stopRemote() else start(false) },
        icon = R.drawable.ic_share, enabled = !s.preparing)
    if (s.toys.none { it.shared }) Help(stringResource(R.string.no_toys_shared), color = MaterialTheme.colorScheme.error)
    Help(when {
        s.preparing -> stringResource(R.string.st_key)
        !r.wanted -> stringResource(R.string.share_help)
        r.connected && r.guests.isEmpty() -> stringResource(R.string.nobody_controlling)
        r.connected -> pluralStringResource(R.plurals.people_controlling, r.guests.size, r.guests.size)
        else -> r.status
    })
    s.shareLink()?.takeIf { r.wanted }?.let { link ->
        Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(16.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Qr(link, Modifier.size(220.dp))
                SelectionContainer { Text(link, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TonalButton(stringResource(R.string.copy), { ui.act.copy(link) }, Modifier.weight(1f), R.drawable.ic_copy)
                    TonalButton(stringResource(R.string.send), { ui.act.share(ui.str(R.string.share_text, link)) }, Modifier.weight(1f), R.drawable.ic_send)
                }
                TextButton(::newLink, enabled = !s.preparing) { Ico(R.drawable.ic_refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.new_link)) }
            }
        }
    }

    NameField(ui)
    SavedField(set.description, s::setDescription, stringResource(R.string.description), singleLine = false, max = Wire.MAX_DESC)
    if (r.wanted && set.listedPublic && r.descDropped) Help(stringResource(R.string.desc_not_listed), color = MaterialTheme.colorScheme.error)

    Section(stringResource(R.string.shared_toys))
    for (t in s.toys) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(t.shared, { s.setShared(t, it) })
            Text(t.name, style = MaterialTheme.typography.bodyLarge)
        }
        LabeledSlider(stringResource(R.string.power_limit), "${(t.cap * 100).roundToInt()}%", t.cap.toFloat(), { s.setCap(t, (it * 100).roundToInt()) }, enabled = t.shared,
            modifier = Modifier.padding(start = 48.dp))
    }

    Section(stringResource(R.string.access))
    PasswordField(password, stringResource(R.string.password))
    Help(stringResource(if (r.wanted && password.text.toString() != sharedWith) R.string.password_next_link else R.string.password_help))
    SwitchRow(stringResource(R.string.public_list), set.listedPublic, { on ->
        // The list carried the key: anyone may have kept it. Offer to shut them out.
        if (!on && set.listedPublic && r.wanted && r.room?.linkKey != null) unlistAsk = true
        s.setListedPublic(on)
    })
    Help(stringResource(R.string.public_list_help))
    if (set.listedPublic && set.brokers.isNotEmpty() && !set.alsoAnnounce) Help(stringResource(R.string.own_servers_only), color = MaterialTheme.colorScheme.error)
    // 1..10, and at the end 0 = as many as the protocol takes.
    val most = set.maxControllers == 0
    LabeledSlider(stringResource(R.string.people_at_once), if (most) stringResource(R.string.people_max, Wire.MAX_CTL) else "${set.maxControllers}",
        if (most) 1f else (set.maxControllers - 1) / 10f, { s.setMaxControllers((it * 10).roundToInt().let { p -> if (p == 10) 0 else p + 1 }) }, steps = 9)
    SwitchRow(stringResource(R.string.lock_label), set.lockWhenControlled, s::setLock)
    Help(stringResource(R.string.lock_help))

    if (unlistAsk) AlertDialog(
        onDismissRequest = { unlistAsk = false },
        title = { Text(stringResource(R.string.unlist_title)) },
        text = { Text(stringResource(R.string.unlist_text)) },
        confirmButton = { TextButton({ unlistAsk = false; newLink() }) { Text(stringResource(R.string.new_link)) } },
        dismissButton = { TextButton({ unlistAsk = false }) { Text(stringResource(R.string.keep_link)) } },
    )
}

/** QR code of [text], dark modules on white so every scanner reads it in both themes. */
@Composable
fun Qr(text: String, modifier: Modifier) {
    val m = remember(text) { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2)) }
    Canvas(modifier.background(Color.White, MaterialTheme.shapes.medium)) {
        val cell = size.minDimension / m.width
        for (y in 0 until m.height) for (x in 0 until m.width) if (m[x, y])
            drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f)) // overlap: no hairlines between modules
    }
}
