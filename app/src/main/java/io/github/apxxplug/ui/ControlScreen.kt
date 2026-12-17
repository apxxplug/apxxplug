package io.github.apxxplug.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.apxxplug.R
import io.github.apxxplug.remote.Link
import io.github.apxxplug.remote.Wire
import kotlinx.coroutines.delay

@Composable
fun ControlScreen(ui: Ui) = Page {
    if (ui.s.guest.joining) Room(ui) else Lobby(ui)
    ui.act.askPassword?.let { PasswordDialog(ui, it) }
}

@Composable
private fun Lobby(ui: Ui) {
    val s = ui.s
    val p = s.guest
    PageTitle(stringResource(R.string.tab_control))
    NameField(ui)
    BigButton(stringResource(R.string.scan_qr), ui.act::scan, icon = R.drawable.ic_qr)
    Collapsible(stringResource(R.string.connect_link)) {
        var link by rememberSaveable { mutableStateOf("") }
        val password = rememberTextFieldState()
        Field(link, { link = it }, stringResource(R.string.link))
        PasswordField(password, stringResource(R.string.password_if_set))
        TonalButton(stringResource(R.string.connect), {
            val l = Wire.parseLink(link)
            if (l == null) ui.act.toast(ui.str(R.string.not_link)) else ui.act.join(l, password.text.toString())
        }, Modifier.fillMaxWidth())
    }

    Section(stringResource(R.string.public_toys))
    var query by rememberSaveable { mutableStateOf("") }
    Field(query, { query = it }, stringResource(R.string.search))
    val all = if (p.wanted && !p.joining) p.publicRooms() else emptyList()
    val q = query.trim()
    val rooms = if (q.isEmpty()) all else all.filter { it.name.contains(q, true) || it.desc.contains(q, true) }
    Help(when {
        !p.connected -> p.status
        all.isEmpty() -> stringResource(R.string.list_empty)
        else -> pluralStringResource(R.plurals.list_n, rooms.size, rooms.size) // what the search shows
    })
    // An entry without own servers was found on ours (or the defaults): join it there.
    for (l in rooms) Card({ ui.act.join(l.link.copy(brokers = l.link.brokers.ifEmpty { s.settings.brokers }), null) }, Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(l.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (l.link.key == null) Ico(R.drawable.ic_lock, stringResource(R.string.password_needed), Modifier.size(18.dp))
            }
            if (l.desc.isNotBlank()) Text(l.desc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Room(ui: Ui) {
    val s = ui.s
    val p = s.guest
    val info = p.info
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val toys = info?.toys ?: emptyList()
    val open = toys.singleOrNull() ?: toys.firstOrNull { it.id == selected }
    val problem = p.problem()
    // A playing toy's level is drawn here from its pattern: redraw while this screen shows (frames stop in the
    // background), so nothing in the service runs for it.
    if (p.moving) {
        var frame by remember { mutableLongStateOf(0L) }
        LaunchedEffect(Unit) { while (true) { delay(50); withFrameMillis { frame = it } } }
        frame
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(info?.name ?: stringResource(R.string.connecting), style = MaterialTheme.typography.headlineSmall)
        info?.desc?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        p.state?.let { st ->
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (problem == null) Pill(stringResource(R.string.online), MaterialTheme.colorScheme.primaryContainer)
                else Pill(stringResource(R.string.offline), MaterialTheme.colorScheme.errorContainer)
                Pill(pluralStringResource(R.plurals.people_controlling, st.ctl.size, st.ctl.size), icon = R.drawable.ic_people)
            }
        }
    }
    if (open == null) problem?.let { Help(it) } // an open toy shows it under its STOP
    if (info != null && toys.isEmpty()) Help(stringResource(R.string.room_no_toys))
    if (open != null) {
        val back = if (toys.size > 1) ({ selected = null }) else null
        back?.let { BackHandler(onBack = it) }
        ToyScreen(ui, RoomTarget(ui, open), back)
    } else for (t in toys) {
        val tr = RoomTarget(ui, t)
        ToyCard(tr.name, if (tr.on) "${tr.percent}% · ${tr.who}" else stringResource(R.string.off), { selected = t.id }) {
            Pill(stringResource(if (tr.on) R.string.on else R.string.off))
        }
    }
    OutlinedButton({ s.fall.cancel(null); p.stop(); p.browse(s.settings.brokers) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.disconnect)) }
}

@Composable
private fun PasswordDialog(ui: Ui, link: Link) {
    val password = rememberTextFieldState()
    AlertDialog(
        onDismissRequest = { ui.act.askPassword = null },
        title = { Text(stringResource(R.string.password_needed)) },
        text = { PasswordField(password, stringResource(R.string.password)) },
        confirmButton = { TextButton({ ui.act.join(link, password.text.toString()) }, enabled = password.text.isNotEmpty()) { Text(stringResource(R.string.connect)) } },
        dismissButton = { TextButton({ ui.act.askPassword = null }) { Text(stringResource(R.string.cancel)) } },
    )
}
