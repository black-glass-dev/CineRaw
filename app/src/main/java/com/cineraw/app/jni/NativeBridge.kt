package com.cineraw.app.jni

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * Bridge to the native C++ core (libcineraw.so).
 *
 * JNI symbols are statically named Java_com_cineraw_app_jni_NativeBridge_*,
 * therefore R8 must not rename this object or its methods — see
 * app/proguard-rules.pro.
 */
object NativeBridge {

    init {
        System.loadLibrary("cineraw")
    }

    /**
     * Computes 4 x 256 histograms from a YUV_420_888 frame.
     * Layout of the result: [0..255]=luma, [256..511]=R, [512..767]=G, [768..1023]=B.
     * All buffers must be direct ByteBuffers (Image plane buffers are).
     */
    external fun computeHistogram(
        y: ByteBuffer, yRowStride: Int,
        u: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        v: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int
    ): IntArray

    /**
     * Writes a focus-peaking overlay (ARGB_8888) computed from the luma plane.
     * Transparent pixels where the gradient is below [threshold].
     */
    external fun computeFocusPeaking(
        y: ByteBuffer, yRowStride: Int,
        width: Int, height: Int, threshold: Int,
        out: Bitmap
    )

    /** Converts a correlated color temperature to Camera2 COLOR_CORRECTION_GAINS {R, Gb, Gr, B}. */
    external fun kelvinToGains(kelvin: Float): FloatArray

    /**
     * Builds a small RGB thumbnail (bayer block average + gamma) from a RAW_SENSOR
     * buffer. [out] must be an ARGB_8888 bitmap whose size follows the same
     * downscale formula as CameraController.thumbnailSize().
     * Returns false when the CFA pattern is unsupported or buffers are invalid.
     */
    external fun rawToBitmap(
        raw: ByteBuffer, rowStride: Int, pixelStride: Int,
        width: Int, height: Int, cfa: Int,
        blackLevels: IntArray, whiteLevel: Int,
        out: Bitmap
    ): Boolean
}
