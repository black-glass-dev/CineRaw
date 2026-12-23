package com.cineraw.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View

/**
 * Draws the focus-peaking bitmap produced by native code.
 *
 * A plain ImageView re-runs layout on every new bitmap, which is wasteful at
 * ~15 fps. This view only invalidates, and it scales the bitmap with bilinear
 * filtering so the thin ridge lines stay smooth when downscaled to the screen.
 */
class PeakingOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private var bitmap: Bitmap? = null
    private val src = Rect()
    private val dst = Rect()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    fun setPeakingBitmap(bmp: Bitmap?) {
        bitmap = bmp
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val b = bitmap ?: return
        if (b.isRecycled) return
        src.set(0, 0, b.width, b.height)
        dst.set(0, 0, width, height)
        canvas.drawBitmap(b, src, dst, paint)
    }
}
