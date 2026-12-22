#pragma once
#include <cstdint>

namespace cineraw {

/** One analysis frame as the camera delivers it (YUV 4:2:0 planes with their strides). */
struct YuvPlanes {
    const uint8_t* y = nullptr;
    int y_stride = 0;
    const uint8_t* u = nullptr;
    int u_stride = 0;
    int u_pixel = 0;
    const uint8_t* v = nullptr;
    int v_stride = 0;
    int v_pixel = 0;
    int width = 0;
    int height = 0;
};

/**
 * Waveform monitor (luma, or RGB parade when `parade` is true).
 * Output: RGBA_8888 bitmap pixels (see ArgbToBitmapPixel), `out_w` x `out_h`, with a
 * graticule every 10 IRE. Columns follow the image left to right. The top row is 100 IRE.
 */
void ComputeWaveform(const YuvPlanes& p, bool parade, uint32_t* out, int out_w, int out_h,
                     int out_stride);

/**
 * Vectorscope (Cb/Cr plot) of size `size` x `size`. The 100 % circle, 75 % circle, the Rec.709
 * colour targets and the skin-tone I-line (123 degrees) are drawn over the density plot.
 */
void ComputeVectorscope(const YuvPlanes& p, uint32_t* out, int size, int out_stride);

/**
 * False colour (ARRI-style video bands) on the luma plane, full frame size `w` x `h`.
 * Purple below 2.5 IRE, blue to 4, green at 38-42, pink at 52-56, yellow at 97-99, red at 99+.
 * Everything else is greyscale. The output is fully opaque.
 */
void ComputeFalseColor(const uint8_t* y, int y_stride, int w, int h, uint32_t* out, int out_stride);

}  // namespace cineraw
