package org.circa.exercise.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.VerticalPager
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.HorizontalPageIndicator
import androidx.wear.compose.material3.VerticalPageIndicator
import androidx.wear.compose.material3.ScreenScaffold
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay
import org.circa.exercise.data.GpsState
import org.circa.exercise.data.LiveView
import org.circa.exercise.model.ActivityType
import org.circa.exercise.model.Fmt
import org.circa.exercise.model.Phase
import org.circa.exercise.model.Zones
import org.circa.symbols.CircaSymbols
import kotlin.math.cos
import kotlin.math.sin

/** The crown pages of the live screen. Distance is left out for activities without GPS. */
internal enum class LivePage { TIME, HR, DISTANCE, CALORIES }

internal fun pagesFor(t: ActivityType): List<LivePage> =
    if (t.hasDistance) LivePage.entries else listOf(LivePage.TIME, LivePage.HR, LivePage.CALORIES)

private const val ARC_START = 135f
private const val ARC_SWEEP = 270f

/**
 * Outer ring: fills with the HR (zone scale) in the current zone colour (grey while paused). Inner thin ring: the five
 * zone bands in their own colours (the current one wider), with a marker at the current HR in the current zone colour -
 * always on. Both rings sit [RING_INSET] in from the edge, which leaves the rim free for the page indicators.
 */
@Composable
internal fun ZoneRings(v: LiveView) {
    Canvas(Modifier.fillMaxSize()) {
        val outerW = 7.dp.toPx(); val innerW = 3.dp.toPx()
        val c = Offset(size.width / 2, size.height / 2)
        val rOuter = size.minDimension / 2 - RING_INSET.toPx() - outerW / 2
        val rInner = rOuter - outerW / 2 - 5.dp.toPx() - innerW / 2
        fun arc(r: Float, start: Float, sweep: Float, color: Color, w: Float, round: Boolean = true) = drawArc(
            color, start, sweep, false, Offset(c.x - r, c.y - r), Size(2 * r, 2 * r),
            style = Stroke(w, cap = if (round) StrokeCap.Round else StrokeCap.Butt),
        )
        arc(rOuter, ARC_START, ARC_SWEEP, TRACK, outerW)
        val scale = v.hrScale
        val paused = v.phase == Phase.PAUSED
        val zoneCol = if (v.zone > 0) ZONE_COLORS[(v.zone - 1).coerceIn(0, 4)] else Color.White
        if (scale > 0f) arc(rOuter, ARC_START, ARC_SWEEP * scale, if (paused) PAUSED_GREY else zoneCol, outerW)
        val band = ARC_SWEEP / Zones.COUNT
        for (i in 0 until Zones.COUNT) {
            val current = i == v.zone - 1
            // Solid colours (a translucent or darkened band over black turns olive/brown); the current zone wider.
            arc(rInner, ARC_START + i * band + 1.5f, band - 3f, ZONE_COLORS[i], if (current) innerW * 1.7f else innerW, round = false)
        }
        if (v.hr != null) {
            val a = Math.toRadians((ARC_START + ARC_SWEEP * scale).toDouble())
            val p = Offset(c.x + rInner * cos(a).toFloat(), c.y + rInner * sin(a).toFloat())
            drawCircle(Color.Black, 7.dp.toPx(), p)
            drawCircle(if (paused) PAUSED_GREY else zoneCol, 5.dp.toPx(), p)
        }
    }
}

private val RING_INSET = 11.dp
private val PAUSED_GREY = Color(0xFF5F6368)

@Composable
private fun GpsIcon(state: GpsState, modifier: Modifier) {
    if (state != GpsState.SEARCHING && state != GpsState.FIXED_NEW) return
    var on by remember { mutableStateOf(true) }
    LaunchedEffect(state) { while (state == GpsState.SEARCHING) { delay(500); on = !on }; on = true }
    Icon(
        CircaSymbols.Filled.SatelliteAlt, contentDescription = if (state == GpsState.SEARCHING) "Finding GPS" else "GPS ready",
        tint = if (state == GpsState.SEARCHING) AMBER else GREEN,
        modifier = modifier.size(18.dp).alpha(if (on) 1f else 0.25f).testTag("gps_icon"),
    )
}

@Composable
private fun BigStat(value: String, label: String?, size: TextUnit = 40.sp) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontSize = if (value.length > 5) (size.value * 0.85f).sp else size, fontWeight = FontWeight.Light,
            maxLines = 1, softWrap = false, color = Color.White, modifier = Modifier.testTag("big_stat"))
        if (label != null) Text(label, fontSize = 11.sp, color = DIM, maxLines = 1, softWrap = false)
    }
}

