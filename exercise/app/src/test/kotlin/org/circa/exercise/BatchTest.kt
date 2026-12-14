package org.circa.exercise

import org.circa.exercise.model.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Batched delivery (screen off) must give exactly what live delivery gives: [Workout.advance]. */
class BatchTest {
    private val t0 = 1_700_000_000_000L

    /** Three minutes of a run: HR every second (crossing zones), steps every 2 s, a fix every second heading north. */
    private fun samples(): List<Sample> = buildList {
        for (s in 1..180) {
            val t = t0 + s * 1000L - 300   // not on the tick: sensors have their own phase
            val bpm = when { s < 60 -> 120; s < 120 -> 150; else -> 175 }
            add(Sample.Hr(t, bpm))
            if (s % 2 == 0) add(Sample.Steps(t - 100, 1_000L + s * 3L / 2))
            add(Sample.Loc(t - 50, 48.0 + s * 3.0e-5, 11.0, 500.0, 5f))   // ~3.3 m/s
        }
    }

    private fun workout() = Workout(ActivityType.RUN, t0, 190, 30, 70.0, Sex.MALE)

    private fun summaryOf(w: Workout, rows: List<String>) =
        listOf(rows.joinToString("\n"), w.zoneMs.toList(), w.kcal, w.hrAvg, w.hrMax, w.steps, w.distanceM, w.splitAt.toList(), w.route.size)

    /** Deliver each sample when taken and advance every second; pause at 100 s for 20 s. Returns rows and buzzes. */
    private fun live(): Triple<Workout, List<String>, Int> {
        val w = workout(); val rows = ArrayList<String>(); var buzz = 0
        val all = samples(); val buf = ArrayList<Sample>(); var i = 0
        var t = t0
        while (t < t0 + 181_000) {
            t += 1000
            while (i < all.size && all[i].timeMs <= t) buf += all[i++]
            w.advance(buf, t).forEach { rows += it.csvRow; if (it.zoneAnnounced) buzz++ }
            if (t == t0 + 100_000) w.pause(t)
            if (t == t0 + 120_000) w.resume(t)
        }
        return Triple(w, rows, buzz)
    }

    /** The same samples in 30 s batches (plus the pause/resume, each preceded by a catch-up as the service does). */
    private fun batched(batchMs: Long): Triple<Workout, List<String>, Int> {
        val w = workout(); val rows = ArrayList<String>(); var buzz = 0
        val all = samples(); val buf = ArrayList<Sample>(); var i = 0
        fun deliverAndAdvance(now: Long) {
            while (i < all.size && all[i].timeMs <= now) buf += all[i++]
            var z = false
            w.advance(buf, now).forEach { rows += it.csvRow; if (it.zoneAnnounced) z = true }
            if (z) buzz++
        }
        val events = (listOf(t0 + 100_000, t0 + 120_000) + (1..6).map { t0 + it * batchMs }).sorted()
        for (e in events) {
            deliverAndAdvance(e)
            if (e == t0 + 100_000) w.pause(e)
            if (e == t0 + 120_000) w.resume(e)
        }
        deliverAndAdvance(t0 + 181_000)
        return Triple(w, rows, buzz)
    }

    @Test fun batchesGiveTheSameRowsAndTotalsAsLive() {
        val (lw, lrows, _) = live()
        val (bw, brows, _) = batched(30_000)
        assertEquals(181 - 20, lrows.size)   // one row per recording second, none while paused
        assertEquals(summaryOf(lw, lrows), summaryOf(bw, brows))
        assertTrue(lw.distanceM > 300)
        assertTrue(lw.steps > 0)
        assertEquals(181_000 - 20_000L, lw.zoneMs.sum())
    }

    @Test fun rowsCarryTheSampleTimesNotTheArrival() {
        val (_, rows, _) = batched(30_000)
        // the HR of second 70 (150 bpm, taken at 69.7 s) is in the row of second 70, not in the batch's row at 90 s
        val r70 = rows.first { it.startsWith("${(t0 + 70_000) / 1000},") }
        assertTrue(r70, r70.contains(",150,"))
        assertTrue(rows.first { it.startsWith("${(t0 + 10_000) / 1000},") }.contains(",120,"))
    }

    @Test fun oneZoneBuzzPerBatch() {
        val (_, _, liveBuzz) = live()
        val (_, _, batchBuzz) = batched(30_000)
        assertEquals(3, liveBuzz)          // into Z2, Z3, Z5
        assertEquals(3, batchBuzz)         // each change in a different 30 s batch: one buzz each, just later
    }

