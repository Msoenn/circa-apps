package org.circa.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import java.time.Instant
import java.time.ZoneId
import org.circa.launcher.model.AmbientFace
import org.circa.launcher.model.AmbientWorkout
import org.circa.launcher.model.ComplicationFormat

/**
 * The always-on face, drawn on a plain [Canvas] - no Compose, no layouts: a doze dream runs with the
 * application processor suspended between minutes, so the AOD face is one static frame plus one
 * redraw a minute.
 *
 * v1.4 is the "time only" option: the time, small and near-white, vertically centred - no date, no
 * battery, no complications, no outlines, no AM/PM marker. Ambient rules it follows
 *:
 *  - black background, one small near-white text, no animation, no seconds;
 *  - the whole drawing is shifted a few px once a minute ([AmbientFace.burnInOffset]) to keep the
 *    same pixels from being lit for hours, and stays well inside the inscribed circle so the shift
 *    cannot clip anything.
 *
 * The size is a fraction of the panel, so the same code draws identically on the 384px emulator
 * panel and on the watch. A filled "7:42" at this size lights about 1.5 % of the panel, far under
 * stock's 15 % ceiling.
 *
 * The colour is near-white (#E8EAED), as stock Wear's ambient digits: the panel runs at its doze
 * brightness then (Settings › Display › Always-on brightness; Low is the framework's 0), and the
 * earlier mid grey (#9AA0A6, light weight) was hard to read on the watch at that level.
 *
 * **Workout** ([setWorkout]): while a workout records, the face is the workout's glance instead - the heart rate
 * large in the middle with a small heart in the zone colour, the time small above, the active time below
 * ("Paused" in amber while paused), and a thin arc along the edge filled to the HR's place on the zone scale. No
 * track, no seconds; "--" when the heart rate is stale ([AmbientWorkout.hrAt]).
 */
class AmbientFaceView(context: Context) : View(context) {

    private var nowMillis: Long = System.currentTimeMillis()
    private var is24Hour: Boolean = false

    /** Near-white, regular weight: thin light strokes vanish at doze brightness. */
    private val timePaint = Paint().apply {
        color = TIME_COLOR
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        isAntiAlias = true
    }

    private var workout: AmbientWorkout? = null
    private var nowElapsed: Long = 0L

    private val smallPaint = Paint().apply {
        color = SECONDARY_COLOR
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        isAntiAlias = true
    }

    private val hrPaint = Paint().apply {
        color = TIME_COLOR
        style = Paint.Style.FILL
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isAntiAlias = true
    }

