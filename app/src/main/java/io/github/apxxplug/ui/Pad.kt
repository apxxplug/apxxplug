package io.github.apxxplug.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * Touch control: horizontal slider (H), vertical slider (V) or 2D pad (XY, x = tempo, y = power).
 * The whole area is the hitbox and the ball jumps to the finger. The power axis can sink on its own
 * after release (Lovense-style ball): [fallPerSec] = 0 keeps it where it was left.
 */
@SuppressLint("ViewConstructor")
class Pad(context: Context, private val mode: Int, private val label: (Float, Float) -> String) : View(context) {
    companion object { const val H = 0; const val V = 1; const val XY = 2 }

    var vx = 0f; private set
    var vy = 0f; private set
    var onChange: ((Float, Float) -> Unit)? = null
    /** Sink speed of the power axis after release, 0 = the ball stays. Turning it on sinks a resting ball at once. */
    var fallPerSec = 0f
        set(v) {
            val turnedOn = v > 0 && field == 0f
            field = v
            if (v == 0f) falling = false else if (turnedOn) startFall()
        }

    private var held = false
    private var falling = false
    private var quietUntil = 0L
    private var lastFrame = 0L
    private val d = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2B2630.toInt() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55EC407A }
    private val ball = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEC407A.toInt() }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40EC407A }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF3EEF5.toInt(); textSize = 15 * d }
    private val rect = RectF()
    private val path = Path()

    private val power get() = if (mode == H) vx else vy

    /** Value from outside (service or remote state). Ignored while the finger or the fall drives it. */
    fun show(nx: Float, ny: Float) {
        if (held || falling || SystemClock.uptimeMillis() < quietUntil) return
        if (nx == vx && ny == vy) return
        vx = nx; vy = ny
        contentDescription = label(vx, vy)
        invalidate()
    }

    private fun radius() = when (mode) {
        H -> height / 2f
        V -> width / 2f
        else -> 28 * d
    }

    /** STOP: the ball must not keep sinking and re-send levels after it. */
    fun cancelFall() {
        falling = false
        quietUntil = 0
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent.requestDisallowInterceptTouchEvent(true); held = true; falling = false }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                held = false
                quietUntil = SystemClock.uptimeMillis() + 700 // remote state lags behind the finger
                if (fallPerSec > 0) startFall()
                if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
                invalidate()
                return true
            }
        }
        val r = radius()
        val nx = ((e.x - r) / (width - 2 * r)).coerceIn(0f, 1f)
        val ny = (1 - (e.y - r) / (height - 2 * r)).coerceIn(0f, 1f)
        set(if (mode == V) vx else nx, if (mode == H) vy else ny, haptic = true)
        return true
    }

    override fun performClick() = super.performClick()

    private fun set(nx: Float, ny: Float, haptic: Boolean) {
        val before = (power * 10).toInt()
        vx = nx; vy = ny
        if (haptic && (power * 10).toInt() != before) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        contentDescription = label(vx, vy)
        onChange?.invoke(vx, vy)
        invalidate()
    }

    private fun startFall() {
        if (held || falling || power <= 0f || !isShown) return
        falling = true
        lastFrame = SystemClock.uptimeMillis()
        postOnAnimation(fall)
    }

    private val fall = object : Runnable {
        override fun run() {
            if (!falling) return
            val now = SystemClock.uptimeMillis()
            val p = (power - fallPerSec * (now - lastFrame) / 1000f).coerceAtLeast(0f)
            lastFrame = now
            if (mode == H) set(p, vy, false) else set(vx, p, false)
            if (p > 0) postOnAnimation(this) else { falling = false; quietUntil = now + 700 }
        }
    }

    override fun onDetachedFromWindow() {
        falling = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val r = radius()
        val corner = if (mode == XY) 22 * d else min(w, h) / 2
        rect.set(0f, 0f, w, h); c.drawRoundRect(rect, corner, corner, track)
        val cx = if (mode == V) w / 2 else r + vx * (w - 2 * r)
        val cy = if (mode == H) h / 2 else h - r - vy * (h - 2 * r)
        // Fill and glow stay inside the track shape: no odd caps at 0, no square-clipped glow.
        path.rewind(); path.addRoundRect(rect, corner, corner, Path.Direction.CW)
        c.save(); c.clipPath(path)
        when (mode) {
            XY -> { c.drawRect(cx - d, 0f, cx + d, h, fill); c.drawRect(0f, cy - d, w, cy + d, fill) } // crosshair
            H -> c.drawRect(0f, 0f, cx, h, fill)
            else -> c.drawRect(0f, cy, w, h, fill)
        }
        if (held || falling) c.drawCircle(cx, cy, r * 1.6f, halo)
        c.restore()
        val t = label(vx, vy)
        // Label sits on the side away from the ball, so the finger and the ball never hide it.
        when (mode) {
            V -> { ink.textAlign = Paint.Align.CENTER; c.drawText(t, w / 2, (if (cy > h / 2) r else h - r) + 5 * d, ink) }
            H -> {
                val left = cx > w / 2
                ink.textAlign = if (left) Paint.Align.LEFT else Paint.Align.RIGHT
                c.drawText(t, if (left) 20 * d else w - 20 * d, h / 2 + 5 * d, ink)
            }
            else -> { ink.textAlign = Paint.Align.LEFT; c.drawText(t, 16 * d, if (cy > h / 2) 28 * d else h - 16 * d, ink) }
        }
        c.drawCircle(cx, cy, r, ball)
    }
}
