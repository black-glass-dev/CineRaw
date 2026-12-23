package com.cineraw.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.cineraw.app.R
import androidx.core.content.ContextCompat

/**
 * Small outline of an aspect ratio, drawn upright, so the picker shows the frame shape
 * (landscape, square or vertical) before the user picks it. [ratio] is width / height.
 */
class RatioIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private var ratio = 1f
    private var filled = false

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.5f
        color = ContextCompat.getColor(context, R.color.cine_text_dim)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.cine_accent)
    }

    /** Filled rectangle marks the current choice. */
    fun setRatio(ratio: Float, selected: Boolean) {
        this.ratio = if (ratio > 0f) ratio else 1f
        this.filled = selected
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = density * 3f
        val boxW = width - 2 * pad
        val boxH = height - 2 * pad
        if (boxW <= 0f || boxH <= 0f) return
        val w: Float
        val h: Float
        if (boxW / boxH > ratio) {
            h = boxH
            w = boxH * ratio
        } else {
            w = boxW
            h = boxW / ratio
        }
        val cx = width / 2f
        val cy = height / 2f
        rect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        if (filled) {
            canvas.drawRoundRect(rect, density * 2f, density * 2f, fill)
        } else {
            canvas.drawRoundRect(rect, density * 2f, density * 2f, outline)
        }
    }
}
