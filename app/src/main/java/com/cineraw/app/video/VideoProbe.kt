package com.cineraw.app.video

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import android.util.Range
import android.util.Size

private const val TAG = "VideoProbe"

/** Codec families. 10-bit is a separate choice, and it exists for HEVC only. */
object VideoCodec {
    const val HEVC = 0
    const val AVC = 1
    const val COUNT = 2

    fun mime(codec: Int): String =
        if (codec == AVC) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC

    /** Encoder profile for a codec and bit depth. */
    fun profile(codec: Int, tenBit: Boolean): Int = when {
        codec == AVC -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        tenBit -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
        else -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
    }

    fun label(codec: Int): String = if (codec == AVC) "H.264" else "HEVC"
}

fun bitLabel(tenBit: Boolean): String = if (tenBit) "10-bit" else "8-bit"

/** Where a clip's frames come from on this phone, and the colour they carry. */
class VideoRoute(val source: Int, val colour: Int, val note: String?)

/** A recording setup the hardware has confirmed. Only [VideoProbe.plan] makes one. */
data class VideoPlan(
    val codec: Int,
    val tenBit: Boolean,
    val width: Int,
    val height: Int,
    val fps: Int,
    /** Bits per second. */
    val bitrate: Int,
    /** [VideoSource] the frames come from. */
    val source: Int,
    /** Colour actually recorded. [VideoColour] */
    val colour: Int,
    /** [VideoContainer] to write. */
    val container: Int,
    /** Name of the hardware encoder to create. */
    val encoderName: String,
    /** AE target frame-rate range the camera request uses. */
    val aeLower: Int,
    val aeUpper: Int,
    /** Bitrate mode the encoder accepted, or [EncoderVariants.UNSET]. */
    val bitrateMode: Int = EncoderVariants.UNSET,
    /** Level the encoder accepted, or 0 for none. */
    val level: Int = 0,
    /** Something the user should know: a fallback, a smaller storage-limited bitrate. */
    val note: String? = null
) {
    val mime: String get() = VideoCodec.mime(codec)

    fun label(): String =
        "${VideoCodec.label(codec)} ${bitLabel(tenBit)} · ${VideoResolutions.labelFor(width, height)} · " +
            "$fps fps · ${bitrate / 1_000_000} Mb/s · ${VideoColour.label(colour)} · " +
            VideoContainer.label(container)
}

/** What the user asked for. [bitrateMbps] 0 means the highest the phone allows. */
data class VideoChoice(
    val codec: Int,
    val tenBit: Boolean,
    /** Index into [VideoResolutions.ALL]. */
    val resolution: Int,
    val fps: Int,
    val bitrateMbps: Int,
    val colour: Int,
    val container: Int
)

class VideoResult(val plan: VideoPlan?, val reason: String?)

/** The plan that was accepted, or every reason none was. */
class VideoOutcome(val plan: VideoPlan?, val reasons: List<String>)

/** The encoder's answer for one plan: the accepted plan, or its first error message. */
private class Confirmed(val plan: VideoPlan?, val detail: String?)

/** Conditions that change from minute to minute. */
class VideoEnv(val freeBytes: Long, val thermalBlocks: Boolean, val thermalText: String)

private fun codecKey(codec: Int, tenBit: Boolean): Int = codec * 2 + if (tenBit) 1 else 0

private fun sameSize(a: Size, b: Size): Boolean = a.width == b.width && a.height == b.height

/**
 * What one camera and this phone's encoders can record. Built once per camera by
 * [VideoProbe.read]. Every answer comes from the platform's own tables; nothing is guessed.
 */
