package com.cineraw.app.camera

import android.util.Size
import java.util.Locale

/**
 * Real resolution figures for one camera, read from Camera2 and never from marketing
 * names. A "50 MP" phone often captures at 12.5 MP: the sensor is 4-in-1 binned, and the
 * camera API only exposes the binned RAW size unless the full-resolution mode is used.
 *
 * @property pixelArray physical photosite grid (SENSOR_INFO_PIXEL_ARRAY_SIZE).
 * @property output the largest still the app captures: the RAW frame, or the JPEG stream on a
 *   device without RAW. This is the device's open gate.
 * @property advertised the largest RAW size the camera lists outside [output] (high
 *   resolution or maximum resolution mode). Reported only, not captured yet.
 */
data class SensorInfo(
    val pixelArray: Size?,
    val output: Size?,
    val advertised: Size?,
) {

    val sensorMp: Double? get() = pixelArray?.let { mp(it.width, it.height) }

    val outputMp: Double? get() = output?.let { mp(it.width, it.height) }

    /** Photosites per output pixel along one axis, rounded (2 for a 2x2 quad-Bayer bin). */
    val binning: Int
        get() {
            val p = pixelArray ?: return 1
            val o = output ?: return 1
            if (o.width <= 0) return 1
            return Math.round(p.width.toFloat() / o.width).coerceAtLeast(1)
        }

    /** Short line for the picker and the mask, for example "12.5 MP". */
    fun outputMpText(): String = outputMp?.let { fmt(it) + " MP" } ?: "? MP"

    /** Longer line for the picker: sensor, output, binning and any advertised full readout. */
    fun summary(): String {
        val out = output?.let { "${fmt(mp(it.width, it.height))} MP (${it.width}×${it.height})" }
            ?: "unknown output"
        val sensor = pixelArray?.let { "sensor ${fmt(mp(it.width, it.height))} MP" }
        val bin = if (binning > 1) ", ${binning}×$binning binned" else ""
        val adv = advertised?.takeIf { a -> output == null || a.width.toLong() * a.height > output.width.toLong() * output.height }
            ?.let { "; full readout ${fmt(mp(it.width, it.height))} MP listed, not used yet" }
            ?: ""
        return "Output $out${sensor?.let { ", $it" } ?: ""}$bin$adv"
    }

    companion object {
        fun mp(w: Int, h: Int): Double = w.toDouble() * h / 1_000_000.0

        fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)
    }
}