@Composable
internal fun SmallStat(icon: ImageVector?, iconTint: Color, value: String, label: String, width: Dp = 76.dp) {
    Column(Modifier.width(width), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, tint = iconTint, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(3.dp))
            }
            Text(value, fontSize = 17.sp, maxLines = 1, softWrap = false, color = Color.White)
        }
        Text(label, fontSize = 10.sp, color = DIM, maxLines = 1, softWrap = false)
    }
}

/**
 * A recording: the controls page on the left and the live metrics on the right of a two-page horizontal pager (the
 * stock Wear exercise layout: swipe right on the metrics = controls, swipe left on the controls = metrics; BACK goes
 * the same way, MainActivity.back). The zone rings sit behind both pages, so the controls read as the same workout.
 */
@Composable
internal fun WorkoutScreen(v: LiveView, controls: Boolean, a: Actions) {
    val h = rememberPagerState(initialPage = if (controls) 0 else 1) { 2 }
    val wantControls by rememberUpdatedState(controls)
    // BACK (or an action) changed the screen: follow it.
    LaunchedEffect(controls) {
        val target = if (controls) 0 else 1
        if (h.currentPage != target || h.currentPageOffsetFraction != 0f) h.animateScrollToPage(target)
    }
    // A swipe settled on the other page: tell the activity (BACK and the side button act on the screen it holds).
    LaunchedEffect(h) {
        snapshotFlow { h.settledPage }.collect { p ->
            if ((p == 0) != wantControls) a.go(if (p == 0) Screen.Controls else Screen.Live)
        }
    }
    Box(Modifier.fillMaxSize().testTag("screen_workout")) {
        ZoneRings(v)
        HorizontalPager(state = h, modifier = Modifier.fillMaxSize(), rotaryScrollableBehavior = null) { p ->
            if (p == 0) ControlsScreen(v, a::toggle, a::useGps) { a.go(Screen.ConfirmEnd) }
            else LiveScreen(v, a::keepAuto, a::discardAuto)
        }
        HorizontalPageIndicator(h, Modifier.align(Alignment.BottomCenter).testTag("h_indicator"))
    }
}

/** The live metrics: one big stat per page of a vertical pager (crown or vertical swipe), indicator on the right edge. */
@Composable
internal fun LiveScreen(v: LiveView, onKeepAuto: () -> Unit = {}, onDiscardAuto: () -> Unit = {}) {
    val pages = pagesFor(v.type)
    val searching = v.gps == GpsState.SEARCHING
    // A new workout starts on the first page (the index used to carry over: Bike on distance -> Strength opened
    // on calories, emulator 2026-10-04).
    key(v.startMs) {
        val vs = rememberPagerState { pages.size }
        Box(Modifier.fillMaxSize().testTag("screen_live")) {
            VerticalPager(state = vs, modifier = Modifier.fillMaxSize()) { i ->
                val pg = pages[i]
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        // An undecided auto workout: the banner takes the top, the stat moves down a little.
                        modifier = Modifier.offset(y = if (v.autoPending) 22.dp else 0.dp).testTag("page_${pg.name.lowercase()}"),
                    ) { LivePageContent(v, pg, searching) }
                }
            }
            if (v.phase == Phase.PAUSED && !v.autoPending) {
                Text("PAUSED", color = AMBER, fontSize = 12.sp, letterSpacing = 1.5.sp, maxLines = 1,
                    modifier = Modifier.align(Alignment.TopCenter).offset(y = TOP_LABEL_Y).testTag("paused_label"))
            } else if (!v.autoPending) GpsIcon(v.gps, Modifier.align(Alignment.TopCenter).offset(y = TOP_LABEL_Y))
            if (v.autoPending) AutoBanner(v, onKeepAuto, onDiscardAuto, Modifier.align(Alignment.TopCenter).offset(y = TOP_LABEL_Y))
            else VerticalPageIndicator(vs, Modifier.align(Alignment.CenterEnd).testTag("v_indicator"))
        }
    }
}

/** Below the inner zone ring at the top of the circle (GPS icon, PAUSED, the auto banner). */
private val TOP_LABEL_Y = 33.dp

