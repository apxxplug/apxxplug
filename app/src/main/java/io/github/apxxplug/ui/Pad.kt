package io.github.apxxplug.ui

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** H = horizontal slider, V = vertical slider, XY = 2D pad (x = tempo, y = power). */
enum class PadMode { H, V, XY }

/**
 * Touch control: the whole area is the hitbox and the ball jumps to the finger. Shows [x], [y] from outside
 * (service or remote state) except while the finger drives it, and for a moment after, since remote state
 * lags behind the finger. With [sinks] the power axis falls on its own after release (the service does the
 * falling, so it goes on with the screen off): then the ball follows [x], [y] at once.
 * [steps] > 0 snaps H/V to that many inner stops. Without [grabAtOnce] a H pad waits to see a sideways drag or a tap,
 * so a page can still scroll over it (settings); the toy pads grab at once.
 * Accessibility: H/V and the 2D pad's y (power) are a slider; [actions] reach the 2D pad's x.
 */
@Composable
fun Pad(
    mode: PadMode, x: Float, y: Float, label: (Float, Float) -> String, onChange: (Float, Float) -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true, sinks: Boolean = false,
    onPress: () -> Unit = {}, onRelease: (Float, Float) -> Unit = { _, _ -> },
    steps: Int = 0, grabAtOnce: Boolean = true, actions: List<CustomAccessibilityAction> = emptyList(),
) {
    var held by remember { mutableStateOf(false) }
    var quietUntil by remember { mutableLongStateOf(0L) }
    var hx by remember { mutableFloatStateOf(x) }
    var hy by remember { mutableFloatStateOf(y) }
    val own = held || SystemClock.uptimeMillis() < quietUntil
    val vx = if (own) hx else x
    val vy = if (own) hy else y
    val text = label(vx, vy)

    val view = LocalView.current
    val change by rememberUpdatedState(onChange)
    val press by rememberUpdatedState(onPress)
    val release by rememberUpdatedState(onRelease)
    val active by rememberUpdatedState(enabled)
    val falls by rememberUpdatedState(sinks)
    val start by rememberUpdatedState(Offset(x, y))

    val c = MaterialTheme.colorScheme
    val track = c.surfaceContainerHighest
    // Disabled colors are made opaque over the track: a see-through ball would show the fill edge through it.
    val accent = if (enabled) c.primary else c.onSurface.copy(alpha = 0.38f).compositeOver(track)
    val fill = if (enabled) c.primary.copy(alpha = 0.3f).compositeOver(track) else c.onSurface.copy(alpha = 0.12f).compositeOver(track)
    val ink = if (enabled) c.onSurface else c.onSurface.copy(alpha = 0.38f)
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.bodyLarge

    val axis = if (mode == PadMode.H) vx else vy
    fun snap(v: Float) = if (steps > 0) (v * (steps + 1)).roundToInt() / (steps + 1f) else v
    /** Ball radius: half the track's thickness, a fixed size on the 2D pad. */
    fun radius(w: Float, h: Float, density: Float) = when (mode) { PadMode.H -> h / 2; PadMode.V -> w / 2; PadMode.XY -> 28 * density }
    Canvas(modifier.semantics {
        contentDescription = text
        progressBarRangeInfo = ProgressBarRangeInfo(axis, 0f..1f, steps)
        if (enabled) {
            setProgress { raw ->
                val v = snap(raw)
                press() // a power pad: stop the falling ball first, like a finger
                if (mode == PadMode.H) change(v, vy) else change(vx, v); true
            }
            customActions = actions
        }
    }.pointerInput(mode, steps, grabAtOnce) {
        fun move(p: Offset) {
            val r = radius(size.width.toFloat(), size.height.toFloat(), density)
            val nx = snap(((p.x - r) / (size.width - 2 * r)).coerceIn(0f, 1f))
            val ny = snap((1 - (p.y - r) / (size.height - 2 * r)).coerceIn(0f, 1f))
            val ticks = if (steps > 0) steps + 1 else 10 // a tick per stop, or per 10 %
            val before = ((if (mode == PadMode.H) hx else hy) * ticks).roundToInt()
            if (mode != PadMode.V) hx = nx
            if (mode != PadMode.H) hy = ny
            if (((if (mode == PadMode.H) hx else hy) * ticks).roundToInt() != before) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            change(hx, hy)
        }
        awaitEachGesture {
            val down = awaitFirstDown()
            if (!active) return@awaitEachGesture // locked: let the page scroll
            var tap = false
            if (!grabAtOnce && mode == PadMode.H) {
                // Up before the slop = tap: jump there. Sideways = drag. Up or down = the page scrolls.
                while (true) {
                    val e = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    if (e.isConsumed) return@awaitEachGesture
                    if (!e.pressed) { tap = true; break }
                    val d = e.position - down.position
                    if (abs(d.y) > viewConfiguration.touchSlop) return@awaitEachGesture
                    if (abs(d.x) > viewConfiguration.touchSlop) { e.consume(); break }
                }
            } else down.consume()
            hx = start.x; hy = start.y
            held = true
            press()
            move(down.position)
            while (!tap) {
                val e = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!e.pressed) break
                e.consume()
                move(e.position)
            }
            held = false
            if (!falls) quietUntil = SystemClock.uptimeMillis() + 700
            release(hx, hy)
        }
    }) {
        val w = size.width; val h = size.height
        val r = radius(w, h, density)
        val corner = CornerRadius(if (mode == PadMode.XY) 24.dp.toPx() else min(w, h) / 2)
        drawRoundRect(track, cornerRadius = corner)
        val cx = if (mode == PadMode.V) w / 2 else r + vx * (w - 2 * r)
        val cy = if (mode == PadMode.H) h / 2 else h - r - vy * (h - 2 * r)
        // Fill and glow stay inside the track shape.
        val shape = Path().apply { addRoundRect(RoundRect(0f, 0f, w, h, corner)) }
        clipPath(shape) {
            val line = 2.dp.toPx()
            when (mode) {
                PadMode.XY -> { drawRect(fill, Offset(cx - line / 2, 0f), Size(line, h)); drawRect(fill, Offset(0f, cy - line / 2), Size(w, line)) }
                PadMode.H -> drawRect(fill, size = Size(cx, h))
                PadMode.V -> drawRect(fill, Offset(0f, cy), Size(w, h - cy))
            }
            if (held) drawCircle(accent.copy(alpha = 0.25f), r * 1.6f, Offset(cx, cy))
        }
        // Label sits on the side away from the ball, so the finger and the ball never hide it.
        // Vertical: the narrow track gets name and value on two centered lines.
        val t = if (mode == PadMode.V) measurer.measure(text, style.copy(color = ink, textAlign = TextAlign.Center), constraints = Constraints.fixedWidth(w.toInt()))
        else measurer.measure(text, style.copy(color = ink))
        val m = 20.dp.toPx()
        val at = when (mode) {
            PadMode.V -> Offset(0f, if (cy > h / 2) m else h - m - t.size.height)
            PadMode.H -> Offset(if (cx > w / 2) m else w - m - t.size.width, (h - t.size.height) / 2)
            PadMode.XY -> Offset(m, if (cy > h / 2) m else h - m - t.size.height)
        }
        drawText(t, topLeft = at)
        drawCircle(accent, r, Offset(cx, cy))
    }
}
