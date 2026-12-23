package com.cineraw.app.camera

import android.hardware.camera2.CameraCharacteristics
import android.view.Surface
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure geometry for the viewfinder and for the still-capture orientation tags.
 *
 * Two different things rotate a frame, and they must not be counted twice:
 *  - The camera framework already delivers the TextureView frames rotated by the
 *    sensor orientation (the buffer content is upright for the sensor's mounting).
 *    The TextureView only needs the *display* rotation on top of that.
 *  - ImageView overlays (focus peaking) are fed raw analysis frames, which are not
 *    rotated by anything, so they need the full sensor-plus-display rotation.
 *
 * The TextureView is laid out at the sensor-corrected content aspect, so nothing
 * is stretched. This follows the Camera2 reference approach.
 */
object PreviewGeometry {

    /** Everything the activity needs to lay out the viewfinder and the overlay. */
    data class Viewfinder(
        /** TextureView content size (sensor-corrected, i.e. as the user sees the scene). */
        val contentWidth: Int,
        val contentHeight: Int,
        /** Rotation for the TextureView (display angle only). */
        val viewRotation: Int,
        /** Unrotated analysis frame size (peaking bitmap size). */
        val analysisWidth: Int,
        val analysisHeight: Int,
        /** Rotation for the peaking overlay (sensor + display). */
        val overlayRotation: Int,
        /**
         * True when the content's width is the sensor's width axis (sensor 0 or 180). The
         * anamorphic squeeze is on that axis, so it is what gets widened for the preview.
         */
        val squeezeOnContentWidth: Boolean = true,
    )

    fun deviceRotationDegrees(displayRotation: Int): Int = when (displayRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    /** Clockwise degrees to rotate the TextureView on top of the framework's sensor rotation. */
    fun viewRotationDegrees(displayRotation: Int): Int =
        (360 - deviceRotationDegrees(displayRotation)) % 360

    /**
     * Clockwise degrees that make a raw (unrotated) sensor frame upright on screen.
     * Used for ImageView overlays, which receive raw analysis frames.
     */
    fun overlayRotationDegrees(sensorOrientation: Int, displayRotation: Int): Int {
        val device = deviceRotationDegrees(displayRotation)
        return (sensorOrientation - device + 360) % 360
    }

    /** JPEG_ORIENTATION value for CaptureRequest (mirror-compensated for front cameras). */
    fun jpegOrientation(sensorOrientation: Int, lensFacing: Int, displayRotation: Int): Int {
        val device = deviceRotationDegrees(displayRotation)
        return if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (360 - (sensorOrientation + device) % 360) % 360
        } else {
            (sensorOrientation - device + 360) % 360
        }
    }

    /** Orientation tag for DngCreator.setOrientation (ExifInterface constants). */
    fun exifOrientationFor(jpegOrientationDegrees: Int): Int = when (jpegOrientationDegrees) {
        90 -> 6 // ExifInterface.ORIENTATION_ROTATE_90
        180 -> 3 // ExifInterface.ORIENTATION_ROTATE_180
        270 -> 8 // ExifInterface.ORIENTATION_ROTATE_270
        else -> 1 // ExifInterface.ORIENTATION_NORMAL
    }

    fun isQuarterTurn(rotation: Int): Boolean = rotation == 90 || rotation == 270

    /** Size of the sensor frame after the framework's sensor rotation. */
    fun contentSize(bufW: Int, bufH: Int, sensorOrientation: Int): Pair<Int, Int> =
        if (isQuarterTurn(sensorOrientation)) bufH to bufW else bufW to bufH

    /**
     * Size of a frame after anamorphic desqueeze. An anamorphic lens squeezes along the
     * sensor's width, so the squeeze turns with the phone: it is horizontal on screen in
     * landscape (the normal hold) and vertical in portrait. [widenWidth] says whether the
     * squeezed axis is the frame's width (true) or its height (false).
     */
    fun desqueezeSize(w: Int, h: Int, widenWidth: Boolean, factor: Float): Pair<Int, Int> {
        if (factor <= 1f) return w to h
        return if (widenWidth) {
            (w * factor).roundToInt() to h
        } else {
            w to (h * factor).roundToInt()
        }
    }

    /**
     * Unrotated layout size (px) for a view showing a [bufW] x [bufH] image,
     * letterboxed into the display box [boxW] x [boxH] after [rotation].
     * For a quarter turn the box is swapped before fitting, because the view is
     * rotated after it is laid out. The result keeps the image aspect exactly.
     */
    fun previewLayoutSize(bufW: Int, bufH: Int, boxW: Int, boxH: Int, rotation: Int): Pair<Int, Int> {
        val (lboxW, lboxH) = if (isQuarterTurn(rotation)) boxH to boxW else boxW to boxH
        val scale = min(lboxW.toFloat() / bufW, lboxH.toFloat() / bufH)
        val w = (bufW * scale).roundToInt().coerceAtLeast(1)
        val h = (bufH * scale).roundToInt().coerceAtLeast(1)
        return w to h
    }

    /**
     * Maps a point given as normalized (0..1) coordinates on the sensor-corrected
     * content (what the user taps) back to normalized coordinates of the raw sensor
     * frame, which is what metering regions are defined in.
     *
     * Content = raw rotated clockwise by [sensorOrientation], so this is the inverse.
     */
    fun contentToBuffer(u: Float, v: Float, sensorOrientation: Int): Pair<Float, Float> =
        when (((sensorOrientation % 360) + 360) % 360) {
            90 -> v to (1f - u)
            180 -> (1f - u) to (1f - v)
            270 -> (1f - v) to u
            else -> u to v
        }
}
