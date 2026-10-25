package org.circa.watchlink

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log

/**
 * Heart rate (type 21, on demand, reference-counted by reason) and the step counter (always on).
 *
 * The HR sensor comes in two variants on the watch: the plain one and a wake-up one (`HeartRate (wake-up)`), whose
 * events wake the AP from suspend. While every active reason is in [wakeUpReasons] (the 5-minute sample window,
 * which runs with the screen off) the wake-up variant is registered, so the sensor hub wakes the CPU when a reading
 * is ready and nothing has to hold a wakelock while the PPG measures. Any other reason (screen on, realtime) keeps
 * the AP awake anyway and uses the plain variant. A switch registers the new variant before releasing the old one
 * so the PPG stays on. Without a wake-up variant (or if registering it fails) the plain one is used for everything
 * and [hrWakeUp] stays false, so the caller holds its own wakelock.
 *
 * Every HR event passes [HrGate] first: the cached last event that Android replays to a new listener is dropped,
 * so only readings measured after the sensor was turned on reach the sinks.
 */
internal class Sensors(
    private val sm: SensorManager,
    private val h: Handler,
    private val sink: HrSink,
    /** Cumulative step-counter value on every event (the step sensor is registered anyway). */
    private val stepSink: (Long) -> Unit = {},
    /** elapsedRealtime of every HR event whose accuracy is SENSOR_STATUS_NO_CONTACT (off the wrist). */
    private val noContactSink: (Long) -> Unit = {},
    /** Reasons that may use the wake-up HR variant (they run with the screen off and hold no wakelock). */
    private val wakeUpReasons: Set<String> = emptySet(),
) : SensorEventListener {

    fun interface HrSink {
        /** One fresh valid reading; [eventMs] is when it was measured (elapsedRealtime ms, from the event). */
        fun onHr(bpm: Int, accuracy: Int, eventMs: Long)
    }

    private val hrSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_HEART_RATE)
    private val hrWakeSensor: Sensor? =
        sm.getDefaultSensor(Sensor.TYPE_HEART_RATE, true)?.takeIf { it.isWakeUpSensor }
    private var hrWakeFailed = false
    private var hrReg: Sensor? = null      // the variant registered now, null = off
    private val gate = HrGate()
    private val stepSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
    private val hrReasons = HashSet<String>()
    private var stepOn = false
    private var lastBpm = 0
    private var lastAcc = Int.MIN_VALUE
    private var lastHrAt = 0L            // elapsedRealtime of the last valid reading
    private var hrEvents = 0L
    private var lastHrLogAt = 0L
    private var stepTotal = -1L

    init {
        Log.i(TAG, "sensors: heartRate=" + (hrSensor?.name ?: "none")
                + " heartRateWakeUp=" + (hrWakeSensor?.name ?: "none")
                + " stepCounter=" + (stepSensor?.name ?: "none"))
    }

    fun startSteps() {
        if (stepOn || stepSensor == null) return
        stepOn = sm.registerListener(this, stepSensor, SensorManager.SENSOR_DELAY_NORMAL, h)
        Log.i(TAG, "step counter register -> $stepOn")
    }

    fun wantHr(reason: String, on: Boolean) {
        val changed = if (on) hrReasons.add(reason) else hrReasons.remove(reason)
        if (!changed) return
        syncHr()
    }

    /** Register the variant the current reasons call for (see the class comment), or release the sensor. */
    private fun syncHr() {
        val old = hrReg
        if (hrReasons.isEmpty()) {
            if (old != null) {
                sm.unregisterListener(this, old)
                hrReg = null
                Log.i(TAG, "HR sensor released (events=$hrEvents)")
            }
            return
        }
        val wake = hrWakeSensor != null && !hrWakeFailed && wakeUpReasons.containsAll(hrReasons)
        var target = (if (wake) hrWakeSensor else hrSensor) ?: return
        if (target === old) {
            Log.i(TAG, "HR reasons now $hrReasons (sensor on, ${variant()})")
            return
        }
        if (old == null) {
            gate.sensorOn(SystemClock.elapsedRealtimeNanos())
            hrEvents = 0
        }
        var ok = register(target)
        if (!ok && target === hrWakeSensor && hrSensor != null && hrSensor !== old) {
            hrWakeFailed = true
            Log.i(TAG, "HR wake-up sensor register failed; using the plain sensor")
            target = hrSensor
            ok = register(target)
        }
        if (ok) {
            hrReg = target
            if (old != null) sm.unregisterListener(this, old)
        }
        Log.i(TAG, "HR sensor register ($hrReasons, ${variant()}) -> $ok")
    }

    /** maxReportLatency 0: no batching, a wake-up event wakes the AP as soon as the hub has it. */
    private fun register(s: Sensor): Boolean =
        sm.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL, HR_MAX_REPORT_LATENCY_US, h)

    fun hrOn(): Boolean = hrReg != null

    /** True while the wake-up variant is registered: its events wake the AP, so no wakelock is needed to wait. */
    fun hrWakeUp(): Boolean = hrReg != null && hrReg === hrWakeSensor

    /** "wake", "plain" or "off", for the per-window log. */
    fun variant(): String = when {
        hrReg == null -> "off"
        hrReg === hrWakeSensor -> "wake"
        else -> "plain"
    }

    /** Replayed / out-of-order HR events dropped since the last [resetHrStats], and the oldest one's age in ms. */
    fun hrDropped(): Int = gate.dropped()

    fun hrDroppedOldestMs(): Long = gate.oldestDroppedAgeMs()

    fun resetHrStats() = gate.resetStats()

    fun stopAll() {
        sm.unregisterListener(this)
        if (hrReg != null) Log.i(TAG, "HR sensor released (stopAll)")
        hrReg = null
        stepOn = false
        hrReasons.clear()
    }

    /** Latest valid bpm if younger than maxAgeMs, else 0 (GB: 0 = no reading). */
    fun latestHr(maxAgeMs: Long): Int {
        if (lastHrAt == 0L || SystemClock.elapsedRealtime() - lastHrAt > maxAgeMs) return 0
        return lastBpm
    }

    fun lastAccuracy(): Int = lastAcc

    /** Cumulative steps since boot, or -1 if unknown. */
    fun stepTotal(): Long = stepTotal

    override fun onSensorChanged(e: SensorEvent) {
        val type = e.sensor.type
        if (type == Sensor.TYPE_HEART_RATE) {
            // The replayed cached event (and a duplicate across a variant switch) never counts as a reading.
            if (!gate.accept(e.timestamp, SystemClock.elapsedRealtimeNanos())) return
            hrEvents++
            val bpm = Math.round(e.values[0])
            lastAcc = e.accuracy
            val now = SystemClock.elapsedRealtime()
            val valid = bpm > 0 && e.accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_LOW
            if (valid) {
                lastBpm = bpm
                lastHrAt = now
                sink.onHr(bpm, e.accuracy, e.timestamp / 1_000_000L)
            } else if (e.accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT) {
                // Off the wrist the PPG emits only `bpm=0 acc=-1 valid=false`; the window needs this to end early.
                noContactSink(now)
            }
            if (hrEvents == 1L || now - lastHrLogAt > 30_000) {
                lastHrLogAt = now
                Log.d(TAG, "HR event bpm=$bpm acc=${e.accuracy} valid=$valid n=$hrEvents")
            }
        } else if (type == Sensor.TYPE_STEP_COUNTER) {
            val v = e.values[0].toLong()
            if (stepTotal < 0) Log.d(TAG, "step counter first value $v")
            stepTotal = v
            stepSink(v)
        }
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

    companion object {
        const val TAG = "WatchLink"

        /** HR registrations do not batch: the first fresh reading is delivered (and wakes the AP) at once. */
        const val HR_MAX_REPORT_LATENCY_US = 0
    }
}
