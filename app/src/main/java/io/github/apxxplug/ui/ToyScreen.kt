package io.github.apxxplug.ui

import android.os.SystemClock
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
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.apxxplug.R
import io.github.apxxplug.r3
import io.github.apxxplug.remote.ToyInfo
import io.github.apxxplug.toy.PatternSpec
import io.github.apxxplug.toy.Shape
import io.github.apxxplug.toy.Swell
import io.github.apxxplug.toy.Source
import io.github.apxxplug.toy.Toy
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** "You control it", "Intiface controls it", "Controlled by: <name>" or "The owner controls it": whole phrases, so nobody named "You" passes for you. */
fun whoText(ui: Ui, src: Source?, mine: Boolean, name: String?): String = when {
    src == Source.INTIFACE -> ui.str(R.string.intiface_controls)
    mine -> ui.str(R.string.you_control)
    src == Source.REMOTE -> ui.str(R.string.controlled_by, name ?: ui.str(R.string.who_someone))
    else -> ui.str(R.string.owner_controls)
}

/** What the toy screen drives: an own toy, or a toy in someone's room. One screen for both. */
interface Target {
    val name: String
    val on: Boolean
    /** 0..1 */
    val level: Double
    val speed: Double
    val pattern: PatternSpec?
    val presets: List<PatternSpec>
    val percent: Int
    /** Who controls it now, see [whoText]. */
    val who: String
    /** Null when the controls may be used, else why not. */
    val blocked: String?
    /** The owner's power limit for remote control, percent, null when there is none. */
    val limit: Int?
    /** The own toy (custom patterns, the button turns it on and off); null in someone's room. */
    val own: Toy?
    fun setLevel(v: Double)
    fun setSpeed(v: Double)
    fun setPattern(p: PatternSpec, restart: Boolean)
    /** Own toy: STOP (off) or turn on. Someone's toy: level 0, never their off. */
    fun stop()
}

class OwnTarget(private val ui: Ui, private val toy: Toy) : Target {
    private val s = ui.s
    override val name get() = toy.name
    override val on get() = toy.on
    override val level get() = toy.effectiveLevel
    override val speed get() = toy.speed
    override val pattern get() = toy.pattern
    override val presets get() = s.presets
    override val percent get() = toy.percent
    override val who get() = whoText(ui, toy.source, toy.source == Source.LOCAL, s.host.nameOf(toy.by))
    override val blocked get() = when {
        !toy.on -> ui.str(R.string.toy_off_help)
        s.locked(toy) -> ui.str(R.string.locked_help)
        else -> null
    }
    override val limit: Int? get() = null
    override val own get() = toy
    override fun setLevel(v: Double) = s.setLevel(toy, v)
    override fun setSpeed(v: Double) = s.setSpeed(toy, v)
    override fun setPattern(p: PatternSpec, restart: Boolean) {
        // A live tweak keeps whoever is in control in control, but it is still the owner's hand: the lock applies.
        if (s.locked(toy)) return
        val keep = !restart && toy.source != Source.INTIFACE
        s.selectPattern(toy, p, if (keep) toy.source else Source.LOCAL, restart, if (keep) toy.by else null)
    }
    override fun stop() = s.setOn(toy, !toy.on)
}

