#pragma once
#include <cstdint>

namespace cineraw {

/**
 * Focus-peaking overlay from a luma plane.
 *
 * Pipeline (all integer, scratch memory reused between frames):
 *   1. 3x3 binomial smoothing removes sensor noise, so grain is not marked.
 *   2. Sobel gradients on the smoothed image give |gx| + |gy| per pixel.
 *   3. An adaptive threshold keeps the strongest `keep_permille`/1000 of the
 *      edge pixels (so the result adapts to contrast and exposure), but never
 *      below a noise floor, so a flat or dark frame shows no false peaks.
 *   4. Non-maximum suppression along the gradient direction thins every edge to
 *      a single crisp ridge (no blobs).
 *   5. Each ridge pixel is painted with `color` and its right/lower neighbour
 *      too, so the line survives the downscale to the on-screen overlay.
 *
 * @param keep_permille  share of edge pixels to mark, in 1/1000 (e.g. 30 = 3%).
 * @param out            ARGB pixels (RGBA_8888 in memory); transparent elsewhere.
 * @param out_stride     pixel stride of `out`.
 */
void ComputeFocusPeaking(const uint8_t* y, int y_row_stride,
                         int width, int height, int keep_permille,
                         uint32_t color, uint32_t* out, int out_stride);

}  // namespace cineraw
