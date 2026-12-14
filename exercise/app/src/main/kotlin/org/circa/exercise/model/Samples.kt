package org.circa.exercise.model

/**
 * One sensor reading with the time it was taken (wall clock ms, from the event's own timestamp, not its arrival).
 * With the screen off the sensors and GNSS batch their readings and deliver them up to [Batching.LATENCY_MS] late;
 * [Workout.advance] replays them second by second, so a batch gives the same rows and totals as live delivery.
 */
sealed class Sample(val timeMs: Long) {
    class Hr(timeMs: Long, val bpm: Int) : Sample(timeMs)
    /** TYPE_STEP_COUNTER value (cumulative since boot). */
    class Steps(timeMs: Long, val counter: Long) : Sample(timeMs)
    class Loc(timeMs: Long, val lat: Double, val lon: Double, val alt: Double?, val accuracy: Float?) : Sample(timeMs)
}

object Batching {
    /** Sensor maxReportLatency, GNSS max update delay and the heartbeat alarm while nobody looks at the screen. */
    const val LATENCY_MS = 30_000L
    /** The heartbeat when the heart-rate sensor cannot buffer a whole batch (no FIFO, not a wake-up sensor). */
    const val SHORT_HEARTBEAT_MS = 15_000L
    /** A catch-up never replays more than this; a longer gap (the process was dead) is skipped like before. */
    const val MAX_CATCHUP_MS = 30 * 60_000L

    /**
     * A sensor/location event's elapsed-realtime timestamp (ns, CLOCK_BOOTTIME) as wall-clock ms, given the two
     * clocks now. Never in the future; a timestamp more than [MAX_CATCHUP_MS] old (a bogus clock) counts as now.
     */
    fun wallMs(eventNanos: Long, nowWallMs: Long, nowElapsedNanos: Long): Long {
        val ageMs = (nowElapsedNanos - eventNanos) / 1_000_000
        return if (ageMs < 0 || ageMs > MAX_CATCHUP_MS) nowWallMs else nowWallMs - ageMs
    }

    /**
     * Sensor max report latency while the launcher's always-on face shows the workout ("glance"): the AOD heart rate
     * is at most this old plus one catch-up. GNSS stays at [LATENCY_MS] (the AOD shows no distance).
     */
    const val GLANCE_LATENCY_MS = 10_000L

    /** How readings are delivered: at once (someone looks), every 10 s (the AOD shows the workout), or batched. */
    enum class Delivery { LIVE, GLANCE, BATCHED }

    fun delivery(looking: Boolean, ambientGlance: Boolean): Delivery = when {
        looking -> Delivery.LIVE
        ambientGlance -> Delivery.GLANCE
        else -> Delivery.BATCHED
    }

    /** The sensors' max report latency for [d]. */
    fun sensorLatencyMs(d: Delivery): Long = when (d) {
        Delivery.LIVE -> 0L
        Delivery.GLANCE -> GLANCE_LATENCY_MS
        Delivery.BATCHED -> LATENCY_MS
    }

    /**
     * The heartbeat interval for a heart-rate sensor with this FIFO (events) and wake-up flag. In [Delivery.GLANCE] a
     * wake-up HR sensor wakes the CPU with its own 10 s batches (each one triggers a catch-up), so the heartbeat stays
     * as it is; without a wake-up sensor the heartbeat itself runs every [GLANCE_LATENCY_MS] (an allow-while-idle
     * alarm, rate-limited in deep doze - the logged fallback).
     */
    fun heartbeatMs(hrFifoMaxEvents: Int?, hrWakeUp: Boolean, d: Delivery = Delivery.BATCHED): Long {
        val batched = if (hrFifoMaxEvents == null || hrWakeUp || hrFifoMaxEvents >= LATENCY_MS / 1000) LATENCY_MS else SHORT_HEARTBEAT_MS
        return if (d == Delivery.GLANCE && !hrWakeUp) minOf(batched, GLANCE_LATENCY_MS) else batched
    }
}
