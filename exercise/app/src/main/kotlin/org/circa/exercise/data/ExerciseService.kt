package org.circa.exercise.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.circa.exercise.model.ActivityType
import org.circa.exercise.model.AutoInterval
import org.circa.exercise.model.AutoParams
import org.circa.exercise.model.AutoRules
import org.circa.exercise.model.Badges
import org.circa.exercise.model.Batching
import org.circa.exercise.model.Geo
import org.circa.exercise.model.Phase
import org.circa.exercise.model.Sample
import org.circa.exercise.model.Summary
import org.circa.exercise.model.Workout
import java.time.Year
import java.time.ZoneId
import java.util.concurrent.Executors

/**
 * The recording foreground service (types health | location). Owns the sensors (TYPE_HEART_RATE, TYPE_STEP_COUNTER,
 * GPS_PROVIDER at 1 s for a workout with [Workout.gps]) and the ongoing notification. All [Workout] mutation happens
 * on the main thread; disk writes go to a single background thread.
 *
 * No wake lock for the workout (battery, 2026-10). Every reading is buffered as a timestamped [Sample] and
 * [Workout.advance] replays them second by second, so it does not matter when they arrive:
 * - **Looking** (the app is visible and the screen interactive): sensors and GPS deliver at once and a 1 s ticker
 *   catches up, so the live screen is current.
 * - **Not looking**: no ticker. The sensors batch (maxReportLatency [Batching.LATENCY_MS]; the wake-up variant when
 *   there is one) and so does GNSS (max update delay, same value). A heartbeat alarm every [Batching.LATENCY_MS]
 *   ([HeartbeatReceiver], allow-while-idle) takes a short timed wake lock, flushes the sensor and GNSS buffers,
 *   catches up (zone buzz, auto keep / rest end), writes to disk and lets the CPU sleep again.
 *
 * Survives the process dying: START_STICKY, and every start (including the sticky restart with a null intent)
 * restores `active/state.json` when no workout is in memory.
 */
class ExerciseService : Service(), SensorEventListener2, LocationListener {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var storage: Storage
    private var workout: Workout? = null
    private val rows = ArrayList<String>()
    /** Readings not yet replayed into the workout (main thread only). */
    private val samples = ArrayList<Sample>()
    private var lastFlush = 0L
    /** The heartbeat's short timed wake lock (never held for longer than [HEARTBEAT_WAKE_MS]). */
    private var beatWake: PowerManager.WakeLock? = null
    private var inBeat = false
    private var flushesPending = 0
    private var heartbeatMs = Batching.LATENCY_MS
    /** The sensors registered, and with which max report latency (us); null = none. */
    private var sensorLatencyUs: Int? = null
    private var sensorCount = 0
    /** GPS requested, and whether batched. */
    private var gpsOn = false
    private var gpsBatched = false
    private var foreground = false
    private var looking = false
    /** Live / glance (the launcher's AOD shows the workout) / batched; see [Batching.delivery]. */
    private var delivery = Batching.Delivery.BATCHED
    /** The workout (start time) whose sensor facts were logged. */
    private var loggedFor = 0L

    private val ticker = object : Runnable {
        override fun run() {
            catchUp()
            if (workout != null && looking) main.postDelayed(this, 1000)
        }
    }

    /** A batch arrived (or a wake-up sensor woke the CPU): catch up once after the whole batch is in. */
    private val batchCatchUp = Runnable { if (!looking && !inBeat) catchUp() }

