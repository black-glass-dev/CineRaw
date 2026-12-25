package com.cineraw.app.video

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.util.Size
import com.cineraw.app.camera.CameraCapabilities

/** Video codecs, MCPro24fps-style. Only codecs with a hardware encoder are offered. */
object VideoCodec {
    const val HEVC_10 = 0
    const val HEVC_8 = 1
    const val AVC_8 = 2
    const val COUNT = 3

    fun mime(codec: Int): String =
        if (codec == AVC_8) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC

    fun profile(codec: Int): Int = when (codec) {
        HEVC_10 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
        HEVC_8 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        else -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
    }

    fun shortName(codec: Int): String = when (codec) {
        HEVC_10 -> "HEVC 10"
        HEVC_8 -> "HEVC 8"
        else -> "H.264"
    }
}

/** A resolved recording setup for one camera. Produced only by [VideoProbe]. */
data class VideoPlan(
    val codec: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    /** True when the camera delivers 10-bit HLG10 frames into a Main10 encoder. */
    val tenBit: Boolean
) {
    val mime: String get() = VideoCodec.mime(codec)

    /** Bytes for [seconds] of recording at this bitrate, with 5% container overhead. */
    fun bytesFor(seconds: Int): Long = bitrate.toLong() * seconds / 8L * 105L / 100L

    fun label(): String =
        "${VideoCodec.shortName(codec)} · ${width}×$height · ${fps} fps · " +
            "${bitrate / 1_000_000} Mb/s · 10 min ≈ ${formatGb(bytesFor(VideoProbe.GATE_SECONDS))}"

    private fun formatGb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f GB", bytes / 1e9)
}

/**
 * Result of the hardware check. [plans] is indexed by codec id. A null entry means that codec
 * cannot pass the check, and [reasons] says why.
 */
data class VideoReport(
    val plans: List<VideoPlan?>,
    val reasons: List<String>,
    val freeBytes: Long,
    val thermal: String
) {
    fun plan(codec: Int): VideoPlan? = plans.getOrNull(codec)
    val anyPlan: Boolean get() = plans.any { it != null }
    fun firstReasonLine(): String = reasons.firstOrNull() ?: "video is not available on this phone"
}

/**
 * Reads what this phone can record and decides whether video may be enabled.
 *
 * Android has no API that reports the maximum recording duration. The 10-minute check is
 * therefore an estimate built from four readings:
 *  - a hardware encoder with the Main10 profile, and the size and frame rate supported;
 *  - the camera's 10-bit HLG10 output (for HEVC 10);
 *  - free storage, against bitrate × 600 s plus a 10% margin;
 *  - the thermal state now and the 60 s thermal headroom forecast.
 * A codec is enabled only when all of these pass.
 */
@android.annotation.SuppressLint("NewApi")
object VideoProbe {
    const val GATE_SECONDS = 600
    private const val MAX_BITRATE = 200_000_000
    private const val STORAGE_MARGIN = 1.10
    private val SIZES = listOf(Size(3840, 2160), Size(1920, 1080))

    fun run(context: Context, caps: CameraCapabilities, fps: Int): VideoReport {
        if (Build.VERSION.SDK_INT < 28) {
            return VideoReport(
                plans = List(VideoCodec.COUNT) { null },
                reasons = listOf("video needs Android 9.0 or newer"),
                freeBytes = 0L,
                thermal = "unknown"
            )
        }
        val free = freeBytes()
        val (thermalOk, thermalText) = thermal(context)
        val camera10 = cameraTenBit(caps)
        val reasons = ArrayList<String>()
        val plans = ArrayList<VideoPlan?>()
        for (codec in 0 until VideoCodec.COUNT) {
            val (plan, reason) = planFor(codec, caps, fps, camera10, free, thermalOk, thermalText)
            plans += plan
            if (plan == null && reason != null) reasons += "${VideoCodec.shortName(codec)}: $reason"
        }
        return VideoReport(plans, reasons, free, thermalText)
    }

    private fun planFor(
        codec: Int,
        caps: CameraCapabilities,
        fps: Int,
        camera10: Boolean,
        free: Long,
        thermalOk: Boolean,
        thermalText: String
    ): Pair<VideoPlan?, String?> {
        val mime = VideoCodec.mime(codec)
        val info = hardwareEncoder(mime) ?: return null to "no hardware encoder"
        val cap = try {
            info.getCapabilitiesForType(mime)
        } catch (e: IllegalArgumentException) {
            return null to "encoder reports no capabilities"
        }
        val profile = VideoCodec.profile(codec)
        if (cap.profileLevels.none { it.profile == profile }) return null to "profile not supported"
        if (codec == VideoCodec.HEVC_10 && !camera10) return null to "camera has no 10-bit HLG output"
        val vc = cap.videoCapabilities ?: return null to "no video capabilities"

        val cameraSizes = caps.characteristics
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(MediaCodec::class.java)
            ?.toList().orEmpty()
        val size = SIZES.firstOrNull { s ->
            cameraSizes.any { it.width == s.width && it.height == s.height } &&
                vc.areSizeAndRateSupported(s.width, s.height, fps.toDouble())
        } ?: return null to "no size at ${fps} fps"

        val bitrate = minOf(vc.bitrateRange.upper, MAX_BITRATE)
        val plan = VideoPlan(
            codec = codec,
            width = size.width,
            height = size.height,
            fps = fps,
            bitrate = bitrate,
            tenBit = codec == VideoCodec.HEVC_10
        )
        val need = plan.bytesFor(GATE_SECONDS)
        if (free < need * STORAGE_MARGIN) {
            return null to "storage: ${formatBytes(free)} free, ${formatBytes(need)} needed for 10 min"
        }
        if (!thermalOk) return null to "thermal: $thermalText"
        return plan to null
    }

    private fun hardwareEncoder(mime: String): MediaCodecInfo? =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                isHardware(info)
        }

    private fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) {
            info.isHardwareAccelerated
        } else {
            !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")
        }

    /** The camera advertises 10-bit output and HLG10 is one of its dynamic range profiles. */
    private fun cameraTenBit(caps: CameraCapabilities): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val c = caps.characteristics
        val abilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return false
        if (!abilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT)) {
            return false
        }
        val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            ?: return false
        return profiles.supportedProfiles.contains(DynamicRangeProfiles.HLG10)
    }

    /** Returns (ok, text). Unknown readings never block; only a measured hot or throttling phone does. */
    private fun thermal(context: Context): Pair<Boolean, String> {
        if (Build.VERSION.SDK_INT < 29) return true to "unknown"
        val pm = context.getSystemService(PowerManager::class.java) ?: return true to "unknown"
        if (pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            return false to "phone is at severe heat"
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val headroom = pm.getThermalHeadroom(60)
            if (!headroom.isNaN() && headroom >= 1f) {
                return false to "throttling forecast within 60 s"
            }
            if (!headroom.isNaN()) return true to "ok (headroom ${String.format(java.util.Locale.US, "%.2f", headroom)})"
        }
        return true to "ok"
    }

    private fun freeBytes(): Long = try {
        @Suppress("DEPRECATION")
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (e: Exception) {
        0L
    }

    private fun formatBytes(bytes: Long): String = String.format(java.util.Locale.US, "%.1f GB", bytes / 1e9)
}
