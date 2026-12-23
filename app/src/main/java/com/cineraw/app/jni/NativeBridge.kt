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
     * Computes the histogram of a YUV_420_888 frame. The result has 1028 entries:
     * [0..255] luma, [256..511] red, [512..767] green, [768..1023] blue,
     * [1024] total samples, [1025] luma at 0, [1026] luma at 255, [1027] luma sum.
     * All buffers must be direct ByteBuffers (Image plane buffers are).
     */
    external fun computeHistogram(
        y: ByteBuffer, yRowStride: Int,
        u: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        v: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int
    ): IntArray

    /**
     * Writes a focus-peaking overlay (RGBA_8888 bitmap) from the luma plane.
     * [keepPermille] is the share of edge pixels to mark, in 1/1000 (e.g. 30 = 3%).
     * [argbColor] is a normal Android colour (0xAARRGGBB); the native side converts
     * it to bitmap byte order.
     */
    external fun computeFocusPeaking(
        y: ByteBuffer, yRowStride: Int,
        width: Int, height: Int, keepPermille: Int,
        argbColor: Int,
        out: Bitmap
    )

    /**
     * Writes zebra stripes (RGBA_8888 bitmap) where the luma reaches [threshold] (0..255).
     * Pixels below the threshold are transparent.
     */
    external fun computeZebra(
        y: ByteBuffer, yRowStride: Int,
        width: Int, height: Int, threshold: Int,
        argbColor: Int,
        out: Bitmap
    )

    /**
     * Waveform monitor (RGBA_8888 bitmap, any size): luma, or the RGB parade when [parade] is true.
     */
    external fun computeWaveform(
        y: ByteBuffer, yRowStride: Int,
        u: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        v: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int,
        parade: Boolean,
        out: Bitmap
    )

    /** Vectorscope (RGBA_8888 square bitmap): Cb/Cr density, graticule, skin I-line. */
    external fun computeVectorscope(
        y: ByteBuffer, yRowStride: Int,
        u: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        v: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int,
        out: Bitmap
    )

    /** False colour (RGBA_8888, same size as the analysis frame): ARRI-style IRE bands. */
    external fun computeFalseColor(
        y: ByteBuffer, yRowStride: Int,
        width: Int, height: Int,
        out: Bitmap
    )

    /** Converts a correlated color temperature to Camera2 COLOR_CORRECTION_GAINS {R, Gb, Gr, B}. */
    external fun kelvinToGains(kelvin: Float): FloatArray

    /**
     * Develops a full RAW_SENSOR frame into the saved JPEG: black/white levels, edge-directed
     * demosaic, as-shot white balance and colour matrix, sRGB, then colour-noise removal on
     * Cb/Cr only (luma is never filtered). The crop is in sensor pixels and [rotation] is the
     * clockwise turn that makes it upright (0, 90, 180 or 270). The result is an encoded
     * 4:4:4 JPEG at [quality] (1..100). Returns null when the input is invalid.
     */
    external fun developJpeg(
        raw: ByteBuffer, rowStride: Int, pixelStride: Int,
        width: Int, height: Int, cfa: Int,
        blackLevels: IntArray, whiteLevel: Int,
        /** COLOR_CORRECTION_GAINS as [R, Gb, Gr, B]. */
        gains: FloatArray,
        /** COLOR_CORRECTION_TRANSFORM, 9 floats row-major. */
        ccm: FloatArray,
        cropX: Int, cropY: Int, cropW: Int, cropH: Int,
        rotation: Int,
        quality: Int,
        /** Natural colour stage (ACES tone mapping with highlight recovery) on or off. */
        natural: Boolean,
        /** Camera Colour look id (0 = off), applied in float before the single 8-bit rounding. */
        look: Int,
        /** Colour intensity of the look in percent (100 = full look). */
        lookPercent: Int
    ): ByteArray?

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
        /** COLOR_CORRECTION_GAINS as [R, Gb, Gr, B]. */
        gains: FloatArray,
        /** COLOR_CORRECTION_TRANSFORM, 9 floats row-major. */
        ccm: FloatArray,
        /** Natural colour stage on or off; the same stack as the JPEG. */
        natural: Boolean,
        /** Camera Colour look id (0 = off); the same look as the JPEG. */
        look: Int,
        lookPercent: Int,
        out: Bitmap
    ): Boolean
}