    private val flushTimeout = Runnable { finishBeat() }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The screen is on: whatever the AOD asked for is over (it asks again on the next doze).
            if (intent.action == Intent.ACTION_SCREEN_ON) Live.ambientGlance = false
            if (workout != null) applyMode()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        storage = Storage(this)
        Notifs.ensureChannels(this)
        instance = this
        registerReceiver(screen, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) },
            RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (workout == null) storage.loadActive()?.takeIf { it.isActive }?.let { w ->
            if (w.isStale(System.currentTimeMillis(), Live.bootWallMs())) closeStale(w) else workout = w
        }
        when (intent?.action) {
            ACTION_START -> ActivityType.fromId(intent.getStringExtra(EXTRA_TYPE))?.let { start(it) }
            ACTION_START_AUTO -> ActivityType.fromId(intent.getStringExtra(EXTRA_TYPE))?.let {
                startAuto(it, AutoInterval.decodeAll(intent.getStringExtra(EXTRA_INTERVALS)), intent.getIntExtra(EXTRA_THR, AutoParams.DEFAULT_THRESHOLD_BPM))
            }
            ACTION_AUTO_KEEP -> keepAuto()
            ACTION_AUTO_DISCARD -> if (workout?.auto == true) discard()
            ACTION_TOGGLE -> workout?.let { if (it.phase == Phase.RECORDING) pause() else resume() }
            ACTION_GPS_ON -> gpsOn()
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_END -> end()
            ACTION_DISCARD -> discard()
        }
        val w = workout
        if (w == null || !w.isActive) {
            if (!foreground) { stopSelf(); return START_NOT_STICKY }
            return START_NOT_STICKY
        }
        goForeground(w)
        if (workout == null) return START_NOT_STICKY
        applyMode()
        scheduleHeartbeat()
        publish()
        StateProvider.notify(this)
        return START_STICKY
    }

    private fun start(type: ActivityType) {
        if (workout?.isActive == true) return
        // A finished workout still waiting for "Done" is saved first, never thrown away.
        storage.loadPending()?.let { storage.commit(it) ; Live.pending.value = null }
        val p = Live.profile(this)
        val year = Year.now().value
        val w = Workout(type, System.currentTimeMillis(), p.maxHr(year), p.age(year), p.weight, p.effectiveSex)
        w.strideM = Geo.strideM(p.heightCm, type)
        storage.begin(w)
        workout = w
        lastFlush = System.currentTimeMillis()
        Haptics.tap(this)
    }

    /**
     * An auto-detected walk/run (see [AutoDetector]): a recording backdated to the first elevated sample, with the
     * intervals that proved it folded in (HR, zones, calories, steps; no GPS before now). It starts undecided: a
     * high-importance notification asks Keep / Discard, and no answer keeps it after [AutoParams.DECIDE_MS].
     */
    private fun startAuto(type: ActivityType, intervals: List<AutoInterval>, thresholdBpm: Int) {
        if (workout?.isActive == true || intervals.isEmpty()) return
        storage.loadPending()?.let { storage.commit(it) ; Live.pending.value = null }
        val p = Live.profile(this)
        val year = Year.now().value
        val now = System.currentTimeMillis()
        val w = Workout(type, intervals.first().startMs, p.maxHr(year), p.age(year), p.weight, p.effectiveSex)
        w.markAuto(now, thresholdBpm)
        w.strideM = Geo.strideM(p.heightCm, type)
        val backfilled = w.backfill(intervals, now)
        storage.begin(w)
        workout = w
        rows += backfilled
        flush(force = true)
        Haptics.detected(this)
    }

    private fun keepAuto() {
        val w = workout ?: return
        if (!w.autoPending) return
        advanceTo(w, System.currentTimeMillis())
        w.keepAuto()
        flush(force = true)
        goForeground(w)   // the card becomes the normal ongoing workout notification
    }

    private fun pause() {
        val w = workout ?: return
        if (w.phase != Phase.RECORDING) return
        val now = System.currentTimeMillis()
        advanceTo(w, now)
        w.pause(now)
        Haptics.tap(this)
        flush(force = true)
        workout?.let { goForeground(it) }
    }

    private fun resume() {
        val w = workout ?: return
        if (w.phase != Phase.PAUSED) return
        val now = System.currentTimeMillis()
        advanceTo(w, now)
        w.resume(now)
        Haptics.tap(this)
        flush(force = true)
        goForeground(w)
    }

    /** "Use GPS" on an auto workout: GPS for the rest of it (the app is visible, so the location type is allowed). */
    private fun gpsOn() {
        val w = workout ?: return
        if (w.gps || !w.type.gps) return
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) { Log.w(TAG, "Use GPS: no location permission"); return }
        advanceTo(w, System.currentTimeMillis())
        w.enableGps()
        flush(force = true)
        goForeground(w)
    }

    /**
     * A session on disk that must not continue ([Workout.isStale]: the watch was powered off during it, or an auto one
     * lost its data for too long). It ends at its last data and is saved (an auto one under the 10-minute rule is
     * dropped), never stretched to now. Promoted first: a RESTORE start must call startForeground.
     */
    private fun closeStale(w: Workout) {
        Log.i(TAG, "stale session (${w.type.id}, auto=${w.auto}, last data ${w.lastTickAt}): ended there")
        workout = w
        goForeground(w)
        if (workout == null) return
        if (w.auto && AutoRules.shouldDrop(w.startMs, w.autoLastActive())) discard() else end(commit = true, at = w.lastTickAt)
    }

    private fun end(commit: Boolean = false, at: Long = System.currentTimeMillis()) {
        val w = workout ?: return
        if (!w.isActive) return
        val now = at
        if (w.auto) AutoDetect.noteEnded(this, now)
        advanceTo(w, now)
        w.finish(now)
        flush(force = true)
        val drop = w.gpsDropSpans.toList()
        io.submit { runCatching { storage.scrubGps(drop) }.onFailure { Log.w(TAG, "scrub failed", it) } }
        val history = storage.history()
        val base = Summary.from(w)
        val summary = base.copy(badges = Badges.compute(base, history, ZoneId.systemDefault()))
        if (commit) {
            // An auto workout that ended by itself nobody is watching: saved (and so synced) at once.
            io.submit { runCatching { storage.commit(summary) }.onFailure { Log.w(TAG, "commit failed", it) } }
            Notifs.saved(this, summary)
        } else {
            io.submit { storage.savePending(summary) }
            Live.pending.value = summary
        }
        workout = null
        Live.view.value = null
        // Notify after the flush/scrub/save that precede it on the single-thread executor: the provider then reads the
        // FINISHED snapshot from disk as idle instead of the stale recording one.
        io.submit { StateProvider.notify(this) }
        stopEverything()
    }

    private fun discard() {
        if (workout?.auto == true) AutoDetect.noteEnded(this, System.currentTimeMillis())
        workout = null
        rows.clear()
        samples.clear()
        Live.view.value = null
        io.submit {
            runCatching { storage.discard() }.onFailure { Log.w(TAG, "discard failed", it) }
            StateProvider.notify(this)
        }
        stopEverything()
    }

    private fun stopEverything() {
        main.removeCallbacks(ticker)
        main.removeCallbacks(batchCatchUp)
        cancelHeartbeat()
        stopSensors()
        samples.clear()
        endBeat()
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    /**
     * Replay the buffered readings up to now, then what depends on the totals: the auto keep / rest end, the disk
     * flush when due, the live view. The ticker runs it every second while someone looks, the heartbeat otherwise.
     */
    private fun catchUp() {
        val w = workout ?: return
        val now = System.currentTimeMillis()
        advanceTo(w, now)
        if (w.auto) {
            if (w.autoPending && AutoRules.decisionDue(w.autoDetectedAt, now)) keepAuto()
            if (w.autoRestExceeded(now)) {
                // 5 minutes at rest: the auto workout is over. Too short = dropped (nothing saved), else saved.
                if (AutoRules.shouldDrop(w.startMs, w.autoLastActive())) discard() else end(commit = true)
                return
            }
            if (w.autoCapReached(now)) { Log.i(TAG, "auto workout reached the cap, ended"); end(commit = true); return }
        }
        if (now - lastFlush >= FLUSH_MS) flush(force = false)
        publish()
        // The launcher's always-on face redraws on this (at most once per batch, every ~10 s).
        if (delivery == Batching.Delivery.GLANCE) StateProvider.notifyAmbient(this)
    }

    /**
     * [Workout.advance] to [now]: the CSV rows, and one zone buzz when the batch crossed into a new zone (with the
     * screen off that is up to one heartbeat late; the vibrator holds its own wake lock while it buzzes).
     */
    private fun advanceTo(w: Workout, now: Long) {
        var zone = false
        for (r in w.advance(samples, now, Live.fakeHr)) {
            rows += r.csvRow
            if (r.zoneAnnounced) zone = true
        }
        if (zone) Haptics.zone(this)
    }

    // ---- Looking or not -----------------------------------------------------------------------------------------

    private fun applyMode() {
        val w = workout ?: return
        val was = looking
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        looking = Live.uiVisible && interactive
        val wasDelivery = delivery
        delivery = Batching.delivery(looking, Live.ambientGlance && !interactive)
        if (delivery != wasDelivery) Log.i(TAG, "delivery: ${delivery.name.lowercase()}")
        startSensors(w)
        main.removeCallbacks(ticker)
        if (looking) {
            // Fresh numbers at once: drain whatever the sensors and GNSS still hold, the ticker shows it.
            if (!was) requestFlushes()
            main.post(ticker)
        } else if (was) {
            catchUp()
            flush(force = false)
        }
        if (delivery != wasDelivery && !looking) {
            // Batched <-> glance: the heartbeat interval changed; entering glance also drains the sensors now so the
            // AOD's first frame has the current heart rate.
            scheduleHeartbeat()
            if (delivery == Batching.Delivery.GLANCE) onHeartbeat()
        }
    }

    // ---- Heartbeat --------------------------------------------------------------------------------------------

    private fun heartbeatIntent(): PendingIntent = PendingIntent.getBroadcast(
        this, 0, Intent(this, HeartbeatReceiver::class.java).setAction(HeartbeatReceiver.ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun scheduleHeartbeat() {
        val am = getSystemService(AlarmManager::class.java)
        val at = SystemClock.elapsedRealtime() + heartbeatMs
        try {
            if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, heartbeatIntent())
            else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, heartbeatIntent())
        } catch (e: Exception) {
            Log.w(TAG, "exact heartbeat refused, inexact", e)
            runCatching { am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, heartbeatIntent()) }
        }
    }

    private fun cancelHeartbeat() {
        runCatching { getSystemService(AlarmManager::class.java).cancel(heartbeatIntent()) }
    }

    /** From [HeartbeatReceiver] (main thread, inside the alarm's own wake lock). */
    private fun onHeartbeat() {
        if (workout == null) return
        scheduleHeartbeat()
        if (inBeat) return
        inBeat = true
        val wl = beatWake ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CircaExercise:catchup").apply { setReferenceCounted(false) }
        beatWake = wl
        // Timed: even if every path below failed, it lets go after HEARTBEAT_WAKE_MS.
        wl.acquire(HEARTBEAT_WAKE_MS)
        try {
            requestFlushes()
        } catch (e: Exception) {
            Log.w(TAG, "heartbeat flush failed", e)
            flushesPending = 0
        }
        if (flushesPending <= 0) finishBeat() else main.postDelayed(flushTimeout, FLUSH_TIMEOUT_MS)
    }

    /** Ask the sensors and GNSS for what they buffered; [flushesPending] counts the completions to wait for. */
    private fun requestFlushes() {
        flushesPending = 0
        if (sensorLatencyUs != null && sensorCount > 0 && getSystemService(SensorManager::class.java).flush(this)) flushesPending += sensorCount
        if (gpsOn) {
            getSystemService(LocationManager::class.java).requestFlush(LocationManager.GPS_PROVIDER, this, FLUSH_REQUEST)
            flushesPending++
        }
    }

    private fun flushDone() {
        if (flushesPending > 0 && --flushesPending == 0 && inBeat) finishBeat()
    }

    /** All flushes completed (or [FLUSH_TIMEOUT_MS] passed): catch up, write, release the wake lock. */
    private fun finishBeat() {
        main.removeCallbacks(flushTimeout)
        if (!inBeat) return
        try {
            catchUp()
            if (workout != null) flush(force = false)
        } catch (e: Exception) {
            Log.w(TAG, "heartbeat catch-up failed", e)
        } finally {
            endBeat()
        }
    }

    /**
     * The beat is over. Its wake lock goes once the disk writes queued so far are done (an auto workout that ended
     * here commits its summary on [io]); at the latest the timeout releases it.
     */
    private fun endBeat() {
        main.removeCallbacks(flushTimeout)
        inBeat = false
        flushesPending = 0
        val wl = beatWake ?: return
        val release = Runnable { if (wl.isHeld) runCatching { wl.release() } }
        try { io.execute(release) } catch (e: Exception) { release.run() }
    }

    private fun flush(force: Boolean) {
        val w = workout ?: return
        val out = ArrayList(rows); rows.clear()
        val snap = w.toJson().toString()
        lastFlush = System.currentTimeMillis()
        io.submit { runCatching { storage.flush(out, snap) }.onFailure { Log.w(TAG, "flush failed", it) } }
        if (force) publish()
    }

    private fun publish() {
        val w = workout ?: return
        val now = System.currentTimeMillis()
        val hr = w.currentHr(now) ?: Live.fakeHr
        val gps = when {
            !w.gps -> GpsState.NONE
            w.lastFixAt == null || now - (w.lastFixAt ?: 0) > GPS_LOST_MS -> GpsState.SEARCHING
            now - (w.firstFixAt ?: 0) < 3000 -> GpsState.FIXED_NEW
            else -> GpsState.FIXED
        }
        Live.viewElapsed = SystemClock.elapsedRealtime()
        Live.view.value = LiveView(
            type = w.type, phase = w.phase, activeMs = w.activeMs(now), hr = hr,
            zone = org.circa.exercise.model.Zones.zoneOf(hr, w.maxHr), maxHr = w.maxHr,
            distanceM = w.distanceM, paceSecPerKm = w.recentPace(), speedKmh = w.recentSpeedKmh(),
            kcal = w.kcal, steps = w.steps, zoneMs = w.zoneMs.toList(), gps = gps, startMs = w.startMs,
            auto = w.auto, autoPending = w.autoPending, canUseGps = w.type.gps && !w.gps,
        )
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun goForeground(w: Workout) {
        val n = if (w.autoPending) Notifs.detected(this, w) else Notifs.workout(this, w)
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
        if (w.gps && granted(Manifest.permission.ACCESS_FINE_LOCATION)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        try {
            startForeground(Notifs.ID_WORKOUT, n, types)
        } catch (e: Exception) {
            // Location FGS from the background (e.g. a sticky restart) is refused on 14+: keep recording without GPS.
            Log.w(TAG, "startForeground($types) failed, retrying health only", e)
            try { startForeground(Notifs.ID_WORKOUT, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH) }
            catch (e2: Exception) {
                // No health permission at all: recording is impossible. Keep the session on disk, stop.
                Log.e(TAG, "startForeground failed", e2)
                workout = null
                Live.view.value = null
                stopSelf()
                return
            }
        }
        foreground = true
    }

    /**
     * Register (or re-register with the latency for [looking]) the sensors and GPS. The wake-up variant of a sensor
     * is preferred: its batch wakes the CPU before the FIFO overflows. Logs the sensors' FIFO facts once per workout.
     */
    @SuppressLint("MissingPermission")
    private fun startSensors(w: Workout) {
        val sm = getSystemService(SensorManager::class.java)
        val hr = sm.getDefaultSensor(Sensor.TYPE_HEART_RATE, true) ?: sm.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        val steps = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER, true) ?: sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        heartbeatMs = Batching.heartbeatMs(hr?.fifoMaxEventCount, hr?.isWakeUpSensor == true, delivery)
        if (delivery == Batching.Delivery.GLANCE && hr != null && !hr.isWakeUpSensor) {
            // Real-watch check: without a wake-up HR sensor the 10 s AOD updates ride an allow-while-idle alarm.
            Log.i(TAG, "glance: hr sensor is not wake-up; heartbeat ${heartbeatMs}ms alarm fallback (rate-limited in deep doze)")
        }
        if (loggedFor != w.startMs) {
            loggedFor = w.startMs
            fun facts(s: Sensor?) = s?.let { "${it.name} wakeUp=${it.isWakeUpSensor} fifoMax=${it.fifoMaxEventCount} fifoReserved=${it.fifoReservedEventCount}" } ?: "none"
            Log.i(TAG, "sensors: hr=[${facts(hr)}] steps=[${facts(steps)}] gps=${w.gps} heartbeat=${heartbeatMs}ms")
        }
        val latencyUs = (Batching.sensorLatencyMs(delivery) * 1000).toInt()
        if (sensorLatencyUs != latencyUs) {
            if (sensorLatencyUs != null) sm.unregisterListener(this)
            sensorCount = 0
            if (hr != null && sm.registerListener(this, hr, SensorManager.SENSOR_DELAY_NORMAL, latencyUs, main)) sensorCount++
            if (hr == null) Log.i(TAG, "no heart-rate sensor")
            if (steps != null && sm.registerListener(this, steps, SensorManager.SENSOR_DELAY_NORMAL, latencyUs, main)) sensorCount++
            sensorLatencyUs = latencyUs
        }
        val wantGps = w.gps && granted(Manifest.permission.ACCESS_FINE_LOCATION)
        if (wantGps && (!gpsOn || gpsBatched == looking)) {
            val req = LocationRequest.Builder(1000L).setMinUpdateIntervalMillis(1000L)
                .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                .setMaxUpdateDelayMillis(if (looking) 0L else Batching.LATENCY_MS).build()
            try {
                // The same listener: replaces the earlier request (live <-> batched) without losing the fix.
                getSystemService(LocationManager::class.java).requestLocationUpdates(LocationManager.GPS_PROVIDER, req, mainExecutor, this)
                gpsOn = true
                gpsBatched = !looking
            } catch (e: Exception) { Log.w(TAG, "GPS unavailable", e) }
        } else if (!wantGps && gpsOn) {
            runCatching { getSystemService(LocationManager::class.java).removeUpdates(this) }
            gpsOn = false
        }
    }

    private fun stopSensors() {
        if (sensorLatencyUs != null) getSystemService(SensorManager::class.java).unregisterListener(this)
        sensorLatencyUs = null
        sensorCount = 0
        if (gpsOn) runCatching { getSystemService(LocationManager::class.java).removeUpdates(this) }
        gpsOn = false
    }

    private fun eventWallMs(elapsedNanos: Long): Long =
        Batching.wallMs(elapsedNanos, System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos())

    private fun gotBatch() {
        if (looking) return
        main.removeCallbacks(batchCatchUp)
        main.post(batchCatchUp)
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (workout == null) return
        val t = eventWallMs(e.timestamp)
        when (e.sensor.type) {
            Sensor.TYPE_HEART_RATE -> {
                val bpm = e.values.firstOrNull()?.toInt() ?: return
                if (e.accuracy != SensorManager.SENSOR_STATUS_NO_CONTACT && bpm > 0) samples += Sample.Hr(t, bpm)
            }
            Sensor.TYPE_STEP_COUNTER -> samples += Sample.Steps(t, e.values.firstOrNull()?.toLong() ?: return)
        }
        gotBatch()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onFlushCompleted(sensor: Sensor?) { flushDone() }

    override fun onLocationChanged(l: Location) {
        if (workout == null) return
        samples += Sample.Loc(eventWallMs(l.elapsedRealtimeNanos), l.latitude, l.longitude,
            if (l.hasAltitude()) l.altitude else null, if (l.hasAccuracy()) l.accuracy else null)
        gotBatch()
    }

    override fun onLocationChanged(locations: List<Location>) { locations.forEach { onLocationChanged(it) } }

    override fun onFlushComplete(requestCode: Int) { if (requestCode == FLUSH_REQUEST) flushDone() }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        main.removeCallbacks(batchCatchUp)
        workout?.let { advanceTo(it, System.currentTimeMillis()); flush(force = false) }
        cancelHeartbeat()
        stopSensors()
        endBeat()
        runCatching { unregisterReceiver(screen) }
        if (instance === this) instance = null
        io.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CircaExercise"
        const val ACTION_START = "org.circa.exercise.START"
        const val ACTION_TOGGLE = "org.circa.exercise.TOGGLE"
        const val ACTION_PAUSE = "org.circa.exercise.PAUSE"
        const val ACTION_RESUME = "org.circa.exercise.RESUME"
        const val ACTION_END = "org.circa.exercise.END"
        const val ACTION_DISCARD = "org.circa.exercise.DISCARD"
        const val ACTION_RESTORE = "org.circa.exercise.RESTORE"
        const val ACTION_START_AUTO = "org.circa.exercise.START_AUTO"
        const val ACTION_AUTO_KEEP = "org.circa.exercise.AUTO_KEEP"
        const val ACTION_AUTO_DISCARD = "org.circa.exercise.AUTO_DISCARD"
        /** The app became visible or invisible ([Live.uiVisible]): live or batched delivery. */
        const val ACTION_UI = "org.circa.exercise.UI"
        /** "Use GPS" on an auto workout. */
        const val ACTION_GPS_ON = "org.circa.exercise.GPS_ON"
        const val EXTRA_INTERVALS = "intervals"
        const val EXTRA_THR = "thr"
        const val EXTRA_TYPE = "type"
        private const val FLUSH_MS = 5_000L
        private const val GPS_LOST_MS = 15_000L
        /** The heartbeat's timed wake lock: covers the flush wait plus the catch-up. */
        private const val HEARTBEAT_WAKE_MS = 5_000L
        /** How long the heartbeat waits for the sensor / GNSS flushes before it catches up anyway. */
        private const val FLUSH_TIMEOUT_MS = 2_000L
        private const val FLUSH_REQUEST = 1

        /** The running service (main thread only), for [HeartbeatReceiver]. */
        private var instance: ExerciseService? = null

        /** The heartbeat alarm fired. Without a running service (the process was restarted) there is nothing to do. */
        /** [StateProvider] `set_ambient`: the launcher's always-on face started or stopped showing the workout. */
        fun ambientChanged() {
            val s = instance ?: return
            s.main.post { if (s.workout != null) s.applyMode() }
        }

        fun heartbeat() {
            instance?.onHeartbeat() ?: Log.i(TAG, "heartbeat without a running recording")
        }

        /**
         * Start an auto recording from the background (a WatchLink sample arrived). A foreground service started from
         * the background needs an exemption; this app holds START_FOREGROUND_SERVICES_FROM_BACKGROUND (privapp
         * allowlist in device/circa), and the refusal is logged rather than crashing the receiver.
         */
        fun startAuto(ctx: Context, type: ActivityType, intervals: String, thresholdBpm: Int) {
            val i = Intent(ctx, ExerciseService::class.java).setAction(ACTION_START_AUTO)
                .putExtra(EXTRA_TYPE, type.id).putExtra(EXTRA_INTERVALS, intervals).putExtra(EXTRA_THR, thresholdBpm)
            try { ctx.startForegroundService(i) }
            catch (e: Exception) { Log.e(TAG, "cannot start the auto recording from the background", e) }
        }

        fun send(ctx: Context, action: String, type: ActivityType? = null) {
            val i = Intent(ctx, ExerciseService::class.java).setAction(action)
            type?.let { i.putExtra(EXTRA_TYPE, it.id) }
            // Only a start/restore may need to promote the service; the other actions go to a running one (the UI only
            // offers them while it is) and must not trip the startForeground() deadline when it is not.
            if (action == ACTION_START || action == ACTION_RESTORE) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }
}
