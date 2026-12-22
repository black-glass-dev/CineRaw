package com.cineraw.app.camera

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Manual capture parameters. `null` for a field means "automatic for that axis".
 * [zoom] is always active (1.0 = no crop).
 */
data class ManualParams(
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val focusDistance: Float? = null,
    val wbKelvin: Int? = null,
    val zoom: Float = 1f
)

/** Device-independent value ladders + formatting helpers. */
object ManualPresets {

    /** Standard ISO ladder; filtered against SENSOR_INFO_SENSITIVITY_RANGE at runtime. */
    val ISO_STEPS: IntArray = intArrayOf(
        50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000,
        1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800,
        16000, 20000, 25000, 32000, 40000, 50000, 64000, 80000, 100000, 128000
    )

    /** Shutter ladder in nanoseconds, ascending (1/8000s … 30s). */
    val SHUTTER_NS: LongArray = run {
        val list = ArrayList<Long>(64)
        val denominators = doubleArrayOf(
            8000.0, 6400.0, 5000.0, 4000.0, 3200.0, 2500.0, 2000.0, 1600.0,
            1250.0, 1000.0, 800.0, 640.0, 500.0, 400.0, 320.0, 250.0, 200.0,
            160.0, 125.0, 100.0, 80.0, 64.0, 50.0, 40.0, 32.0, 30.0, 25.0,
            20.0, 15.0, 13.0, 10.0, 8.0, 6.0, 5.0, 4.0, 3.0, 2.5, 2.0, 1.6, 1.3, 1.0
        )
        for (d in denominators) {
            list.add((1_000_000_000.0 / d).toLong())
        }
        for (s in doubleArrayOf(1.3, 1.6, 2.0, 2.5, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0, 13.0, 15.0, 20.0, 25.0, 30.0)) {
            list.add((s * 1_000_000_000.0).toLong())
        }
        list.toLongArray()
    }

    const val WB_MIN_K = 2500
    const val WB_MAX_K = 10000
    const val WB_STEP_K = 50
    const val WB_NEUTRAL_K = 6500
    // Progress 0 is AUTO; manual positions 1..151 cover 2500K..10000K inclusively.
    val WB_PROGRESS_MAX: Int = (WB_MAX_K - WB_MIN_K) / WB_STEP_K + 1

    const val ZOOM_PROGRESS_MAX = 100
    const val ZOOM_MAX_FACTOR = 8f

    fun kelvinForProgress(p: Int): Int = WB_MIN_K + (p - 1) * WB_STEP_K

    fun progressForKelvin(k: Int): Int = (k - WB_MIN_K) / WB_STEP_K + 1

    /** Logarithmic zoom: progress 0..100 maps to 1x..[maxFactor]. */
    fun zoomForProgress(p: Int, maxFactor: Float = ZOOM_MAX_FACTOR): Float {
        val limit = maxFactor.coerceIn(1f, ZOOM_MAX_FACTOR)
        if (p <= 0 || limit <= 1f) return 1f
        val t = p.coerceIn(0, ZOOM_PROGRESS_MAX).toFloat() / ZOOM_PROGRESS_MAX
        return (kotlin.math.exp(t * kotlin.math.ln(limit.toDouble()))).toFloat()
    }

    fun progressForZoom(factor: Float, maxFactor: Float = ZOOM_MAX_FACTOR): Int {
        val limit = maxFactor.coerceIn(1f, ZOOM_MAX_FACTOR)
        if (limit <= 1f) return 0
        val f = factor.coerceIn(1f, limit)
        val t = kotlin.math.ln(f.toDouble()) / kotlin.math.ln(limit.toDouble())
        return (t * ZOOM_PROGRESS_MAX).roundToInt().coerceIn(0, ZOOM_PROGRESS_MAX)
    }

    // ---- formatting -------------------------------------------------------

    fun formatIso(iso: Int?): String = iso?.toString() ?: "AUTO"

    fun formatShutter(ns: Long?): String {
        if (ns == null) return "AUTO"
        if (ns >= 1_000_000_000L) {
            val seconds = ns / 1_000_000_000.0
            return if (seconds == seconds.toLong().toDouble()) {
                "${seconds.toLong()}s"
            } else {
                String.format(Locale.US, "%.1fs", seconds)
            }
        }
        val denom = 1_000_000_000.0 / ns
        return if (denom >= 10.0) {
            "1/${denom.roundToInt()}s"
        } else {
            String.format(Locale.US, "1/%.1fs", denom)
        }
    }

    fun formatFocus(distance: Float?): String {
        if (distance == null) return "AUTO"
        if (distance <= 0.001f) return "∞"
        return if (distance >= 1f) {
            String.format(Locale.US, "%.1fm", distance)
        } else {
            String.format(Locale.US, "%.0fcm", distance * 100f)
        }
    }

    fun formatKelvin(kelvin: Int?): String = kelvin?.let { formatWb(it) } ?: "AUTO"

    /** Lower Kelvin = warmer picture, higher = cooler; 6500K is neutral. */
    fun formatWb(kelvin: Int): String = when {
        kelvin < WB_NEUTRAL_K - 250 -> "WARM ${kelvin}K"
        kelvin > WB_NEUTRAL_K + 250 -> "COOL ${kelvin}K"
        else -> "${kelvin}K"
    }

    fun formatZoom(factor: Float): String = String.format(Locale.US, "%.1f×", factor)

    fun formatEv(steps: Int, stepSize: android.util.Rational?): String {
        val ev = steps * (stepSize?.toFloat() ?: (1f / 3f))
        return String.format(Locale.US, "%+.1f", ev)
    }
}
