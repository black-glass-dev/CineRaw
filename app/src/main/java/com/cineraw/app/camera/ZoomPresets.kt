package com.cineraw.app.camera

/**
 * Zoom presets framed in 35 mm-equivalent focal lengths, the way Samsung's zoom row works.
 *
 * Each lens has a native framing at 1x: its focal length, converted from the lens list
 * (LENS_INFO_AVAILABLE_FOCAL_LENGTHS) to a 35 mm equivalent using the sensor size. A target
 * focal length [t] is therefore reached on that lens with digital zoom `t / native`, which is
 * a centred crop of the sensor.
 *
 * A crop can only make a lens look longer. So a target is reachable on a lens only when:
 *  - the crop is at least 1x (the lens is not already longer than the target), and
 *  - the crop does not exceed the lens' max digital zoom.
 *
 * When the current lens cannot reach a target (for example a 35 mm target on a 50 mm lens),
 * [bestLens] finds another lens that can. A target nothing can reach is shown as unavailable.
 */
object ZoomPresets {

    /** The three presets, in millimetres (35 mm equivalent). */
    val TARGETS_MM = intArrayOf(35, 50, 80)

    /** Tolerance for float comparisons at the edges of the range. */
    private const val EPS = 1e-3f

    /** A lens that can be used for zoom presets. */
    data class LensRef(val cameraId: String, val nativeMm: Float, val maxZoom: Float)

    /** Digital zoom that frames [targetMm] on a lens whose 1x framing is [nativeMm]. */
    fun zoomFor(targetMm: Float, nativeMm: Float): Float = targetMm / nativeMm

    /** True when [targetMm] can be framed on this lens by a crop within its zoom range. */
    fun reachable(targetMm: Float, lens: LensRef): Boolean {
        if (!(lens.nativeMm > 0f) || !(lens.maxZoom >= 1f)) return false
        val z = zoomFor(targetMm, lens.nativeMm)
        return z >= 1f - EPS && z <= lens.maxZoom + EPS
    }

    /**
     * The lens to use for [targetMm]. Among lenses that can reach it, the one with the
     * smallest crop wins, because a smaller crop keeps more sensor resolution. Null when no
     * lens can reach the target.
     */
    fun bestLens(targetMm: Float, lenses: Collection<LensRef>): LensRef? =
        lenses.filter { reachable(targetMm, it) }
            .minByOrNull { zoomFor(targetMm, it.nativeMm) }

    /** The 35 mm equivalent a zoom factor frames on this lens. */
    fun mmAt(zoom: Float, nativeMm: Float): Float = zoom * nativeMm
}