    @Test fun aSilentMinuteIsNotLost() {
        // no readings at all for 60 s (the CPU slept): the time still counts in full, not capped at 5 s
        val w = workout()
        val rows = w.advance(ArrayList(), t0 + 60_000).map { it.csvRow }
        assertEquals(60, rows.size)
        assertEquals(60_000L, w.zoneMs.sum())
        assertEquals(60_000L, w.activeMs(t0 + 60_000))
    }

    @Test fun lateSampleIsAppliedAtTheNextTick() {
        val w = workout()
        w.advance(ArrayList(), t0 + 10_000)
        // a reading from 8 s that only arrives now: fresh enough (10 s) for the next ticks
        val r = w.advance(arrayListOf(Sample.Hr(t0 + 8_000, 140)), t0 + 12_000)
        assertEquals(2, r.size)
        assertTrue(r[0].csvRow.contains(",140,"))
        assertEquals(140, w.hrMax)
    }

    @Test fun samplesAfterNowWaitForTheNextCall() {
        val w = workout()
        val buf = arrayListOf<Sample>(Sample.Hr(t0 + 1_500, 130), Sample.Hr(t0 + 5_500, 160))
        w.advance(buf, t0 + 3_000)
        assertEquals(1, buf.size)
        assertEquals(130, w.hrMax)
        w.advance(buf, t0 + 6_000)
        assertTrue(buf.isEmpty())
        assertEquals(160, w.hrMax)
    }

    @Test fun aDeadProcessGapIsNotReplayed() {
        val w = workout()
        w.advance(ArrayList(), t0 + 10_000)
        val r = w.advance(ArrayList(), t0 + 10_000 + Batching.MAX_CATCHUP_MS + 60_000)
        assertEquals(1, r.size)
        assertEquals(10_000L + Workout.MAX_TICK_MS, w.zoneMs.sum())
    }

    @Test fun autoRestEndReachedByACatchUp() {
        val w = Workout(ActivityType.WALK, t0, 190, 30, 70.0, Sex.MALE)
        val now = t0 + 10 * 60_000L
        w.markAuto(now, 114)
        w.backfill(listOf(AutoInterval(t0, now, 140, 1000)), now)
        val buf = ArrayList<Sample>()
        var t = now
        var endedAt: Long? = null
        // at rest (HR 70, no steps), caught up only every 30 s
        while (endedAt == null && t < now + 15 * 60_000L) {
            for (s in 1..30) buf += Sample.Hr(t + s * 1000L - 200, 70)
            t += 30_000
            w.advance(buf, t)
            if (w.autoRestExceeded(t)) endedAt = t
        }
        assertNotNull(endedAt)
        val restMs = endedAt!! - w.autoLastActive()
        assertTrue(restMs >= AutoParams.REST_END_MS && restMs < AutoParams.REST_END_MS + 30_000)
    }

    @Test fun autoWorkoutHasNoGpsAndDistanceFromSteps() {
        val w = Workout(ActivityType.WALK, t0, 190, 30, 70.0, Sex.MALE)
        w.strideM = Geo.strideM(180, ActivityType.WALK)
        assertEquals(0.747, w.strideM, 1e-9)
        val now = t0 + 10 * 60_000L
        w.markAuto(now, 114)
        assertFalse(w.gps)
        w.backfill(listOf(AutoInterval(t0, now, 140, 1000)), now)
        assertEquals(747.0, w.distanceM, 1e-6)
        // fixes are ignored without GPS; steps keep adding distance
        val buf = arrayListOf<Sample>(
            Sample.Steps(now + 500, 5_000), Sample.Loc(now + 600, 48.0, 11.0, null, 5f),
            Sample.Steps(now + 30_500, 5_400), Sample.Loc(now + 30_600, 48.001, 11.0, null, 5f),
        )
        w.advance(buf, now + 31_000)
        assertEquals(747.0 + 400 * 0.747, w.distanceM, 1e-6)
        assertTrue(w.route.isEmpty())
        assertEquals(1, w.splitAt.size)   // 1 km passed on steps alone
        // "Use GPS": from now on the distance comes from fixes, not steps
        w.enableGps()
        val before = w.distanceM
        w.advance(arrayListOf(Sample.Steps(now + 32_000, 5_500), Sample.Loc(now + 32_100, 48.0, 11.0, null, 5f),
            Sample.Loc(now + 42_100, 48.0003, 11.0, null, 5f)), now + 43_000)
        assertEquals(before + Geo.haversine(48.0, 11.0, 48.0003, 11.0), w.distanceM, 1e-6)
        assertEquals(2, w.route.size)
    }

