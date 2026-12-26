package com.cineraw.app

import android.content.Context
import com.cineraw.app.camera.AspectRatios

/** App settings persisted in SharedPreferences (shared with SettingsActivity). */
class SettingsRepository(context: Context) {

    companion object {
        const val PREFS_NAME = "cineraw_settings"

        /** Anamorphic squeeze factors for the preview (1 = off). */
        val DESQUEEZE_STEPS = floatArrayOf(1f, 1.25f, 1.33f, 1.5f, 1.8f, 2f)

        /** Frame rates for the shutter-angle readout (degrees = 360 * fps * exposure). */
        val CINE_FPS_STEPS = intArrayOf(24, 25, 30, 48, 50, 60)

        /** Camera Colour choices (ids 0..10, index = id). Must match camera_look_entries. */
        const val CAMERA_LOOK_COUNT = 11

        /** Colour intensity range in percent. 100 is the full look. */
        const val INTENSITY_MIN = 0
        const val INTENSITY_MAX = 150
        const val INTENSITY_DEFAULT = 100

        /** Stored when a manual control has no saved position for this lens. */
        const val MANUAL_UNSET = Int.MIN_VALUE

        /** Stored for a control in AUTO. Manual positions are always 0 or larger. */
        const val MANUAL_AUTO = -1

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

    /** Horizon level indicator in the viewfinder (uses the accelerometer). */
    var level: Boolean
        get() = prefs.getBoolean("level", false)
        set(value) {
            prefs.edit().putBoolean("level", value).apply()
        }

    /** Scope on the analysis frame: 0 off, 1 waveform, 2 RGB parade, 3 vectorscope. */
    var scopeMode: Int
        get() = prefs.getInt("scope", 0).coerceIn(0, 3)
        set(value) {
            prefs.edit().putInt("scope", value.coerceIn(0, 3)).apply()
        }

    /** ARRI-style false colour exposure map over the preview. */
    var falseColour: Boolean
        get() = prefs.getBoolean("false_colour", false)
        set(value) {
            prefs.edit().putBoolean("false_colour", value).apply()
        }

    /** Index into [DESQUEEZE_STEPS]: anamorphic preview squeeze (the saved files stay squeezed). */
    var desqueezeIndex: Int
        get() = prefs.getInt("desqueeze", 0).coerceIn(0, DESQUEEZE_STEPS.lastIndex)
        set(value) {
            prefs.edit().putInt("desqueeze", value.coerceIn(0, DESQUEEZE_STEPS.lastIndex)).apply()
        }

    val desqueezeFactor: Float
        get() = DESQUEEZE_STEPS[desqueezeIndex]

    /** Frame rate for the shutter-angle readout and control. */
    var cineFps: Int
        get() = prefs.getInt("cine_fps", 24).takeIf { it in CINE_FPS_STEPS } ?: 24
        set(value) {
            prefs.edit().putInt("cine_fps", value).apply()
        }

    /** Zebra stripes on highlights at or above [ZEBRA_THRESHOLD] (exposure check). */
    var zebra: Boolean
        get() = prefs.getBoolean("zebra", false)
        set(value) {
            prefs.edit().putBoolean("zebra", value).apply()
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

    /** Aspect ratio choice: an [AspectRatios] id. Open gate keeps the full sensor. */
    var aspectId: String
        get() = try {
            // A stored value of another type (old build or a corrupted file) must not crash
            // the camera screen; it falls back to open gate.
            val id: String? = prefs.getString("aspect", AspectRatios.OPEN_GATE_ID)
            val known = id != null && (id == AspectRatios.CUSTOM_ID || AspectRatios.find(id) != null)
            if (known && id != null) id else AspectRatios.OPEN_GATE_ID
        } catch (_: ClassCastException) {
            AspectRatios.OPEN_GATE_ID
        }
        set(value) {
            prefs.edit().putString("aspect", value).apply()
        }

    var customAspectW: Int
        get() = prefs.getInt("aspect_w", 3)
        set(value) {
            prefs.edit().putInt("aspect_w", value).apply()
        }

    var customAspectH: Int
        get() = prefs.getInt("aspect_h", 2)
        set(value) {
            prefs.edit().putInt("aspect_h", value).apply()
        }

    /** How the area outside the frame is drawn: [AspectRatios.MASK_DIM] and friends. */
    var maskStyle: Int
        get() = prefs.getInt("mask_style", AspectRatios.MASK_DIM)
        set(value) {
            prefs.edit().putInt("mask_style", value).apply()
        }

    /** Width / height of the chosen aspect; 0 for open gate. */
    val aspectRatio: Float
        get() = AspectRatios.ratioFor(aspectId, customAspectW, customAspectH)

    var timerIndex: Int
        get() = prefs.getInt("timer", 0)
        set(value) {
            prefs.edit().putInt("timer", value).apply()
        }

    /** Capture sound, an index into the shutter_sound_entries array (see ShutterSound). */
    var shutterSound: Int
        get() = prefs.getInt("shutter_sound", com.cineraw.app.ui.ShutterSound.CLASSIC)
            .coerceIn(0, com.cineraw.app.ui.ShutterSound.COUNT - 1)
        set(value) {
            prefs.edit().putInt("shutter_sound", value).apply()
        }

    /** Video container: [com.cineraw.app.video.VideoContainer]. MP4 by default. */
    var videoContainer: Int
        get() = prefs.getInt("video_container", com.cineraw.app.video.VideoContainer.MP4)
            .coerceIn(0, com.cineraw.app.video.VideoContainer.COUNT - 1)
        set(value) {
            prefs.edit().putInt("video_container", value).apply()
        }

    /** Video colour: [com.cineraw.app.video.VideoColour]. Rec.709 by default. */
    var videoColour: Int
        get() = prefs.getInt("video_colour", com.cineraw.app.video.VideoColour.REC709)
            .coerceIn(0, com.cineraw.app.video.VideoColour.COUNT - 1)
        set(value) {
            prefs.edit().putInt("video_colour", value).apply()
        }

    /** Video codec: [com.cineraw.app.video.VideoCodec]. HEVC by default. */
    var videoCodec: Int
        get() = prefs.getInt("video_codec2", com.cineraw.app.video.VideoCodec.HEVC)
            .coerceIn(0, com.cineraw.app.video.VideoCodec.COUNT - 1)
        set(value) {
            prefs.edit().putInt("video_codec2", value).apply()
        }

    /** 10-bit recording. Only HEVC offers it. On by default. */
    var videoTenBit: Boolean
        get() = prefs.getBoolean("video_10bit", true)
        set(value) {
            prefs.edit().putBoolean("video_10bit", value).apply()
        }

    /** Index into [com.cineraw.app.video.VideoResolutions.ALL]. Largest by default. */
    var videoResolution: Int
        get() = prefs.getInt("video_res", 0).coerceIn(0, com.cineraw.app.video.VideoResolutions.ALL.size - 1)
        set(value) {
            prefs.edit().putInt("video_res", value).apply()
        }

    /** Frames per second for video. */
    var videoFps: Int
        get() = prefs.getInt("video_fps", 24)
        set(value) {
            prefs.edit().putInt("video_fps", value).apply()
        }

    /** Bitrate in Mb/s. 0 means the highest the phone allows. */
    var videoBitrate: Int
        get() = prefs.getInt("video_bitrate_mbps", 0).coerceAtLeast(0)
        set(value) {
            prefs.edit().putInt("video_bitrate_mbps", value.coerceAtLeast(0)).apply()
        }

    var lastCameraId: String?
        get() = prefs.getString("camera", null)
        set(value) {
            prefs.edit().putString("camera", value).apply()
        }

    val timerSeconds: Int get() = timerSecondsFor(timerIndex)

    val guideRatio: Float
        get() = GUIDE_RATIOS.getOrElse(guideIndex) { 0f }

    /** Camera Colour selection: index 0 = Off. Kept while the switch is off. */
    var cameraLookId: Int
        get() = prefs.getInt("look_id", 0).coerceIn(0, CAMERA_LOOK_COUNT - 1)
        set(value) {
            prefs.edit().putInt("look_id", value.coerceIn(0, CAMERA_LOOK_COUNT - 1)).apply()
        }

    /** Camera Colour switch. Off means JPEG output has no look, whatever is selected. */
    var cameraLookOn: Boolean
        get() = prefs.getBoolean("look_on", false)
        set(value) {
            prefs.edit().putBoolean("look_on", value).apply()
        }

    /**
     * Natural colour: the everyday camera-like rendering for JPEG output. On by default.
     * Off gives flat colour, meant for editing in other software.
     */
    var naturalColour: Boolean
        get() = prefs.getBoolean("natural", true)
        set(value) {
            prefs.edit().putBoolean("natural", value).apply()
        }

    /** Colour intensity in percent, applied to the whole look (Natural and/or Camera Colour). */
    var colourIntensity: Int
        get() = prefs.getInt("look_pct", INTENSITY_DEFAULT).coerceIn(INTENSITY_MIN, INTENSITY_MAX)
        set(value) {
            prefs.edit().putInt("look_pct", value.coerceIn(INTENSITY_MIN, INTENSITY_MAX)).apply()
        }

    /**
     * The Camera Colour id JPEG output uses right now (0 = none). It combines with Natural
     * (see [naturalColour]) rather than replacing it.
     */
    val effectiveCameraLook: Int
        get() = if (cameraLookOn) cameraLookId else 0

    /** Torch state, restored when the camera opens again. */
    var torchOn: Boolean
        get() = prefs.getBoolean("torch", false)
        set(value) {
            prefs.edit().putBoolean("torch", value).apply()
        }

    /** Saved slider position for one lens: progress, [MANUAL_AUTO], or [MANUAL_UNSET]. */
    fun manualPos(cameraId: String, key: String): Int =
        prefs.getInt("m.$cameraId.$key", MANUAL_UNSET)

    fun setManualPos(cameraId: String, key: String, value: Int) {
        prefs.edit().putInt("m.$cameraId.$key", value).apply()
    }
}
