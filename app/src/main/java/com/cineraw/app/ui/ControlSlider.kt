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
 * Progress is an index; formatters render it (index 0 usually means AUTO).
 */
class ControlSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : LinearLayout(context, attrs, defStyle) {

    private val label: TextView
    private val value: TextView
    private val seek: SeekBar

    /** Called when the user moves the slider (not for programmatic sets). */
    var onUserProgress: ((Int) -> Unit)? = null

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
            }
        })
    }

    fun setLabel(text: String) {
        label.text = text
    }

    fun setMax(max: Int) {
        seek.max = max.coerceAtLeast(0)
    }

    fun getProgress(): Int = seek.progress

    /** Programmatic set: updates the display without notifying [onUserProgress]. */
    fun setProgressSilently(progress: Int) {
        suppressCallback = true
        seek.progress = progress.coerceIn(0, seek.max)
        suppressCallback = false
        updateValue()
    }

    fun setSliderEnabled(enabled: Boolean) {
        seek.isEnabled = enabled
        alpha = if (enabled) 1f else 0.45f
    }

    private fun updateValue() {
        val f = formatter
        value.text = if (f != null) f(seek.progress) else seek.progress.toString()
    }
}
