#include "histogram.h"

#include <algorithm>
#include <cstddef>
#include <cstring>

namespace cineraw {
namespace {

// Clamp an int to [0, 255] without a branch the optimizer cannot vectorize.
inline int Clamp8(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

}  // namespace

void ComputeHistogram(const uint8_t* y, int y_row_stride,
                      const uint8_t* u, int u_row_stride, int u_pixel_stride,
                      const uint8_t* v, int v_row_stride, int v_pixel_stride,
                      int width, int height, int32_t* out) {
    std::memset(out, 0, sizeof(int32_t) * kHistogramSize);
    if (!y || !u || !v || !out || width <= 0 || height <= 0) return;

    int32_t* __restrict luma_bins = out;
    int32_t* __restrict red_bins = out + 256;
    int32_t* __restrict green_bins = out + 512;
    int32_t* __restrict blue_bins = out + 768;

    int64_t luma_sum = 0;

    // Luma: every pixel, exact.
    for (int row = 0; row < height; ++row) {
        const uint8_t* yl = y + static_cast<ptrdiff_t>(row) * y_row_stride;
        for (int x = 0; x < width; ++x) {
            const int Y = yl[x];
            luma_bins[Y]++;
            luma_sum += Y;
        }
    }

    // RGB: every second pixel in each direction (a quarter of the samples is
    // statistically indistinguishable on screen and halves the per-frame cost).
    // Full-range BT.601 in Q10 fixed point:
    //   R = Y + 1.402*(V-128)
    //   G = Y - 0.344*(U-128) - 0.714*(V-128)
    //   B = Y + 1.772*(U-128)
    for (int row = 0; row < height; row += 2) {
        const uint8_t* yl = y + static_cast<ptrdiff_t>(row) * y_row_stride;
        const uint8_t* ul = u + static_cast<ptrdiff_t>(row >> 1) * u_row_stride;
        const uint8_t* vl = v + static_cast<ptrdiff_t>(row >> 1) * v_row_stride;
        for (int x = 0; x < width; x += 2) {
            const int cx = x >> 1;
            const int Y = yl[x];
            const int U = static_cast<int>(ul[cx * u_pixel_stride]) - 128;
            const int V = static_cast<int>(vl[cx * v_pixel_stride]) - 128;
            const int r = Y + ((1436 * V + 512) >> 10);
            const int g = Y - ((352 * U + 731 * V + 512) >> 10);
            const int b = Y + ((1815 * U + 512) >> 10);
            red_bins[Clamp8(r)]++;
            green_bins[Clamp8(g)]++;
            blue_bins[Clamp8(b)]++;
        }
    }

    const int64_t total = static_cast<int64_t>(width) * height;
    out[kStatTotal] = static_cast<int32_t>(total);
    out[kStatClipLow] = luma_bins[0];
    out[kStatClipHigh] = luma_bins[255];
    out[kStatSumLuma] = static_cast<int32_t>(std::min<int64_t>(luma_sum, INT32_MAX));
}

}  // namespace cineraw
