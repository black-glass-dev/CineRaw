package com.cineraw.app.ui

import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import java.util.WeakHashMap

/**
 * Motion and touch feedback shared by every control.
 *
 * Motion is physics-based: each property moves on a damped spring (stiffness and damping
 * ratio in the same range Apple uses for its UI springs, damping ratio about 0.6 to 1.0).
 * Presses scale a control down a little and let it spring back. Taps and value steps fire
 * haptics. Every motion is short, so it stays cheap on all devices. When the system turns
 * animations off, values jump to their end state.
 */
object Feedback {

    /** Running springs per view and property, so a new move replaces the old one cleanly. */
    private val running = WeakHashMap<View, MutableMap<DynamicAnimation.ViewProperty, SpringAnimation>>()

    private var lastTickMs = 0L

    private fun motionOn(view: View): Boolean = Settings.Global.getFloat(
        view.context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f
    ) > 0f

    /**
     * Moves [prop] of [view] to [target] on a spring. [onEnd] runs when the spring settles
     * (or is cancelled by a newer move).
     */
    fun spring(
        view: View,
        prop: DynamicAnimation.ViewProperty,
        target: Float,
        stiffness: Float = 320f,
        ratio: Float = 0.8f,
        onEnd: (() -> Unit)? = null
    ) {
        if (!motionOn(view)) {
            prop.setValue(view, target)
            onEnd?.invoke()
            return
        }
        val map = running.getOrPut(view) { mutableMapOf() }
        map[prop]?.cancel()
        val anim = SpringAnimation(view, prop, target)
        anim.spring = SpringForce(target).setStiffness(stiffness).setDampingRatio(ratio)
        if (onEnd != null) anim.addEndListener { _, _, _, _ -> onEnd() }
        map[prop] = anim
        anim.start()
    }

    /**
     * Press feedback for a control: on touch down it haptic-taps and springs to
     * [pressedScale]; on release it springs back with a little overshoot. The touch is never
     * consumed, so clicks still fire.
     */
    fun attachPress(
        view: View,
        pressedScale: Float = 0.94f,
        haptic: Int = HapticFeedbackConstants.KEYBOARD_TAP
    ) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.performHapticFeedback(haptic)
                    spring(v, DynamicAnimation.SCALE_X, pressedScale, 900f, 1f)
                    spring(v, DynamicAnimation.SCALE_Y, pressedScale, 900f, 1f)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    spring(v, DynamicAnimation.SCALE_X, 1f, 300f, 0.55f)
                    spring(v, DynamicAnimation.SCALE_Y, 1f, 300f, 0.55f)
                }
            }
            false
        }
    }

    /** A light tap haptic, for switches and discrete choices. */
    fun tap(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private var lastShutterMs = 0L

    /**
     * The light tick that goes with a shutter release. The segment tick is the softest
     * system tick (Android 11 and later); older systems get the clock tick.
     */
    fun shutter(view: View) {
        val now = SystemClock.uptimeMillis()
        if (now - lastShutterMs < 40L) return
        lastShutterMs = now
        val kind = if (Build.VERSION.SDK_INT >= 30) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(kind)
    }

    /**
     * Springs a plain number from [from] to [to], calling [onUpdate] on every frame. Used for
     * values that are not a view property (zoom in log space, iris opening). Returns the
     * running animation so the caller can cancel it. With animations switched off the value
     * jumps to [to] at once.
     */
    fun springValue(
        view: View,
        from: Float,
        to: Float,
        stiffness: Float = 320f,
        ratio: Float = 0.8f,
        onUpdate: (Float) -> Unit,
        onEnd: (() -> Unit)? = null
    ): SpringAnimation? {
        if (!motionOn(view)) {
            onUpdate(to)
            onEnd?.invoke()
            return null
        }
        val anim = SpringAnimation(FloatValueHolder(from))
        anim.spring = SpringForce(to).setStiffness(stiffness).setDampingRatio(ratio)
        anim.addUpdateListener { _, value, _ -> onUpdate(value) }
        if (onEnd != null) anim.addEndListener { _, _, _, _ -> onEnd() }
        anim.start()
        return anim
    }

    /** Haptic for one step of a value drag. Throttled, so a long drag does not buzz constantly. */
    fun tick(view: View) {
        val now = SystemClock.uptimeMillis()
        if (now - lastTickMs < 45L) return
        lastTickMs = now
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /**
     * Shows a panel by springing it up into place, or hides it by springing it down and
     * then setting it to GONE. A hide that a show interrupts leaves the panel visible.
     */
    fun slide(view: View, show: Boolean) {
        val rise = view.resources.displayMetrics.density * 28f
        if (show) {
            if (view.visibility != View.VISIBLE) {
                view.visibility = View.VISIBLE
                view.alpha = 0f
                view.translationY = rise
            }
            spring(view, DynamicAnimation.TRANSLATION_Y, 0f, 320f, 0.82f)
            spring(view, DynamicAnimation.ALPHA, 1f, 320f, 1f)
        } else {
            if (view.visibility != View.VISIBLE) return
            spring(view, DynamicAnimation.ALPHA, 0f, 480f, 1f)
            spring(view, DynamicAnimation.TRANSLATION_Y, rise, 480f, 1f) {
                // Only hide when the panel really reached its hidden position.
                if (view.translationY >= rise - 1f) view.visibility = View.GONE
            }
        }
    }
}
