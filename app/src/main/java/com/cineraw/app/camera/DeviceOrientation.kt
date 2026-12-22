package com.cineraw.app.camera

import android.content.Context
import android.view.OrientationEventListener
import android.view.Surface

/**
 * Physical device orientation from the accelerometer.
 *
 * MainActivity is locked to portrait, so Display.getRotation() stays 0 whatever way the
 * phone is held. That made every landscape shot use the portrait crop and mask. This
 * listener keeps reporting the real orientation, so the JPEG orientation, the saved crop
 * and the viewfinder mask all follow the phone.
 *
 * [rotation] uses the Surface.ROTATION_* values (counter-clockwise, like
 * Display.getRotation()). The listener reports clockwise angles, so the bins are mirrored.
 * Bins follow the CameraX mapping: 45..134 is ROTATION_270, 135..224 ROTATION_180,
 * 225..314 ROTATION_90, everything else ROTATION_0.
 */
class DeviceOrientation(
    context: Context,
    private val onChanged: (Int) -> Unit
) : OrientationEventListener(context) {

    /** Current device rotation, counter-clockwise, as a Surface.ROTATION_* value. */
    @Volatile
    var rotation: Int = Surface.ROTATION_0
        private set

    override fun onOrientationChanged(angle: Int) {
        if (angle == ORIENTATION_UNKNOWN) return
        val next = binFor(angle)
        if (next != rotation) {
            rotation = next
            onChanged(next)
        }
    }

    companion object {
        /** Clockwise listener angle (0..359) to a Surface.ROTATION_* value. */
        fun binFor(angle: Int): Int {
            val a = ((angle % 360) + 360) % 360
            return when (a) {
                in 45 until 135 -> Surface.ROTATION_270
                in 135 until 225 -> Surface.ROTATION_180
                in 225 until 315 -> Surface.ROTATION_90
                else -> Surface.ROTATION_0
            }
        }
    }
}