    private val iconPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val arcPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        isAntiAlias = true
    }

    private val heart = Path()
    private val arcBounds = RectF()

    init {
        setBackgroundColor(Color.BLACK)
    }

    /** The workout to draw instead of the time-only face (null = the time-only face), as of [nowElapsed]. */
    fun setWorkout(workout: AmbientWorkout?, nowElapsed: Long) {
        this.workout = workout
        this.nowElapsed = nowElapsed
        invalidate()
    }

    /** New state for the frame being drawn: the wall clock and the 12/24h setting. */
    fun setFace(nowMillis: Long, is24Hour: Boolean) {
        this.nowMillis = nowMillis
        this.is24Hour = is24Hour
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawColor(Color.BLACK)

        val unit = if (w < h) w else h
        val (dx, dy) = AmbientFace.burnInOffset(nowMillis)
        canvas.save()
        canvas.translate(dx.toFloat(), dy.toFloat())

        val local = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault())
        // Digits only, 12 or 24 h: stock's ambient face carries no AM/PM marker either.
        val text = ComplicationFormat.timeParts(local.toLocalTime(), is24Hour).digits
        workout?.let {
            drawWorkout(canvas, it, text, w, h, unit)
            canvas.restore()
            return
        }
        timePaint.textSize = unit * TIME_TEXT_SIZE
        // Vertically centred on the glyphs' own height (the digits' ink), not on the line box.
        val metrics = timePaint.fontMetrics
        val baseline = h / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(text, w / 2f, baseline, timePaint)
        canvas.restore()
    }

    private fun drawWorkout(canvas: Canvas, wk: AmbientWorkout, time: String, w: Float, h: Float, unit: Float) {
        val cx = w / 2f
        val cy = h / 2f
        val bpm = wk.hrAt(nowElapsed)
        val zoneColor = if (bpm != null && wk.zone in 1..ZONE_COLORS.size) ZONE_COLORS[wk.zone - 1] else SECONDARY_COLOR

        // The arc: the HR's place on the zone scale, along the edge from 7:30 clockwise to 4:30 (no track).
        val scale = if (wk.paused) 0f else wk.scaleAt(nowElapsed)
        // Below a few degrees the arc is a stray dash at the edge, not a reading: then none (the heart's colour still
        // says the zone).
        if (ARC_SWEEP_DEG * scale >= ARC_MIN_SWEEP_DEG) {
            val r = unit * ARC_RADIUS
            arcPaint.strokeWidth = unit * ARC_STROKE
            arcPaint.color = zoneColor
            arcPaint.alpha = ARC_ALPHA
            arcBounds.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(arcBounds, ARC_START_DEG, ARC_SWEEP_DEG * scale, false, arcPaint)
        }

        // The time, small, above.
        smallPaint.textSize = unit * SMALL_TEXT_SIZE
        smallPaint.color = SECONDARY_COLOR
        canvas.drawText(time, cx, centredBaseline(smallPaint, h * TIME_ROW), smallPaint)

        // The heart rate: the number centred on the panel (on the same axis as the time and the active time), a
        // heart in the zone colour hanging to its left.
        hrPaint.textSize = unit * HR_TEXT_SIZE
        val hrText = AmbientWorkout.hrText(bpm)
        val textW = hrPaint.measureText(hrText)
        val icon = unit * HEART_SIZE
        val gap = unit * HEART_GAP
        val hrBaseline = centredBaseline(hrPaint, h * HR_ROW)
        hrPaint.color = if (bpm != null) TIME_COLOR else SECONDARY_COLOR
        canvas.drawText(hrText, cx - textW / 2f, hrBaseline, hrPaint)
        val digitsTop = hrBaseline + hrPaint.fontMetrics.ascent * DIGIT_ASCENT
        val digitsMid = (digitsTop + hrBaseline) / 2f
        iconPaint.color = zoneColor
        drawHeart(canvas, cx - textW / 2f - gap - icon / 2f, digitsMid, icon)

        // The active time below; "Paused" in amber while paused.
        val elapsed = AmbientWorkout.elapsedText(wk.activeAt(nowElapsed))
        smallPaint.color = if (wk.paused) PAUSED_COLOR else SECONDARY_COLOR
        canvas.drawText(
            if (wk.paused) "Paused · $elapsed" else elapsed, cx, centredBaseline(smallPaint, h * ELAPSED_ROW), smallPaint,
        )
    }

    /** The baseline that centres [paint]'s digits (cap height, not the line box) on [centreY]. */
    private fun centredBaseline(paint: Paint, centreY: Float): Float {
        val m = paint.fontMetrics
        // Digits have no descender: centre the ascent-to-baseline ink, scaled to the digits' height.
        return centreY - m.ascent * DIGIT_ASCENT / 2f
    }

    /** A filled heart of width [size] centred on ([x], [y]). */
    private fun drawHeart(canvas: Canvas, x: Float, y: Float, size: Float) {
        val s = size / 2f
        heart.reset()
        heart.moveTo(x, y + s * 0.85f)
        heart.cubicTo(x - s * 1.25f, y - s * 0.05f, x - s * 0.75f, y - s * 1.05f, x, y - s * 0.45f)
        heart.cubicTo(x + s * 0.75f, y - s * 1.05f, x + s * 1.25f, y - s * 0.05f, x, y + s * 0.85f)
        heart.close()
        canvas.drawPath(heart, iconPaint)
    }

    private companion object {
        /** Time size, as a fraction of the panel's short side. */
        const val TIME_TEXT_SIZE = 0.19f

        // Workout glance, fractions of the panel's short side / height.
        const val SMALL_TEXT_SIZE = 0.085f
        const val HR_TEXT_SIZE = 0.27f
        const val HEART_SIZE = 0.085f
        const val HEART_GAP = 0.025f
        const val TIME_ROW = 0.25f
        const val HR_ROW = 0.49f
        const val ELAPSED_ROW = 0.73f
        const val ARC_RADIUS = 0.455f
        const val ARC_STROKE = 0.014f
        const val ARC_ALPHA = 170
        const val ARC_START_DEG = 135f
        const val ARC_SWEEP_DEG = 270f
        const val ARC_MIN_SWEEP_DEG = 12f

        /** Digit height as a fraction of the font's ascent (Roboto digits ~ 0.72 of the ascent). */
        const val DIGIT_ASCENT = 0.72f

        /** #BDC1C6: secondary text, dimmer than the digits. */
        val SECONDARY_COLOR = Color.rgb(0xBD, 0xC1, 0xC6)

        /** The exercise app's "PAUSED" amber. */
        val PAUSED_COLOR = Color.rgb(0xFD, 0xD6, 0x63)

        /** The exercise app's zone colours (apps/exercise ui/Theme.kt ZONE_COLORS), zones 1..5. */
        val ZONE_COLORS = intArrayOf(
            Color.rgb(0x8A, 0xB4, 0xF8), Color.rgb(0x81, 0xC9, 0x95), Color.rgb(0xFD, 0xD6, 0x63),
            Color.rgb(0xF9, 0xAB, 0x00), Color.rgb(0xF2, 0x8B, 0x82),
        )

        /** #E8EAED: stock Wear's near-white ambient digits. */
        val TIME_COLOR = Color.rgb(0xE8, 0xEA, 0xED)
    }
}