class VideoHardware internal constructor(
    private val encoderNames: Array<String?>,
    private val caps: Array<MediaCodecInfo.VideoCapabilities?>,
    private val profileKeys: Set<Int>,
    private val encoderSizes: List<Size>,
    private val p010Sizes: List<Size>,
    private val fpsRanges: List<Range<Int>>,
    private val streamMap: StreamConfigurationMap?,
    private val modes: Array<Set<Int>>,
    private val levels: IntArray
) {
    fun encoderFor(codec: Int): String? = encoderNames.getOrNull(codec)

    /** Every way this encoder may be asked for the format, in the order to try. */
    fun variantsFor(codec: Int, tenBit: Boolean): List<EncoderVariant> =
        EncoderVariants.build(modes.getOrElse(codec) { emptySet() }, levels.getOrElse(codecKey(codec, tenBit)) { 0 })

    fun profileOk(codec: Int, tenBit: Boolean): Boolean {
        if (encoderNames.getOrNull(codec) == null) return false
        if (codec == VideoCodec.AVC && tenBit) return false
        return profileKeys.contains(codecKey(codec, tenBit))
    }

    /** Codecs with at least one working bit depth and size. */
    fun codecs(): List<Int> = (0 until VideoCodec.COUNT).filter { bitDepths(it).isNotEmpty() }

    fun bitDepths(codec: Int): List<Boolean> =
        listOf(false, true).filter { profileOk(codec, it) && resolutions(codec, it).isNotEmpty() }

    fun resolutions(codec: Int, tenBit: Boolean): List<VideoResolution> =
        VideoResolutions.ALL.filter { fpsOptions(codec, tenBit, it).isNotEmpty() }

    fun fpsOptions(codec: Int, tenBit: Boolean, res: VideoResolution): List<Int> =
        VideoResolutions.FPS.filter { supports(codec, tenBit, res, it) }

    fun supports(codec: Int, tenBit: Boolean, res: VideoResolution, fps: Int): Boolean {
        if (!profileOk(codec, tenBit)) return false
        val size = Size(res.width, res.height)
        if (route(codec, tenBit, VideoColour.REC709, size) == null) return false
        return rateOk(codec, size, fps)
    }

    /**
     * Where frames come from for this size. 10-bit prefers the camera's own 10-bit output.
     * The last 10-bit option takes 8-bit frames into a 10-bit file, which is named in the note.
     */
    fun route(codec: Int, tenBit: Boolean, wantColour: Int, size: Size): VideoRoute? {
        val encoderOk = encoderSizes.any { sameSize(it, size) }
        if (!tenBit) {
            return if (encoderOk) VideoRoute(VideoSource.DIRECT, VideoColour.REC709, null) else null
        }
        return when {
            p010Sizes.any { sameSize(it, size) } -> VideoRoute(VideoSource.P010, VideoColour.REC709, null)
            encoderOk -> VideoRoute(
                VideoSource.DIRECT,
                VideoColour.REC709,
                "10-bit file made from the camera's 8-bit output."
            )
            else -> null
        }
    }

    /** The AE target range for [fps]: the fixed (fps, fps) range when the camera has one. */
    fun aeRange(fps: Int): Range<Int>? {
        if (fpsRanges.isEmpty()) return Range(fps, fps)
        fpsRanges.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
        return fpsRanges.filter { it.lower <= fps && fps <= it.upper }.minByOrNull { it.upper - it.lower }
    }

    /** Bitrate limits of the encoder, in bits per second. */
    fun bitrateRange(codec: Int): Range<Int>? = caps.getOrNull(codec)?.bitrateRange

    private fun rateOk(codec: Int, size: Size, fps: Int): Boolean {
        val vc = caps.getOrNull(codec) ?: return false
        if (!vc.areSizeAndRateSupported(size.width, size.height, fps.toDouble())) return false
        return aeRange(fps) != null && frameDurationOk(size, fps)
    }

    /** The camera's own limit for this size. A missing reading never blocks. */
    private fun frameDurationOk(size: Size, fps: Int): Boolean {
        val map = streamMap ?: return true
        val duration = try {
            map.getOutputMinFrameDuration(MediaCodec::class.java, size)
        } catch (e: Exception) {
            0L
        }
        if (duration <= 0L) return true
        return 1_000_000_000.0 / duration + 0.5 >= fps
    }
}

/** Settings and the hardware check. The probe returns plans; it never starts recording. */
@android.annotation.SuppressLint("NewApi")
object VideoProbe {
    /** The recording length the hardware check must support. */
    const val GATE_SECONDS = 600
    private const val STORAGE_MARGIN = 1.10

