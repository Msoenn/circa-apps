package org.circa.launcher

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import org.circa.launcher.data.ExerciseContract
import org.circa.launcher.model.WakeTarget

/**
 * Stock's "return to the watch face": after the screen has been off for a while, the next wake
 * lands on the watch face instead of the app that was on screen before.
 *
 * **Mechanism.** `ACTION_SCREEN_OFF`/`ACTION_SCREEN_ON` are sent with
 * `FLAG_RECEIVER_REGISTERED_ONLY` (`Notifier.sendGoToSleepBroadcast` / `sendWakeUpBroadcast`), so a
 * manifest receiver can never see them; they have to be caught by a receiver registered in a live
 * process. This receiver is registered from [AuroraApp] (the launcher's `Application`), i.e. at
 * process scope, so it survives the activity being stopped or recreated while the screen is off -
 * a `MainActivity`-registered receiver would not. It is not a service: there is nothing to do
 * between the two broadcasts but remember a timestamp.
 *
 * On `ACTION_SCREEN_ON` the elapsed time since the screen went off decides: at least
 * [SCREEN_OFF_RETURN_THRESHOLD_MS] and the launcher brings itself to the front on the face (page 0,
 * tray closed); less than that and whatever was on screen stays there, which is stock's "glance at
 * the watch and put it back" behaviour.
 *
 * **While a workout records or is paused** (the exercise app's state provider) the long-off wake lands on the
 * workout's live screen instead ([WakeTarget]): it is `showWhenLocked`, so the heart rate is one wake away even
 * with a PIN - no face, no bouncer.
 *
 * Bringing the activity forward from the background is a background activity launch, so the
 * launcher declares `START_ACTIVITIES_FROM_BACKGROUND` (`signature|privileged`, granted by the
 * platform signature - see launcher/README.md).
 */
object WatchFaceReturn {

    /** Screen-off time after which the next wake returns to the watch face. */
    const val SCREEN_OFF_RETURN_THRESHOLD_MS = 15_000L

    private const val TAG = "WatchFaceReturn"

    /**
     * When the screen last went off, in `SystemClock.elapsedRealtime()` terms (null = the launcher
     * has not seen a screen-off since it started). Only ever touched on the main thread: broadcasts
     * are delivered there, and [register] is called from `Application.onCreate`.
     */
    private var screenOffElapsedRealtime: Long? = null

    /** True when the wake at [nowElapsedRealtime] should leave the app that was on screen. */
    fun shouldReturnToFace(screenOffElapsedRealtime: Long?, nowElapsedRealtime: Long): Boolean =
        target(screenOffElapsedRealtime, nowElapsedRealtime, workoutActive = false) != WakeTarget.STAY

    /** Where the wake at [nowElapsedRealtime] lands. */
    fun target(screenOffElapsedRealtime: Long?, nowElapsedRealtime: Long, workoutActive: Boolean): WakeTarget =
        WakeTarget.of(
            screenOffElapsedRealtime?.let { nowElapsedRealtime - it },
            SCREEN_OFF_RETURN_THRESHOLD_MS,
            workoutActive,
        )

    /** The exercise app's live screen (it resolves to the running workout). */
    fun workoutIntent(): Intent = Intent()
        .setClassName("org.circa.exercise", "org.circa.exercise.MainActivity")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Whether a workout records or is paused right now (the exercise app's state provider). Never throws. */
    private fun workoutActive(context: Context): Boolean = try {
        context.contentResolver.query(
            ExerciseContract.CURRENT, arrayOf(ExerciseContract.COL_STATE), null, null, null,
        )?.use { c -> c.moveToFirst() && ExerciseContract.isActive(c.getString(0)) } ?: false
    } catch (e: Exception) {
        false
    }

    /** The HOME intent that lands the launcher on the face whatever screen it was showing. */
    fun homeIntent(context: Context): Intent = Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_HOME)
        .setComponent(ComponentName(context, MainActivity::class.java))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Register the process-wide screen-off/on receiver. Idempotent per process. */
    fun register(context: Context) {
        val appContext = context.applicationContext
        appContext.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_SCREEN_OFF ->
                            screenOffElapsedRealtime = SystemClock.elapsedRealtime()

                        Intent.ACTION_SCREEN_ON -> {
                            val offAt = screenOffElapsedRealtime
                            screenOffElapsedRealtime = null
                            if (!shouldReturnToFace(offAt, SystemClock.elapsedRealtime())) return
                            val workout = workoutActive(appContext)
                            val to = target(offAt, SystemClock.elapsedRealtime(), workout)
                            try {
                                appContext.startActivity(
                                    if (to == WakeTarget.WORKOUT) workoutIntent() else homeIntent(appContext),
                                )
                                if (to == WakeTarget.WORKOUT) Log.i(TAG, "wake -> workout")
                            } catch (e: RuntimeException) {
                                // A refused background activity launch (no
                                // START_ACTIVITIES_FROM_BACKGROUND) must not kill the launcher.
                                Log.w(TAG, "could not return to the watch face", e)
                            }
                        }
                    }
                }
            },
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            Context.RECEIVER_NOT_EXPORTED,
        )
    }
}
