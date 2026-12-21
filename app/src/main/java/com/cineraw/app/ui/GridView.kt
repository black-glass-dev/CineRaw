package com.cineraw.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Composition grid overlay.
 *
 * gridType: 0 off, 1 thirds, 2 fourths (4x4), 3 golden ratio,
 *           4 diagonals, 5 center cross.
 * guideRatio: frame guide aspect (w/h); <= 0 disables it.
 */
class GridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    var gridType: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    var guideRatio: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(112, 255, 255, 255)
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }

    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(166, 255, 179, 0)
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        when (gridType) {
            1 -> drawEvenLines(canvas, w, h, 3)
            2 -> drawEvenLines(canvas, w, h, 4)
            3 -> drawGolden(canvas, w, h)
            4 -> drawDiagonals(canvas, w, h)
            5 -> drawCenterCross(canvas, w, h)
        }

        if (guideRatio > 0.01f) {
            drawGuide(canvas, w, h, guideRatio)
        }
    }

    private fun drawEvenLines(canvas: Canvas, w: Float, h: Float, divisions: Int) {
        for (i in 1 until divisions) {
            val x = w * i / divisions
            val y = h * i / divisions
            canvas.drawLine(x, 0f, x, h, linePaint)
            canvas.drawLine(0f, y, w, y, linePaint)
        }
    }

    private fun drawGolden(canvas: Canvas, w: Float, h: Float) {
        val p1 = 0.381966f
        val p2 = 0.618034f
        for (p in floatArrayOf(p1, p2)) {
            canvas.drawLine(w * p, 0f, w * p, h, linePaint)
            canvas.drawLine(0f, h * p, w, h * p, linePaint)
        }
    }

    private fun drawDiagonals(canvas: Canvas, w: Float, h: Float) {
        // Main diagonals.
        canvas.drawLine(0f, 0f, w, h, linePaint)
        canvas.drawLine(w, 0f, 0f, h, linePaint)
        // Corner 45-degree lines (clipped to the shorter side).
        val m = minOf(w, h)
        canvas.drawLine(0f, 0f, m, m, linePaint)               // redundant with main? no: same line as main diagonal only if square.
        canvas.drawLine(w, 0f, w - m, m, linePaint)
        canvas.drawLine(0f, h, m, h - m, linePaint)
        canvas.drawLine(w, h, w - m, h - m, linePaint)
    }

    private fun drawCenterCross(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2f
        val cy = h / 2f
        canvas.drawLine(cx, 0f, cx, h, linePaint)
        canvas.drawLine(0f, cy, w, cy, linePaint)
    }

    private fun drawGuide(canvas: Canvas, w: Float, h: Float, ratio: Float) {
        val viewAspect = w / h
        val (rw, rh) = if (viewAspect > ratio) {
            h * ratio to h
        } else {
            w to w / ratio
        }
        val left = (w - rw) / 2f
        val top = (h - rh) / 2f
        canvas.drawRect(left, top, left + rw, top + rh, guidePaint)
    }
}