    /** Reads the codecs, sizes, frame rates and bitrates of one camera. */
    fun read(context: Context, chars: CameraCharacteristics): VideoHardware {
        val names = arrayOfNulls<String>(VideoCodec.COUNT)
        val caps = arrayOfNulls<MediaCodecInfo.VideoCapabilities>(VideoCodec.COUNT)
        val keys = HashSet<Int>()
        val modes = Array<Set<Int>>(VideoCodec.COUNT) { emptySet() }
        val levels = IntArray(VideoCodec.COUNT * 2)
        if (Build.VERSION.SDK_INT >= 28) {
            for (codec in 0 until VideoCodec.COUNT) {
                val mime = VideoCodec.mime(codec)
                val info = hardwareEncoder(mime) ?: continue
                val cc = try {
                    info.getCapabilitiesForType(mime)
                } catch (e: IllegalArgumentException) {
                    continue
                }
                val vc = cc.videoCapabilities ?: continue
                names[codec] = info.name
                caps[codec] = vc
                val enc = cc.encoderCapabilities
                modes[codec] = listOf(EncoderVariants.CQ, EncoderVariants.VBR, EncoderVariants.CBR)
                    .filter { enc?.isBitrateModeSupported(it) == true }
                    .toSet()
                for (tenBit in listOf(false, true)) {
                    val wanted = VideoCodec.profile(codec, tenBit)
                    if (cc.profileLevels.any { it.profile == wanted }) keys += codecKey(codec, tenBit)
                    levels[codecKey(codec, tenBit)] = cc.profileLevels
                        .filter { it.profile == wanted }
                        .maxOfOrNull { it.level } ?: 0
                }
            }
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val encoderSizes = map?.getOutputSizes(MediaCodec::class.java)?.toList().orEmpty()
        val p010Sizes = map?.getOutputSizes(VideoSource.YCBCR_P010)?.toList().orEmpty()
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        return VideoHardware(
            encoderNames = names,
            caps = caps,
            profileKeys = keys,
            encoderSizes = encoderSizes,
            p010Sizes = p010Sizes,
            fpsRanges = ranges,
            streamMap = map,
            modes = modes,
            levels = levels
        )
    }

    fun env(context: Context): VideoEnv {
        val (blocks, text) = thermal(context)
        return VideoEnv(freeBytes(), blocks, text)
    }

    /**
     * Options to try in order: the wanted one, the same codec in 8-bit, then H.264. Each one is
     * first corrected to what this phone offers, and the corrections are returned as notes.
     */
    /**
     * The settings to try, in order. The user's choice comes first. Then the same codec and bit depth
     * at each smaller size, so 10-bit is kept as long as possible. Then 8-bit, then H.264.
     */
    fun attempts(hw: VideoHardware, want: VideoChoice): List<Pair<VideoChoice, List<String>>> {
        val out = ArrayList<Pair<VideoChoice, List<String>>>()
        val first = normalize(hw, want)
        out += first
        val base = first.first
        val sizes = hw.resolutions(base.codec, base.tenBit)
        for (index in base.resolution + 1 until VideoResolutions.ALL.size) {
            val size = VideoResolutions.ALL[index]
            if (sizes.none { it == size }) continue
            val (c, n) = normalize(hw, base.copy(resolution = index))
            val baseLabel = VideoResolutions.ALL[base.resolution].label
            out += c to (first.second + n + "$baseLabel could not be recorded. Using ${size.label}.")
        }
        if (base.tenBit) {
            val (c, n) = normalize(hw, base.copy(tenBit = false))
            out += c to (first.second + n + "Recording 8-bit instead.")
        }
        if (base.codec != VideoCodec.AVC && hw.codecs().contains(VideoCodec.AVC)) {
            val (c, n) = normalize(hw, base.copy(codec = VideoCodec.AVC, tenBit = false))
            out += c to (first.second + n + "Recording H.264 instead.")
        }
        return out.distinctBy { it.first }
    }

    /** The first setup in [attempts] that the phone accepts, or every reason it was refused. */
    fun choose(hw: VideoHardware, choice: VideoChoice, env: VideoEnv): VideoOutcome {
        val reasons = ArrayList<String>()
        for ((candidate, notes) in attempts(hw, choice)) {
            val result = plan(hw, candidate, env, notes)
            if (result.plan != null) return VideoOutcome(result.plan, emptyList())
            result.reason?.let { reasons += it }
        }
        return VideoOutcome(null, reasons.distinct())
    }

    /** Moves each setting to the nearest value this phone offers, and says what changed. */
    fun normalize(hw: VideoHardware, want: VideoChoice): Pair<VideoChoice, List<String>> {
        val notes = ArrayList<String>()
        var c = want
        val codecs = hw.codecs()
        if (codecs.isEmpty()) return c to notes
        if (c.codec !in codecs) {
            val to = codecs.first()
            notes += "${VideoCodec.label(c.codec)} is not available here. Using ${VideoCodec.label(to)}."
            c = c.copy(codec = to)
        }
        val depths = hw.bitDepths(c.codec)
        if (c.tenBit !in depths) {
            val to = depths.first()
            notes += "${bitLabel(c.tenBit)} is not available for ${VideoCodec.label(c.codec)} here. Using ${bitLabel(to)}."
            c = c.copy(tenBit = to)
        }
        val sizes = hw.resolutions(c.codec, c.tenBit)
        val wanted = VideoResolutions.ALL.getOrNull(c.resolution)
        if (wanted == null || sizes.none { it == wanted }) {
            val to = sizes.first()
            notes += "${wanted?.label ?: "This size"} is not available here. Using ${to.label}."
            c = c.copy(resolution = VideoResolutions.ALL.indexOf(to))
        }
        val res = VideoResolutions.ALL[c.resolution]
        val rates = hw.fpsOptions(c.codec, c.tenBit, res)
        if (c.fps !in rates) {
            val to = rates.lastOrNull { it <= c.fps } ?: rates.first()
            notes += "${c.fps} fps is not available at ${res.label}. Using $to fps."
            c = c.copy(fps = to)
        }
        return c to notes
    }

    /**
     * Confirms one setup: the size and rate are offered, free storage holds [GATE_SECONDS] at the
     * bitrate, and the encoder accepts the exact format. Heat is checked when recording starts.
     */
    fun plan(hw: VideoHardware, choice: VideoChoice, env: VideoEnv, notes: List<String> = emptyList()): VideoResult {
        val res = VideoResolutions.ALL.getOrNull(choice.resolution) ?: return VideoResult(null, "unknown size")
        val name = "${VideoCodec.label(choice.codec)} ${bitLabel(choice.tenBit)} ${res.label} ${choice.fps} fps"
        if (!hw.supports(choice.codec, choice.tenBit, res, choice.fps)) {
            return VideoResult(null, "$name is not offered by this phone")
        }
        val size = Size(res.width, res.height)
        val route = hw.route(choice.codec, choice.tenBit, choice.colour, size)
            ?: return VideoResult(null, "$name has no camera source")
        val range = hw.aeRange(choice.fps) ?: return VideoResult(null, "$name has no camera frame-rate range")
        val encoder = hw.encoderFor(choice.codec) ?: return VideoResult(null, "no hardware encoder")
        val limits = hw.bitrateRange(choice.codec) ?: return VideoResult(null, "no bitrate range")
        val lower = limits.lower
        val upper = limits.upper

        // Storage must hold GATE_SECONDS at the lowest bitrate the encoder accepts.
        val fit = (env.freeBytes / STORAGE_MARGIN * 8.0 / (GATE_SECONDS * 1.05)).toLong()
        if (fit < lower) {
            return VideoResult(
                null,
                "not enough free storage for 10 minutes: ${formatBytes(env.freeBytes)} free, " +
                    "about ${formatBytes(bytesFor(lower))} needed"
            )
        }
        val wanted = if (choice.bitrateMbps > 0) choice.bitrateMbps * 1_000_000 else upper
        var bitrate = wanted.coerceIn(lower, upper)
        val all = ArrayList<String>(notes)
        if (bitrate > fit) {
            bitrate = fit.toInt()
            all += "Bitrate lowered to ${bitrate / 1_000_000} Mb/s to fit 10 minutes in free storage."
        }
        if (choice.colour == VideoColour.REC2020 && route.colour != VideoColour.REC2020) {
            all += "Rec.2020 is not available for this setup. Recording Rec.709."
        }
        route.note?.let { all += it }
        val plan = VideoPlan(
            codec = choice.codec,
            tenBit = choice.tenBit,
            width = size.width,
            height = size.height,
            fps = choice.fps,
            bitrate = bitrate,
            source = route.source,
            colour = route.colour,
            container = choice.container,
            encoderName = encoder,
            aeLower = range.lower,
            aeUpper = range.upper,
            note = all.takeIf { it.isNotEmpty() }?.joinToString(" ")
        )
        val confirmed = confirm(plan, lower, hw.variantsFor(choice.codec, choice.tenBit))
        val accepted = confirmed.plan ?: return VideoResult(null, "the encoder refused $name: ${confirmed.detail}")
        return VideoResult(accepted, null)
    }

    /** Lines for Settings: what this phone can record, with every option it does or does not offer. */
    fun describe(hw: VideoHardware, env: VideoEnv): List<String> {
        val lines = ArrayList<String>()
        lines += "Free storage ${formatBytes(env.freeBytes)} · Heat: ${env.thermalText}"
        if (hw.codecs().isEmpty()) {
            lines += "No hardware video encoder was found."
            return lines
        }
        for (codec in 0 until VideoCodec.COUNT) {
            for (tenBit in listOf(false, true)) {
                if (codec == VideoCodec.AVC && tenBit) continue
                val name = "${VideoCodec.label(codec)} ${bitLabel(tenBit)}"
                if (!hw.profileOk(codec, tenBit)) {
                    lines += "$name: not offered by the encoder"
                    continue
                }
                val usable = hw.resolutions(codec, tenBit)
                if (usable.isEmpty()) {
                    lines += "$name: no size works with both the camera and the encoder"
                    continue
                }
                val first = usable.first()
                val route = hw.route(codec, tenBit, VideoColour.REC709, Size(first.width, first.height))
                lines += "$name · source: ${routeName(route, tenBit)}"
                for (r in VideoResolutions.ALL) {
                    val fps = hw.fpsOptions(codec, tenBit, r)
                    lines += if (fps.isEmpty()) {
                        "  ${r.label}: not offered"
                    } else {
                        "  ${r.label}: ${fps.joinToString(" ")} fps"
                    }
                }
                hw.bitrateRange(codec)?.let {
                    lines += "  Bitrate ${it.lower / 1_000_000} to ${it.upper / 1_000_000} Mb/s"
                }
            }
        }
        return lines
    }

    private fun routeName(route: VideoRoute?, tenBit: Boolean): String = when {
        route == null -> "none"
        route.source == VideoSource.P010 -> "10-bit camera output"
        tenBit -> "8-bit camera output, saved as 10-bit"
        else -> "8-bit camera output"
    }

    /**
     * Asks the encoder to accept the plan. Each variant creates the encoder, configures it with the
     * exact format and creates its input Surface. The first accepted variant is returned with its
     * settings. If none is accepted, the first error message is returned, since it is the most direct.
     */
    /**
     * Asks the encoder, in order, to take each variant. The first one it accepts is used. Every
     * refusal is kept with its reason. A variant other than the first is never used silently: the
     * plan carries a note saying what changed.
     */
    private fun confirm(plan: VideoPlan, lower: Int, variants: List<EncoderVariant>): Confirmed {
        val refused = ArrayList<String>()
        for ((index, variant) in variants.withIndex()) {
            val bitrate = EncoderVariants.scaledBitrate(plan.bitrate, variant.bitratePercent, lower)
            val candidate = plan.copy(
                bitrateMode = variant.bitrateMode,
                level = variant.level,
                bitrate = bitrate
            )
            try {
                val codec = MediaCodec.createByCodecName(candidate.encoderName)
                try {
                    codec.configure(encoderFormat(candidate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.createInputSurface().release()
                } finally {
                    codec.release()
                }
                val notes = ArrayList<String>()
                if (variant.bitratePercent < 100) {
                    notes += "Bitrate lowered to ${bitrate / 1_000_000} Mb/s because the encoder refused the full rate."
                }
                if (index > 0) {
                    notes += "The encoder accepted a fallback setting (${variantName(variant)})."
                }
                val merged = (listOfNotNull(plan.note) + notes).joinToString(" ").takeIf { it.isNotEmpty() }
                return Confirmed(candidate.copy(note = merged), null)
            } catch (e: Exception) {
                val why = (e.message ?: e.javaClass.simpleName).replace('\n', ' ').take(120)
                refused += "${variantName(variant)}: $why"
                Log.w(TAG, "encoder refused ${candidate.encoderName} with $variant: $e")
            }
        }
        return Confirmed(null, if (refused.isEmpty()) "no setting was accepted" else refused.joinToString("; "))
    }

    /** A short name for an encoder setting, for the refusal list and notes. */
    private fun variantName(v: EncoderVariant): String {
        val mode = when (v.bitrateMode) {
            EncoderVariants.VBR -> "VBR"
            EncoderVariants.CBR -> "CBR"
            EncoderVariants.CQ -> "CQ"
            else -> "default mode"
        }
        val level = if (v.level == EncoderVariants.UNSET) "" else ", level ${v.level}"
        return "$mode$level, ${v.bitratePercent}% bitrate"
    }

    private fun bytesFor(bitrate: Int): Long = bitrate.toLong() * GATE_SECONDS / 8L * 105L / 100L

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

    /** Returns (blocks recording now, text). Only a measured severe heat blocks; a forecast only informs. */
    private fun thermal(context: Context): Pair<Boolean, String> {
        if (Build.VERSION.SDK_INT < 29) return false to "not reported"
        val pm = context.getSystemService(PowerManager::class.java) ?: return false to "not reported"
        if (pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            return true to "severe, let the phone cool"
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val headroom = pm.getThermalHeadroom(60)
            if (!headroom.isNaN() && headroom >= 1f) return false to "throttling soon"
        }
        return false to "normal"
    }

    private fun freeBytes(): Long = try {
        @Suppress("DEPRECATION")
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (e: Exception) {
        0L
    }

    fun formatBytes(bytes: Long): String = String.format(java.util.Locale.US, "%.1f GB", bytes / 1e9)
}
