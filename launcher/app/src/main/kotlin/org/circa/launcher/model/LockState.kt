package org.circa.launcher.model

/**
 * How the launcher treats the keyguard. With "On-wrist unlock" (OnWristTrustAgent) the keyguard still
 * comes up at every screen-off, but the device is *trusted*: `KeyguardManager.isDeviceLocked` is false and the
 * system dismisses the keyguard without the PIN. The launcher then shows the normal (unlocked) face and asks
 * for that silent dismissal itself, so a wake on the wrist never lands on the locked face.
 */
enum class LockState {
    /** No keyguard. */
    UNLOCKED,

    /** Keyguard up, but trusted: dismiss it without a PIN. */
    TRUSTED,

    /** Keyguard up and the PIN is needed: the locked face. */
    LOCKED;

    companion object {
        fun of(keyguardLocked: Boolean, deviceLocked: Boolean): LockState = when {
            !keyguardLocked -> UNLOCKED
            deviceLocked -> LOCKED
            else -> TRUSTED
        }
    }
}
