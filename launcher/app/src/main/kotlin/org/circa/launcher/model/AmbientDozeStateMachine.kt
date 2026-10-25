package org.circa.launcher.model

/**
 * The panel policy of the always-on face (the platform's doze component), as a pure state machine:
 * no Android dependency, so the ordering that keeps the application processor suspendable is unit
 * tested rather than only observable on hardware.
 *
 * **Why the panel state matters.** While the panel is in `Display.STATE_DOZE` the display still
 * needs the application processor: the power manager may not suspend (and with the framework's
 * legacy coupling, `PowerManagerService` keeps its `PowerManager.SuspendLockout` kernel wake lock
 * held for as long as any display is not off). Only in `Display.STATE_DOZE_SUSPEND` does the panel
 * keep the last frame in its own memory and the AP become suspendable - which is exactly what an
 * always-on display is for. A doze dream that leaves the panel in `STATE_DOZE` therefore keeps the
 * CPU running for the whole time the AOD is showing.
 *
 * **What AOSP does** (`SystemUI`'s `DozeService`/`DozeScreenState`/`DozeUi`): the always-on state
 * maps to `STATE_DOZE_SUSPEND` (`DozeMachine.State.screenState()`: `DOZE_AOD` ->
 * `STATE_DOZE_SUSPEND`), the panel is only raised into `STATE_DOZE` to push a new frame, and on the
 * way into doze that frame is given `ENTER_DOZE_DELAY` (4000 ms) to reach the panel before the state
 * changes (`DozeScreenState.transitionTo`, which holds a wake lock for it). The minute update is
 * scheduled as an exact *wakeup* alarm for the next whole minute (`DozeUi.scheduleTimeTick` ->
 * `AlarmTimeout` -> `AlarmManager.setExact(ELAPSED_REALTIME_WAKEUP, ...)`) because the platform's own
 * `ACTION_TIME_TICK` is a non-wakeup (`ELAPSED_REALTIME`) alarm and cannot arrive while the AP is
 * suspended.
 *
 * **This machine** has three phases:
 *
 * | event                                        | phase     | panel state to request |
 * |----------------------------------------------|-----------|------------------------|
 * | dream started / shown again (first frame)   | HOLDING   | `DOZE`, at most [entryHoldMillis]  |
 * | minute tick (redraw)                         | HOLDING   | `DOZE`, at most [redrawHoldMillis] |
 * | frame committed, panel in DOZE, then one more | SUSPENDED | `DOZE_SUSPEND` |
 * | hold cap elapsed                             | SUSPENDED | `DOZE_SUSPEND` |
 * | hidden (charging, off the wrist)             | OFF       | `OFF` |
 * | dream stopped                                | SUSPENDED | `DOZE_SUSPEND` |
 *
 * i.e. `tick -> DOZE -> draw -> DOZE_SUSPEND`. The hold ends as soon as the new frame is known to be
 * on the panel ([onFrameCommitted]): a frame has to be committed while the display already reports
 * `STATE_DOZE` (the state change is asynchronous, and a frame pushed before it may be dropped), so
 * the first commit seen in DOZE asks for one more frame and the commit of that one ends the hold.
 * That is a few vsyncs; the hold values are only caps for when no commit arrives. The service keeps
 * a wake lock for the length of the hold - without it the cap, a `Handler` delay on the uptime
 * clock, only ran out after the CPU had been awake for that long in total, which with the AP
 * suspended could take minutes, all of them in `DOZE`.
 */