/** A toy in the joined room: shown from the owner's last state, rendered locally; changes go out as `set`. */
class RoomTarget(private val ui: Ui, info: ToyInfo) : Target {
    private val g = ui.s.guest
    private val id = info.id
    private val st = g.toyState(id)
    override val name: String = info.name.ifBlank { ui.str(R.string.toy) }
    override val on get() = st?.on != false
    override val level get() = st?.level ?: 0.0
    override val speed get() = st?.speed ?: 1.0
    override val pattern get() = st?.pattern
    override val presets get() = g.info?.presets ?: emptyList()
    override val percent get() = ((st?.render(SystemClock.elapsedRealtime()) ?: 0.0) * 100).roundToInt()
    override val who get() = whoText(ui, Source.entries.firstOrNull { it.name.lowercase() == st?.src }, st?.src == "remote" && st.by == g.id, st?.by?.let(g::nameOf))
    override val blocked get() = g.problem() ?: if (!on) ui.str(R.string.owner_off_help) else null
    override val limit = (info.cap * 100).roundToInt().takeIf { it < 100 }
    override val own: Toy? get() = null
    override fun setLevel(v: Double) = g.set(id) { put("level", r3(v)) }
    override fun setSpeed(v: Double) = g.set(id) { put("speed", r3(v)) }
    override fun setPattern(p: PatternSpec, restart: Boolean) = g.set(id) { put("pattern", p.toJson()) }
    override fun stop() = g.set(id) { put("level", 0) }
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

/** Slider fraction 0..1 to a value on a log scale [min]..[max], and back. */
fun logOf(f: Float, min: Double, max: Double) = min * (max / min).pow(f.toDouble())
fun logFrac(v: Double, min: Double, max: Double) = (ln(v.coerceIn(min, max) / min) / ln(max / min)).toFloat().coerceIn(0f, 1f)
/** Tempo 0.25x .. 4x, middle = 1x. */
fun tempoOf(f: Float) = logOf(f, 0.25, 4.0)
fun tempoFrac(speed: Double) = logFrac(speed, 0.25, 4.0)
private fun pct(f: Float) = "${(f * 100).roundToInt()}%"
private fun spd(f: Float) = "%.2fx".format(tempoOf(f))

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToyScreen(ui: Ui, t: Target, onBack: (() -> Unit)?) {
    val s = ui.s
    val set = s.settings
    val key = if (t.own != null) "own" else "peer"
    var mode by rememberSaveable { mutableIntStateOf(set.mode(key)) }
    var fall by rememberSaveable { mutableStateOf(set.fall(key)) }
    var fallSec by rememberSaveable { mutableDoubleStateOf(set.fallSeconds(key)) }
    val ok = t.blocked == null
    val power = t.level.toFloat()
    val tempo = tempoFrac(t.speed)
    val fallTo: (Double) -> Unit = { v -> t.setLevel(v) }
    val setPower = { v: Float -> t.setLevel(v.toDouble()) }
    val setTempo = { v: Float -> t.setSpeed(tempoOf(v)) }
    val powerName = stringResource(R.string.power)
    val tempoName = stringResource(R.string.tempo)
    val faster = stringResource(R.string.tempo_faster)
    val slower = stringResource(R.string.tempo_slower)
    // Wide pads: name and value on one line. Narrow vertical ones: two lines.
    val powerH = { v: Float -> "$powerName ${pct(v)}" }
    val tempoH = { v: Float -> "$tempoName ${spd(v)}" }
    val powerV = { v: Float -> "$powerName\n${pct(v)}" }
    val tempoV = { v: Float -> "$tempoName\n${spd(v)}" }

    /** A power pad stops the falling ball while held and lets it fall from where the finger left it. */
    @Composable
    fun PowerPad(m: PadMode, x: Float, y: Float, label: (Float, Float) -> String, set: (Float, Float) -> Unit, mod: Modifier,
                 actions: List<CustomAccessibilityAction> = emptyList()) =
        Pad(m, x, y, label, set, mod, ok, sinks = fall, onPress = { s.fall.cancel(t.own) }, onRelease = { rx, ry ->
            if (fall) s.fall.start((if (m == PadMode.H) rx else ry).toDouble(), fallSec, t.own, fallTo)
        }, actions = actions)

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
        BigButton(stringResource(if (turnOn) R.string.turn_on else R.string.stop), { s.fall.cancel(t.own); t.stop() }, Modifier.height(72.dp),
            danger = !turnOn, enabled = t.own != null || s.guest.problem() == null)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(t.who)
            t.limit?.let { Pill(stringResource(R.string.limit_value, it)) }
        }
        t.blocked?.let { Help(it, color = MaterialTheme.colorScheme.error) }
        Segments(stringArrayResource(R.array.modes).toList(), mode, { mode = it; set.setMode(key, it) }, ok)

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
                // Screen readers: power is the slider, tempo goes by these steps (an eighth of the range, about 1.2x).
                val tempoBy = { d: Float -> CustomAccessibilityAction(if (d > 0) faster else slower) { setTempo((tempo + d).coerceIn(0f, 1f)); true } }
                PowerPad(PadMode.XY, tempo, power, { x, y -> "${pct(y)} · ${spd(x)}" }, { x, y -> setPower(y); setTempo(x) }, Modifier.fillMaxWidth().height(340.dp),
                    listOf(tempoBy(0.125f), tempoBy(-0.125f)))
                Help(stringResource(R.string.pad_help))
            }
        }
        Segments(listOf(stringResource(R.string.steady_power), stringResource(R.string.falling_power)), if (fall) 1 else 0, { i ->
            fall = i == 1; set.setFall(key, fall)
            if (fall) s.fall.start(t.level, fallSec, t.own, fallTo) else s.fall.cancel(t.own) // a resting ball falls at once
        }, ok)
        if (fall) Tweak(stringResource(R.string.fall_time), fallSec, 1.0, 60.0, log = true, fmt = { "%.1f s".format(it) }, enabled = ok) {
            fallSec = it; set.setFallSeconds(key, it)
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
    val f = if (log) logFrac(value, min, max) else ((value - min) / (max - min)).toFloat().coerceIn(0f, 1f)
    LabeledSlider(label, fmt(value), f, { set(if (log) logOf(it, min, max) else min + it * (max - min)) }, enabled = enabled)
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
    Chips(stringArrayResource(R.array.envelopes).toList(), p.envelope.ordinal, { i -> tweak { it.copy(envelope = Swell.entries[i]) } }, enabled)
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
