package android.service.trust

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Compile-only stub of the @SystemApi class (frameworks/base core/java/android/service/trust). Kotlin, not Java: the
 * Java compile of an Android library needs the JDK image transform, which fails with this SDK's
 * core-for-system-modules.jar. Signatures match the framework's; nothing here runs.
 */
@Suppress("unused", "UNUSED_PARAMETER")
open class TrustAgentService : Service() {
    override fun onBind(intent: Intent?): IBinder? = throw RuntimeException("Stub!")
    open fun onUnlockAttempt(successful: Boolean): Unit = throw RuntimeException("Stub!")
    open fun onTrustTimeout(): Unit = throw RuntimeException("Stub!")
    open fun onDeviceLocked(): Unit = throw RuntimeException("Stub!")
    open fun onDeviceUnlocked(): Unit = throw RuntimeException("Stub!")
    fun grantTrust(message: CharSequence, durationMs: Long, flags: Int): Unit = throw RuntimeException("Stub!")
    fun revokeTrust(): Unit = throw RuntimeException("Stub!")
    fun setManagingTrust(managingTrust: Boolean): Unit = throw RuntimeException("Stub!")
    fun lockUser(): Unit = throw RuntimeException("Stub!")
}
