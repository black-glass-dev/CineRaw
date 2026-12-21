#pragma once

#include <cstdint>

namespace cineraw {

/**
 * Computes a focus-peaking overlay from a luma plane.
 *
 * For every interior pixel the horizontal and vertical gradient magnitudes
 * are estimated with |I(x+1)-I(x-1)| + |I(y+1)-I(y-1)| (NEON on arm).
 * Where the sum reaches `threshold` the output pixel is painted with
 * `color` (0xAARRGGBB), otherwise it is fully transparent.
 *
 * @param out        ARGB_8888 pixels, at least width*height entries.
 * @param out_stride pixel stride of `out` (in pixels, not bytes).
 */
void ComputeFocusPeaking(const uint8_t* y, int y_row_stride,
                         int width, int height, int threshold,
                         uint32_t color, uint32_t* out, int out_stride);

}  // namespace cineraw
