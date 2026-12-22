package com.cineraw.app.camera

import android.hardware.camera2.CameraCharacteristics
import android.view.Surface
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure geometry for the viewfinder.
 *
 * The preview is NOT drawn with a TextureView matrix. Instead the view is laid
 * out at the sensor buffer's own aspect ratio (so nothing is stretched) and then
 * rotated around its centre with View.setRotation, which is a standard,
 * well-defined transform. Touch points inside the view are then already in
 * buffer-aligned coordinates, which keeps focus/metering and the peaking overlay
 * trivially consistent with what the sensor records.
 */
object PreviewGeometry {

    fun deviceRotationDegrees(displayRotation: Int): Int = when (displayRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    /** Degrees (clockwise) to rotate the sensor buffer so it appears upright on screen. */
    fun rotationDegrees(sensorOrientation: Int, displayRotation: Int): Int {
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

    /**
     * Unrotated layout size (px) for a view that shows the whole [bufW] x [bufH]
     * buffer, letterboxed into the display box [boxW] x [boxH] after [rotation].
     *
     * The view keeps the buffer's aspect (no stretching). For a quarter turn the
     * available box is swapped before fitting, because the view is rotated after
     * it has been laid out.
     */
    fun previewLayoutSize(bufW: Int, bufH: Int, boxW: Int, boxH: Int, rotation: Int): Pair<Int, Int> {
        val (lboxW, lboxH) = if (isQuarterTurn(rotation)) boxH to boxW else boxW to boxH
        val scale = min(lboxW.toFloat() / bufW, lboxH.toFloat() / bufH)
        val w = (bufW * scale).roundToInt().coerceAtLeast(1)
        val h = (bufH * scale).roundToInt().coerceAtLeast(1)
        return w to h
    }
}
