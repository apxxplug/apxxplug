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
import androidx.compose.runtime.getValue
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
import io.github.apxxplug.remote.RemoteClient

@Composable
fun ControlScreen(ui: Ui) = Page {
    if (ui.s.peer.joining) Room(ui) else Lobby(ui)
    ui.act.askPassword?.let { PasswordDialog(ui, it) }
}

@Composable
private fun Lobby(ui: Ui) {
    val s = ui.s
    val p = s.peer
    PageTitle(stringResource(R.string.tab_control))
    NameField(ui)
    BigButton(stringResource(R.string.scan_qr), ui.act::scan, icon = R.drawable.ic_qr)
    Collapsible(stringResource(R.string.connect_link)) {
        var link by rememberSaveable { mutableStateOf("") }
        val password = rememberTextFieldState()
        Field(link, { link = it }, stringResource(R.string.link))
        PasswordField(password, stringResource(R.string.password_if_set))
        TonalButton(stringResource(R.string.connect), {
            val l = RemoteClient.parseLink(link)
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
        else -> pluralStringResource(R.plurals.list_n, all.size, all.size)
    })
    for (l in rooms) Card({ ui.act.join(RemoteClient.Link(l.room, l.key, l.brokers.ifEmpty { s.brokers }, l.check), null) }, Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(l.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (l.key == null) Ico(R.drawable.ic_lock, stringResource(R.string.password_needed), Modifier.size(18.dp))
            }
            if (l.desc.isNotBlank()) Text(l.desc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Room(ui: Ui) {
    val s = ui.s
    val p = s.peer
    val info = p.info
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val toys = p.toys
    val open = toys.singleOrNull() ?: toys.firstOrNull { it.optString("id") == selected }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(info?.optString("name")?.ifBlank { null } ?: stringResource(R.string.connecting), style = MaterialTheme.typography.headlineSmall)
        info?.optString("desc")?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (p.state != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (p.online) Pill(stringResource(R.string.online), MaterialTheme.colorScheme.primaryContainer)
            else Pill(stringResource(R.string.offline), MaterialTheme.colorScheme.errorContainer)
            val n = p.state?.optInt("controllers") ?: 0
            Pill(pluralStringResource(R.plurals.people_controlling, n, n), icon = R.drawable.ic_people)
        }
    }
    p.problem()?.let { Help(it) }
    if (open != null) {
        val back = if (toys.size > 1) ({ selected = null }) else null
        back?.let { BackHandler(onBack = it) }
        ToyScreen(ui, RoomTarget(ui, open.optString("id"), open), back)
    } else for (t in toys) {
        val tr = RoomTarget(ui, t.optString("id"), t)
        ToyCard(tr.name, if (tr.on) "${tr.percent}% · ${tr.who}" else stringResource(R.string.off), { selected = t.optString("id") }) {
            Pill(stringResource(if (tr.on) R.string.on else R.string.off))
        }
    }
    OutlinedButton({ s.cancelFall(null); p.stop(); p.browse(s.brokers) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.disconnect)) }
}

@Composable
private fun PasswordDialog(ui: Ui, link: RemoteClient.Link) {
    val password = rememberTextFieldState()
    AlertDialog(
        onDismissRequest = { ui.act.askPassword = null },
        title = { Text(stringResource(R.string.password_needed)) },
        text = { PasswordField(password, stringResource(R.string.password)) },
        confirmButton = { TextButton({ ui.act.join(link, password.text.toString()) }, enabled = password.text.isNotEmpty()) { Text(stringResource(R.string.connect)) } },
        dismissButton = { TextButton({ ui.act.askPassword = null }) { Text(stringResource(R.string.cancel)) } },
    )
}
