package com.cineraw.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.ln

/**
 * Luma + RGB histogram drawn from the native analysis.
 *
 * Data layout (see histogram.h): [0..255] luma, [256..511] R, [512..767] G,
 * [768..1023] B, [1024] total, [1025] luma at 0, [1026] luma at 255, [1027] luma sum.
 *
 * Reading aids: a log-scaled height (so shadows and highlights stay visible next
 * to the midtone peak), quarter-tone graticule, clipping markers at both ends,
 * and a readout of the mean brightness and clipped share.
 */
class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private var data: IntArray? = null

    // Reused drawing objects (nothing is allocated per frame except the paths).
    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val frameRect = RectF()
    private val plotRect = RectF()
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(150, 0, 0, 0)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Color.argb(60, 255, 255, 255)
    }
    private val gridPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.75f)
        color = Color.argb(45, 255, 255, 255)
    }
    private val lumaFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(60, 255, 255, 255)
    }
    private val lumaLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
        color = Color.argb(235, 255, 255, 255)
    }
    private val redLine = channelPaint(Color.argb(210, 255, 88, 88))
    private val greenLine = channelPaint(Color.argb(210, 96, 230, 150))
    private val blueLine = channelPaint(Color.argb(210, 90, 150, 255))
    private val clipLowPaint = Paint().apply { color = Color.argb(230, 90, 150, 255) }
    private val clipHighPaint = Paint().apply { color = Color.argb(230, 255, 88, 88) }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 255, 255)
        textSize = dp(8.5f)
    }

    private val lumaPath = Path()
    private val redPath = Path()
    private val greenPath = Path()
    private val bluePath = Path()
    private val fillPath = Path()

    private fun channelPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        this.color = color
    }

    fun setHistogram(newData: IntArray?) {
        data = newData
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = data ?: return
        if (d.size < HISTOGRAM_SIZE || width <= dp(40f) || height <= dp(30f)) return

        val w = width.toFloat()
        val h = height.toFloat()
        frameRect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f)
        canvas.drawRoundRect(frameRect, dp(6f), dp(6f), framePaint)
        canvas.drawRoundRect(frameRect, dp(6f), dp(6f), borderPaint)

        val pad = dp(6f)
        val top = dp(20f)                    // room for the readout
        val bottom = h - dp(12f)             // room for the 0/255 labels
        plotRect.set(pad, top, w - pad, bottom)

        // Scale from the largest bin, ignoring the two end bins so a clipped
        // spike does not flatten the rest of the histogram.
        var peak = 1
        for (i in 1..254) {
            peak = maxOf(peak, d[i], d[256 + i], d[512 + i], d[768 + i])
        }
        val logPeak = ln(1.0 + peak.toDouble()).toFloat()

        // Quarter-tone graticule.
        for (q in 1..3) {
            val gx = plotRect.left + plotRect.width() * q / 4f
            canvas.drawLine(gx, plotRect.top, gx, plotRect.bottom, gridPaint)
        }
        canvas.drawLine(plotRect.left, plotRect.bottom, plotRect.right, plotRect.bottom, gridPaint)

        buildPath(d, 0, logPeak, lumaPath)
        // Filled luma area under the outline.
        fillPath.set(lumaPath)
        fillPath.lineTo(plotRect.right, plotRect.bottom)
        fillPath.lineTo(plotRect.left, plotRect.bottom)
        fillPath.close()
        canvas.drawPath(fillPath, lumaFill)

        buildPath(d, 256, logPeak, redPath)
        buildPath(d, 512, logPeak, greenPath)
        buildPath(d, 768, logPeak, bluePath)
        canvas.drawPath(redPath, redLine)
        canvas.drawPath(greenPath, greenLine)
        canvas.drawPath(bluePath, blueLine)
        canvas.drawPath(lumaPath, lumaLine)

        // Clipping markers on the plot edges (shadows left, highlights right).
        val total = d[1024].coerceAtLeast(1)
        val lowShare = d[1025].toFloat() / total
        val highShare = d[1026].toFloat() / total
        if (lowShare > CLIP_THRESHOLD) {
            canvas.drawRect(plotRect.left, bottom - dp(4f), plotRect.left + dp(3f), bottom, clipLowPaint)
        }
        if (highShare > CLIP_THRESHOLD) {
            canvas.drawRect(plotRect.right - dp(3f), bottom - dp(4f), plotRect.right, bottom, clipHighPaint)
        }

        // Readout: mean brightness and clipped share.
        val mean = d[1027].toFloat() / total
        val clipPct = (lowShare + highShare) * 100f
        canvas.drawText(
            String.format(Locale.ROOT, "Y %d  clip %.1f%%", mean.toInt(), clipPct),
            plotRect.left, dp(12f), textPaint
        )
        canvas.drawText("0", plotRect.left, h - dp(2f), textPaint)
        val endLabel = "255"
        canvas.drawText(endLabel, plotRect.right - textPaint.measureText(endLabel), h - dp(2f), textPaint)
    }

    /** Builds an outline across the plot for one channel (bins 0..255 map to the width). */
    private fun buildPath(d: IntArray, offset: Int, logPeak: Float, out: Path) {
        out.reset()
        val left = plotRect.left
        val bottom = plotRect.bottom
        val plotH = plotRect.height()
        val step = plotRect.width() / 255f
        for (i in 0..255) {
            val c = d[offset + i]
            val norm = if (logPeak > 0f) ln(1.0 + c.toDouble()).toFloat() / logPeak else 0f
            val x = left + i * step
            val y = bottom - plotH * norm.coerceIn(0f, 1f)
            if (i == 0) out.moveTo(x, y) else out.lineTo(x, y)
        }
    }

    private companion object {
        const val HISTOGRAM_SIZE = 1028
        const val CLIP_THRESHOLD = 0.001f
    }
}
