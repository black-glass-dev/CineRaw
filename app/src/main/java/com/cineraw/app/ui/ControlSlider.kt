package com.cineraw.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.LinearLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import android.widget.SeekBar
import android.widget.TextView
import com.cineraw.app.R

/**
 * Label + value + seekbar control used for the manual parameter row.
 *
 * Two kinds of control share this view:
 *  - AUTO-capable (ISO, shutter, focus, WB): AUTO is its own state, not a seekbar position.
 *    The seekbar progress is always a real ladder index, so dragging to the minimum stays
 *    in manual. Tapping the value toggles AUTO and manual. The bar is shown only in manual.
 *  - Neutral-based (EV, zoom, tint): [neutralProgress] is the centre or default position.
 *    The bar is shown only when the value is off neutral.
 *
 * [onUserProgress] receives [AUTO_PROGRESS] when the user taps the value back to AUTO.
 */
class ControlSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : LinearLayout(context, attrs, defStyle) {

    companion object {
        /** Reported through [onUserProgress] when the control returns to AUTO. */
        const val AUTO_PROGRESS = -1
    }

    private val label: TextView
    private val value: TextView
    private val seek: SeekBar

    /** Called when the user moves the slider or taps the value (not for programmatic sets). */
    var onUserProgress: ((Int) -> Unit)? = null

    /** True for controls that have an AUTO state (ISO, shutter, focus, WB). */
    var supportsAuto: Boolean = false
        set(value) {
            field = value
            refreshVisibility()
        }

    /** AUTO state. Only meaningful when [supportsAuto] is set. */
    private var auto = true

    /** Progress that means the neutral setting (EV, zoom and tint). Not used with [supportsAuto]. */
    var neutralProgress: Int = 0
        set(value) {
            field = value
            refreshVisibility()
        }

    /** Progress applied when the user taps the value from neutral or AUTO. */
    var defaultManualProgress: Int = -1

    /** Renders the current progress into the value text. */
    var formatter: ((Int) -> String)? = null
        set(value) {
            field = value
            updateValue()
        }

    private var suppressCallback = false

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.view_control_slider, this, true)
        label = findViewById(R.id.sliderLabel)
        value = findViewById(R.id.sliderValue)
        seek = findViewById(R.id.sliderSeek)
        // Start hidden without an animation.
        seek.visibility = GONE

        value.setOnClickListener { onValueTapped() }
        Feedback.attachPress(value, pressedScale = 0.96f)

        // The controls live inside a horizontal scroller. Keep the parent from
        // stealing a horizontal drag once the user starts on a seekbar.
        seek.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN,
                android.view.MotionEvent.ACTION_MOVE -> parent?.requestDisallowInterceptTouchEvent(true)
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
            }
            false // Let SeekBar handle the event itself.
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && !suppressCallback && supportsAuto) auto = false
                updateValue()
                if (fromUser && !suppressCallback) {
                    Feedback.tick(seek)
                    onUserProgress?.invoke(progress)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                parent?.requestDisallowInterceptTouchEvent(false)
                // Neutral-based controls hide the bar when back at neutral. AUTO-capable
                // controls never leave manual from a drag, so the minimum stays manual.
                refreshVisibility()
            }
        })
        refreshVisibility()
    }

    fun setLabel(text: String) {
        label.text = text
    }

    fun setMax(max: Int) {
        seek.max = max.coerceAtLeast(0)
    }

    fun getProgress(): Int = seek.progress

    /** Largest progress value the seekbar accepts. */
    val maxProgress: Int
        get() = seek.max

    /** True while the control is in manual mode (not AUTO, or off neutral). */
    val isManual: Boolean
        get() = if (supportsAuto) !auto else seek.progress != neutralProgress

    /** Programmatic set of a manual position: updates the display without notifying [onUserProgress]. */
    fun setProgressSilently(progress: Int) {
        if (supportsAuto) auto = false
        suppressCallback = true
        seek.progress = progress.coerceIn(0, seek.max)
        suppressCallback = false
        updateValue()
        refreshVisibility()
    }

    /** Programmatic set to AUTO. The seekbar position is reset but hidden. */
    fun setAutoSilently() {
        auto = true
        suppressCallback = true
        seek.progress = 0
        suppressCallback = false
        updateValue()
        refreshVisibility()
    }

    fun setSliderEnabled(enabled: Boolean) {
        seek.isEnabled = enabled
        value.isEnabled = enabled
        alpha = if (enabled) 1f else 0.45f
        refreshVisibility()
    }

    private fun onValueTapped() {
        if (!seek.isEnabled) return
        if (supportsAuto) {
            if (auto) {
                if (seek.max <= 0) return
                val start = (if (defaultManualProgress >= 0) defaultManualProgress else seek.max / 2)
                    .coerceIn(0, seek.max)
                setProgressSilently(start)
                onUserProgress?.invoke(start)
            } else {
                setAutoSilently()
                onUserProgress?.invoke(AUTO_PROGRESS)
            }
            return
        }
        if (seek.max <= 0) return
        val next = if (isManual) {
            neutralProgress
        } else {
            val d = if (defaultManualProgress >= 0) defaultManualProgress else seek.max / 2
            d.coerceIn(0, seek.max).let { if (it == neutralProgress) (it + 1).coerceAtMost(seek.max) else it }
        }
        setProgressSilently(next)
        onUserProgress?.invoke(next)
    }

    /**
     * Shows the seekbar only in manual mode. AUTO shows just the value. The bar
     * slides and fades in or out so the row does not jump.
     */
    private fun refreshVisibility() {
        val show = seek.isEnabled && isManual
        val slide = resources.displayMetrics.density * 8f
        if (show) {
            if (seek.visibility != VISIBLE) {
                seek.alpha = 0f
                seek.translationY = -slide
                seek.visibility = VISIBLE
            }
            Feedback.spring(seek, DynamicAnimation.TRANSLATION_Y, 0f, 320f, 0.85f)
            Feedback.spring(seek, DynamicAnimation.ALPHA, 1f, 320f, 1f)
        } else {
            if (seek.visibility != VISIBLE) return
            Feedback.spring(seek, DynamicAnimation.ALPHA, 0f, 480f, 1f)
            Feedback.spring(seek, DynamicAnimation.TRANSLATION_Y, -slide, 480f, 1f) {
                // Hide only if the bar really settled out of view (a new show may have replaced this).
                if (seek.translationY <= -slide + 1f) seek.visibility = GONE
            }
        }
        updateValue()
    }

    private fun updateValue() {
        value.text = when {
            supportsAuto && auto -> "AUTO"
            else -> formatter?.invoke(seek.progress) ?: seek.progress.toString()
        }
        // AUTO reads white. A manual value reads in the accent colour, as on cinema cameras.
        value.setTextColor(
            context.getColor(if (isManual) R.color.cine_accent else R.color.cine_text)
        )
    }
}
