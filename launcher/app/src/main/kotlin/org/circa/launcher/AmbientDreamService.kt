package org.circa.launcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.dreams.DreamService
import android.text.format.DateFormat
import android.util.Log
import android.view.Display
import org.circa.launcher.data.ExerciseContract
import org.circa.launcher.model.AmbientDozeStateMachine
import org.circa.launcher.model.AmbientWorkout
import org.circa.launcher.model.AmbientDozeStateMachine.CommitAction
import org.circa.launcher.model.AmbientDozeStateMachine.Screen
import org.circa.launcher.model.AodBrightness
import org.circa.launcher.model.AodPresence
import org.circa.launcher.model.WristPresence

/**
 * The always-on (ambient/doze) face, as the platform's **doze component**:
 * `config_dozeComponent` is pointed at this service by the `aurora-doze` RRO (see
 * launcher/README.md and launcher/README.md). `DreamManagerService` starts it
 * whenever the power manager is dozing - i.e. on screen-off once always-on display is available and
 * enabled - and `config_dozeAlwaysOnDisplayAvailable` + `Settings.Secure.DOZE_ALWAYS_ON` are what
 * make the panel actually stay in the low-power doze state instead of turning off.
 *
 * It draws the "time only" ambient face (black, a small grey time, nothing else) through
 * [AmbientFaceView] and re-renders once a minute, and it keeps the panel in
 * `Display.STATE_DOZE_SUSPEND` between those redraws: that is the state in which the panel holds the
 * last frame itself and the application processor is allowed to suspend. See
 * [AmbientDozeStateMachine] for the state machine (a redraw is given a short `STATE_DOZE` hold first,
 * ended by the new frame's commit and covered by a partial wake lock) and for the AOSP
 * `DozeService`/`DozeScreenState`/`DozeUi` behaviour it copies.
 *
 * While the watch is charging, or has been off the wrist for a while ([AodPresence]), the face is not
 * shown: the dream stays the doze component but asks for `Display.STATE_OFF` and stops its minute
 * alarm, like stock Wear. It is shown again as soon as the watch is unplugged or back on the wrist.
 *
 * While a workout records, the face is the workout's glance ([AmbientFaceView.setWorkout]): the dream reads the
 * exercise app's `/ambient` row, tells the exercise service it is showing it (`set_ambient`, so the service delivers
 * every 10 s instead of 30 s) and redraws whenever the service notifies a new batch, plus the minute tick. It says
 * `set_ambient 0` when the face goes away (dream stopped, off the wrist, charging) or the workout ends.
 *
 * The minute update is an exact **wakeup** alarm for the next whole minute, as AOSP's `DozeUi`
 * schedules it: the platform's own `ACTION_TIME_TICK` is an `ELAPSED_REALTIME` (non-wakeup) alarm
 * and cannot be delivered while the AP is suspended - which, with this fix, is most of the time. That
 * broadcast remains the tick source for a non-doze run of the same service (a screensaver preview,
 * where the display stays on and it does arrive).
 *
 * Everything it needs from the platform is `startDozing()`/`stopDozing()`/`setDozeScreenState(int)`/
 * `setDozeScreenBrightness(float)` (and `canDoze()`), which are `@hide` ("for use by system UI components only") and therefore
 * reached by reflection; see [callHidden].
 */
class AmbientDreamService : DreamService() {

    private lateinit var face: AmbientFaceView

    private val doze = AmbientDozeStateMachine()
    private val handler = Handler(Looper.getMainLooper())

    /** True while the platform runs this service as the *doze* dream (not as a plain screensaver). */
    private var dozing = false

    /** Whether this doze session's first frame has been drawn (it gets the longer entry hold). */
    private var firstFrameDrawn = false

    /** Whether the charger is plugged in (from the sticky battery broadcast, then power events). */
    private var plugged = false

    /** Why the face is hidden right now (display OFF), or null while it shows. */
    private var hiddenFor: AodPresence.Reason? = null