    @Test fun manualGpsActivityKeepsGpsAndStepsAddNoDistance() {
        val w = workout()
        assertTrue(w.gps)
        w.advance(arrayListOf(Sample.Steps(t0 + 500, 100), Sample.Steps(t0 + 1_500, 300)), t0 + 2_000)
        assertEquals(200, w.steps)
        assertEquals(0.0, w.distanceM, 0.0)
        // an activity without GPS never gets distance, from steps or otherwise
        val s = Workout(ActivityType.STRENGTH, t0, 190, 30, 70.0, Sex.MALE)
        assertFalse(s.gps)
        s.enableGps()
        assertFalse(s.gps)
        s.advance(arrayListOf(Sample.Steps(t0 + 500, 100), Sample.Steps(t0 + 1_500, 300)), t0 + 2_000)
        assertEquals(0.0, s.distanceM, 0.0)
    }

    @Test fun gpsFlagAndStrideSurviveSnapshot() {
        val w = Workout(ActivityType.RUN, t0, 190, 30, 70.0, Sex.MALE)
        w.strideM = Geo.strideM(160, ActivityType.RUN)
        w.markAuto(t0, 114)
        val back = Workout.fromJson(JSONObject(w.toJson().toString()))
        assertFalse(back.gps)
        assertEquals(1.04, back.strideM, 1e-9)
        // a snapshot from before this change (no "gps"): as the activity says
        val old = w.toJson().apply { remove("gps"); remove("stride") }
        assertTrue(Workout.fromJson(JSONObject(old.toString())).gps)
    }

    @Test fun strideDefaults() {
        assertEquals(1.70 * 0.415, Geo.strideM(null, ActivityType.WALK), 1e-9)
        assertEquals(1.70 * 0.65, Geo.strideM(null, ActivityType.INDOOR_RUN), 1e-9)
        assertEquals(1.70 * 0.415, Geo.strideM(20, ActivityType.HIKE), 1e-9)   // nonsense height = default
    }

    @Test fun eventTimestampsToWallClock() {
        val wall = t0; val el = 5_000_000_000_000L
        assertEquals(wall - 2_500, Batching.wallMs(el - 2_500_000_000L, wall, el))
        assertEquals(wall, Batching.wallMs(el + 1_000_000L, wall, el))                        // future: now
        assertEquals(wall, Batching.wallMs(el - (Batching.MAX_CATCHUP_MS + 1) * 1_000_000, wall, el))   // bogus: now
    }

    @Test fun heartbeatShortensWithoutAHeartRateFifo() {
        assertEquals(30_000L, Batching.heartbeatMs(null, false))        // no sensor
        assertEquals(30_000L, Batching.heartbeatMs(0, true))            // a wake-up sensor wakes the CPU itself
        assertEquals(30_000L, Batching.heartbeatMs(300, false))
        assertEquals(15_000L, Batching.heartbeatMs(0, false))
        assertEquals(15_000L, Batching.heartbeatMs(29, false))
    }

    @Test fun ambientGlanceDeliversEveryTenSeconds() {
        val g = Batching.Delivery.GLANCE
        assertEquals(Batching.Delivery.LIVE, Batching.delivery(looking = true, ambientGlance = true))
        assertEquals(g, Batching.delivery(looking = false, ambientGlance = true))
        assertEquals(Batching.Delivery.BATCHED, Batching.delivery(looking = false, ambientGlance = false))
        assertEquals(0L, Batching.sensorLatencyMs(Batching.Delivery.LIVE))
        assertEquals(10_000L, Batching.sensorLatencyMs(g))
        assertEquals(30_000L, Batching.sensorLatencyMs(Batching.Delivery.BATCHED))
        // A wake-up HR sensor's own 10 s batches wake the CPU: the heartbeat stays the backstop.
        assertEquals(30_000L, Batching.heartbeatMs(300, true, g))
        // Otherwise the alarm carries the 10 s updates (the logged fallback).
        assertEquals(10_000L, Batching.heartbeatMs(300, false, g))
        assertEquals(10_000L, Batching.heartbeatMs(0, false, g))
        assertEquals(10_000L, Batching.heartbeatMs(null, false, g))
    }
}

/** The auto walk that "keeps logging forever" (2026-10-25): it must end when the walking stops. */
class AutoEndTest {
    private val t0 = 1_700_000_000_000L
    private val thr = 114

    private fun autoWalk(): Pair<Workout, Long> {
        val w = Workout(ActivityType.WALK, t0, 190, 30, 70.0, Sex.MALE)
        val now = t0 + 10 * 60_000L
        w.markAuto(now, thr)
        w.backfill(listOf(AutoInterval(t0, now, 140, 1000)), now)
        return w to now
    }

