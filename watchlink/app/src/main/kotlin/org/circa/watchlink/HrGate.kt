package org.circa.watchlink

/**
 * Freshness gate for heart-rate events. Pure Kotlin, host-tested; [Sensors] owns one and feeds it every HR event.
 *
 * Android hands every new listener of an on-change sensor the sensor's cached last event, with that event's
 * original timestamp. On the watch a 5-minute window used to end on that replay 20-60 ms after opening, so the
 * stored "sample" was whatever the PPG last measured, possibly hours earlier. The gate accepts an event only when it
 * was measured after the sensor was turned on ([onNs], elapsedRealtimeNanos, the clock of SensorEvent.timestamp) and
 * after the last accepted event; the second rule also drops the duplicate delivery while [Sensors] switches between
 * the wake-up and non-wakeup variants of the sensor.
 *
 * Dropped events are counted, with the age of the oldest one, so the per-window log can show whether the timestamp
 * clock is what this assumes (a fresh reading must never show up as "stale").
 */
class HrGate {
    private var onNs = Long.MAX_VALUE
    private var lastNs = Long.MIN_VALUE
    private var dropped = 0
    private var oldestAgeNs = 0L

    /** The sensor was turned on at [nowNs]: events measured before it are replays. */
    fun sensorOn(nowNs: Long) {
        onNs = nowNs
        lastNs = Long.MIN_VALUE
    }

    /** True when the event measured at [eventNs] (seen at [nowNs]) is fresh; false drops and counts it. */
    fun accept(eventNs: Long, nowNs: Long): Boolean {
        if (eventNs > onNs && eventNs > lastNs) {
            lastNs = eventNs
            return true
        }
        dropped++
        oldestAgeNs = Math.max(oldestAgeNs, nowNs - eventNs)
        return false
    }

    /** Events dropped since the last [resetStats]. */
    fun dropped(): Int = dropped

    /** Age (at delivery) of the oldest dropped event since the last [resetStats], in ms; 0 when none. */
    fun oldestDroppedAgeMs(): Long = oldestAgeNs / 1_000_000L

    fun resetStats() {
        dropped = 0
        oldestAgeNs = 0L
    }
}
