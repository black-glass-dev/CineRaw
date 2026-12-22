package com.cineraw.app.camera

import android.graphics.Matrix
import android.util.Size
import android.view.Surface
import kotlin.math.min

/**
 * Pure math for mapping between sensor buffer space, the rotated display and
 * the view. Kept separate from CameraController so it is easy to reason about
 * (and to unit test later).
 *
 * All view coordinates are portrait (the activity is orientation-locked).
 */
object PreviewGeometry {

    fun deviceRotationDegrees(displayRotation: Int): Int = when (displayRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    /** Degrees to rotate the sensor buffer so it appears upright on screen. */
    fun rotationDegrees(sensorOrientation: Int, displayRotation: Int): Int {
        val device = deviceRotationDegrees(displayRotation)
        return (sensorOrientation - device + 360) % 360
    }

    /** JPEG_ORIENTATION value for CaptureRequest (mirror-compensated for front cameras). */
    fun jpegOrientation(sensorOrientation: Int, lensFacing: Int, displayRotation: Int): Int {
        val device = deviceRotationDegrees(displayRotation)
        return if (lensFacing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT) {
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

    private fun displaySize(bufW: Int, bufH: Int, rotation: Int): Pair<Float, Float> {
        return if (rotation == 90 || rotation == 270) {
            bufH.toFloat() to bufW.toFloat()
        } else {
            bufW.toFloat() to bufH.toFloat()
        }
    }

    /**
     * Uniform scale that shows the WHOLE sensor frame inside the view
     * (letterboxed). The viewfinder must show exactly what the sensor records:
     * the earlier cover-crop hid ~40% of the width in portrait, so the preview
     * looked nothing like the stock camera or the saved photo.
     */
    private fun fitScale(dispW: Float, dispH: Float, viewW: Float, viewH: Float): Float =
        min(viewW / dispW, viewH / dispH)

    fun fitScale(bufW: Int, bufH: Int, viewW: Float, viewH: Float, rotation: Int): Float {
        val (dispW, dispH) = displaySize(bufW, bufH, rotation)
        return fitScale(dispW, dispH, viewW, viewH)
    }

    /** Translation that centers the scaled frame in the view (letterbox offsets). */
    private fun targetTranslation(
        dispW: Float, dispH: Float, scale: Float, viewW: Float, viewH: Float
    ): Pair<Float, Float> {
        // bufferToDisplay() already rotates points into the positive display
        // coordinate space. Adding the rotated width/height here a second time
        // moved 90°/270° previews completely outside the TextureView, leaving
        // the viewfinder black while capture callbacks still ran normally.
        val targetX = (viewW - dispW * scale) / 2f
        val targetY = (viewH - dispH * scale) / 2f
        return targetX to targetY
    }

    /**
     * Matrix for TextureView.setTransform: the view draws its buffer stretched
     * into (0,0)-(viewW,viewH) by default, so the source quad is the view rect
     * (representing normalized buffer coords) and the destination quad is where
     * the rotated + fit-scaled buffer corners must land.
     */
    fun textureTransform(bufW: Int, bufH: Int, viewW: Float, viewH: Float, rotation: Int): Matrix {
        val (dispW, dispH) = displaySize(bufW, bufH, rotation)
        val scale = fitScale(dispW, dispH, viewW, viewH)
        val (tx, ty) = targetTranslation(dispW, dispH, scale, viewW, viewH)

        // source: view rect corners = buffer normalized (0,0),(1,0),(1,1),(0,1)
        val src = floatArrayOf(
            0f, 0f, viewW, 0f, viewW, viewH, 0f, viewH
        )
        // destination: buffer corners mapped through rotation + fit scale
        val dst = FloatArray(8)
        val u = floatArrayOf(0f, 1f, 1f, 0f)
        val v = floatArrayOf(0f, 0f, 1f, 1f)
        for (i in 0 until 4) {
            val (dx, dy) = bufferToDisplay(u[i], v[i], rotation)
            dst[i * 2] = dx * dispW * scale + tx
            dst[i * 2 + 1] = dy * dispH * scale + ty
        }
        val m = Matrix()
        m.setPolyToPoly(src, 0, dst, 0, 4)
        return m
    }

    /**
     * Matrix for an ImageView that shows a buffer-sized bitmap (focus peaking).
     * Source quad is the bitmap rect itself.
     */
    fun bitmapTransform(bufW: Int, bufH: Int, viewW: Float, viewH: Float, rotation: Int): Matrix {
        val (dispW, dispH) = displaySize(bufW, bufH, rotation)
        val scale = fitScale(dispW, dispH, viewW, viewH)
        val (tx, ty) = targetTranslation(dispW, dispH, scale, viewW, viewH)

        val src = floatArrayOf(
            0f, 0f, bufW.toFloat(), 0f, bufW.toFloat(), bufH.toFloat(), 0f, bufH.toFloat()
        )
        val dst = FloatArray(8)
        val u = floatArrayOf(0f, 1f, 1f, 0f)
        val v = floatArrayOf(0f, 0f, 1f, 1f)
        for (i in 0 until 4) {
            val (dx, dy) = bufferToDisplay(u[i], v[i], rotation)
            dst[i * 2] = dx * dispW * scale + tx
            dst[i * 2 + 1] = dy * dispH * scale + ty
        }
        val m = Matrix()
        m.setPolyToPoly(src, 0, dst, 0, 4)
        return m
    }

    /** Normalized buffer coords (0..1) for a normalized view point (may fall outside 0..1). */
    fun viewToBuffer(
        nx: Float, ny: Float, viewW: Float, viewH: Float,
        bufW: Int, bufH: Int, rotation: Int
    ): Pair<Float, Float> {
        val (dispW, dispH) = displaySize(bufW, bufH, rotation)
        val scale = fitScale(dispW, dispH, viewW, viewH)
        val (tx, ty) = targetTranslation(dispW, dispH, scale, viewW, viewH)
        val px = nx * viewW
        val py = ny * viewH
        val dx = (px - tx) / (dispW * scale)
        val dy = (py - ty) / (dispH * scale)
        return displayToBuffer(dx, dy, rotation)
    }

    /** Normalized buffer -> normalized display (rotated) coordinates. */
    private fun bufferToDisplay(u: Float, v: Float, rotation: Int): Pair<Float, Float> =
        when (rotation) {
            90 -> (1f - v) to u
            180 -> (1f - u) to (1f - v)
            270 -> v to (1f - u)
            else -> u to v
        }

    private fun displayToBuffer(dx: Float, dy: Float, rotation: Int): Pair<Float, Float> =
        when (rotation) {
            90 -> dy to (1f - dx)
            180 -> (1f - dx) to (1f - dy)
            270 -> (1f - dy) to dx
            else -> dx to dy
        }
}
