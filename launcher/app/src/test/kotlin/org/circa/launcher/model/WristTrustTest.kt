package org.circa.launcher.model

import org.circa.launcher.model.WristTrust.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WristTrustTest {
    private val hour = 3_600_000L

    private fun session(at: Long = 1_000L) = WristTrust().apply { onCredentialUnlock(onWrist = true, nowElapsed = at) }

    @Test fun pinOnTheWristStartsASessionCappedAtTheMaxHours() {
        val t = session(1_000L)
        assertEquals(Decision.Grant(12 * hour), t.decide(true, true, 12, 1_000L))
        assertEquals(Decision.Grant(12 * hour - 5_000L), t.decide(true, true, 12, 6_000L))
    }

    @Test fun noPinMeansNoTrust() {
        // Before any PIN (e.g. after boot, or a restarted agent) nothing is granted, even on the wrist.
        assertEquals(Decision.Revoke("no PIN on the wrist"), WristTrust().decide(true, true, 12, 0L))
    }

    @Test fun pinEnteredOffTheWristOrWithoutAReadingDoesNotStartASession() {
        val off = WristTrust().apply { onCredentialUnlock(onWrist = false, nowElapsed = 0L) }
        assertNull(off.sessionStartElapsed)
        assertEquals(Decision.Revoke("no PIN on the wrist"), off.decide(true, true, 12, 1L))
        val unknown = WristTrust().apply { onCredentialUnlock(onWrist = null, nowElapsed = 0L) }
        assertNull(unknown.sessionStartElapsed)
    }

    @Test fun takingItOffEndsTheSessionForGood() {
        val t = session()
        t.onWristChanged(false)
        assertEquals(Decision.Revoke("off the wrist"), t.decide(true, false, 12, 2_000L))
        // Back on the wrist (maybe someone else's): still no trust until a new PIN.
        t.onWristChanged(true)
        assertEquals(Decision.Revoke("no PIN on the wrist"), t.decide(true, true, 12, 3_000L))
        t.onCredentialUnlock(true, 4_000L)
        assertEquals(Decision.Grant(12 * hour), t.decide(true, true, 12, 4_000L))
    }

    @Test fun lostSensorFailsClosed() {
        val t = session()
        t.onWristChanged(null)
        assertEquals(Decision.Revoke("wrist unknown"), t.decide(true, null, 12, 2_000L))
        assertNull(t.sessionStartElapsed)
    }

    @Test fun capReachedAndExpiry() {
        val t = session(0L)
        assertEquals(Decision.Revoke("cap reached"), t.decide(true, true, 12, 12 * hour))
        val u = session(0L)
        u.onExpired()
        assertEquals(Decision.Revoke("no PIN on the wrist"), u.decide(true, true, 12, 1L))
    }

    @Test fun zeroHoursMeansPlatformLimitsOnly() {
        assertEquals(Decision.Grant(0L), session(0L).decide(true, true, 0, 100 * hour))
    }

    @Test fun settingOffRevokesButKeepsTheSession() {
        val t = session()
        assertEquals(Decision.Revoke("disabled"), t.decide(false, true, 12, 2_000L))
        assertEquals(Decision.Grant(12 * hour - 1_000L), t.decide(true, true, 12, 2_000L))
    }

    @Test fun settingsParse() {
        assertEquals(true, WristTrust.parseEnabled(null))
        assertEquals(true, WristTrust.parseEnabled("1"))
        assertEquals(false, WristTrust.parseEnabled(" 0 "))
        assertEquals(12, WristTrust.parseMaxHours(null))
        assertEquals(12, WristTrust.parseMaxHours("x"))
        assertEquals(12, WristTrust.parseMaxHours("-3"))
        assertEquals(0, WristTrust.parseMaxHours("0"))
        assertEquals(24, WristTrust.parseMaxHours("24"))
    }

    @Test fun lockState() {
        assertEquals(LockState.UNLOCKED, LockState.of(keyguardLocked = false, deviceLocked = false))
        assertEquals(LockState.LOCKED, LockState.of(keyguardLocked = true, deviceLocked = true))
        assertEquals(LockState.TRUSTED, LockState.of(keyguardLocked = true, deviceLocked = false))
    }
}
