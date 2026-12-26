package com.cineraw.app.video

/**
 * One way of asking an encoder for the same recording. The variants differ only in settings an
 * encoder may refuse: the bitrate mode, the level, and a lower bitrate. They are tried in order
 * until the encoder accepts one, and the accepted one is the one that records.
 */
data class EncoderVariant(
    /** [EncoderVariants.CQ], [EncoderVariants.VBR], [EncoderVariants.CBR] or [EncoderVariants.UNSET]. */
    val bitrateMode: Int,
    /** A MediaCodecInfo level, or [EncoderVariants.UNSET]. */
    val level: Int,
    /** Share of the planned bitrate. 100 is the full bitrate. */
    val bitratePercent: Int
)

/**
 * Builds the variant list. This file has no Android classes, so the order can be unit tested.
 */
object EncoderVariants {
    /** Leave the key out of the format, so the encoder picks its own default. */
    const val UNSET = -1

    // The same values as MediaFormat.BITRATE_MODE_CQ, _VBR and _CBR.
    const val CQ = 0
    const val VBR = 1
    const val CBR = 2

    /** Bitrate modes in preference order. VBR gives the best quality per bit. */
    private val MODE_ORDER = intArrayOf(VBR, CBR, CQ)

    /** Full bitrate first; the lower share is a last resort for encoders that refuse the full rate. */
    private val PERCENTS = intArrayOf(100, 60)

    /**
     * [supportedModes]: the bitrate modes the encoder reports. [maxLevel]: its highest level for the
     * profile, or 0 when it reports none. Unset comes last for each choice, so a plain format is
     * still tried.
     */
    fun build(supportedModes: Set<Int>, maxLevel: Int): List<EncoderVariant> {
        val modes = MODE_ORDER.filter { it in supportedModes } + UNSET
        val levels = if (maxLevel > 0) listOf(maxLevel, UNSET) else listOf(UNSET)
        val out = ArrayList<EncoderVariant>()
        for (percent in PERCENTS) {
            for (mode in modes) {
                for (level in levels) {
                    out += EncoderVariant(mode, level, percent)
                }
            }
        }
        return out.distinct()
    }

    /** The bitrate for [percent] of [bitrate], never below [lower]. */
    fun scaledBitrate(bitrate: Int, percent: Int, lower: Int): Int {
        val scaled = bitrate.toLong() * percent / 100L
        return maxOf(lower.toLong(), scaled).toInt()
    }
}
