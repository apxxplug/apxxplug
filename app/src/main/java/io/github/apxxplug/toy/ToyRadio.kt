package io.github.apxxplug.toy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import io.github.apxxplug.R

/**
 * Radio side. AP81 only listens (it never advertises back), so this is transmit-only.
 *
 * Smoothness: Android's minimum legacy advertising interval is 100 ms, so one set puts each frame
 * on air only 1-2 times and the toy, which scans only part of the time, misses frames and jumps.
 * We run several sets carrying the same frame (their events drift apart), and send a new frame
 * every [frameMs], sampling the wanted level at send time so no value goes stale in a queue.
 * Everything runs on the main thread.
 */
@SuppressLint("MissingPermission") // service starts only after activity got the Bluetooth permissions
class ToyRadio(
    private val appContext: Context,
    private val main: Handler,
    /** Level 0..100 the toy should have right now; polled when a frame goes out. */
    private val wanted: () -> Int,
    private val changed: () -> Unit,
) {
    private val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter

    var error: String? = null; private set
    var advertising = false; private set
    /** Measured gap between the last two frames, for the debug line. */
    var lastGapMs = 0L; private set
    /** Gap between frames. Vendor app uses ~100 ms. Calibration knob. */
    var frameMs = 80L
    /** One of AdvertisingSetParameters.TX_POWER_*. Lower it to shrink range. Restarts the sets. */
    var txPower = AdvertisingSetParameters.TX_POWER_HIGH
        set(v) {
            if (v == field) return
            field = v
            if (running) { stopSets(); poke() } // sets pick up the new power when they restart
        }

    private val sets = arrayOfNulls<AdvertisingSet>(SETS)
    private val callbacks = Array(SETS) { SetCallback(it) }
    private var pendingCallbacks = 0
    private var busySince = 0L
    private var lastSent = 0L
    private var lastLevel = -1
    private var lastChangeAt = 0L
    private var counter = 0
    private var oneShot: Int? = null // CMD_START, goes out before the next level frame
    private var running = false

    private val pumpRunnable = Runnable { pump() }

    fun start() {
        if (running) return
        running = true
        appContext.registerReceiver(stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        if (adapter?.isEnabled != true) error = appContext.getString(R.string.radio_bt_off)
        oneShot = Protocol.CMD_START // vendor sends this once when it "connects" the toy
        pump()
    }

    /** Call when the wanted level may have changed: sends now if the frame gap allows. */
    fun poke() {
        if (running) pump()
    }

    private fun pump() {
        if (!running || adapter?.isEnabled != true) return
        val now = SystemClock.elapsedRealtime()
        if (pendingCallbacks > 0 && now - busySince < 1000) return schedule(10)
        if (pendingCallbacks > 0) { // stack never answered: drop the sets, start fresh
            Log.w(TAG, "advertising callbacks timed out, restarting sets")
            stopSets()
        }
        val wait = lastSent + frameMs - now
        if (wait > 0) return schedule(wait)

        val level = wanted().coerceIn(0, 100)
        val cmd = oneShot
        // Keep re-sending a steady level for a while (toy may have missed it), then go quiet until it changes.
        val steady = level == lastLevel && cmd == null
        if (steady && now - lastChangeAt > HOLD_MS) return schedule(frameMs)
        if (!steady) lastChangeAt = now
        oneShot = null

        counter = (counter + 1) and 0xFF
        val payload = if (cmd != null) Protocol.payload(Protocol.BROADCAST, counter, cmd)
        else Protocol.vibrate(level, counter = counter)
        if (cmd == null) lastLevel = level
        lastGapMs = if (lastSent == 0L) 0 else now - lastSent
        lastSent = now
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "tx gap=${lastGapMs}ms ${cmd?.let { "cmd=0x%02X".format(it) } ?: "level=$level"}")
        transmit(AdvertiseData.Builder().addManufacturerData(Protocol.COMPANY_ID, payload).build(), now)
        schedule(frameMs)
    }

    private fun schedule(delay: Long) {
        main.removeCallbacks(pumpRunnable)
        main.postDelayed(pumpRunnable, delay)
    }

    private fun transmit(data: AdvertiseData, now: Long) {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return fail(appContext.getString(R.string.radio_no_adv))
        busySince = now
        pendingCallbacks = 0
        for (i in 0 until SETS) {
            val s = sets[i]
            try {
                if (s != null) s.setAdvertisingData(data)
                else advertiser.startAdvertisingSet(params, data, null, null, null, callbacks[i])
                pendingCallbacks++
            } catch (e: Exception) {
                fail(appContext.getString(R.string.radio_error, e.message))
            }
        }
    }

    private val params get() = AdvertisingSetParameters.Builder()
        .setLegacyMode(true)
        .setConnectable(true) // same PDU type as vendor app (ADV_IND)
        .setScannable(true)
        .setInterval(AdvertisingSetParameters.INTERVAL_MIN) // 100 ms, lowest Android allows
        .setTxPowerLevel(txPower) // default HIGH: toy sits inside a body
        .build()

    private inner class SetCallback(val index: Int) : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(s: AdvertisingSet?, txPower: Int, status: Int) {
            if (status == ADVERTISE_SUCCESS && s != null) {
                sets[index] = s
                if (index == 0) { error = null; advertising = true; changed() }
            } else if (index == 0) {
                fail(appContext.getString(R.string.radio_rejected, status)) // extra sets failing is fine, set 0 is not
            }
            done()
        }

        override fun onAdvertisingDataSet(s: AdvertisingSet?, status: Int) {
            if (status != ADVERTISE_SUCCESS) Log.w(TAG, "set $index data rejected: $status")
            done()
        }

        override fun onAdvertisingSetStopped(s: AdvertisingSet?) {
            if (sets[index] == s) sets[index] = null
        }

        private fun done() {
            if (pendingCallbacks > 0) pendingCallbacks--
        }
    }

    private fun stopSets() {
        val advertiser = adapter?.bluetoothLeAdvertiser
        for (i in 0 until SETS) {
            if (sets[i] != null) try { advertiser?.stopAdvertisingSet(callbacks[i]) } catch (_: Exception) {}
            sets[i] = null
        }
        pendingCallbacks = 0
        advertising = false
    }

    /** Bluetooth toggled: the stack drops our sets silently, start over when it is back. */
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    sets.fill(null); pendingCallbacks = 0; advertising = false
                    fail(appContext.getString(R.string.radio_bt_off))
                }
                BluetoothAdapter.STATE_ON -> {
                    error = null
                    lastLevel = -1 // force re-send of current level
                    oneShot = Protocol.CMD_START
                    changed()
                    poke()
                }
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        main.removeCallbacks(pumpRunnable)
        try { appContext.unregisterReceiver(stateReceiver) } catch (_: Exception) {}
        stopSets()
    }

    private fun fail(msg: String) {
        error = msg
        changed()
    }

    companion object {
        private const val TAG = "ApxxRadio"
        /** Parallel advertising sets with the same frame. Phones offer 10-16, system needs a few. */
        const val SETS = 3
        const val HOLD_MS = 2000L
    }
}
