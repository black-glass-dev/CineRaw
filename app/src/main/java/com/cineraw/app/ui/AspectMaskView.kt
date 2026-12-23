package com.cineraw.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.cineraw.app.camera.AspectRatios

/**
 * Shows the chosen aspect ratio over the viewfinder. Outside the frame it dims,
 * hides, or draws only the frame lines. It never takes touches, so tap-to-focus
 * still reaches the preview beneath it.
 */
class AspectMaskView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    // Declared first: the paints below read it during construction.
    private val density: Float = resources.displayMetrics.density

    /** Visible preview rectangle in this view's coordinates (after rotation). */
    private val visual = RectF()

    /** Chosen frame inside [visual]. Empty when open gate or no preview yet. */
    private val frame = RectF()

    private var ratio = 0f
    private var style = AspectRatios.MASK_DIM
    private var label = ""

    private val dimPaint = Paint().apply {
        color = 0xB3000000.toInt()  // 70% black
        style = Paint.Style.FILL
    }
    private val hidePaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = density * 1.2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        textSize = density * 11f
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(density * 3f, 0f, 0f, 0xCC000000.toInt())
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** [ratio] is width / height; 0 hides the mask (open gate). */
    fun setConfig(ratio: Float, style: Int, label: String) {
        this.ratio = ratio
        this.style = style
        this.label = label
        updateFrame()
        invalidate()
    }

    /** Sets the visible preview rectangle, in this view's coordinates. */
    fun setVisualRect(left: Float, top: Float, right: Float, bottom: Float) {
        visual.set(left, top, right, bottom)
        updateFrame()
        invalidate()
    }

    private fun updateFrame() {
        val vw = visual.width()
        val vh = visual.height()
        if (ratio <= 0f || vw <= 0f || vh <= 0f) {
            frame.setEmpty()
            return
        }
        // Fit the ratio inside the visible preview, centred, without going outside it.
        val fw: Float
        val fh: Float
        if (vw / vh > ratio) {
            fh = vh
            fw = vh * ratio
        } else {
            fw = vw
            fh = vw / ratio
        }
        val cx = visual.centerX()
        val cy = visual.centerY()
        frame.set(cx - fw / 2f, cy - fh / 2f, cx + fw / 2f, cy + fh / 2f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (frame.isEmpty) return

        val w = width.toFloat()
        val h = height.toFloat()
        val fill = when (style) {
            AspectRatios.MASK_HIDE -> hidePaint
            AspectRatios.MASK_DIM -> dimPaint
            else -> null
        }
        if (fill != null) {
            canvas.drawRect(0f, 0f, w, frame.top, fill)
            canvas.drawRect(0f, frame.bottom, w, h, fill)
            canvas.drawRect(0f, frame.top, frame.left, frame.bottom, fill)
            canvas.drawRect(frame.right, frame.top, w, frame.bottom, fill)
        }
        canvas.drawRect(frame, linePaint)
        if (label.isNotEmpty()) {
            canvas.drawText(label, frame.left + density * 8f, frame.top + density * 18f, textPaint)
        }
    }
}