@Composable
private fun LivePageContent(v: LiveView, pg: LivePage, searching: Boolean) {
    when (pg) {
        LivePage.TIME -> {
            // GPS activities: "finding GPS…" under the clock until the first fix (design round 2, GPS mock)
            BigStat(Fmt.duration(v.activeMs), if (searching) "finding GPS…" else null, 44.sp)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.Center) {
                SmallStat(CircaSymbols.Filled.Favorite, RED, v.hr?.toString() ?: "--", "bpm", 68.dp)
                if (v.type.hasDistance) SmallStat(CircaSymbols.Filled.Distance, DIM, Fmt.km(v.distanceM), "km", 68.dp)
                else SmallStat(CircaSymbols.Filled.LocalFireDepartment, RED, v.kcal.toInt().toString(), "kcal", 68.dp)
            }
        }
        LivePage.HR -> {
            BigStat(v.hr?.toString() ?: "--", if (v.zone > 0) "bpm · zone ${v.zone}" else "bpm", 44.sp)
            Spacer(Modifier.height(6.dp))
            // The current zone always, plus the zone with the most time besides it.
            val busiest = (1..5).filter { it != v.zone && v.zoneMs.getOrElse(it) { 0L } >= 1000 }
                .maxByOrNull { v.zoneMs[it] }
            val top = (listOfNotNull(v.zone.takeIf { it > 0 && v.zoneMs.getOrElse(it) { 0L } >= 1000 }) +
                listOfNotNull(busiest)).sorted()
            Text(
                if (top.isEmpty()) "No zone time yet" else top.joinToString("  ·  ") { "Z$it ${Fmt.zoneTime(v.zoneMs[it])}" },
                fontSize = 12.sp, color = DIM, maxLines = 1, softWrap = false,
            )
        }
        LivePage.DISTANCE -> {
            BigStat(Fmt.km(v.distanceM), if (searching) "km · finding GPS…" else "km")
            Spacer(Modifier.height(6.dp))
            if (v.type.speedNotPace) SmallStat(CircaSymbols.Filled.Speed, DIM, Fmt.speed(v.speedKmh), "km/h")
            else SmallStat(CircaSymbols.Filled.AvgPace, DIM, Fmt.pace(v.paceSecPerKm), "pace /km")
        }
        LivePage.CALORIES -> {
            BigStat(v.kcal.toInt().toString(), "kcal")
            Spacer(Modifier.height(6.dp))
            Row {
                // The burn rate (time is on the first page already); steps when the watch counts them.
                val perHour = if (v.activeMs >= 60_000) (v.kcal * 3_600_000.0 / v.activeMs).toInt().toString() else "--"
                SmallStat(CircaSymbols.Filled.LocalFireDepartment, RED, perHour, "kcal/h")
                if (v.steps > 0) SmallStat(CircaSymbols.Filled.Steps, DIM, v.steps.toString(), "steps")
            }
        }
    }
}

/** "Walk detected" with the same Keep / Discard choice as the notification (no answer = keep after 2 minutes). */
@Composable
private fun AutoBanner(v: LiveView, onKeep: () -> Unit, onDiscard: () -> Unit, modifier: Modifier) {
    Column(modifier.testTag("auto_banner"), horizontalAlignment = Alignment.CenterHorizontally) {
        // Paused (the side button works as ever): the title says so, in the PAUSED label's amber.
        if (v.phase == Phase.PAUSED) Text("PAUSED", fontSize = 12.sp, color = AMBER, letterSpacing = 1.5.sp, maxLines = 1,
            modifier = Modifier.testTag("auto_title"))
        else Text("${v.type.label} detected", fontSize = 12.sp, color = Color.White, maxLines = 1, softWrap = false,
            modifier = Modifier.testTag("auto_title"))
        Spacer(Modifier.height(3.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            BannerButton("Keep", CircaSymbols.Filled.Check, ACCENT, ON_ACCENT_DARK, "btn_auto_keep", onKeep)
            BannerButton("Discard", CircaSymbols.Filled.Delete, TONAL, Color.White, "btn_auto_discard", onDiscard)
        }
    }
}

@Composable
private fun BannerButton(label: String, icon: ImageVector, bg: Color, fg: Color, tag: String, onClick: () -> Unit) {
    Row(
        Modifier.height(28.dp).clip(RoundedCornerShape(50)).background(bg).clickable(onClick = onClick)
            .padding(horizontal = 7.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(2.dp))
        Text(label, fontSize = 11.sp, color = fg, maxLines = 1, softWrap = false)
    }
}

/** The left page of a recording: Pause/Resume and End; an auto workout recorded without GPS also offers "Use GPS". */
@Composable
internal fun ControlsScreen(v: LiveView, onToggle: () -> Unit, onUseGps: () -> Unit = {}, onEnd: () -> Unit) {
    Box(Modifier.fillMaxSize().testTag("screen_controls"), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // The elapsed time always shows; paused says so in amber where the activity name goes.
            Text(Fmt.duration(v.activeMs), fontSize = 26.sp, fontWeight = FontWeight.Light, maxLines = 1, color = Color.White)
            if (v.phase == Phase.PAUSED) Text("PAUSED", color = AMBER, fontSize = 11.sp, letterSpacing = 1.5.sp, maxLines = 1,
                modifier = Modifier.testTag("controls_paused"))
            else Text(v.type.label, fontSize = 11.sp, color = DIM, maxLines = 1, softWrap = false)
            Spacer(Modifier.height(8.dp))
            // 54 dp discs: inside the inner zone ring, which this page shares with the metrics.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (v.phase == Phase.PAUSED) DiscButton(CircaSymbols.Filled.PlayArrow, "Resume", TONAL, Color.White, "btn_resume", size = 54.dp, onClick = onToggle)
                else DiscButton(CircaSymbols.Filled.Pause, "Pause", TONAL, Color.White, "btn_pause", size = 54.dp, onClick = onToggle)
                DiscButton(CircaSymbols.Filled.Stop, "End", RED, ON_RED, "btn_end", size = 54.dp, onClick = onEnd)
            }
            if (v.auto && v.canUseGps) {
                Spacer(Modifier.height(8.dp))
                BannerButton("Use GPS", CircaSymbols.Filled.SatelliteAlt, TONAL, Color.White, "btn_use_gps", onUseGps)
            }
        }
    }
}

