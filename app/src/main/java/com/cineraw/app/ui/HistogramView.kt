package com.cineraw.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * RGB + luma histogram drawn from data produced by native code.
 * Data layout: [0..255]=luma, [256..511]=R, [512..767]=G, [768..1023]=B.
 */
class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private var data: IntArray? = null

    private val lumaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.25f)
    }
    private val lumaFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(48, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 82, 82)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 105, 240, 174)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val bluePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 68, 138, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    fun setHistogram(newData: IntArray?) {
        data = newData
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = data ?: return
        if (d.size < 1024 || width <= 2 || height <= 2) return

        var max = 1
        for (v in d) if (v > max) max = v

        // Background for readability.
        canvas.drawColor(Color.argb(90, 0, 0, 0))

        drawSeries(canvas, d, 256, max, redPaint, fill = false)
        drawSeries(canvas, d, 512, max, greenPaint, fill = false)
        drawSeries(canvas, d, 768, max, bluePaint, fill = false)
        drawSeries(canvas, d, 0, max, lumaPaint, fill = true)
    }

    private fun drawSeries(
        canvas: Canvas, d: IntArray, offset: Int, max: Int, paint: Paint, fill: Boolean
    ) {
        val w = width.toFloat()
        val h = height.toFloat()
        val path = Path()
        val step = w / 255f
        for (i in 0..255) {
            val v = d[offset + i]
            val norm = v.toFloat() / max
            val x = i * step
            val y = h - 1f - norm * (h - 2f)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        if (fill) {
            val fillPath = Path(path)
            fillPath.lineTo(w, h)
            fillPath.lineTo(0f, h)
            fillPath.close()
            canvas.drawPath(fillPath, lumaFill)
        }
        canvas.drawPath(path, paint)
    }
}
