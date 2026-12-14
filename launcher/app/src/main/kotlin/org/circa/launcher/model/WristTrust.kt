package org.circa.launcher.model

/**
 * "On-wrist unlock" (stock Wear's on-body unlock): after the PIN has been entered *on the wrist*,
 * the watch stays unlocked for as long as it stays on the wrist, up to an optional cap. The pure
 * decision behind [org.circa.launcher.OnWristTrustAgent]; nothing here touches Android, so it is unit
 * tested in `WristTrustTest`.
 *
 * The platform (TrustManagerService) enforces the hard rules on top of this: no trust before the first
 * unlock after boot, after a lockout, after lockdown, or 72 h after the last PIN; trust can only start
 * while the device is unlocked; and the trust ends if the agent's process dies. This class adds:
 *
 * * a **session** starts only with a correct PIN entered while the watch is known to be on the wrist;
 * * any reading other than "on the wrist" (off, or no reading at all) ends the session for good - the
 *   next session needs a new PIN, so a watch taken off and put on someone else's wrist is locked;
 * * the session ends [maxHours] after the PIN (0 = no cap of our own, the platform's limits only);
 * * the setting being off ends it too.
 *
 * Extra end conditions (Bedtime, for example) go into [decide] as another input.
 */
class WristTrust {

    /** What the agent should do now. */
    sealed interface Decision {
        /** Grant trust for [durationMs] (0 = until revoked). */
        data class Grant(val durationMs: Long) : Decision

        /** Revoke trust (no-op when none is granted). */
        data class Revoke(val reason: String) : Decision
    }

    /** `elapsedRealtime` of the PIN entry that started the current session, or null. */
    var sessionStartElapsed: Long? = null
        private set

    /**
     * A credential unlock (onUnlockAttempt(true)). Starts a session only when the watch is on the wrist
     * right now; a PIN typed with the watch on the table does not keep it unlocked when it is put on.
     */
    fun onCredentialUnlock(onWrist: Boolean?, nowElapsed: Long) {
        sessionStartElapsed = if (onWrist == true) nowElapsed else null
    }

    /** A wrist reading (or the loss of it). Anything but "on" ends the session. */
    fun onWristChanged(onWrist: Boolean?) {
        if (onWrist != true) sessionStartElapsed = null
    }

    /** The platform's own expiry of our grant (the cap reached): the session is over. */
    fun onExpired() {
        sessionStartElapsed = null
    }

    /**
     * The decision for the current state. [enabled] is the "On-wrist unlock" setting,
     * [maxHours] the cap (0 = none, negative is treated as the default).
     */
    fun decide(enabled: Boolean, onWrist: Boolean?, maxHours: Int, nowElapsed: Long): Decision {
        val start = sessionStartElapsed
        return when {
            !enabled -> Decision.Revoke("disabled")
            onWrist == null -> Decision.Revoke("wrist unknown")
            !onWrist -> Decision.Revoke("off the wrist")
            start == null -> Decision.Revoke("no PIN on the wrist")
            else -> {
                val hours = if (maxHours < 0) DEFAULT_MAX_HOURS else maxHours
                if (hours == 0) {
                    Decision.Grant(0L)
                } else {
                    val remaining = hours * HOUR_MS - (nowElapsed - start)
                    if (remaining > 0) Decision.Grant(remaining) else Decision.Revoke("cap reached")
                }
            }
        }
    }

    companion object {
        /** `Settings.Secure`: "0" turns "On-wrist unlock" off; unset or anything else is on. */
        const val ENABLED_KEY = "circa_wrist_trust"

        /** `Settings.Global`: hours a session may last after the PIN; 0 = platform limits only. */
        const val MAX_HOURS_KEY = "circa_wrist_trust_max_hours"

        const val DEFAULT_MAX_HOURS = 12

        private const val HOUR_MS = 3_600_000L

        fun parseEnabled(raw: String?): Boolean = raw?.trim() != "0"

        fun parseMaxHours(raw: String?): Int = raw?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: DEFAULT_MAX_HOURS
    }
}
