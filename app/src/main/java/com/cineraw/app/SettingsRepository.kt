package com.cineraw.app

import android.content.Context

/** App settings persisted in SharedPreferences (shared with SettingsActivity). */
class SettingsRepository(context: Context) {

    companion object {
        const val PREFS_NAME = "cineraw_settings"

        const val FORMAT_RAW_JPEG = 0
        const val FORMAT_RAW = 1
        const val FORMAT_JPEG = 2

        /** Guide index -> aspect ratio (w/h); index 0 = off. Must match guide_entries. */
        val GUIDE_RATIOS = floatArrayOf(0f, 1f, 3f / 2f, 4f / 3f, 16f / 9f, 21f / 9f)

        /** Peaking colour index -> ARGB. Must match peaking_color_entries. */
        val PEAKING_COLORS = intArrayOf(
            0xFFFFEB3B.toInt(), // yellow (default)
            0xFFFF1744.toInt(), // red
            0xFF00E676.toInt(), // green
            0xFF2979FF.toInt(), // blue
            0xFFFFFFFF.toInt()  // white
        )

        /** Peaking behaviour: shown in manual focus at all times. */
        const val PEAKING_ALWAYS = 0

        /** Peaking behaviour: shown in manual focus only while the focus is being adjusted. */
        const val PEAKING_WHILE_ADJUSTING = 1

        /** Timer index -> seconds. Must match timer_entries. */
        fun timerSecondsFor(index: Int): Int = when (index) {
            1 -> 2
            2 -> 5
            3 -> 10
            else -> 0
        }
    }

    private val prefs =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var captureFormat: Int
        get() = prefs.getInt("format", FORMAT_RAW_JPEG)
        set(value) {
            prefs.edit().putInt("format", value).apply()
        }

    var gridType: Int
        get() = prefs.getInt("grid", 0)
        set(value) {
            prefs.edit().putInt("grid", value).apply()
        }

    var guideIndex: Int
        get() = prefs.getInt("guide", 0)
        set(value) {
            prefs.edit().putInt("guide", value).apply()
        }

    var histogram: Boolean
        get() = prefs.getBoolean("hist", true)
        set(value) {
            prefs.edit().putBoolean("hist", value).apply()
        }

    var peaking: Boolean
        get() = prefs.getBoolean("peak", true)
        set(value) {
            prefs.edit().putBoolean("peak", value).apply()
        }

    /** Index into [PEAKING_COLORS]. */
    var peakingColor: Int
        get() = prefs.getInt("peak_color", 0)
        set(value) {
            prefs.edit().putInt("peak_color", value).apply()
        }

    /** [PEAKING_ALWAYS] or [PEAKING_WHILE_ADJUSTING]. */
    var peakingMode: Int
        get() = prefs.getInt("peak_mode", PEAKING_ALWAYS)
        set(value) {
            prefs.edit().putInt("peak_mode", value).apply()
        }

    val peakingArgb: Int
        get() = PEAKING_COLORS.getOrElse(peakingColor) { PEAKING_COLORS[0] }

    var timerIndex: Int
        get() = prefs.getInt("timer", 0)
        set(value) {
            prefs.edit().putInt("timer", value).apply()
        }

    var lastCameraId: String?
        get() = prefs.getString("camera", null)
        set(value) {
            prefs.edit().putString("camera", value).apply()
        }

    val timerSeconds: Int get() = timerSecondsFor(timerIndex)

    val guideRatio: Float
        get() = GUIDE_RATIOS.getOrElse(guideIndex) { 0f }
}
