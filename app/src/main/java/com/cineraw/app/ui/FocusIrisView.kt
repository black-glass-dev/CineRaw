package com.cineraw.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.SpringAnimation
import com.cineraw.app.R
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Tap-to-focus marker: a lens iris over a focus bracket.
 *
 * A tap plays a short sequence, like a lens acquiring focus:
 *  1. The bracket comes in from a larger size and settles, and the view fades up.
 *  2. The six iris blades turn and close on a spring, with a small undershoot, then click
 *     (a light haptic when they seat).
 *  3. The iris opens part way to hold, and the whole marker fades away.
 *
 * Every step is a damped spring, so the motion has physical weight. With the system's
 * animations turned off, the states jump straight to their end values.
 */
class FocusIrisView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Aperture opening: 1 fully open, 0 closed. */
    private var open = 1f

    /** Bracket scale: 1 is resting size. */
    private var bracket = 1f

    /** Blade rotation in degrees. */
    private var spin = 0f

    /** Whole-view opacity. */
    private var fade = 0f

    private val density = resources.displayMetrics.density
    private val springs = mutableListOf<SpringAnimation>()
    private val steps = mutableListOf<Runnable>()

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
        color = ContextCompat.getColor(context, R.color.cine_text_dim)
    }
    private val bladePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeJoin = Paint.Join.ROUND
        color = ContextCompat.getColor(context, R.color.cine_text)
    }
    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.cine_ok)
    }
    private val path = Path()

    init {
        visibility = GONE
    }

    /** Starts the focus sequence. The view hides itself when it ends. */
    fun play() {
        cancelSequence()
        visibility = VISIBLE
        open = 1f
        bracket = 1.4f
        spin = 0f
        fade = 0f
        invalidate()

        // 1. Bracket settles in and the view fades up.
        track(Feedback.springValue(this, 0f, 1f, 420f, 0.9f, { fade = it; invalidate() }))
        track(Feedback.springValue(this, 1.4f, 1f, 380f, 0.72f, { bracket = it; invalidate() }))

        val close = Runnable {
            // 2. Blades turn in and the aperture shuts. A small undershoot gives the snap.
            track(Feedback.springValue(this, 1f, 0f, 240f, 0.58f, { open = it; invalidate() }) {
                Feedback.tap(this)
            })
            track(Feedback.springValue(this, 0f, 28f, 200f, 0.7f, { spin = it; invalidate() }))
        }
        val hold = Runnable {
            // 3. Iris opens part way and holds, then the marker fades.
            track(Feedback.springValue(this, open, 0.55f, 300f, 1f, { open = it; invalidate() }))
        }
        val out = Runnable {
            track(Feedback.springValue(this, 1f, 0f, 300f, 1f, { fade = it; invalidate() }) {
                visibility = GONE
            })
        }

        later(CLOSE_DELAY_MS) {
            close.run()
            later(HOLD_DELAY_MS - CLOSE_DELAY_MS) { hold.run() }
            later(OUT_DELAY_MS - CLOSE_DELAY_MS) { out.run() }
        }
    }

    /** Runs [step] after [delayMs], remembered so a new tap can cancel it. */
    private fun later(delayMs: Long, step: () -> Unit) {
        val r = Runnable { step() }
        steps.add(r)
        postDelayed(r, delayMs)
    }

    private fun track(anim: SpringAnimation?) {
        if (anim != null) springs.add(anim)
    }

    private fun cancelSequence() {
        steps.forEach { removeCallbacks(it) }
        steps.clear()
        springs.forEach { it.cancel() }
        springs.clear()
    }

    override fun onDetachedFromWindow() {
        cancelSequence()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (fade <= 0f) return
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val a = fade.coerceIn(0f, 1f)

        // Iris ring (outer guide) and the aperture drawn from six blades.
        val ringR = size * 0.34f
        ringPaint.alpha = (a * 150).toInt()
        canvas.drawCircle(cx, cy, ringR, ringPaint)

        val apertureR = ringR * (0.22f + 0.78f * open.coerceIn(0f, 1f))
        bladePaint.alpha = (a * 235).toInt()
        path.reset()
        for (i in 0 until 6) {
            val ang = Math.toRadians((60.0 * i + spin))
            val vx = cx + apertureR * cos(ang).toFloat()
            val vy = cy + apertureR * sin(ang).toFloat()
            if (i == 0) path.moveTo(vx, vy) else path.lineTo(vx, vy)
            // Each blade runs from its vertex out to the guide ring, swept by the same spin.
            val outAng = ang + Math.toRadians(38.0)
            val ox = cx + ringR * cos(outAng).toFloat()
            val oy = cy + ringR * sin(outAng).toFloat()
            canvas.drawLine(vx, vy, ox, oy, bladePaint)
        }
        path.close()
        canvas.drawPath(path, bladePaint)

        // Focus bracket: four corners that sit outside the iris.
        val half = size * 0.44f * bracket
        val len = size * 0.14f
        bracketPaint.alpha = (a * 255).toInt()
        for (sx in intArrayOf(-1, 1)) for (sy in intArrayOf(-1, 1)) {
            val x = cx + sx * half
            val y = cy + sy * half
            canvas.drawLine(x, y, x - sx * len, y, bracketPaint)
            canvas.drawLine(x, y, x, y - sy * len, bracketPaint)
        }
    }

    private companion object {
        const val CLOSE_DELAY_MS = 110L
        const val HOLD_DELAY_MS = 620L
        const val OUT_DELAY_MS = 1250L
    }
}
