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
    /** [VideoSource] the frames come from. */
    val source: Int,
    /** Colour actually recorded (may differ from the request, see [note]). [VideoColour] */
    val colour: Int,
    /** [VideoContainer] to write. */
    val container: Int,
    /** Something the user should know: a fallback, a smaller size, a limited bitrate. */
    val note: String? = null
) {
    val mime: String get() = VideoCodec.mime(codec)

    /** HEVC 10 is always 10-bit. The other codecs are 8-bit. */
    val tenBit: Boolean get() = codec == VideoCodec.HEVC_10

    /** Bytes for [seconds] of recording at this bitrate, with 5% container overhead. */
    fun bytesFor(seconds: Int): Long = bitrate.toLong() * seconds / 8L * 105L / 100L

    fun label(): String =
        "${VideoCodec.shortName(codec)} · ${VideoColour.label(colour)} · ${width}×$height · " +
            "$fps fps · ${bitrate / 1_000_000} Mb/s · ${VideoContainer.label(container)}"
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
 *  - a hardware encoder with the codec's profile, and the size and frame rate supported;
 *  - 10-bit camera output: either the P010 stream, or the HLG10 dynamic range profile;
 *  - free storage. The bitrate is the highest the encoder allows that still fits 10 minutes;
 *  - thermal state now and the 60 s thermal headroom forecast.
 * A codec is enabled only when all of these pass.
 */
@android.annotation.SuppressLint("NewApi")
object VideoProbe {
    const val GATE_SECONDS = 600
    private const val STORAGE_MARGIN = 1.10
    /** Below this the picture is too soft to be worth recording as the chosen codec. */
    private const val MIN_BITRATE = 20_000_000
    private val SIZES = listOf(Size(3840, 2160), Size(1920, 1080))

    fun run(context: Context, caps: CameraCapabilities, fps: Int, colour: Int, container: Int): VideoReport {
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
        val reasons = ArrayList<String>()
        val plans = ArrayList<VideoPlan?>()
        for (codec in 0 until VideoCodec.COUNT) {
            val (plan, reason) = planFor(codec, caps, fps, colour, container, free, thermalOk, thermalText)
            plans += plan
            if (plan == null && reason != null) reasons += "${VideoCodec.shortName(codec)}: $reason"
        }
        return VideoReport(plans, reasons, free, thermalText)
    }

    private class Route(val source: Int, val colour: Int, val note: String?)

    private fun planFor(
        codec: Int,
        caps: CameraCapabilities,
        fps: Int,
        wantColour: Int,
        container: Int,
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
        if (cap.profileLevels.none { it.profile == VideoCodec.profile(codec) }) {
            return null to "profile not supported by the encoder"
        }
        val vc = cap.videoCapabilities ?: return null to "no video capabilities"
        val streamMap = caps.characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val encoderSizes = streamMap?.getOutputSizes(MediaCodec::class.java)?.toList().orEmpty()
        val p010Sizes = streamMap?.getOutputSizes(VideoSource.YCBCR_P010)?.toList().orEmpty()
        val hlg10 = cameraHlg10(caps)

        // First size, in order of preference, that has a route for this codec.
        var chosen: Size? = null
        var route: Route? = null
        var smaller = false
        for (size in SIZES) {
            if (!vc.areSizeAndRateSupported(size.width, size.height, fps.toDouble())) continue
            val r = routeFor(codec, wantColour, size, encoderSizes, p010Sizes, hlg10) ?: continue
            chosen = size
            route = r
            break
        }
        if (chosen == null || route == null) {
            val why = if (codec == VideoCodec.HEVC_10) {
                "the camera gives no 10-bit output at 4K or 1080p"
            } else {
                "no 4K or 1080p size at $fps fps"
            }
            return null to why
        }
        if (chosen != SIZES.first()) smaller = true

        val upper = vc.bitrateRange.upper
        val lower = vc.bitrateRange.lower
        // Highest bitrate that still fits 10 minutes in free storage, capped at the encoder's max.
        val budgetBytes = free / STORAGE_MARGIN
        val fitBps = (budgetBytes * 8.0 / (GATE_SECONDS * 1.05)).toLong()
        val bitrate = minOf(upper.toLong(), fitBps).toInt()
        if (bitrate < maxOf(lower, MIN_BITRATE)) {
            val need = (maxOf(lower, MIN_BITRATE).toLong() * GATE_SECONDS / 8L * 105L / 100L)
            return null to "storage: ${formatBytes(free)} free, about ${formatBytes(need)} needed for 10 min"
        }
        if (!thermalOk) return null to "thermal: $thermalText"

        val notes = ArrayList<String>()
        route.note?.let { notes += it }
        if (smaller) notes += "4K is not available for this route. Using 1080p."
        if (bitrate < upper) notes += "Bitrate limited to ${bitrate / 1_000_000} Mb/s by free storage."
        val plan = VideoPlan(
            codec = codec,
            width = chosen.width,
            height = chosen.height,
            fps = fps,
            bitrate = bitrate,
            source = route.source,
            colour = route.colour,
            container = container,
            note = notes.takeIf { it.isNotEmpty() }?.joinToString(" ")
        )
        return plan to null
    }

    /**
     * Picks where the frames come from. HEVC 10 prefers the camera's P010 output, which can be
     * Rec.709 (or HLG when requested). HLG10 is the alternative when P010 is missing.
     */
    private fun routeFor(
        codec: Int,
        wantColour: Int,
        size: Size,
        encoderSizes: List<Size>,
        p010Sizes: List<Size>,
        hlg10: Boolean
    ): Route? {
        fun has(list: List<Size>) = list.any { it.width == size.width && it.height == size.height }
        if (codec != VideoCodec.HEVC_10) {
            if (!has(encoderSizes)) return null
            val note = if (wantColour == VideoColour.REC2020) "Rec.2020 needs HEVC 10. Recording Rec.709." else null
            return Route(VideoSource.DIRECT, VideoColour.REC709, note)
        }
        val wantsHlg = wantColour == VideoColour.REC2020
        val p010Ok = has(p010Sizes)
        val hlgOk = hlg10 && has(encoderSizes)
        return when {
            wantsHlg && hlgOk -> Route(VideoSource.HLG, VideoColour.REC2020, null)
            p010Ok -> Route(
                VideoSource.P010,
                VideoColour.REC709,
                if (wantsHlg) "Rec.2020 is not available on this camera. Recording Rec.709 10-bit." else null
            )
            hlgOk -> Route(
                VideoSource.HLG,
                VideoColour.REC2020,
                "This camera records 10-bit as Rec.2020 only. Recording Rec.2020 10-bit."
            )
            else -> null
        }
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

    /** The camera offers an HLG10 dynamic range profile (API 33+). */
    private fun cameraHlg10(caps: CameraCapabilities): Boolean {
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
            if (!headroom.isNaN()) {
                return true to "ok (headroom ${String.format(java.util.Locale.US, "%.2f", headroom)})"
            }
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
