package org.circa.launcher.model

/**
 * What the always-on face shows while a workout records (the exercise app's `/ambient` row): heart rate, active
 * time, zone. Pure, so the formats and the staleness rule are unit tested (`AmbientWorkoutTest`).
 *
 * The numbers are computed by the exercise service at [atElapsed] (`elapsedRealtime`, the same clock in every
 * process) and arrive every ~10 s while the face shows them. The active time is extrapolated to now while recording;
 * the heart rate is shown only while at most [HR_STALE_MS] old, else "--" (a sensor that stopped delivering must
 * not leave an old number on the wrist).
 */
data class AmbientWorkout(
    val activity: String,
    val paused: Boolean,
    val activeMs: Long,
    val atElapsed: Long,
    val hr: Int?,
    val zone: Int,
    val maxHr: Int,
) {
    /** Active time at [nowElapsed]: frozen while paused, extrapolated while recording. */
    fun activeAt(nowElapsed: Long): Long =
        if (paused || atElapsed <= 0L) activeMs else activeMs + (nowElapsed - atElapsed).coerceAtLeast(0L)

    /** The heart rate to show at [nowElapsed], or null ("--") when there is none or it is too old. */
    fun hrAt(nowElapsed: Long): Int? = hr?.takeIf { it > 0 && atElapsed > 0L && nowElapsed - atElapsed <= HR_STALE_MS }

    /** Where the HR sits on the zone scale (50 %..100 % of max HR), 0..1, like the live screen's ring. */
    fun scaleAt(nowElapsed: Long): Float {
        val bpm = hrAt(nowElapsed) ?: return 0f
        if (maxHr <= 0) return 0f
        return ((bpm.toFloat() / maxHr - 0.5f) / 0.5f).coerceIn(0f, 1f)
    }

    companion object {
        /** Older than this, the AOD heart rate shows "--" (three missed 10 s updates). */
        const val HR_STALE_MS = 30_000L

        const val NO_HR = "--"

        fun hrText(bpm: Int?): String = bpm?.toString() ?: NO_HR

        /**
         * Active time without seconds (the AOD updates every ~10 s, a seconds digit would jump): "0 min", "42 min",
         * "1 h 05".
         */
        fun elapsedText(activeMs: Long): String {
            val minutes = (activeMs.coerceAtLeast(0L) / 60_000L)
            return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${(minutes % 60).toString().padStart(2, '0')}"
        }
    }
}

/**
 * Which screen a wake lands on ([org.circa.launcher.WatchFaceReturn]): after a long enough screen-off, the watch face,
 * except while a workout records or is paused - then the workout's live screen (stock Wear returns to the ongoing
 * workout too). A short screen-off keeps whatever was on screen.
 */
enum class WakeTarget {
    STAY, FACE, WORKOUT;

    companion object {
        fun of(screenOffForMs: Long?, thresholdMs: Long, workoutActive: Boolean): WakeTarget = when {
            screenOffForMs == null || screenOffForMs < thresholdMs -> STAY
            workoutActive -> WORKOUT
            else -> FACE
        }
    }
}
