package org.circa.launcher

import android.app.KeyguardManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.trust.TrustAgentService
import android.util.Log
import org.circa.launcher.model.WristPresence
import org.circa.launcher.model.WristTrust

/**
 * "On-wrist unlock": a trust agent that keeps the device unlocked while the watch stays on the wrist
 * after a PIN entered on the wrist (policy: [WristTrust]). The wrist state comes from [WristPresence], which
 * [WakeGestures] feeds from the wake-up off-body sensor in this same process (or, on the emulator, from the
 * shell-only `DEBUG_OFFBODY` broadcast).
 *
 * Why a trust agent and not a keyguard hook: the platform keeps every hard rule (no trust before the first
 * unlock after boot, after a lockout or lockdown, 72 h after the last PIN; trust only starts while unlocked),
 * and the trust ends by itself if this process dies (TrustAgentWrapper drops it on disconnect) - it fails
 * closed. The agent is enabled without a Settings UI: TrustManagerService enables a new *system* agent it
 * discovers (`checkNewAgentsForUser`) as long as `config_defaultTrustAgent` stays empty.
 *
 * Granting only matters while the device is unlocked, so a grant is attempted after a credential unlock
 * ([onDeviceUnlocked]) and whenever the inputs change while unlocked; any change for the worse revokes at once.
 * Locking itself (taken off -> lock now) stays with WakeGestures' "Lock when taken off".
 */
class OnWristTrustAgent : TrustAgentService() {

    private val policy = WristTrust()
    private val handler = Handler(Looper.getMainLooper())
    /** Whether our last call was a grant (for the log; the platform keeps the real state). */
    private var granted = false

    private val wristListener: () -> Unit = {
        val onWrist = WristPresence.onWrist
        policy.onWristChanged(onWrist)
        apply("wrist ${onWrist ?: "unknown"}")
    }

    private val settingsObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = apply("setting")
    }

    override fun onCreate() {
        super.onCreate()
        setManagingTrust(true)
        WristPresence.addListener(wristListener)
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(WristTrust.ENABLED_KEY), false, settingsObserver,
        )
        contentResolver.registerContentObserver(
            Settings.Global.getUriFor(WristTrust.MAX_HOURS_KEY), false, settingsObserver,
        )
        Log.i(TAG, "created; wrist=${WristPresence.onWrist} enabled=${enabled()} maxHours=${maxHours()}")
    }

    override fun onDestroy() {
        WristPresence.removeListener(wristListener)
        contentResolver.unregisterContentObserver(settingsObserver)
        super.onDestroy()
    }

    override fun onUnlockAttempt(successful: Boolean) {
        if (!successful) return
        policy.onCredentialUnlock(WristPresence.onWrist, SystemClock.elapsedRealtime())
        Log.i(TAG, "PIN entered; wrist=${WristPresence.onWrist} session=${policy.sessionStartElapsed != null}")
    }

    override fun onDeviceUnlocked() = apply("unlocked")

    override fun onTrustTimeout() {
        policy.onExpired()
        granted = false
        Log.i(TAG, "trust expired (cap)")
    }

    private fun apply(why: String) {
        val decision = policy.decide(enabled(), WristPresence.onWrist, maxHours(), SystemClock.elapsedRealtime())
        when (decision) {
            is WristTrust.Decision.Grant -> {
                // Trust can only start while unlocked (TrustManagerService.updateTrust); a grant while locked
                // would only sit there until the next PIN, which re-evaluates anyway.
                if (deviceLocked()) return
                runCatching { grantTrust(getString(R.string.wrist_trust_message), decision.durationMs, 0) }
                    .onSuccess {
                        if (!granted) Log.i(TAG, "granted ($why), duration=${decision.durationMs} ms")
                        granted = true
                    }
                    .onFailure { Log.w(TAG, "grantTrust failed", it) }
            }
            is WristTrust.Decision.Revoke -> {
                val had = granted
                runCatching { revokeTrust() }.onFailure { Log.w(TAG, "revokeTrust failed", it) }
                granted = false
                if (had) Log.i(TAG, "revoked ($why): ${decision.reason}")
            }
        }
    }

    private fun deviceLocked(): Boolean = getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false

    private fun enabled(): Boolean =
        WristTrust.parseEnabled(Settings.Secure.getString(contentResolver, WristTrust.ENABLED_KEY))

    private fun maxHours(): Int =
        WristTrust.parseMaxHours(Settings.Global.getString(contentResolver, WristTrust.MAX_HOURS_KEY))

    private companion object {
        const val TAG = "CircaWristTrust"
    }
}
