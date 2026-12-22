#pragma once
#include <cstdint>

namespace cineraw {

/// Layout of the int32 array produced by ComputeHistogram (kHistogramSize entries).
///   [0..255]     luma (Y) histogram, every pixel
///   [256..511]   red histogram   (BT.601 full-range, sampled every 2x2 block)
///   [512..767]   green histogram
///   [768..1023]  blue histogram
///   [1024]       number of luma samples
///   [1025]       luma samples at 0   (shadow clipping)
///   [1026]       luma samples at 255 (highlight clipping)
///   [1027]       sum of luma values (for the mean)
inline constexpr int kHistogramBins = 256;
inline constexpr int kHistogramSize = 1028;
inline constexpr int kStatTotal = 1024;
inline constexpr int kStatClipLow = 1025;
inline constexpr int kStatClipHigh = 1026;
inline constexpr int kStatSumLuma = 1027;

/// Computes the histogram of a YUV_420_888 frame. `out` must hold kHistogramSize
/// values; it is fully overwritten. Chroma is addressed with the real subsampling
/// (`x >> 1`, `row >> 1`) and the plane pixel strides, so NV21/NV12 and planar
/// layouts are both handled.
void ComputeHistogram(const uint8_t* y, int y_row_stride,
                      const uint8_t* u, int u_row_stride, int u_pixel_stride,
                      const uint8_t* v, int v_row_stride, int v_pixel_stride,
                      int width, int height, int32_t* out);

}  // namespace cineraw
