#pragma once

#include <cstdint>
#include <vector>

#include "color_pipeline.h"

namespace cineraw {

/**
 * RAW_SENSOR (Bayer) to upright YCbCr develop, used for the saved JPEG.
 *
 * What it does, and nothing else:
 *  1. Black-level subtraction and white-level scaling per Bayer site.
 *  2. Demosaic: edge-directed green (gradient-corrected, Hamilton-Adams style), then
 *     red and blue as green plus a colour difference interpolated from the same-colour
 *     neighbours. Linear in the interior for linear scenes.
 *  3. As-shot white balance gains and colour matrix (the same ones the thumbnail uses).
 *  4. sRGB transfer curve, then JFIF YCbCr (full range).
 *  5. Colour-noise removal on Cb and Cr only: a luma-guarded, chroma-guarded bilateral.
 *     Y is never filtered, so no sharpening, tone curve or luma noise reduction happens.
 *  6. Crop and rotation to upright (the crop is in sensor pixels, so the Bayer phase is
 *     kept by making the origin and size even).
 */
struct DevelopParams {
    const uint8_t* raw = nullptr;  ///< base of the Bayer plane, 16-bit little-endian samples
    int row_stride = 0;            ///< bytes between rows
    int pixel_stride = 2;          ///< bytes between samples (2 for RAW_SENSOR)
    int width = 0;                 ///< full RAW frame width (sensor pixels)
    int height = 0;                ///< full RAW frame height
    int cfa = 0;                   ///< SENSOR_INFO_COLOR_FILTER_ARRANGEMENT: 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR
    /** Black level for each site, index = (x & 1) + 2 * (y & 1). */
    int black[4] = {0, 0, 0, 0};
    int white = 1023;              ///< white level (saturation) of the RAW frame
    ColorPipeline color;           ///< as-shot gains (green = 1) and colour matrix
    /** Crop in sensor pixels. A non-positive size means the whole frame. */
    int crop_x = 0;
    int crop_y = 0;
    int crop_w = 0;
    int crop_h = 0;
    /** Clockwise degrees that make the crop upright: 0, 90, 180 or 270. */
    int rotation = 0;
    /** Colour-noise strength (Cb and Cr standard deviation scale, 8-bit units). 0 disables. */
    float chroma_sigma = 8.0f;
    /** Luma edge guard (8-bit units): chroma across a luma edge is not averaged. */
    float luma_guard = 14.0f;
    /** Natural colour stage (ACES tone mapping with highlight recovery), see camera_look.h. */
    bool natural = false;
    /** Camera colour id (see camera_look.h). 0 is off. Combines with `natural`. */
    int look = 0;
    /** Colour intensity of the look in percent (100 = full look, 0 = none, up to 150). */
    int look_percent = 100;
};

/** Interleaved 8-bit Y, Cb, Cr (JFIF, full range), row-major, upright. */
struct YccImage {
    int width = 0;
    int height = 0;
    std::vector<uint8_t> data;  // width * height * 3
};

/**
 * Develops [p] into an upright YCbCr image. Returns false for invalid parameters.
 * Rows are processed by up to 4 threads.
 */
bool DevelopUpright(const DevelopParams& p, YccImage& out);

/**
 * Linear, colour-pipeline-free demosaic of one sensor pixel (sensor coordinates, not
 * cropped). Values are 0..1 before the colour pipeline. Exposed for host tests.
 */
void DemosaicLinear(const DevelopParams& p, int x, int y, float& r, float& g, float& b);

/** Upright size of a [crop_w] x [crop_h] crop turned by [rotation] degrees. */
void UprightSize(int rotation, int crop_w, int crop_h, int& out_w, int& out_h);

/**
 * Maps an upright pixel (ux, uy) to a crop-relative sensor pixel (sx, sy) for a clockwise
 * rotation of the crop by [rotation] degrees.
 */
void UprightToCrop(int rotation, int crop_w, int crop_h, int ux, int uy, int& sx, int& sy);

/** Colour-noise removal in place on an interleaved YCbCr image. Y is left unchanged. */
void DenoiseChromaInPlace(YccImage& img, float sigma_c, float luma_guard);

}  // namespace cineraw
