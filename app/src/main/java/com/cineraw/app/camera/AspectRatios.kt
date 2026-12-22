package com.cineraw.app.camera

import android.graphics.Rect

/**
 * One aspect-ratio choice for the viewfinder mask and the saved JPEG crop.
 * [ratio] is width / height. 0 means open gate: the full sensor, no mask.
 */
data class AspectPreset(
    val id: String,
    val name: String,
    val ratio: Float,
    /** Where this ratio is used, shown in the picker. */
    val usage: String
)

/**
 * Aspect ratios for cinema, film and social use, plus open gate and custom.
 * Ratios follow the common names in film, medium-format and large-format practice.
 */
object AspectRatios {

    const val OPEN_GATE_ID = "open"
    const val CUSTOM_ID = "custom"

    /** Mask styles for the area outside the chosen frame. */
    const val MASK_DIM = 0
    const val MASK_HIDE = 1
    const val MASK_LINES = 2

    val PRESETS: List<AspectPreset> = listOf(
        AspectPreset(OPEN_GATE_ID, "Open gate", 0f,
            "Full sensor, no mask. Keeps every pixel so you can reframe later."),
        AspectPreset("r1x1", "1:1", 1f,
            "Medium format 6×6 film (Hasselblad, Rolleiflex), square social posts"),
        AspectPreset("r4x5", "4:5", 0.8f,
            "Large format 4×5 and 8×10 prints, portrait social posts"),
        AspectPreset("r5x4", "5:4", 1.25f,
            "Large format 4×5 sheet film, 8×10 prints"),
        AspectPreset("r7x6", "7:6", 7f / 6f,
            "Medium format 6×7 film (Mamiya RB67/RZ67, Pentax 67)"),
        AspectPreset("r4x3", "4:3", 4f / 3f,
            "Medium format 6×4.5 (645), Micro Four Thirds, phone default"),
        AspectPreset("r3x2", "3:2", 1.5f,
            "35mm film and full-frame stills, medium format 6×9"),
        AspectPreset("r143", "1.43:1", 1.43f,
            "IMAX 15-perf 70mm (Dunkirk, Oppenheimer)"),
        AspectPreset("r166", "1.66:1", 1.66f,
            "European widescreen, Super 16 frame"),
        AspectPreset("r169", "16:9", 16f / 9f,
            "HD and 4K TV, YouTube, streaming"),
        AspectPreset("r185", "1.85:1", 1.85f,
            "US flat widescreen theatrical (Jurassic Park, Get Out)"),
        AspectPreset("r190", "1.90:1", 1.90f,
            "Digital IMAX"),
        AspectPreset("r200", "2.00:1", 2.0f,
            "Univisium, common in streaming series"),
        AspectPreset("r220", "2.20:1", 2.20f,
            "70mm film (Lawrence of Arabia, Todd-AO)"),
        AspectPreset("r235", "2.35:1", 2.35f,
            "Original CinemaScope 1953 to 1970 (The Robe, Ben-Hur)"),
        AspectPreset("r239", "2.39:1", 2.39f,
            "Anamorphic scope, modern 'Scope (Blade Runner 2049, Dune)"),
        AspectPreset("r276", "2.76:1", 2.76f,
            "Ultra Panavision 70 (Ben-Hur 1959, The Hateful Eight)"),
        AspectPreset("r916", "9:16", 9f / 16f,
            "Vertical video: Reels, Shorts, Stories"),
        AspectPreset("r3x1", "3:1", 3f,
            "Medium format 6×17 panoramic"),
        AspectPreset(CUSTOM_ID, "Custom", 0f,
            "Enter any width and height"),
    )

    fun find(id: String): AspectPreset? = PRESETS.firstOrNull { it.id == id }

    /** Ratio for a choice; custom uses the entered width and height. */
    fun ratioFor(id: String, customW: Int, customH: Int): Float {
        if (id == CUSTOM_ID) {
            return if (customW > 0 && customH > 0) customW.toFloat() / customH else 0f
        }
        return find(id)?.ratio ?: 0f
    }

    /** Largest width x height with [ratio] that fits in maxW x maxH, sides even. */
    fun fit(maxW: Int, maxH: Int, ratio: Float): Pair<Int, Int> {
        if (maxW <= 0 || maxH <= 0) return 0 to 0
        if (ratio <= 0f) return (maxW and 1.inv()) to (maxH and 1.inv())
        var w = maxW
        var h = Math.round(w / ratio)
        if (h > maxH) {
            h = maxH
            w = Math.round(h * ratio)
        }
        return (w and 1.inv()) to (h and 1.inv())
    }

    /** Centred crop of a w x h image to [ratio]. */
    fun centredCrop(w: Int, h: Int, ratio: Float): Rect {
        val (fw, fh) = fit(w, h, ratio)
        val left = (w - fw) / 2
        val top = (h - fh) / 2
        return Rect(left, top, left + fw, top + fh)
    }

    /** Ratio text such as "2.39:1" or "16:9", for the picker and the mask label. */
    fun ratioText(id: String, customW: Int, customH: Int): String = when (id) {
        CUSTOM_ID -> "$customW:$customH"
        OPEN_GATE_ID -> "Open gate"
        else -> find(id)?.name ?: ""
    }

    /** Label such as "2.39:1 · 4032×1686" for a sensor of maxW x maxH. */
    fun resolutionLabel(id: String, customW: Int, customH: Int, maxW: Int, maxH: Int): String {
        val ratio = ratioFor(id, customW, customH)
        val (w, h) = fit(maxW, maxH, ratio)
        val name = ratioText(id, customW, customH)
        return "$name · ${w}×${h}"
    }
}