/** End asks to save. */
@Composable
internal fun ConfirmEndScreen(onSave: () -> Unit, onDiscard: () -> Unit) {
    Box(Modifier.fillMaxSize().testTag("screen_confirm_end"), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Save workout?", fontSize = 16.sp, maxLines = 1, softWrap = false, color = Color.White)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                DiscButton(CircaSymbols.Filled.Delete, "Discard", TONAL, Color.White, "btn_discard", onClick = onDiscard)
                DiscButton(CircaSymbols.Filled.Check, "Save", ACCENT, ON_ACCENT_DARK, "btn_save", onClick = onSave)
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

/** Discarding is final, so it asks once more. */
@Composable
internal fun ConfirmDiscardScreen(onKeep: () -> Unit, onDiscard: () -> Unit) {
    Box(Modifier.fillMaxSize().testTag("screen_confirm_discard"), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Discard workout?", fontSize = 16.sp, maxLines = 1, softWrap = false, color = Color.White)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                DiscButton(CircaSymbols.Filled.Undo, "Keep", TONAL, Color.White, "btn_keep", onClick = onKeep)
                DiscButton(CircaSymbols.Filled.Delete, "Discard", RED, ON_RED, "btn_discard_confirm", onClick = onDiscard)
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

/** "Start last exercise": a 3 s countdown with Cancel. */
@Composable
internal fun CountdownScreen(type: ActivityType, onGo: () -> Unit, onCancel: () -> Unit) {
    var left by remember { mutableIntStateOf(3) }
    var frac by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(type) {
        val t0 = System.currentTimeMillis()
        while (true) {
            val e = System.currentTimeMillis() - t0
            frac = (e / 3000f).coerceAtMost(1f)
            left = 3 - (e / 1000).toInt()
            if (e >= 3000) break
            delay(40)
        }
        onGo()
    }
    // Its own scaffold with no clock: the list's TimeText stayed on top of the ring's start (emulator 2026-12-14).
    ScreenScaffold(timeText = {}) { _ ->
        Box(Modifier.fillMaxSize().testTag("screen_countdown"), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val w = 6.dp.toPx(); val inset = 5.dp.toPx() + w / 2
                val s = Size(size.width - 2 * inset, size.height - 2 * inset)
                drawArc(TRACK, 0f, 360f, false, Offset(inset, inset), s, style = Stroke(w))
                drawArc(ACCENT, -90f, 360f * frac, false, Offset(inset, inset), s, style = Stroke(w, cap = StrokeCap.Round))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconDisc(type.icon(), type.color(), 22.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(type.label, fontSize = 14.sp, maxLines = 1, softWrap = false, color = Color.White)
                }
                Text(left.coerceAtLeast(1).toString(), fontSize = 56.sp, fontWeight = FontWeight.Light, color = Color.White,
                    maxLines = 1, modifier = Modifier.testTag("countdown_value"))
                DiscButton(CircaSymbols.Filled.Close, "Cancel", TONAL, Color.White, "btn_cancel", size = 56.dp, onClick = onCancel)
            }
        }
    }
}
