package com.cineraw.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.cineraw.app.R
import kotlin.math.abs

/**
 * Horizon level for the portrait-locked viewfinder. A fixed reference line sits at the
 * centre. A horizon line rotates with the device roll and turns green when within
 * [LEVEL_TOLERANCE_DEG] of level, so a level horizon is obvious at a glance.
 */
class LevelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    companion object {
        const val LEVEL_TOLERANCE_DEG = 1.0f
    }

    private val density = resources.displayMetrics.density
    private var rollDeg = 0f

    private val ok = ContextCompat.getColor(context, R.color.cine_ok)
    private val off = ContextCompat.getColor(context, R.color.cine_accent)
    private val ref = ContextCompat.getColor(context, R.color.cine_text_dim)

    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 2f
        strokeCap = Paint.Cap.ROUND
    }
    private val refPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.5f
        color = ref
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Roll in degrees, clockwise positive, as the canvas rotates it. */
    fun setRoll(degrees: Float) {
        if (abs(degrees - rollDeg) < 0.1f) return
        rollDeg = degrees
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val half = width * 0.22f
        val level = abs(rollDeg) <= LEVEL_TOLERANCE_DEG

        // Fixed reference: the device's own frame, drawn as two short ticks with a gap.
        val gap = density * 18f
        canvas.drawLine(cx - half, cy, cx - gap, cy, refPaint)
        canvas.drawLine(cx + gap, cy, cx + half, cy, refPaint)

        // Horizon: a long line through the centre, rotated by the roll.
        horizonPaint.color = if (level) ok else off
        canvas.save()
        canvas.rotate(rollDeg, cx, cy)
        canvas.drawLine(cx - half * 1.6f, cy, cx + half * 1.6f, cy, horizonPaint)
        canvas.restore()
    }
}
