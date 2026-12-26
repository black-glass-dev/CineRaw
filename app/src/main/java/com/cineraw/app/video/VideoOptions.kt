package com.cineraw.app.video

/** Container written to disk. Chosen in Settings. */
object VideoContainer {
    const val MP4 = 0
    const val MOV = 1
    const val MKV = 2
    const val COUNT = 3

    fun extension(container: Int): String = when (container) {
        MOV -> "mov"
        MKV -> "mkv"
        else -> "mp4"
    }

    fun mime(container: Int): String = when (container) {
        MOV -> "video/quicktime"
        MKV -> "video/x-matroska"
        else -> "video/mp4"
    }

    fun label(container: Int): String = when (container) {
        MOV -> "MOV"
        MKV -> "MKV"
        else -> "MP4"
    }
}

/** Colour standard requested in Settings. If the phone cannot give it, Rec.709 is used and noted. */
object VideoColour {
    /** BT.709 primaries and SDR transfer. Works with 8-bit and 10-bit. */
    const val REC709 = 0
    /** BT.2020 primaries. Used only where the camera delivers it. */
    const val REC2020 = 1
    const val COUNT = 2

    fun label(colour: Int): String = if (colour == REC2020) "Rec.2020" else "Rec.709"
}

/** Where the encoder's frames come from. */
object VideoSource {
    /** Camera writes frames straight into the encoder Surface (8-bit). */
    const val DIRECT = 0
    /** Camera writes 10-bit YCbCr P010 to an ImageReader. ImageWriter hands each frame to the encoder. */
    const val P010 = 1

    /** ImageFormat.YCBCR_P010 (API 33). The value is stable and is valid on older APIs. */
    const val YCBCR_P010 = 54
}

/**
 * A frame size offered in the UI. The list is only the set of names and the order to try.
 * [VideoProbe] keeps only the sizes this phone's encoder and camera accept.
 */
data class VideoResolution(val width: Int, val height: Int, val label: String)

object VideoResolutions {
    /**
     * Order of the chips. Index 0 is the default: plain 4K, which most flagship encoders accept.
     * The 4:3 and 12 MP sizes come next, and are shown only where the phone can record them.
     */
    val ALL: List<VideoResolution> = listOf(
        VideoResolution(3840, 2160, "4K"),
        VideoResolution(4096, 2160, "DCI 4K"),
        VideoResolution(4096, 3072, "4K 4:3"),
        VideoResolution(4032, 3024, "12 MP"),
        VideoResolution(2560, 1440, "1440p"),
        VideoResolution(1920, 1080, "1080p"),
        VideoResolution(1280, 720, "720p")
    )

    /** Frame rates offered, in frames per second. The phone decides which ones are kept. */
    val FPS: IntArray = intArrayOf(24, 25, 30, 48, 50, 60, 90, 120)

    fun labelFor(width: Int, height: Int): String =
        ALL.firstOrNull { it.width == width && it.height == height }?.label ?: "${width}x$height"
}
