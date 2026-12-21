#pragma once

#include <cstdint>

namespace cineraw {

/**
 * Computes 4 x 256 histograms (luma, R, G, B) from a YUV_420_888 frame.
 * The YUV -> RGB conversion is done with NEON fixed-point arithmetic on
 * every other pixel; the luma histogram covers every pixel.
 *
 * Output layout: out[0..255]=Y, [256..511]=R, [512..767]=G, [768..1023]=B.
 * `out` must point to 1024 int32 values (the function zero-fills it).
 */
void ComputeHistogram(const uint8_t* y, int y_row_stride,
                      const uint8_t* u, int u_row_stride, int u_pixel_stride,
                      const uint8_t* v, int v_row_stride, int v_pixel_stride,
                      int width, int height, int32_t* out);

}  // namespace cineraw
