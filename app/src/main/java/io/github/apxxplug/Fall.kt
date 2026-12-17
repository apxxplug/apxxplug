package io.github.apxxplug

import android.os.Handler
import android.os.SystemClock
import io.github.apxxplug.toy.Toy

/** The sinking ball: a level that falls to 0 on its own. In the service, not the UI, so it goes on with the screen off. */
class Fall(private val main: Handler) {
    private var set: ((Double) -> Unit)? = null
    /** Own toy the ball drives, null for a toy in someone else's room. */
    var toy: Toy? = null; private set
    private var value = 0.0
    private var perSecond = 0.0
    private var at = 0L
    private val step = object : Runnable {
        override fun run() {
            val s = set ?: return
            val now = SystemClock.elapsedRealtime()
            value = (value - perSecond * (now - at) / 1000.0).coerceAtLeast(0.0)
            at = now
            s(value)
            if (value > 0) main.postDelayed(this, 50) else set = null
        }
    }

    /** Level sinks from [from] (0..1) to 0 in [seconds], sent through [set] (own [toy], or one in a joined room). */
    fun start(from: Double, seconds: Double, toy: Toy?, set: (Double) -> Unit) {
        end()
        if (from <= 0 || seconds <= 0) return
        this.toy = toy
        this.set = set; value = from; perSecond = 1 / seconds
        at = SystemClock.elapsedRealtime()
        main.postDelayed(step, 50)
    }

    fun end() {
        set = null
        toy = null
        main.removeCallbacks(step)
    }

    /** Stops the ball only if it drives [toy] (null = a toy in someone else's room). */
    fun cancel(toy: Toy?) { if (set != null && this.toy === toy) end() }
}
