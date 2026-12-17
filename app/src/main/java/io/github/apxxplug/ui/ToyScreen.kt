package io.github.apxxplug.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import io.github.apxxplug.R
import io.github.apxxplug.toy.Envelope
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.Shape
import io.github.apxxplug.toy.Source
import io.github.apxxplug.toy.Toy
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import org.json.JSONObject

/** What the toy screen drives: an own toy, or a toy in someone's room. One screen for both. */
interface Target {
    val name: String
    val on: Boolean
    val level: Int
    val speed: Double
    val pattern: PatternSpec?
    val presets: List<PatternSpec>
    val percent: Int
    /** Who controls it now, as a whole line: "You're in control" is its own phrase, so a person named "You" never looks like you. */
    val who: String
    /** Null when the controls may be used, else why not. */
    val blocked: String?
    /** The owner's power limit for remote control, null when there is none. */
    val limit: Int?
    /** The own toy (custom patterns, the button turns it on and off); null in someone's room. */
    val own: Toy?
    fun setLevel(v: Int)
    fun setSpeed(v: Double)
    fun setPattern(p: PatternSpec, restart: Boolean)
    /** Own toy: STOP (off) or turn on. Someone's toy: level 0, never their off. */
    fun stop()
}

class OwnTarget(private val ui: Ui, private val toy: Toy) : Target {
    private val s = ui.s
    override val name get() = toy.name
    override val on get() = toy.on
    override val level get() = toy.level
    override val speed get() = toy.speed
    override val pattern get() = toy.pattern
    override val presets get() = s.presets
    override val percent get() = toy.percent
    override val who get() = when (toy.source) {
        Source.LOCAL -> ui.str(R.string.you_control)
        Source.INTIFACE -> ui.str(R.string.intiface_controls)
        Source.REMOTE -> ui.str(R.string.controlled_by, s.remote.chat.nameOf(toy.by) ?: ui.str(R.string.who_someone))
    }
    override val blocked get() = when {
        !toy.on -> ui.str(R.string.toy_off_help)
        s.locked(toy) -> ui.str(R.string.locked_help)
        else -> null
    }
    override val limit: Int? get() = null
    override val own get() = toy
    override fun setLevel(v: Int) = s.setLevel(toy, v)
    override fun setSpeed(v: Double) = s.setSpeed(toy, v)
    override fun setPattern(p: PatternSpec, restart: Boolean) {
        // A live tweak keeps whoever is in control in control, but it is still the owner's hand: the lock applies.
        if (s.locked(toy)) return
        val keep = !restart && toy.source != Source.INTIFACE
        s.selectPattern(toy, p, if (keep) toy.source else Source.LOCAL, restart, if (keep) toy.by else null)
    }
    override fun stop() = s.setOn(toy, !toy.on)
}

class RoomTarget(private val ui: Ui, private val id: String, info: JSONObject) : Target {
    private val p = ui.s.peer
    private val st = p.toyState(id)
    override val name: String = info.optString("name").ifBlank { ui.str(R.string.toy) }
    override val on get() = st?.optBoolean("on", true) != false
    // Numbers are checked in RemoteClient.readState.
    override val level get() = st?.optInt("level") ?: 0
    override val speed get() = st?.optDouble("speed", 1.0) ?: 1.0
    override val pattern get() = st?.optJSONObject("pattern")?.let(PatternSpec::fromJson)
    override val presets get() = p.presets
    override val percent get() = st?.optJSONArray("out")?.let { a -> (0 until a.length()).maxOfOrNull { abs(a.optDouble(it, 0.0)) } }
        ?.let { (it * 100).roundToInt() } ?: 0
    override val who get() = when (st?.optString("source")) {
        "intiface" -> ui.str(R.string.intiface_controls)
        "remote" -> st.optString("by").let { if (it == p.id) ui.str(R.string.you_control) else ui.str(R.string.controlled_by, p.chat.nameOf(it) ?: ui.str(R.string.who_someone)) }
        else -> ui.str(R.string.owner_controls)
    }
    override val blocked get() = p.problem() ?: if (!on) ui.str(R.string.owner_off_help) else null
    override val limit = info.optInt("cap", 100).takeIf { it < 100 }
    override val own: Toy? get() = null
    private fun send(type: String, put: JSONObject.() -> Unit) = p.sendSoon(JSONObject().put("type", type).put("toy", id).apply(put))
    override fun setLevel(v: Int) = send("level") { put("level", v) }
    override fun setSpeed(v: Double) = send("speed") { put("speed", v) }
    override fun setPattern(p: PatternSpec, restart: Boolean) = send("pattern") { put("pattern", p.toJson()); put("restart", restart) }
    override fun stop() = p.stopToy(id)
}

