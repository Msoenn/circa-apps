package org.circa.launcher.model

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Whether the always-on face should show at all, like stock Wear: not while the watch is on the
 * charger and not once it has been off the wrist for [OFF_WRIST_GRACE_MILLIS]. The dream then
 * turns the display off (`Display.STATE_OFF` while still dozing) instead of drawing; no setting is
 * written, so nothing sticks if the launcher dies, and the user's always-on setting (or Bedtime's
 * override of it) stays the one that decides whether there is an AOD in the first place.
 *
 * The off-wrist grace is checked at the dream's minute ticks, so the face goes off 30-90 s after the
 * watch is taken off without any wake of its own, and a brief off-body flicker never turns it off.
 * Coming back (on the wrist again, unplugged) is immediate.
 */
object AodPresence {

    /** Why the AOD is off. */
    enum class Reason(val label: String) {
        CHARGING("charging"),
        OFF_WRIST("off the wrist"),
    }

    /** How long the watch must have been off the wrist before the face goes off. */
    const val OFF_WRIST_GRACE_MILLIS = 30_000L

    /**
     * The reason to hide the face now, or null to show it. [offBodySinceElapsed] is the
     * `elapsedRealtime` the watch left the wrist ([WristPresence]), null while it is on the wrist
     * or the state is unknown (no sensor: treated as worn).
     */
    fun hideReason(
        plugged: Boolean,
        offBodySinceElapsed: Long?,
        nowElapsed: Long,
        graceMillis: Long = OFF_WRIST_GRACE_MILLIS,
    ): Reason? = when {
        plugged -> Reason.CHARGING
        offBodySinceElapsed != null && nowElapsed - offBodySinceElapsed >= graceMillis -> Reason.OFF_WRIST
        else -> null
    }
}

/**
 * The process's last known wrist state, published by `WakeGestures` (which owns the off-body
 * sensor) and read by the always-on dream. Main thread only, like both of them.
 */
object WristPresence {

    /** `elapsedRealtime` when the watch left the wrist; null while on it or unknown. */
    var offBodySinceElapsed: Long? = null
        private set

    /**
     * The last reading itself: true = on the wrist, false = off it, null = no reading yet (no sensor,
     * or none delivered since the process started). The always-on face treats null as worn; the
     * on-wrist trust agent ([org.circa.launcher.OnWristTrustAgent]) treats it as *not* worn (fail closed).
     */
    var onWrist: Boolean? = null
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /**
     * One off-body reading at [nowElapsed]. A repeated "off" keeps the original time, so the grace
     * runs from when the watch actually left the wrist. Listeners hear only real changes.
     */
    fun update(offBody: Boolean, nowElapsed: Long) {
        val before = offBodySinceElapsed
        val wasOn = onWrist
        offBodySinceElapsed = if (offBody) before ?: nowElapsed else null
        onWrist = !offBody
        if (offBodySinceElapsed != before || onWrist != wasOn) listeners.forEach { it() }
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** Back to "unknown" (tests). */
    fun reset() {
        offBodySinceElapsed = null
        onWrist = null
        listeners.clear()
    }
}
