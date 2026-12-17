package io.github.apxxplug.toy

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import io.github.apxxplug.R
import kotlin.math.roundToInt

/**
 * AP81 driver. The toy only listens (it never advertises back), so this is transmit-only.
 *
 * Android's minimum legacy advertising interval is 100 ms, so each frame goes on air only 1-2 times
 * and the toy, which scans only part of the time, may skip one; [SETS] parallel sets cut that.
 * Skipping is fine, going back is not (see [transmit]). We send a new frame every [FRAME_MS], sampling the wanted level at send time so no
 * value goes stale in a queue.
 * Everything runs on the main thread.
 */
@SuppressLint("MissingPermission") // nothing is sent before [permitted]
class ToyRadio(
    private val appContext: Context,
    private val main: Handler,
    /** Output 0..1 the toy should have right now; polled when a frame goes out. */
    private val wanted: () -> Double,
    private val changed: () -> Unit,
    /** Bluetooth went off while the toy may have been running. */
    private val btOff: () -> Unit,
    /** The toy's start threshold, [Toy.floor]. */
    private val floor: () -> Int,
) {
    private val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter

    /** Android 12+ asks the user for Bluetooth; without it the app still controls others, its own toy just gets nothing. */
    private var permitted = permitted()
    private var failed: String? = null
    /** Why the toy gets nothing, null when fine. */
    val error get() = if (!permitted) appContext.getString(R.string.radio_no_permission) else failed
    private var advertising = false
    /** Sending to the toy right now. */
    val active get() = advertising
    /** Since when a "0" frame is fully on air, 0 = not yet (or a level went out after it). */
    private var zeroOnAirSince = 0L
    val bluetoothOn get() = permitted && adapter?.isEnabled == true
    /** One of AdvertisingSetParameters.TX_POWER_*. Lower it to shrink range. Restarts the sets. */
    var txPower = AdvertisingSetParameters.TX_POWER_HIGH
        set(v) {
            if (v == field) return
            field = v
            if (running) { stopSets(); poke() } // sets pick up the new power when they restart
        }

    /** The steps of one frame, see [transmit]. */
    private enum class Step { IDLE, PAUSE, WRITE, RESUME }

    private val sets = arrayOfNulls<AdvertisingSet>(SETS)
    /** Bumped when all sets are dropped; callbacks of an older generation are ignored. */
    private var gen = 0
    private var callbacks = Array(SETS) { SetCallback(it, gen) }
    private val starting = BooleanArray(SETS)
    private var lastStartAt = 0L
    private var pendingCallbacks = 0
    private var busySince = 0L
    private var lastSent = 0L
    private var lastLevel = -1
    private var lastChangeAt = 0L
    private var counter = 0
    private var oneShot: Int? = null // CMD_START, goes out before the next level frame
    private var running = false
    /** A steady "0" was on air long enough: sets stopped, no pump, until the level changes (battery: the toy may sit on 0 for hours). */
    private var parked = false

    private val pumpRunnable = Runnable { pump() }
    private var offAt = 0L

    /** On: send the wanted level. Off: make sure 0 arrived, then go quiet. */
    fun setOn(on: Boolean) {
        main.removeCallbacks(goQuiet)
        if (!on) { offAt = SystemClock.elapsedRealtime(); goQuiet.run(); return }
        if (running) return
        running = true
        oneShot = Protocol.CMD_START // vendor sends this once when it "connects" the toy
        pump()
    }

    /**
     * Off: the wanted level is 0 now. Advertising stops once "0" has been on air for a few frames (the toy may
     * miss one), or after 2 s whatever happens: the toy keeps its last level, so it must not stop on a running one.
     */
    private val goQuiet: Runnable = Runnable {
        if (!running) return@Runnable
        val now = SystemClock.elapsedRealtime()
        if (adapter?.isEnabled == true && sets.any { it != null } && (zeroOnAirSince == 0L || now - zeroOnAirSince < 300) && now - offAt < 2000) {
            poke(); main.postDelayed(goQuiet, 50); return@Runnable
        }
        running = false
        main.removeCallbacks(pumpRunnable)
        stopSets()
        changed()
    }

    private fun permitted() = Build.VERSION.SDK_INT < 31 ||
        appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED

    /** The user may have granted or taken back the Bluetooth permission. */
    fun recheck() {
        val p = permitted()
        if (p == permitted) return
        permitted = p
        failed = null
        changed()
        poke()
    }

    /** Call when the wanted level may have changed: sends now if the frame gap allows. */
    fun poke() {
        if (running) pump()
    }

    private fun pump() {
        if (!running || !bluetoothOn) return
        val now = SystemClock.elapsedRealtime()
        if (pendingCallbacks > 0 && now - busySince < 1000) return schedule(10)
        if (pendingCallbacks > 0) { // stack never answered: drop the sets, start fresh
            Log.w(TAG, "advertising callbacks timed out, restarting sets")
            stopSets()
        }
        val wait = lastSent + FRAME_MS - now
        if (wait > 0) return schedule(wait)

        val level = scale((wanted().coerceIn(0.0, 1.0) * 100).roundToInt(), floor())
        val cmd = oneShot
        // Keep re-sending a steady level for a while (toy may have missed it), then go quiet until it changes.
        val steady = level == lastLevel && cmd == null
        if (steady && parked) return // the next change pokes us
        // Quiet only while some set is on air; with none, keep going so transmit() retries starting them.
        if (steady && now - lastChangeAt > HOLD_MS && sets.any { it != null }) {
            // "0" fully on air for the whole hold: the toy has it, nothing left to repeat. A new level restarts the sets.
            if (level == 0 && zeroOnAirSince > 0) { parked = true; stopSets(); return }
            return schedule(FRAME_MS)
        }
        parked = false
        if (!steady) lastChangeAt = now
        oneShot = null

        counter = (counter + 1) and 0xFF
        val payload = if (cmd != null) Protocol.payload(Protocol.BROADCAST, counter, cmd)
        else Protocol.vibrate(level, counter)
        if (cmd == null) { lastLevel = level; if (level != 0) zeroOnAirSince = 0 }
        val gap = if (lastSent == 0L) 0 else now - lastSent
        lastSent = now
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "tx gap=${gap}ms ${cmd?.let { "cmd=0x%02X".format(it) } ?: "level=$level"}")
        transmit(AdvertiseData.Builder().addManufacturerData(Protocol.COMPANY_ID, payload).build(), now)
        schedule(FRAME_MS)
    }

    private fun schedule(delay: Long) {
        main.removeCallbacks(pumpRunnable)
        main.postDelayed(pumpRunnable, delay)
    }

    /**
     * The toy takes any counter that differs from the last one, older ones too, so two different frames
     * must never be on air at once. Sets update one by one, so each frame goes in three steps:
     * pause every set, write the frame, resume. A resumed set sends its first packet at once, so every
     * frame gets one packet per set right away instead of waiting up to a full interval.
     * Each step starts when the previous step's callbacks are back.
     */
    private fun transmit(data: AdvertiseData, now: Long) {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return fail(appContext.getString(R.string.radio_no_adv))
        busySince = now
        pendingCallbacks = 0
        frame = data
        rejected.clear()
        live = sets.filterNotNull()
        // Missing sets (first frame, failed or dropped by the stack) start in the write step, with the new frame.
        // Retried every few seconds only: a phone out of sets would otherwise fail on every frame.
        missing = if (lastStartAt == 0L || now - lastStartAt > RETRY_MS) (0 until SETS).filter { sets[it] == null && !starting[it] } else emptyList()
        if (missing.isNotEmpty()) lastStartAt = now
        this.advertiser = advertiser
        step = Step.PAUSE
        next()
    }

    private var frame: AdvertiseData? = null
    private var live = emptyList<AdvertisingSet>()
    private var missing = emptyList<Int>()
    private val rejected = mutableSetOf<AdvertisingSet>()
    private var advertiser: BluetoothLeAdvertiser? = null
    private var step = Step.IDLE

    /** Runs the next step of [transmit]; skips steps with nothing to do. */
    private fun next() {
        while (pendingCallbacks == 0 && step != Step.IDLE) {
            when (step) {
                Step.PAUSE -> { step = Step.WRITE; live.forEach { s -> call { s.enableAdvertising(false, 0, 0) } } }
                Step.WRITE -> {
                    step = Step.RESUME
                    live.forEach { s -> call { s.setAdvertisingData(frame) } }
                    missing.forEach { i -> call { advertiser?.startAdvertisingSet(params, frame, null, null, null, callbacks[i]); starting[i] = true } }
                }
                Step.RESUME -> { step = Step.IDLE; live.filter { it !in rejected }.forEach { s -> call { s.enableAdvertising(true, 0, 0) } } }
                Step.IDLE -> {}
            }
        }
        if (step == Step.IDLE && pendingCallbacks == 0 && lastLevel == 0 && zeroOnAirSince == 0L && sets.any { it != null })
            zeroOnAirSince = SystemClock.elapsedRealtime()
        if (step == Step.IDLE && pendingCallbacks == 0 && Log.isLoggable(TAG, Log.DEBUG))
            Log.d(TAG, "frame on ${sets.count { it != null }} sets after ${SystemClock.elapsedRealtime() - busySince}ms")
    }

    private inline fun call(block: () -> Unit) {
        try {
            block()
            pendingCallbacks++
        } catch (e: Exception) {
            fail(appContext.getString(R.string.radio_error, e.message))
        }
    }

    private val params get() = AdvertisingSetParameters.Builder()
        .setLegacyMode(true)
        .setConnectable(true) // same PDU type as vendor app (ADV_IND)
        .setScannable(true)
        .setInterval(AdvertisingSetParameters.INTERVAL_MIN) // 100 ms, lowest Android allows
        .setTxPowerLevel(txPower) // default HIGH: toy sits inside a body
        .build()

    private inner class SetCallback(val index: Int, val gen: Int) : AdvertisingSetCallback() {
        private val stale get() = gen != this@ToyRadio.gen

        override fun onAdvertisingSetStarted(s: AdvertisingSet?, txPower: Int, status: Int) {
            if (stale || !running) { // started after we dropped the sets: stop it, or it keeps sending its frame
                if (s != null) try { adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(this) } catch (_: Exception) {}
                return
            }
            starting[index] = false
            if (status == ADVERTISE_SUCCESS && s != null) {
                sets[index] = s
                lastLevel = -1 // a set that was missing: make sure the current level goes out again
                if (!advertising) { failed = null; advertising = true; changed() }
            } else if (sets.all { it == null }) {
                fail(appContext.getString(R.string.radio_rejected, status)) // extra sets failing is fine, all failing is not
            }
            done()
        }

        override fun onAdvertisingDataSet(s: AdvertisingSet?, status: Int) {
            if (status != ADVERTISE_SUCCESS) {
                Log.w(TAG, "set $index data rejected: $status")
                s?.let { rejected += it } // still holds the old frame: keep it paused
            }
            done()
        }

        override fun onAdvertisingEnabled(s: AdvertisingSet?, enable: Boolean, status: Int) {
            if (status != ADVERTISE_SUCCESS) Log.w(TAG, "set $index enable=$enable rejected: $status")
            done()
        }

        override fun onAdvertisingSetStopped(s: AdvertisingSet?) {
            if (!stale && sets[index] == s) sets[index] = null
        }

        private fun done() {
            if (stale) return
            if (pendingCallbacks > 0) pendingCallbacks--
            next()
        }
    }

    private fun stopSets() {
        val advertiser = adapter?.bluetoothLeAdvertiser
        for (i in 0 until SETS) {
            if (sets[i] != null) try { advertiser?.stopAdvertisingSet(callbacks[i]) } catch (_: Exception) {}
        }
        dropSets()
    }

    /** Forget all sets; late callbacks of the old ones are ignored (or stop their set). */
    private fun dropSets() {
        sets.fill(null)
        starting.fill(false)
        gen++
        callbacks = Array(SETS) { SetCallback(it, gen) }
        pendingCallbacks = 0
        lastStartAt = 0
        step = Step.IDLE
        advertising = false
    }

    /**
     * Emergency "0" (Bluetooth going off, app crashing): no time for the three steps. Pause the extra sets,
     * then write and resume the first one. The stack should run these in order, so the old frame stays off
     * air; not verified on hardware. Best effort, whatever the stack still sends.
     */
    fun sendZeroNow() {
        val live = sets.filterNotNull()
        if (live.isEmpty()) return
        counter = (counter + 1) and 0xFF
        val zero = AdvertiseData.Builder().addManufacturerData(Protocol.COMPANY_ID, Protocol.vibrate(0, counter)).build()
        try {
            live.drop(1).forEach { it.enableAdvertising(false, 0, 0) }
            live[0].setAdvertisingData(zero)
            live[0].enableAdvertising(true, 0, 0) // it may be paused mid-frame
        } catch (_: Exception) {}
        lastLevel = 0
    }

    /** Bluetooth toggled: the stack drops our sets silently, start over when it is back. */
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    if (lastLevel != 0) sendZeroNow()
                    dropSets()
                    fail(appContext.getString(R.string.radio_bt_off))
                    btOff()
                }
                BluetoothAdapter.STATE_ON -> {
                    failed = null
                    // Force re-send of the current level: the toy may have missed the emergency "0" at switch-off.
                    lastLevel = -1
                    oneShot = Protocol.CMD_START
                    changed()
                    poke()
                }
            }
        }
    }

    init { // after stateReceiver: it must exist before it is registered
        appContext.registerReceiver(stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        if (adapter?.isEnabled != true) failed = appContext.getString(R.string.radio_bt_off)
    }

    /** Service ends: 0 out, everything released. */
    fun release() {
        try { appContext.unregisterReceiver(stateReceiver) } catch (_: Exception) {}
        main.removeCallbacks(goQuiet)
        if (!running) return
        running = false
        main.removeCallbacks(pumpRunnable)
        // Still running: put "0" on air and give it a moment before the sets go (the toy keeps its last level).
        if (lastLevel != 0 && sets.any { it != null }) { sendZeroNow(); main.postDelayed({ stopSets() }, 500) }
        else stopSets()
    }

    private fun fail(msg: String) {
        failed = msg
        changed()
    }

    companion object {
        private const val TAG = "ApxxRadio"
        /**
         * Parallel advertising sets with the same frame: more packets on air, so the toy, which scans only
         * part of the time, misses fewer frames (one set skips visibly on AP81). See [transmit] for how
         * they stay in step. Phones offer 10-16, system needs a few.
         */
        const val SETS = 3
        /**
         * Gap between frames. Tuned on AP81 against Android's fixed 100 ms advertising interval: below the
         * interval every frame gets exactly the fresh packets of the resume step; 100 ms and up mixes in
         * late repeats of the old frame, under ~70 ms the switch steps (~25 ms) eat the airtime.
         */
        const val FRAME_MS = 80L
        const val HOLD_MS = 2000L
        const val RETRY_MS = 3000L

        /** 0 stays off; 1..100 spread over floor..100 so the whole slider is usable. */
        fun scale(level: Int, floor: Int): Int =
            if (level <= 0) 0 else floor + ((100 - floor) * level.coerceAtMost(100) + 50) / 100
    }
}
