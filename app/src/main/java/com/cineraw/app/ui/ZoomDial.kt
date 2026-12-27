package com.cineraw.app.ui

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import com.cineraw.app.R
import com.cineraw.app.camera.ManualPresets
import com.cineraw.app.camera.ZoomPresets
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Samsung-style zoom row: a readout above three preset chips (35, 50, 85 mm).
 *
 * Tapping a chip asks the owner to zoom to that framing. The readout shows the focal length
 * in millimetres first and then, after a short pause, the zoom multiplier (1.5x). Dragging
 * the row zooms continuously. While the finger moves the readout shows the multiplier. After
 * the drag pauses, it shows millimetres. A detent tick fires when a drag crosses a preset.
 */
class ZoomDial @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    interface Listener {
        /** A preset chip was tapped. The owner zooms, or switches lens when it is unavailable. */
        fun onPresetTapped(mm: Int)

        /** A drag moved the zoom to [zoom], a factor from 1x up to the lens' maximum. */
        fun onDragZoom(zoom: Float)

        /** The drag finished. */
        fun onDragEnded()
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val readout = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 13f
        letterSpacing = 0.06f
        setTextColor(ContextCompat.getColor(context, R.color.cine_text))
        setPadding(0, 0, 0, (6 * density).toInt())
    }

    private val row = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
    }

    private val chips: List<TextView> = ZoomPresets.TARGETS_MM.map { mm ->
        TextView(context).apply {
            text = mm.toString()
            gravity = Gravity.CENTER
            textSize = 13f
            letterSpacing = 0.04f
            contentDescription = "$mm mm"
            minWidth = (46 * density).toInt()
            minHeight = (28 * density).toInt()
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            setTextColor(ContextCompat.getColor(context, R.color.cine_text_dim))
        }
    }

    private var nativeMm: Float? = null
    private var maxZoom = 1f
    private var zoom = 1f
    private var available = BooleanArray(chips.size) { true }

    /** True while the readout shows millimetres rather than the multiplier. */
    private var showMm = false
    private var dragging = false
    private var downX = 0f
    private var downProgress = 0
    private var downChip = -1

    private val showZoomUnit = Runnable {
        showMm = false
        renderReadout()
    }
    private val showMmUnit = Runnable {
        showMm = true
        renderReadout()
    }
    private val hideReadout = Runnable {
        Feedback.spring(readout, DynamicAnimation.ALPHA, 0f, 300f, 1f)
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(readout, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(row, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        chips.forEach { chip ->
            row.addView(chip, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = (4 * density).toInt()
                marginEnd = (4 * density).toInt()
            })
        }
        readout.alpha = 0f
        setOnTouchListener { _, event -> onTouch(event) }
    }

    /**
     * Sets what the row maps to. [nativeMm] is the current lens' 1x framing in 35 mm
     * equivalent, or null when the lens has no focal data. [available] says which presets the
     * current lens can reach by crop.
     */
    fun configure(nativeMm: Float?, maxZoom: Float, available: BooleanArray) {
        this.nativeMm = nativeMm
        this.maxZoom = max(1f, maxZoom)
        this.available = BooleanArray(chips.size) { i -> available.getOrElse(i) { false } }
        updateChips()
        if (readout.alpha > 0f) renderReadout()
    }

    /** Shows [zoom] without any readout animation. Used by pinch, the slider and springs. */
    fun setZoom(zoom: Float) {
        this.zoom = zoom
        updateChips()
        if (readout.alpha > 0f) renderReadout()
    }

    private fun onTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = false
                downX = event.x
                downProgress = ManualPresets.progressForZoom(zoom, maxZoom)
                downChip = chipAt(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                if (!dragging && abs(dx) > touchSlop) {
                    dragging = true
                    downChip = -1
                    handler.removeCallbacks(showMmUnit)
                    handler.removeCallbacks(hideReadout)
                    revealReadout()
                }
                if (dragging) {
                    val w = max(1, width).toFloat()
                    val p = (downProgress + dx / w * ManualPresets.ZOOM_PROGRESS_MAX)
                        .roundToInt()
                        .coerceIn(0, ManualPresets.ZOOM_PROGRESS_MAX)
                    val next = ManualPresets.zoomForProgress(p, maxZoom)
                    detentTicks(zoom, next)
                    setZoom(next)
                    showMm = false
                    renderReadout()
                    // The readout switches to millimetres once the finger rests.
                    handler.removeCallbacks(showMmUnit)
                    handler.postDelayed(showMmUnit, DRAG_PAUSE_MS)
                    listener?.onDragZoom(next)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(showMmUnit)
                handler.removeCallbacks(showZoomUnit)
                if (dragging) {
                    dragging = false
                    showMm = true
                    renderReadout()
                    listener?.onDragEnded()
                    scheduleHide()
                } else if (event.actionMasked == MotionEvent.ACTION_UP && downChip >= 0) {
                    tapPreset(downChip)
                }
                downChip = -1
                return true
            }
        }
        return true
    }

    private fun tapPreset(index: Int) {
        val mm = ZoomPresets.TARGETS_MM[index]
        val chip = chips[index]
        Feedback.tap(chip)
        Feedback.spring(chip, DynamicAnimation.SCALE_X, 0.9f, 900f, 1f)
        Feedback.spring(chip, DynamicAnimation.SCALE_Y, 0.9f, 900f, 1f)
        chip.postDelayed({
            Feedback.spring(chip, DynamicAnimation.SCALE_X, 1f, 300f, 0.55f)
            Feedback.spring(chip, DynamicAnimation.SCALE_Y, 1f, 300f, 0.55f)
        }, 90L)
        if (!available[index]) {
            // No crop reaches this framing on the current lens. The owner decides what to do.
            listener?.onPresetTapped(mm)
            return
        }
        // Mark the tapped preset at once. The owner springs the zoom in afterwards.
        paintChips(index)
        revealReadout()
        showMm = true
        renderReadout()
        handler.removeCallbacks(showZoomUnit)
        handler.postDelayed(showZoomUnit, PRESET_ZOOM_DELAY_MS)
        scheduleHide()
        listener?.onPresetTapped(mm)
    }

    /** Ticks once for every preset millimetre the zoom passes during a drag step. */
    private fun detentTicks(from: Float, to: Float) {
        val n = nativeMm ?: return
        val a = ZoomPresets.mmAt(from, n)
        val b = ZoomPresets.mmAt(to, n)
        for (t in ZoomPresets.TARGETS_MM) {
            val crossed = (a - t) * (b - t) < 0f
            if (crossed) Feedback.tap(this)
        }
    }

    private fun chipAt(x: Float): Int {
        val r = Rect()
        chips.forEachIndexed { i, chip ->
            chip.getHitRect(r)
            r.offset(row.left, row.top)
            if (x >= r.left && x <= r.right) return i
        }
        return -1
    }

    private fun renderReadout() {
        val n = nativeMm
        readout.text = if (n != null && showMm) {
            String.format(Locale.US, "%.0f mm", ZoomPresets.mmAt(zoom, n))
        } else {
            ManualPresets.formatZoom(zoom)
        }
    }

    private fun updateChips() {
        val n = nativeMm
        val active = if (n == null) -1 else ZoomPresets.TARGETS_MM.indexOfFirst {
            abs(ZoomPresets.mmAt(zoom, n) - it) < 0.5f
        }
        paintChips(active)
    }

    /** Paints the preset strip: [active] is the lit preset (or -1), unavailable ones are dimmed. */
    private fun paintChips(active: Int) {
        val disc = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 15f * density
            setColor(ContextCompat.getColor(context, R.color.cine_text))
        }
        chips.forEachIndexed { i, chip ->
            val lit = i == active
            val on = available.getOrElse(i) { false }
            chip.background = if (lit) disc else null
            chip.setTextColor(
                ContextCompat.getColor(context, if (lit) R.color.cine_black else R.color.cine_text_dim)
            )
            chip.alpha = if (on) 1f else 0.3f
        }
    }

    private fun revealReadout() {
        handler.removeCallbacks(hideReadout)
        if (readout.alpha < 1f) Feedback.spring(readout, DynamicAnimation.ALPHA, 1f, 320f, 1f)
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideReadout)
        handler.postDelayed(hideReadout, READOUT_HOLD_MS)
    }

    private companion object {
        /** A preset shows its millimetres first, then the multiplier after this pause. */
        const val PRESET_ZOOM_DELAY_MS = 420L

        /** A drag shows the multiplier while moving, then millimetres after this rest. */
        const val DRAG_PAUSE_MS = 600L

        /** How long the readout stays after the last touch. */
        const val READOUT_HOLD_MS = 1600L
    }
}