/** A toy in a list: icon, name, one status line, and a switch or state at the end. */
@Composable
fun ToyCard(name: String, status: String, onClick: () -> Unit, trailing: @Composable () -> Unit) =
    Card(onClick, Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                Ico(R.drawable.ic_toy, null, modifier = Modifier.padding(10.dp).size(24.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            trailing()
        }
    }

private fun tempoOf(f: Float) = 0.25 * 16.0.pow(f.toDouble()) // 0.25x .. 4x, middle = 1x
private fun tempoFrac(speed: Double) = (ln(speed / 0.25) / ln(16.0)).toFloat().coerceIn(0f, 1f)
private fun pct(f: Float) = "${(f * 100).roundToInt()}%"
private fun spd(f: Float) = "%.2fx".format(tempoOf(f))

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToyScreen(ui: Ui, t: Target, onBack: (() -> Unit)?) {
    val prefs = ui.act.prefs
    val key = if (t.own != null) "own" else "peer"
    var mode by rememberSaveable { mutableIntStateOf(prefs.getInt("$key.mode", 0)) }
    var fall by rememberSaveable { mutableStateOf(prefs.getBoolean("$key.fall", false)) }
    var fallSec by rememberSaveable { mutableDoubleStateOf(prefs.getFloat("$key.fallSec", 4f).toDouble()) }
    val s = ui.s
    val ok = t.blocked == null
    val power = t.level / 100f
    val tempo = tempoFrac(t.speed)
    val fallTo: (Int) -> Unit = { v -> t.setLevel(v) }
    val setPower = { v: Float -> t.setLevel((v * 100).roundToInt()) }
    val setTempo = { v: Float -> t.setSpeed(tempoOf(v)) }
    val powerName = stringResource(R.string.power)
    val tempoName = stringResource(R.string.tempo)
    // Wide pads: name and value on one line. Narrow vertical ones: two lines.
    val powerH = { v: Float -> "$powerName ${pct(v)}" }
    val tempoH = { v: Float -> "$tempoName ${spd(v)}" }
    val powerV = { v: Float -> "$powerName\n${pct(v)}" }
    val tempoV = { v: Float -> "$tempoName\n${spd(v)}" }

    /** A power pad stops the falling ball while held and lets it fall from where the finger left it. */
    @Composable
    fun PowerPad(m: PadMode, x: Float, y: Float, label: (Float, Float) -> String, set: (Float, Float) -> Unit, mod: Modifier) =
        Pad(m, x, y, label, set, mod, ok, sinks = fall, onPress = { s.cancelFall(t.own) }, onRelease = { rx, ry ->
            if (fall) s.startFall(((if (m == PadMode.H) rx else ry) * 100).roundToInt(), fallSec, t.own, fallTo)
        })

    @Composable
    fun TempoPad(m: PadMode, v: Float, label: (Float) -> String, mod: Modifier) =
        if (m == PadMode.H) Pad(m, v, 0f, { x, _ -> label(x) }, { x, _ -> setTempo(x) }, mod, ok)
        else Pad(m, 0f, v, { _, y -> label(y) }, { _, y -> setTempo(y) }, mod, ok)

    val tall = Modifier.width(100.dp).height(340.dp)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) IconButton(onBack) { Ico(R.drawable.ic_back, stringResource(R.string.back)) }
            Text(t.name, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (t.on) "${t.percent}%" else "–", style = MaterialTheme.typography.displaySmall)
        }
        // Right under the header, the same place in every mode: nothing above it changes height.
        // Own toy: STOP turns it off and works even when locked. Someone's toy: STOP is a level 0.
        val turnOn = t.own != null && !t.on
        BigButton(stringResource(if (turnOn) R.string.turn_on else R.string.stop), { s.cancelFall(t.own); t.stop() }, Modifier.height(72.dp),
            danger = !turnOn, enabled = t.own != null || s.peer.problem() == null)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(t.who)
            t.limit?.let { Pill(stringResource(R.string.limit_value, it)) }
        }
        t.blocked?.let { Help(it, color = MaterialTheme.colorScheme.error) }
        Segments(stringArrayResource(R.array.modes).toList(), mode, { mode = it; prefs.edit { putInt("$key.mode", it) } }, ok)

        when (mode) {
            0 -> {
                PowerPad(PadMode.H, power, 0f, { x, _ -> powerH(x) }, { x, _ -> setPower(x) }, Modifier.fillMaxWidth().height(68.dp))
                TempoPad(PadMode.H, tempo, tempoH, Modifier.fillMaxWidth().height(68.dp))
            }
            1 -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(40.dp, Alignment.CenterHorizontally)) {
                PowerPad(PadMode.V, 0f, power, { _, y -> powerV(y) }, { _, y -> setPower(y) }, tall)
                TempoPad(PadMode.V, tempo, tempoV, tall)
            }
            2 -> {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    PowerPad(PadMode.V, 0f, power, { _, y -> powerV(y) }, { _, y -> setPower(y) }, tall)
                }
                TempoPad(PadMode.H, tempo, tempoH, Modifier.fillMaxWidth().height(68.dp))
            }
            else -> {
                PowerPad(PadMode.XY, tempo, power, { x, y -> "${pct(y)} · ${spd(x)}" }, { x, y -> setPower(y); setTempo(x) }, Modifier.fillMaxWidth().height(340.dp))
                Help(stringResource(R.string.pad_help))
            }
        }
        Segments(listOf(stringResource(R.string.steady_power), stringResource(R.string.falling_power)), if (fall) 1 else 0, { i ->
            fall = i == 1; prefs.edit { putBoolean("$key.fall", fall) }
            if (fall) s.startFall(t.level, fallSec, t.own, fallTo) else s.cancelFall(t.own) // a resting ball falls at once
        }, ok)
        if (fall) Tweak(stringResource(R.string.fall_time), fallSec, 1.0, 60.0, log = true, fmt = { "%.1f s".format(it) }, enabled = ok) {
            fallSec = it; prefs.edit { putFloat("$key.fallSec", it.toFloat()) }
        }

        Section(stringResource(R.string.pattern))
        val presets = t.presets
        Chips(presets.map { it.name }, presets.indexOfFirst { it.name == t.pattern?.name }, { i -> t.setPattern(presets[i], true) }, ok)
        Collapsible(stringResource(R.string.customize_pattern)) { PatternEditor(ui, t, ok) }
    }
}

