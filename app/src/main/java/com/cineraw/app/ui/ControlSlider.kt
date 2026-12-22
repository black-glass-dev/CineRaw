package com.cineraw.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.cineraw.app.R

/**
 * Label + value + seekbar control used for the manual parameter row.
 *
 * Progress is an index; formatters render it. The [neutralProgress] position is
 * AUTO (or the default for EV, zoom and tint). At neutral only the value text is
 * shown. Tapping the value switches to manual at [defaultManualProgress] and reveals
 * the seekbar. Tapping again, or dragging back to neutral, returns to AUTO and hides it.
 */
class ControlSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : LinearLayout(context, attrs, defStyle) {

    private val label: TextView
    private val value: TextView
    private val seek: SeekBar

    /** Called when the user moves the slider or taps the value (not for programmatic sets). */
    var onUserProgress: ((Int) -> Unit)? = null

    /** Progress that means AUTO (or the neutral setting for EV, zoom and tint). */
    var neutralProgress: Int = 0
        set(value) {
            field = value
            refreshVisibility()
        }

    /** Progress applied when the user taps the value from neutral. */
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
        // Start hidden (AUTO) without an animation.
        seek.visibility = GONE

        value.setOnClickListener { onValueTapped() }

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
                updateValue()
                if (fromUser && !suppressCallback) {
                    onUserProgress?.invoke(progress)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                parent?.requestDisallowInterceptTouchEvent(false)
                // Dragging back to neutral returns the control to AUTO and hides the bar.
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

    /** True while the control is off neutral, i.e. in manual mode. */
    val isManual: Boolean
        get() = seek.progress != neutralProgress

    /** Programmatic set: updates the display without notifying [onUserProgress]. */
    fun setProgressSilently(progress: Int) {
        suppressCallback = true
        seek.progress = progress.coerceIn(0, seek.max)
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
        if (!seek.isEnabled || seek.max <= 0) return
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
        seek.animate().cancel()
        if (show) {
            if (seek.visibility != VISIBLE) {
                seek.alpha = 0f
                seek.translationY = -slide
                seek.visibility = VISIBLE
            }
            seek.animate().alpha(1f).translationY(0f).setDuration(180L).start()
        } else {
            if (seek.visibility != VISIBLE) return
            seek.animate().alpha(0f).translationY(-slide).setDuration(150L)
                .withEndAction {
                    seek.visibility = GONE
                    seek.alpha = 1f
                    seek.translationY = 0f
                }
                .start()
        }
    }

    private fun updateValue() {
        val f = formatter
        value.text = if (f != null) f(seek.progress) else seek.progress.toString()
    }
}
