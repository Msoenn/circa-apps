package org.circa.launcher.model

import org.circa.launcher.model.AodPresence.Reason
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AodPresenceTest {

    private val grace = AodPresence.OFF_WRIST_GRACE_MILLIS

    @After
    fun tearDown() = WristPresence.reset()

    @Test
    fun wornAndUnpluggedShowsTheFace() {
        assertNull(AodPresence.hideReason(plugged = false, offBodySinceElapsed = null, nowElapsed = 1_000_000L))
    }

    @Test
    fun chargingHidesTheFaceAtOnce() {
        assertEquals(Reason.CHARGING, AodPresence.hideReason(plugged = true, offBodySinceElapsed = null, nowElapsed = 0L))
        // Charging wins over a fresh off-wrist reading.
        assertEquals(Reason.CHARGING, AodPresence.hideReason(plugged = true, offBodySinceElapsed = 0L, nowElapsed = 1L))
    }

    @Test
    fun offTheWristHidesOnlyAfterTheGrace() {
        val off = 100_000L
        assertNull(AodPresence.hideReason(false, off, off))
        assertNull(AodPresence.hideReason(false, off, off + grace - 1))
        assertEquals(Reason.OFF_WRIST, AodPresence.hideReason(false, off, off + grace))
        assertEquals(Reason.OFF_WRIST, AodPresence.hideReason(false, off, off + 10 * grace))
    }

    @Test
    fun graceIsConfigurable() {
        assertNull(AodPresence.hideReason(false, 0L, 9L, graceMillis = 10L))
        assertEquals(Reason.OFF_WRIST, AodPresence.hideReason(false, 0L, 10L, graceMillis = 10L))
    }

    @Test
    fun wristPresenceKeepsTheTimeTheWatchLeftTheWrist() {
        var changes = 0
        val listener = { changes++; Unit }
        WristPresence.addListener(listener)

        WristPresence.update(offBody = true, nowElapsed = 1_000L)
        // A repeated "off" (for example a re-registration) does not restart the grace.
        WristPresence.update(offBody = true, nowElapsed = 5_000L)
        assertEquals(1_000L, WristPresence.offBodySinceElapsed)
        assertEquals(1, changes)

        WristPresence.update(offBody = false, nowElapsed = 6_000L)
        assertNull(WristPresence.offBodySinceElapsed)
        assertEquals(2, changes)

        WristPresence.removeListener(listener)
        WristPresence.update(offBody = true, nowElapsed = 7_000L)
        assertEquals(2, changes)
    }

    @Test
    fun aFlickerBackOnTheWristResetsTheGrace() {
        WristPresence.update(offBody = true, nowElapsed = 0L)
        WristPresence.update(offBody = false, nowElapsed = 10_000L)
        WristPresence.update(offBody = true, nowElapsed = 20_000L)
        val since = WristPresence.offBodySinceElapsed
        assertNull(AodPresence.hideReason(false, since, 20_000L + grace - 1))
        assertEquals(Reason.OFF_WRIST, AodPresence.hideReason(false, since, 20_000L + grace))
    }
}