/** Slider over [min, max], optionally logarithmic. */
@Composable
private fun Tweak(label: String, value: Double, min: Double, max: Double, log: Boolean = false, fmt: (Double) -> String, enabled: Boolean, set: (Double) -> Unit) {
    fun of(f: Float) = if (log) min * (max / min).pow(f.toDouble()) else min + f * (max - min)
    val f = (if (log) ln(value.coerceIn(min, max) / min) / ln(max / min) else (value - min) / (max - min)).toFloat().coerceIn(0f, 1f)
    LabeledSlider(label, fmt(value), f, { set(of(it)) }, enabled = enabled)
}

@Composable
private fun PatternEditor(ui: Ui, t: Target, enabled: Boolean) {
    val p = t.pattern ?: return
    /** Any change marks the pattern as modified ("*") and keeps it playing from where it is. */
    fun tweak(change: (PatternSpec) -> PatternSpec) = t.setPattern(change(p).copy(name = p.name.removeSuffix("*") + "*"), false)
    val percent = { v: Double -> "${(v * 100).roundToInt()}%" }

    Text(stringResource(R.string.shape), style = MaterialTheme.typography.labelLarge)
    Chips(stringArrayResource(R.array.shapes).toList(), p.shape.ordinal, { i -> tweak { it.copy(shape = Shape.entries[i]) } }, enabled)
    Tweak(stringResource(R.string.period), p.period, 0.1, 30.0, log = true, fmt = { "%.2f s".format(it) }, enabled = enabled) { v -> tweak { it.copy(period = v) } }
    Tweak(stringResource(R.string.low), p.low, 0.0, 1.0, fmt = percent, enabled = enabled) { v -> tweak { it.copy(low = v) } }
    Tweak(stringResource(R.string.high), p.high, 0.0, 1.0, fmt = percent, enabled = enabled) { v -> tweak { it.copy(high = v) } }
    Tweak(stringResource(R.string.duty), p.duty, 0.02, 0.98, fmt = percent, enabled = enabled) { v -> tweak { it.copy(duty = v) } }
    Tweak(stringResource(R.string.steps), p.steps.toDouble(), 1.0, 12.0, fmt = { "${it.roundToInt()}" }, enabled = enabled) { v -> tweak { it.copy(steps = v.roundToInt()) } }
    Text(stringResource(R.string.envelope), style = MaterialTheme.typography.labelLarge)
    Chips(stringArrayResource(R.array.envelopes).toList(), p.envelope.ordinal, { i -> tweak { it.copy(envelope = Envelope.entries[i]) } }, enabled)
    Tweak(stringResource(R.string.envelope_period), p.envelopePeriod, 2.0, 300.0, log = true, fmt = { "%.0f s".format(it) }, enabled = enabled) { v -> tweak { it.copy(envelopePeriod = v) } }
    Tweak(stringResource(R.string.envelope_depth), p.depth, 0.0, 1.0, fmt = percent, enabled = enabled) { v -> tweak { it.copy(depth = v) } }
    Tweak(stringResource(R.string.jitter), p.jitter, 0.0, 1.0, fmt = percent, enabled = enabled) { v -> tweak { it.copy(jitter = v) } }

    if (t.own == null) return
    val s = ui.s
    var name by rememberSaveable { mutableStateOf("") }
    Field(name, { name = it }, stringResource(R.string.pattern_name), enabled = enabled)
    val fallback = stringResource(R.string.custom_n, s.customPresets.size + 1)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TonalButton(stringResource(R.string.save), {
            val n = name.trim().ifEmpty { fallback }
            s.saveCustomPreset(p.copy(name = n))
            t.setPattern(p.copy(name = n), false)
            ui.act.toast(ui.str(R.string.saved, n))
        }, Modifier.weight(1f), enabled = enabled)
        TonalButton(stringResource(R.string.delete), { s.deleteCustomPreset(p.name) }, Modifier.weight(1f),
            enabled = enabled && s.customPresets.any { it.name == p.name })
    }
}
