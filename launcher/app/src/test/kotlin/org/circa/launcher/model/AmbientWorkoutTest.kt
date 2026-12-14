package org.circa.launcher.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AmbientWorkoutTest {
    private fun wk(paused: Boolean = false, hr: Int? = 142, at: Long = 100_000L) =
        AmbientWorkout("run", paused, activeMs = 600_000L, atElapsed = at, hr = hr, zone = 3, maxHr = 190)

    @Test fun heartRateGoesStaleAfterThirtySeconds() {
        val w = wk()
        assertEquals(142, w.hrAt(100_000L))
        assertEquals(142, w.hrAt(130_000L))
        assertNull(w.hrAt(130_001L))
        assertEquals("142", AmbientWorkout.hrText(w.hrAt(110_000L)))
        assertEquals("--", AmbientWorkout.hrText(w.hrAt(200_000L)))
        assertEquals("--", AmbientWorkout.hrText(wk(hr = null).hrAt(100_000L)))
        assertNull(wk(at = 0L).hrAt(10L))   // no timestamp: never shown
    }

    @Test fun activeTimeRunsWhileRecordingAndFreezesWhilePaused() {
        assertEquals(660_000L, wk().activeAt(160_000L))
        assertEquals(600_000L, wk(paused = true).activeAt(160_000L))
        assertEquals(600_000L, wk().activeAt(50_000L))    // clock before the row: no negative
    }

    @Test fun elapsedHasNoSeconds() {
        assertEquals("0 min", AmbientWorkout.elapsedText(59_999L))
        assertEquals("42 min", AmbientWorkout.elapsedText(42 * 60_000L + 30_000L))
        assertEquals("1 h 05", AmbientWorkout.elapsedText(65 * 60_000L))
        assertEquals("0 min", AmbientWorkout.elapsedText(-5L))
    }

    @Test fun zoneScale() {
        assertEquals(0f, wk(hr = 95).scaleAt(100_000L), 0.001f)       // 50 % of max
        assertEquals(1f, wk(hr = 190).scaleAt(100_000L), 0.001f)
        assertEquals(0.5f, wk(hr = 142).scaleAt(100_000L), 0.01f)
        assertEquals(0f, wk().scaleAt(500_000L), 0.001f)               // stale
    }

    @Test fun wakeTarget() {
        val th = 15_000L
        assertEquals(WakeTarget.STAY, WakeTarget.of(null, th, workoutActive = true))
        assertEquals(WakeTarget.STAY, WakeTarget.of(14_999L, th, workoutActive = true))
        assertEquals(WakeTarget.WORKOUT, WakeTarget.of(15_000L, th, workoutActive = true))
        assertEquals(WakeTarget.FACE, WakeTarget.of(60_000L, th, workoutActive = false))
    }
}
