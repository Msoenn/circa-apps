package org.circa.exercise.data

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.circa.exercise.model.ActivityType
import org.circa.exercise.model.Phase
import org.circa.exercise.model.Profile
import org.circa.exercise.model.Summary
import org.circa.exercise.model.WorkoutState
import org.circa.exercise.model.Zones

/** GPS indicator: blinking while searching, solid green for 3 s after the first fix, then hidden. */
enum class GpsState { NONE, SEARCHING, FIXED_NEW, FIXED }

/** An immutable view of the running workout for the UI (published once a second and on every change). */
data class LiveView(
    val type: ActivityType,
    val phase: Phase,
    val activeMs: Long,
    val hr: Int?,
    val zone: Int,
    val maxHr: Int,
    val distanceM: Double,
    val paceSecPerKm: Double?,
    val speedKmh: Double?,
    val kcal: Double,
    val steps: Long,
    val zoneMs: List<Long>,
    val gps: GpsState,
    /** Identifies the workout (its start time): the UI starts each new workout on the first page. */
    val startMs: Long = 0L,
    /** An auto-detected walk/run, and whether it still waits for Keep / Discard. */
    val auto: Boolean = false,
    val autoPending: Boolean = false,
    /** A GPS activity recorded without GPS (an auto workout): the controls offer "Use GPS". */
    val canUseGps: Boolean = false,
) {
    val hrScale: Float get() = Zones.scale(hr, maxHr)
}

/**
 * Process-wide state shared by the service, the activities and the sync provider. The service is the only writer of
 * [view]; [pending] is the finished workout waiting for "Done" on the summary screen.
 */
object Live {
    val view = MutableStateFlow<LiveView?>(null)
    val pending = MutableStateFlow<Summary?>(null)

    /** The app's activity is started (visible): the service delivers live, not in batches. */
    @Volatile var uiVisible = false

    /**
     * The launcher's always-on face shows the workout ([StateProvider] `set_ambient`): with the screen off the service
     * delivers every [org.circa.exercise.model.Batching.GLANCE_LATENCY_MS] instead of 30 s and tells the launcher
     * after each catch-up. Cleared when the screen turns on (the launcher sets it again on the next doze), so a
     * launcher that died while dozing cannot leave it on.
     */
    @Volatile var ambientGlance = false

    /** `elapsedRealtime` when [view] was last published (the AOD's age of the heart rate). */
    @Volatile var viewElapsed = 0L

    /** Emulator-only fake heart rate (DebugReceiver); null = off. */
    @Volatile var fakeHr: Int? = null

    @Volatile private var loaded = false

    /** Load what is on disk once per process (a finished-but-unsaved summary; a running session is the service's). */
    fun ensureLoaded(ctx: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val st = Storage(ctx)
            pending.value = st.loadPending()
            loaded = true
        }
    }

    /** Wall-clock time of this boot. */
    fun bootWallMs(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    /**
     * The session on disk that the service will continue: active and not stale ([Workout.isStale]: a recording cut by
     * a power-off, or an auto one without data for too long). A stale one is not "recording" for anyone (launcher
     * indicator, auto-detection); the service ends it at its last data on its next start.
     */
    private fun activeOnDisk(ctx: Context) =
        Storage(ctx).loadActive()?.takeIf { it.isActive && !it.isStale(System.currentTimeMillis(), bootWallMs()) }

    /** A session is on disk that should be closed (stale) while no service holds a workout in this process. */
    fun staleOnDisk(ctx: Context): Boolean =
        view.value == null && Storage(ctx).loadActive()?.isStale(System.currentTimeMillis(), bootWallMs()) == true

    /** True while a workout is recording or paused (also before the service restored it after a process death). */
    fun isRecording(ctx: Context): Boolean {
        view.value?.let { return it.phase != Phase.FINISHED }
        return activeOnDisk(ctx) != null
    }

    /** The active workout's type (recording or paused), or null. */
    fun activeType(ctx: Context): ActivityType? {
        view.value?.let { return if (it.phase != Phase.FINISHED) it.type else null }
        return activeOnDisk(ctx)?.type
    }

    /**
     * The running workout for the launcher's state provider ([StateProvider]): the workout in memory, else the
     * snapshot on disk (a service that has not been restored yet), else idle. Never throws.
     */
    fun state(ctx: Context): WorkoutState {
        view.value?.takeIf { it.phase != Phase.FINISHED }?.let { return WorkoutState.of(it.type.id, it.phase, it.startMs) }
        val w = activeOnDisk(ctx)
        return if (w != null) WorkoutState.of(w.type.id, w.phase, w.startMs) else WorkoutState.IDLE_STATE
    }

    fun profile(ctx: Context): Profile {
        val cr = ctx.contentResolver
        fun s(k: String) = runCatching { Settings.Secure.getString(cr, k) }.getOrNull()
        return Profile.parse(
            s("circa_profile_birth_year"), s("circa_profile_weight_kg"), s("circa_profile_height_cm"),
            s("circa_profile_sex"), s("circa_profile_max_hr"),
        )
    }
}
