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
    val usage: String,
    /** Picker section, one of the AspectRatios.GROUP_* values. */
    val group: Int
)

/**
 * Aspect ratios for cinema, film, social and panoramic use, plus open gate and custom.
 * Names follow common film, medium-format and large-format practice. Ratios are
 * landscape (w > h) unless the name is vertical; vertical presets are shown upright.
 */
object AspectRatios {

    const val OPEN_GATE_ID = "open"
    const val CUSTOM_ID = "custom"

    /** Mask styles for the area outside the chosen frame. */
    const val MASK_DIM = 0
    const val MASK_HIDE = 1
    const val MASK_LINES = 2

    const val GROUP_SENSOR = 0
    const val GROUP_CINEMA = 1
    const val GROUP_PHOTO = 2
    const val GROUP_VERTICAL = 3
    const val GROUP_PANORAMA = 4
    const val GROUP_CUSTOM = 5

    /** Section titles for the picker, in display order. */
    val GROUP_TITLES: Map<Int, String> = linkedMapOf(
        GROUP_SENSOR to "Device open gate",
        GROUP_CINEMA to "Cinema and widescreen",
        GROUP_PHOTO to "Photo and film",
        GROUP_VERTICAL to "Vertical and social",
        GROUP_PANORAMA to "Panoramic",
        GROUP_CUSTOM to "Custom",
    )

    val PRESETS: List<AspectPreset> = listOf(
        AspectPreset(OPEN_GATE_ID, "Open gate", 0f,
            "Full sensor, no mask. Keeps every pixel so you can reframe later.",
            GROUP_SENSOR),

        // Cinema and widescreen
        AspectPreset("r137", "1.37:1", 1.37f,
            "Academy ratio, 35mm sound-era films (1932 to 1953)", GROUP_CINEMA),
        AspectPreset("r143", "1.43:1", 1.43f,
            "IMAX 15-perf 70mm (Dunkirk, Oppenheimer)", GROUP_CINEMA),
        AspectPreset("r166", "1.66:1", 1.66f,
            "European widescreen, Super 16 frame", GROUP_CINEMA),
        AspectPreset("r169", "16:9", 16f / 9f,
            "HD and 4K TV, YouTube, streaming, Super 35 TV", GROUP_CINEMA),
        AspectPreset("r185", "1.85:1", 1.85f,
            "US flat widescreen theatrical (Jurassic Park, Get Out)", GROUP_CINEMA),
        AspectPreset("r190", "1.90:1", 1.90f,
            "Digital IMAX and large-venue projection", GROUP_CINEMA),
        AspectPreset("r200", "2.00:1", 2.0f,
            "Univisium, common in streaming series", GROUP_CINEMA),
        AspectPreset("r220", "2.20:1", 2.20f,
            "70mm film (Lawrence of Arabia, Todd-AO)", GROUP_CINEMA),
        AspectPreset("r233", "21:9", 21f / 9f,
            "Ultrawide monitors, 2.33:1 cinema and TV", GROUP_CINEMA),
        AspectPreset("r235", "2.35:1", 2.35f,
            "Original CinemaScope 1953 to 1970 (The Robe, Ben-Hur)", GROUP_CINEMA),
        AspectPreset("r239", "2.39:1", 2.39f,
            "Anamorphic scope, modern 'Scope (Blade Runner 2049, Dune)", GROUP_CINEMA),
        AspectPreset("r276", "2.76:1", 2.76f,
            "Ultra Panavision 70 (Ben-Hur 1959, The Hateful Eight)", GROUP_CINEMA),

        // Photo and film
        AspectPreset("r1x1", "1:1", 1f,
            "Medium format 6×6 film (Hasselblad, Rolleiflex), square posts", GROUP_PHOTO),
        AspectPreset("r54", "5:4", 1.25f,
            "Large format 4×5 sheet film, 8×10 prints", GROUP_PHOTO),
        AspectPreset("r76", "7:6", 7f / 6f,
            "Medium format 6×7 film (Mamiya RB67/RZ67, Pentax 67)", GROUP_PHOTO),
        AspectPreset("r43", "4:3", 4f / 3f,
            "Medium format 6×4.5 (645), Micro Four Thirds, phone default", GROUP_PHOTO),
        AspectPreset("r32", "3:2", 1.5f,
            "35mm film and full-frame stills, medium format 6×9", GROUP_PHOTO),
        AspectPreset("r21", "2:1", 2.0f,
            "Medium format 6×12 roll film", GROUP_PHOTO),

        // Vertical and social
        AspectPreset("r45", "4:5", 0.8f,
            "Large format 4×5 and 8×10 prints, portrait social posts", GROUP_VERTICAL),
        AspectPreset("r23", "2:3", 2f / 3f,
            "35mm and full-frame portrait prints", GROUP_VERTICAL),
        AspectPreset("r34", "3:4", 0.75f,
            "Portrait 645 and phone photos", GROUP_VERTICAL),
        AspectPreset("r67", "6:7", 6f / 7f,
            "Portrait 6×7 medium format", GROUP_VERTICAL),
        AspectPreset("r916", "9:16", 9f / 16f,
            "Vertical video: Reels, Shorts, Stories", GROUP_VERTICAL),

        // Panoramic
        AspectPreset("r3x1", "3:1", 3f,
            "Medium format 6×17 panoramic", GROUP_PANORAMA),
        AspectPreset("r329", "32:9", 32f / 9f,
            "Super ultrawide monitors, dual-screen panorama", GROUP_PANORAMA),

        AspectPreset(CUSTOM_ID, "Custom", 0f,
            "Enter any width and height", GROUP_CUSTOM),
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

    /**
     * Minimum output for a ready-made ratio to be offered on this sensor. Open gate and custom
     * are always offered. A ready-made ratio is hidden when its frame would be under this.
     */
    const val MIN_OFFERED_PIXELS = 1_000_000L

    fun offered(p: AspectPreset, maxW: Int, maxH: Int): Boolean {
        if (p.id == OPEN_GATE_ID || p.id == CUSTOM_ID) return true
        if (maxW <= 0 || maxH <= 0) return true
        val (w, h) = fit(maxW, maxH, p.ratio)
        return w.toLong() * h >= MIN_OFFERED_PIXELS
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
