#pragma once
#include <cstdint>

namespace cineraw {

/**
 * Zebra stripes: marks pixels whose luma reaches `threshold` (0..255).
 *
 * Output is an RGBA bitmap (same byte order as the peaking overlay). Pixels at or
 * above the threshold get diagonal stripes of `color`, a band of 8 pixels wide.
 * Every other pixel is fully transparent, so the preview shows through.
 *
 * @param color      already in bitmap byte order (see ArgbToBitmapPixel).
 * @param out_stride pixel stride of `out`.
 */
void ComputeZebra(const uint8_t* y, int y_row_stride, int width, int height,
                  int threshold, uint32_t color, uint32_t* out, int out_stride);

}  // namespace cineraw