    /** Counts holds, so a frame-commit callback left over from an earlier hold is ignored. */
    private var holdGeneration = 0

    /** `elapsedRealtime` the current hold started, for the log. */
    private var holdStartedAt = 0L

    /**
     * Keeps the CPU awake for the length of a `STATE_DOZE` hold, as AOSP's `DozeScreenState` does.
     * Without it the AP suspends as soon as the alarm's broadcast is done, the hold's [endHold] cap
     * (a delay on the uptime clock) stalls, and the panel sits in `DOZE` for minutes. Not reference
     * counted (one hold at a time), and every acquire has a timeout so it can never leak.
     */
    private val holdWakeLock: PowerManager.WakeLock? by lazy {
        getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            ?.apply { setReferenceCounted(false) }
    }

    /**
     * Ends the current `STATE_DOZE` hold: the frame the hold was for is on the panel (or the cap ran
     * out), so the panel may go back to `STATE_DOZE_SUSPEND` and the application processor may
     * suspend again.
     */
    private val endHold = Runnable { finishHold("cap") }

    /** The running workout the face shows, or null for the time-only face. */
    private var workout: AmbientWorkout? = null

    /** Whether we told the exercise service the face shows its workout. */
    private var ambientAsked = false
    private var workoutObserving = false

    /** The exercise app's state changed (start/pause/end) or a glance batch arrived: re-read and redraw. */
    private val workoutObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            if (!workoutObserving) return
            workout = readWorkout()
            syncAmbient()
            redraw()
        }
    }

    /** Wrist state changes from [WakeGestures] (via [WristPresence]). */
    private val wristListener: () -> Unit = { updatePresence("wrist") }

    /** Charger plugged in or out. */
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            plugged = intent?.action == Intent.ACTION_POWER_CONNECTED
            updatePresence("power")
        }
    }

    /** Minute updates, from our own wakeup alarm while dozing and from the platform's tick otherwise. */
    private val minuteTick = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = redraw()
    }

    /** The wakeup alarm's own action; only ever delivered to us (`setPackage`). */
    private val alarmTickFilter = IntentFilter(ACTION_MINUTE_TICK)

    /** The platform's minute broadcast; an `ELAPSED_REALTIME` alarm, so only usable while awake. */
    private val platformTickFilter = IntentFilter(Intent.ACTION_TIME_TICK)

    /**
     * The alarm that wakes the AP for the minute update. An explicit intent to ourselves, so the
     * runtime-registered [minuteTick] receiver can accept it while the service is alive.
     */
    private val minuteTickAlarm: PendingIntent by lazy {
        PendingIntent.getBroadcast(
            this,
            0,
            Intent(ACTION_MINUTE_TICK).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        setInteractive(false)
        setFullscreen(true)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        face = AmbientFaceView(this)
        setContentView(face)
        // The panel state to hold while dozing; applied when startDozing() follows. It is STATE_DOZE
        // (the scanning state) until the first frame has been given its hold: a panel that suspended
        // before the face was drawn would keep an empty frame.
        callHidden("setDozeScreenState", displayState(Screen.DOZE))
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        firstFrameDrawn = false
        doze.onStopped()
        // The panel brightness while dozing: Circa Settings' Always-on brightness (default Normal).
        // Without it the framework's doze default applies (config_screenBrightnessDoze, 0 here).
        val brightness = AodBrightness.resolve(
            Settings.Secure.getString(contentResolver, AodBrightness.SECURE_KEY),
        )
        callHidden("setDozeScreenBrightness", brightness.dozeBrightness)
        // Ask the power manager to keep the panel in the low-power doze state and to let the AP
        // suspend; a doze dream is the only thing that can do this (DreamManagerService acquires its
        // "dream:doze" wake lock for us). canDoze() is what separates this from a preview/screensaver
        // run of the same service, where the panel is not ours to drive.
        dozing = hiddenBoolean("canDoze") && callHidden("startDozing")
        // While dozing the panel suspends and only the wakeup alarm can bring the face up to date, so
        // the receiver takes the alarm's action then and the platform's ACTION_TIME_TICK otherwise (a
        // screensaver preview, where the display stays on and that broadcast does arrive).
        registerReceiver(
            minuteTick,
            if (dozing) alarmTickFilter else platformTickFilter,
            Context.RECEIVER_NOT_EXPORTED,
        )
        hiddenFor = null
        if (dozing) {
            // Charging and wrist state decide whether the face shows at all (AodPresence).
            plugged = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it != 0 } ?: false
            registerReceiver(
                powerReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                },
                Context.RECEIVER_EXPORTED,
            )
            WristPresence.addListener(wristListener)
            workoutObserving = true
            runCatching { contentResolver.registerContentObserver(ExerciseContract.URI, true, workoutObserver) }
            workout = readWorkout()
        }
        redraw()
        syncAmbient()
    }

    override fun onDreamingStopped() {
        handler.removeCallbacks(endHold)
        releaseHoldWakeLock()
        cancelMinuteTick()
        runCatching { unregisterReceiver(minuteTick) }
        if (dozing) {
            runCatching { unregisterReceiver(powerReceiver) }
            WristPresence.removeListener(wristListener)
            workoutObserving = false
            runCatching { contentResolver.unregisterContentObserver(workoutObserver) }
        }
        workout = null
        syncAmbient()
        hiddenFor = null
        doze.onStopped()
        callHidden("stopDozing")
        super.onDreamingStopped()
    }

    /**
     * Draws the face and keeps the panel in `DOZE` (and the CPU awake) until the new frame has been
     * committed while the display reports `STATE_DOZE` ([onFrameCommit]), or at most the hold's cap
     * ([endHold]); then the panel suspends. Called when the dream starts, when the face is shown
     * again, and at every minute tick - which is also when the off-wrist grace is checked, so hiding
     * the face never needs a wake of its own.
     */
    private fun redraw() {
        if (dozing && hideIfNeeded()) return
        val now = System.currentTimeMillis()
        face.setWorkout(workout, SystemClock.elapsedRealtime())
        face.setFace(
            nowMillis = now,
            is24Hour = DateFormat.is24HourFormat(this),
        )
        val holdMillis = if (firstFrameDrawn) {
            doze.onMinuteTick(now)
        } else {
            firstFrameDrawn = true
            doze.onStarted(now)
        }
        // A non-doze run (screensaver preview): draw only - there is no panel state of ours to set.
        if (!dozing) return
        handler.removeCallbacks(endHold)
        // The cap plus a margin: the lock is released when the hold ends, the timeout is a backstop.
        holdWakeLock?.acquire(holdMillis + WAKE_LOCK_MARGIN_MILLIS)
        holdStartedAt = SystemClock.elapsedRealtime()
        val generation = ++holdGeneration
        applyPanelState()
        awaitFrameCommit(generation)
        handler.postDelayed(endHold, holdMillis)
        scheduleMinuteTick()
        Log.i(TAG, "face at $now: panel ${doze.screen}, hold until frame commit (cap ${holdMillis}ms)")
    }

    /** Runs [onFrameCommit] when the face's next frame has been committed. */
    private fun awaitFrameCommit(generation: Int) {
        face.viewTreeObserver.registerFrameCommitCallback { onFrameCommit(generation) }
    }

    /**
     * A frame of the face was committed during the hold. Until the display reports `STATE_DOZE`
     * (the state change is asynchronous) the frame may not have reached the panel, so another one is
     * drawn; once a frame requested in DOZE is committed, the hold ends.
     */
    private fun onFrameCommit(generation: Int) {
        if (generation != holdGeneration) return
        val inDoze = face.display?.state == Display.STATE_DOZE
        when (doze.onFrameCommitted(inDoze)) {
            CommitAction.IGNORE -> Unit
            CommitAction.DRAW_AGAIN -> {
                face.invalidate()
                awaitFrameCommit(generation)
            }
            CommitAction.END_HOLD -> finishHold("frame committed")
        }
    }

    /** Ends the hold (if one is running): panel to `DOZE_SUSPEND`, wake lock released. */
    private fun finishHold(why: String) {
        handler.removeCallbacks(endHold)
        if (doze.phase == AmbientDozeStateMachine.Phase.HOLDING) {
            doze.onHoldElapsed()
            applyPanelState()
            Log.i(TAG, "redraw hold over ($why) after ${SystemClock.elapsedRealtime() - holdStartedAt}ms, panel ${doze.screen}")
        }
        releaseHoldWakeLock()
    }

    private fun releaseHoldWakeLock() {
        holdWakeLock?.let { if (it.isHeld) it.release() }
    }

    /**
     * Re-checks [AodPresence] after a wrist or charger change: hides the face, or shows it again
     * (through the first-frame path) when the reason it was hidden for has gone.
     */
    private fun updatePresence(source: String) {
        if (!dozing) return
        if (hideIfNeeded()) { syncAmbient(); return }
        if (hiddenFor == null) return
        Log.i(TAG, "AOD back on ($source): no longer ${hiddenFor?.label}")
        hiddenFor = null
        firstFrameDrawn = false
        redraw()
        syncAmbient()
    }

    /**
     * Hides the face (display `STATE_OFF`, no minute alarm, no hold) when [AodPresence] says so;
     * returns whether it is hidden.
     */
    private fun hideIfNeeded(): Boolean {
        val reason = AodPresence.hideReason(
            plugged, WristPresence.offBodySinceElapsed, SystemClock.elapsedRealtime(),
        ) ?: return false
        if (hiddenFor == reason && doze.phase == AmbientDozeStateMachine.Phase.OFF) return true
        hiddenFor = reason
        handler.removeCallbacks(endHold)
        releaseHoldWakeLock()
        cancelMinuteTick()
        doze.onHidden()
        applyPanelState()
        Log.i(TAG, "AOD off: ${reason.label}, display OFF until that changes")
        return true
    }

    /** The exercise app's `/ambient` row, or null when nothing records (or the app is missing). Never throws. */
    private fun readWorkout(): AmbientWorkout? = try {
        contentResolver.query(ExerciseContract.AMBIENT, null, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            fun col(name: String) = c.getColumnIndex(name)
            val state = c.getString(col(ExerciseContract.COL_STATE))
            if (!ExerciseContract.isActive(state)) return@use null
            val hrCol = col(ExerciseContract.COL_HR)
            AmbientWorkout(
                activity = c.getString(col(ExerciseContract.COL_ACTIVITY)) ?: "",
                paused = state == ExerciseContract.STATE_PAUSED,
                activeMs = c.getLong(col(ExerciseContract.COL_ACTIVE_MS)),
                atElapsed = c.getLong(col(ExerciseContract.COL_AT_ELAPSED)),
                hr = if (hrCol < 0 || c.isNull(hrCol)) null else c.getInt(hrCol),
                zone = c.getInt(col(ExerciseContract.COL_ZONE)),
                maxHr = c.getInt(col(ExerciseContract.COL_MAX_HR)),
            )
        }
    } catch (e: Exception) {
        Log.d(TAG, "exercise /ambient not readable: $e")
        null
    }

    /**
     * Tells the exercise service whether the face shows its workout right now (dozing, face not hidden, a workout
     * running), so it delivers every 10 s only then. Best effort; the service also drops it when the screen turns on.
     */
    private fun syncAmbient() {
        val want = dozing && workoutObserving && hiddenFor == null && workout != null
        if (want == ambientAsked) return
        ambientAsked = want
        runCatching {
            contentResolver.call(ExerciseContract.AUTHORITY, ExerciseContract.METHOD_SET_AMBIENT, if (want) "1" else "0", null)
        }.onFailure { Log.d(TAG, "set_ambient failed: $it") }
        Log.i(TAG, "workout glance ${if (want) "on" else "off"}")
    }

    /** Puts the panel into the state the machine asks for. */
    private fun applyPanelState() = callHidden("setDozeScreenState", displayState(doze.screen))

    private fun displayState(screen: Screen): Int = when (screen) {
        Screen.DOZE -> Display.STATE_DOZE
        Screen.DOZE_SUSPEND -> Display.STATE_DOZE_SUSPEND
        Screen.OFF -> Display.STATE_OFF
    }

    /**
     * Schedules the next minute update as an exact wakeup alarm aligned to the next whole minute -
     * AOSP `DozeUi.scheduleTimeTick` (`AlarmTimeout` -> `AlarmManager.setExact(ELAPSED_REALTIME_WAKEUP,
     * ...)`), which is what makes the tick arrive while the AP is suspended. `canScheduleExactAlarms`
     * is checked like WatchLink does (SCHEDULE_EXACT_ALARM is declared in the manifest); without it
     * the frame may be a little late, never wrong.
     */
    private fun scheduleMinuteTick() {
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        val delayMillis = AmbientDozeStateMachine.millisUntilNextMinute(System.currentTimeMillis())
        val at = SystemClock.elapsedRealtime() + delayMillis
        try {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, at, minuteTickAlarm,
                )
                Log.i(TAG, "minute tick in ${delayMillis}ms (exact wakeup)")
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, at, minuteTickAlarm,
                )
                Log.w(TAG, "minute tick in ${delayMillis}ms (inexact: exact alarms not allowed)")
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "exact wakeup alarm refused; minute updates may be batched", e)
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, at, minuteTickAlarm,
            )
        }
    }

    private fun cancelMinuteTick() {
        getSystemService(AlarmManager::class.java)?.cancel(minuteTickAlarm)
    }

    /**
     * Calls one of `DreamService`'s hidden doze methods. They are public API in the platform but
     * carry no stub in the public SDK the launcher compiles against, so they are resolved at
     * runtime - the launcher is platform-signed, which is what lets a non-system app call them
     * (the same reason the tray's `PowerManager.setPowerSaveModeEnabled` can be used). A platform
     * without them (a phone image, say) leaves the dream as a plain screensaver: the face is still
     * drawn, it just does not drive the panel into its doze state.
     */
    private fun callHidden(name: String, vararg args: Any): Boolean =
        try {
            val types = args.map {
                when (it) {
                    is Int -> Integer.TYPE
                    is Float -> java.lang.Float.TYPE
                    else -> it.javaClass
                }
            }.toTypedArray()
            DreamService::class.java.getMethod(name, *types).invoke(this, *args)
            Log.i(TAG, "$name(${args.joinToString()}) ok")
            true
        } catch (e: ReflectiveOperationException) {
            Log.w(TAG, "$name() is not callable on this platform", e)
            false
        }

    /** Reads one of those hidden no-argument getters (`canDoze()`); false when it is not there. */
    private fun hiddenBoolean(name: String): Boolean =
        try {
            DreamService::class.java.getMethod(name).invoke(this) as? Boolean ?: false
        } catch (e: ReflectiveOperationException) {
            Log.w(TAG, "$name() is not callable on this platform", e)
            false
        }

    private companion object {
        const val TAG = "AmbientDreamService"

        /** Only ever delivered to us (`setPackage`), the wakeup alarm's own action. */
        const val ACTION_MINUTE_TICK = "org.circa.launcher.action.MINUTE_TICK"

        /** The hold's partial wake lock, as it shows in batterystats. */
        const val WAKE_LOCK_TAG = "circa:aod-redraw"

        /** Wake lock timeout beyond the hold's cap; only a backstop, the hold releases it. */
        const val WAKE_LOCK_MARGIN_MILLIS = 500L
    }
}
