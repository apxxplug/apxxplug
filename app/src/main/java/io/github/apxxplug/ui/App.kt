package io.github.apxxplug.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Badge
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.apxxplug.ControlService
import io.github.apxxplug.R
import io.github.apxxplug.remote.ChatLine
import io.github.apxxplug.remote.Wire
import io.github.apxxplug.toy.Source

/**
 * The service as screens see it. Reading [s] in a composable subscribes it to service changes, so only the
 * screens that show service data recompose when a toy moves, not the whole app.
 */
class Ui(private val service: ControlService, val act: MainActivity) {
    val s: ControlService get() = act.version.let { service }
    fun str(@StringRes id: Int, vararg args: Any): String = act.getString(id, *args)
}

const val TAB_TOYS = 0
const val TAB_SHARE = 1
const val TAB_CONTROL = 2
const val TAB_OPTIONS = 3
private val TABS = listOf(
    R.string.tab_toys to R.drawable.ic_toy, R.string.tab_share to R.drawable.ic_share,
    R.string.tab_control to R.drawable.ic_control, R.string.tab_options to R.drawable.ic_options,
)

@Composable
fun App(act: MainActivity, ui: Ui?) = Scaffold(
    Modifier.imePadding(),
    bottomBar = {
        Column {
            ui?.let { ChatBar(it) }
            NavigationBar {
                TABS.forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(act.tab == i, { act.showTab(i) }, { Ico(icon, null) }, label = { Text(stringResource(label)) })
                }
            }
        }
    },
) { pad ->
    Column(Modifier.padding(pad).fillMaxSize()) {
        Warnings(act)
        if (ui != null) Box(Modifier.weight(1f)) {
            when (act.tab) {
                TAB_TOYS -> ToysScreen(ui)
                TAB_SHARE -> ShareScreen(ui)
                TAB_CONTROL -> ControlScreen(ui)
                else -> OptionsScreen(ui)
            }
        }
    }
}

@Composable
private fun ToysScreen(ui: Ui) = Page {
    val s = ui.s
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val toy = selected?.let(s::toy)
    if (toy != null) {
        BackHandler { selected = null }
        ToyScreen(ui, OwnTarget(ui, toy)) { selected = null }
        return@Page
    }
    PageTitle(stringResource(R.string.tab_toys))
    for (t in s.toys) {
        val status = when {
            !t.on -> stringResource(R.string.off)
            t.driver.error != null -> t.driver.error!!
            t.source != Source.LOCAL -> OwnTarget(ui, t).who + " · ${t.percent}%"
            t.percent > 0 -> stringResource(R.string.sending, t.percent)
            else -> stringResource(R.string.ready)
        }
        // Opening the toy turns it on (STOP already zeroed its level); off at app start until then.
        ToyCard(t.name, status, { selected = t.id; if (!t.on && s.bluetoothOn) s.setOn(t, true) }) {
            Switch(t.on, { s.setOn(t, it) }, Modifier.semantics { contentDescription = t.name })
        }
    }
}

/** Problems the user can fix (permission, Bluetooth, internet, battery), above every tab. */
@Composable
private fun Warnings(act: MainActivity) {
    val list = act.checks.filter { !it.ok }
    if (list.isEmpty()) return
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (w in list) Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.errorContainer)) {
            Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Ico(R.drawable.ic_warning, null)
                Text(stringResource(w.warning), Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium)
                TextButton(w.fix) { Text(stringResource(w.fixLabel)) }
            }
        }
    }
}

/** Controller names in chat, by id: the same person keeps a color, look-alike names differ. */
private val NAME_COLORS = listOf(0xFF1E88E5, 0xFF43A047, 0xFFFB8C00, 0xFF8E24AA, 0xFF00ACC1, 0xFFC0CA33).map { Color(it) }

/**
 * Bar above the tabs while sharing or in someone's room: last line and unread count, tap to open.
 * On the Control tab it is the joined room's chat, elsewhere the own room's (when both are on).
 */
@Composable
private fun ChatBar(ui: Ui) {
    val s = ui.s
    val guestChat = s.guest.joining && s.guest.room != null && (ui.act.tab == TAB_CONTROL || !s.host.wanted)
    val chat = when {
        guestChat -> s.guest.chat
        s.host.wanted -> s.host.chat
        else -> return
    }
    var open by rememberSaveable { mutableStateOf(false) }
    if (open) LaunchedEffect(chat, chat.total) { chat.seen = chat.total }
    val unread = if (open) 0 else chat.total - chat.seen
    // Owner: only with someone to read it. Controller: only when the owner is there.
    val why = if (guestChat) { if (s.guest.canChat) null else s.guest.problem() ?: ui.str(R.string.connecting) }
        else if (!s.host.connected || s.host.guests.isEmpty()) ui.str(R.string.chat_wait) else null
    val focus = LocalFocusManager.current

    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().clickable { open = !open; if (!open) focus.clearFocus() }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Ico(R.drawable.ic_chat, null)
                // Own lines bare: others always carry "name: ", so no nick passes for you.
                val last = chat.lines.lastOrNull()
                Text(last?.let { if (it.event != null) eventText(ui, it) else if (it.mine) it.text else "${it.name}: ${it.text}" } ?: stringResource(R.string.chat),
                    Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                if (unread > 0) Badge { Text("$unread") }
                Ico(R.drawable.ic_expand, null, modifier = Modifier.rotate(if (open) 0f else 180f))
            }
            if (!open) return@Column
            if (chat.lines.isEmpty()) Help(stringResource(R.string.chat_empty), modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            else {
                val lines = chat.lines.reversed() // a copy: the chat itself changes in place
                LazyColumn(Modifier.heightIn(max = 230.dp).padding(horizontal = 12.dp), reverseLayout = true, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(lines) { if (it.event != null) EventLine(eventText(ui, it)) else Bubble(it) }
                }
            }
            var text by rememberSaveable { mutableStateOf("") }
            val say = {
                if (if (guestChat) s.guest.say(text) else s.host.say(text)) text = ""
            }
            Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                LineField(text, { text = Wire.cut(it, Wire.MAX_CHAT) }, { Text(why ?: stringResource(R.string.message), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    Modifier.weight(1f), enabled = why == null,
                    keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { say() })) // keep the keyboard up for the next line
                IconButton(say, enabled = why == null) { Ico(R.drawable.ic_send, stringResource(R.string.send)) }
            }
        }
    }
}

private fun eventText(ui: Ui, l: ChatLine) = ui.str(if (l.event == ChatLine.JOIN) R.string.chat_joined else R.string.chat_left, l.name)

/** "X joined" / "X left": centered and muted, not a bubble. */
@Composable
private fun EventLine(text: String) = Text(text, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurfaceVariant,
    style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)

@Composable
private fun Bubble(l: ChatLine) = Box(Modifier.fillMaxWidth(), contentAlignment = if (l.mine) Alignment.CenterEnd else Alignment.CenterStart) {
    val c = MaterialTheme.colorScheme
    Surface(Modifier.widthIn(max = 300.dp), shape = MaterialTheme.shapes.medium, color = if (l.mine) c.primaryContainer else c.surfaceContainerHighest) {
        Text(buildAnnotatedString {
            if (!l.mine) {
                val color = if (l.from.isEmpty()) c.primary else NAME_COLORS[l.from.hashCode().mod(NAME_COLORS.size)]
                withStyle(SpanStyle(color = color, fontWeight = FontWeight.Bold)) { append(l.name) }
                append("\n")
            }
            append(l.text)
        }, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
    }
}
