package com.cineraw.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.animation.ArgbEvaluator
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.cineraw.app.R
import kotlin.math.min

/**
 * The capture button face: a white ring with a solid centre.
 *
 * - [setLocked] morphs the centre from a circle into a rounded square (the stop mark of a
 *   locked burst), on a spring.
 * - [setRecording] turns the centre red while a burst runs.
 * - [pulse] gives a quick compression of the centre, one per burst frame.
 *
 * All three run on springs, so they settle the way iOS controls do.
 */
class ShutterDrawable(context: Context) : Drawable() {

    private val density = context.resources.displayMetrics.density
    private val ringWidth = 4f * density
    private val white = 0xFFFFFFFF.toInt()
    private val red = ContextCompat.getColor(context, R.color.cine_danger)
    private val motionOn = Settings.Global.getFloat(
        context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
    ) > 0f

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ringWidth
        color = white
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private val argb = ArgbEvaluator()

    private val morph = Motion(0f, stiffness = 260f, ratio = 0.72f)
    private val recording = Motion(0f, stiffness = 300f, ratio = 0.9f)
    private val squeeze = Motion(0f, stiffness = 700f, ratio = 0.42f)

    fun setLocked(locked: Boolean) = morph.animateTo(if (locked) 1f else 0f)

    fun setRecording(on: Boolean) = recording.animateTo(if (on) 1f else 0f)

    /** Squeezes the centre, then springs it back. Used for each burst frame. */
    fun pulse() {
        squeeze.set(1f)
        squeeze.animateTo(0f)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val full = min(b.width(), b.height()) / 2f

        // Outer ring stays a circle.
        canvas.drawCircle(cx, cy, full - ringWidth / 2f, ringPaint)

        // Centre: circle at rest, rounded square when locked, squeezed on each frame.
        val inset = lerp(7f * density, 22f * density, morph.value) + 3f * density * squeeze.value
        rect.set(cx - full + inset, cy - full + inset, cx + full - inset, cy + full - inset)
        val half = rect.width() / 2f
        val corner = lerp(half, 5f * density, morph.value)
        fillPaint.color = argb.evaluate(recording.value.coerceIn(0f, 1f), white, red) as Int
        canvas.drawRoundRect(rect, corner, corner, fillPaint)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    /** One value that springs towards a target and invalidates the drawable on each step. */
    private inner class Motion(initial: Float, stiffness: Float, ratio: Float) {
        private val holder = FloatValueHolder(initial)
        private val anim = SpringAnimation(holder).apply {
            spring = SpringForce(initial).setStiffness(stiffness).setDampingRatio(ratio)
            addUpdateListener { _, _, _ -> invalidateSelf() }
        }

        val value: Float get() = holder.value

        fun set(v: Float) {
            anim.cancel()
            holder.value = v
            invalidateSelf()
        }

        fun animateTo(target: Float) {
            if (!motionOn) {
                set(target)
                return
            }
            anim.animateToFinalPosition(target)
        }
    }
}