    /** [seconds] of readings from [from]: HR every second, the step counter as [stepsAt] says. Caught up every 30 s. */
    private fun run(w: Workout, from: Long, seconds: Int, counter0: Long, hr: (Int) -> Int, stepsAt: (Int) -> Long,
                    stop: (Long) -> Boolean = { false }): Pair<Long, Long> {
        val buf = ArrayList<Sample>()
        var t = from
        var counter = counter0
        for (s in 1..seconds) {
            counter = counter0 + stepsAt(s)
            buf += Sample.Hr(from + s * 1000L - 300, hr(s))
            buf += Sample.Steps(from + s * 1000L - 200, counter)
            if (s % 30 == 0) { t = from + s * 1000L; w.advance(buf, t); if (stop(t)) return t to counter }
        }
        return t to counter
    }

    @Test fun walkThenSittingWithWristFidgetsEndsWithinTheRestWindow() {
        val (w, now) = autoWalk()
        w.keepAuto()
        // 10 more minutes of walking: 100 steps/min, HR 140
        val (walkEnd, c) = run(w, now, 600, 50_000, { 140 }, { s -> s * 100L / 60 })
        assertFalse(w.autoRestExceeded(walkEnd))
        // then sitting: HR still 120 (over the threshold: recovering, or a stale value), and the wrist moves now and
        // then - a burst of 6 counted "steps" every 40 s (9 steps/min)
        var endedAt: Long? = null
        run(w, walkEnd, 20 * 60, c, { 120 }, { s -> (s / 40) * 6L }) { t ->
            (w.autoRestExceeded(t) || w.autoCapReached(t)).also { if (it) endedAt = t }
        }
        assertNotNull("never ended", endedAt)
        // the trailing step window lags by up to a minute, the catch-up by up to 30 s
        assertTrue("ended ${(endedAt!! - walkEnd) / 1000} s after the walk",
            endedAt!! - walkEnd <= AutoParams.REST_END_MS + AutoParams.REST_WINDOW_MS + 30_000)
        assertFalse(AutoRules.shouldDrop(w.startMs, w.autoLastActive()))
    }

    @Test fun walkingOnNeverEndsByRestButHitsTheCap() {
        val (w, now) = autoWalk()
        var endedAt: Long? = null
        run(w, now, 5 * 3600, 0, { 140 }, { s -> s * 100L / 60 }) { t ->
            if (w.autoRestExceeded(t)) fail("rest during a walk")
            w.autoCapReached(t).also { if (it) endedAt = t }
        }
        assertNotNull(endedAt)
        assertEquals(AutoParams.MAX_AUTO_MS.toDouble(), (endedAt!! - w.startMs).toDouble(), 30_000.0)
        // a manual workout has no cap
        assertFalse(Workout(ActivityType.WALK, t0, 190, 30, 70.0, Sex.MALE).autoCapReached(t0 + 10 * 3600_000L))
    }

    @Test fun aRecordingCutByAPowerOffIsStaleAndEndsAtItsLastData() {
        val (w, now) = autoWalk()
        w.keepAuto()
        run(w, now, 300, 0, { 140 }, { s -> s * 100L / 60 })
        val disk = Workout.fromJson(JSONObject(w.toJson().toString()))
        val last = disk.lastTickAt
        assertEquals(now + 300_000, last)
        // same boot, a short gap (process restart): carried on
        assertFalse(disk.isStale(last + 60_000, bootWallMs = t0 - 3600_000))
        // the watch was off and booted again after the last data: stale, whatever the gap
        assertTrue(disk.isStale(last + 60_000, bootWallMs = last + 30_000))
        // an auto session without data for longer than STALE_MS: stale even without a reboot
        assertTrue(disk.isStale(last + AutoParams.STALE_MS + 1, bootWallMs = t0 - 3600_000))
        // closed at its last data: the active time stops there, not at "now" hours later
        disk.advance(ArrayList(), last)
        disk.finish(last)
        assertEquals(last - t0, disk.activeMs(last + 5 * 3600_000L))
        assertEquals(Phase.FINISHED, disk.phase)
        assertFalse(disk.isStale(last + 5 * 3600_000L, last + 1))   // finished = nothing to close
    }

    @Test fun manualSessionIsStaleOnlyAfterAReboot() {
        val w = Workout(ActivityType.RUN, t0, 190, 30, 70.0, Sex.MALE)
        w.advance(ArrayList(), t0 + 60_000)
        assertFalse(w.isStale(t0 + 60_000 + 3 * 3600_000L, bootWallMs = t0 - 1))
        assertTrue(w.isStale(t0 + 60_000 + 3 * 3600_000L, bootWallMs = t0 + 120_000))
    }
}
