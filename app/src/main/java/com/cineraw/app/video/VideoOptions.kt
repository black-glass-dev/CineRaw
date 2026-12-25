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

/** Colour standard requested in Settings. */
object VideoColour {
    /** BT.709 primaries and SDR transfer. Works with 8-bit and 10-bit. */
    const val REC709 = 0
    /** BT.2020 primaries and HLG transfer. Needs the camera's HLG10 output. */
    const val REC2020 = 1
    const val COUNT = 2

    fun label(colour: Int): String = if (colour == REC2020) "Rec.2020 HLG" else "Rec.709"
}

/** Where the encoder's frames come from. */
object VideoSource {
    /** Camera writes 8-bit YUV straight into the encoder Surface. */
    const val DIRECT = 0
    /** Camera writes 10-bit YCbCr P010 to an ImageReader. ImageWriter hands each frame to the encoder. */
    const val P010 = 1
    /** Camera writes 10-bit HLG10 frames straight into the encoder Surface. */
    const val HLG = 2

    /** ImageFormat.YCBCR_P010 (API 33). The value is stable and is valid on older APIs. */
    const val YCBCR_P010 = 54
}