class AmbientDozeStateMachine(
    /**
     * The longest the panel stays in `DOZE` for the *first* frame of a doze session. Matches AOSP's
     * `DozeScreenState.ENTER_DOZE_DELAY`: the screen-off transition around the dream's start may
     * still be running, and a frame pushed too early would be lost.
     */
    private val entryHoldMillis: Long = ENTRY_HOLD_MILLIS,
    /**
     * The longest the panel stays in `DOZE` after a minute redraw, when no frame commit ends the
     * hold sooner (~1.7 % of a minute).
     */
    private val redrawHoldMillis: Long = REDRAW_HOLD_MILLIS,
) {

    /** The panel state the service must request, mapped there to `Display.STATE_*`. */
    enum class Screen { DOZE, DOZE_SUSPEND, OFF }

    /** Whether a just-drawn frame is still being given time to reach the panel, or the AOD is off. */
    enum class Phase { HOLDING, SUSPENDED, OFF }

    /** What the service does after a frame commit. */
    enum class CommitAction {
        /** Not holding (a late callback): nothing. */
        IGNORE,

        /** Draw one more frame and wait for its commit. */
        DRAW_AGAIN,

        /** The frame is on the panel: end the hold. */
        END_HOLD,
    }

    var phase: Phase = Phase.SUSPENDED
        private set

    /** Wall-clock time the current hold's cap runs out, or [NEVER] while not holding. */
    var holdUntilMillis: Long = NEVER
        private set

    /** Whether a commit during this hold has already seen the display in `STATE_DOZE`. */
    private var dozeSeen = false

    /** The state to request now. */
    val screen: Screen
        get() = when (phase) {
            Phase.HOLDING -> Screen.DOZE
            Phase.SUSPENDED -> Screen.DOZE_SUSPEND
            Phase.OFF -> Screen.OFF
        }

    /**
     * The dream started (or the AOD is shown again after [onHidden]) and is drawing its first
     * frame. Returns the hold's cap, after which the service calls [onHoldElapsed].
     */
    fun onStarted(nowMillis: Long): Long = hold(nowMillis, entryHoldMillis)

    /**
     * A minute elapsed and the face is being redrawn. Returns the hold's cap. A tick that lands
     * while a hold is still running simply restarts that hold: the frame it draws is the newest one
     * and needs its own time on the panel.
     */
    fun onMinuteTick(nowMillis: Long): Long = hold(nowMillis, redrawHoldMillis)

    /**
     * A frame was committed during a hold; [displayInDoze] is whether the display reported
     * `STATE_DOZE` at that moment. Ends the hold only on the commit of a frame that was requested
     * after the display was seen in DOZE.
     */
    fun onFrameCommitted(displayInDoze: Boolean): CommitAction {
        if (phase != Phase.HOLDING) return CommitAction.IGNORE
        if (displayInDoze && dozeSeen) return CommitAction.END_HOLD
        dozeSeen = displayInDoze
        return CommitAction.DRAW_AGAIN
    }

    /** The hold ended (frame committed or cap): the frame is on the panel, so it may suspend again. */
    fun onHoldElapsed() {
        if (phase == Phase.OFF) return
        phase = Phase.SUSPENDED
        clearHold()
    }

    /** The AOD is hidden (charging, off the wrist): the panel goes off until [onStarted]. */
    fun onHidden() {
        phase = Phase.OFF
        clearHold()
    }

    /** The dream stopped (the panel is the platform's again): the machine is idle and suspended. */
    fun onStopped() {
        phase = Phase.SUSPENDED
        clearHold()
    }

    private fun hold(nowMillis: Long, holdMillis: Long): Long {
        phase = Phase.HOLDING
        holdUntilMillis = nowMillis + holdMillis
        dozeSeen = false
        return holdMillis
    }

    private fun clearHold() {
        holdUntilMillis = NEVER
        dozeSeen = false
    }

    companion object {
        /** AOSP `DozeScreenState.ENTER_DOZE_DELAY`; the entry hold's cap. */
        const val ENTRY_HOLD_MILLIS = 4_000L

        /** The cap of the panel hold after a minute redraw; see [redrawHoldMillis]. */
        const val REDRAW_HOLD_MILLIS = 1_000L

        /** No hold pending. `Long.MIN_VALUE` cannot be a wall-clock time. */
        const val NEVER = Long.MIN_VALUE

        private const val MINUTE_MILLIS = 60_000L

        /**
         * Milliseconds from [nowMillis] to the next whole minute of wall-clock time - AOSP
         * `DozeUi.roundToNextMinute`, which is what keeps the minute alarm aligned to the clock
         * instead of drifting with the alarm's own dispatch latency. `floorDiv` rather than `/` so a
         * clock set before 1970 still lands on the next minute instead of the previous one.
         */
        fun millisUntilNextMinute(nowMillis: Long): Long =
            (Math.floorDiv(nowMillis, MINUTE_MILLIS) + 1) * MINUTE_MILLIS - nowMillis
    }
}
