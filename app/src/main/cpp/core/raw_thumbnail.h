#pragma once

#include <jni.h>
#include <cstdint>

#include "color_pipeline.h"

namespace cineraw {

/**
 * Builds a small ARGB_8888 thumbnail from a RAW_SENSOR buffer:
 * per-output-pixel block averaging of each Bayer colour (proper chroma
 * downsample), black-level subtraction, white-level scaling and an sRGB
 * gamma LUT. Rows are processed by up to 4 threads.
 *
 * @param bitmap       ARGB_8888 Bitmap; size MUST match ThumbnailSize().
 * @param raw          base address of the raw plane (16-bit little-endian samples).
 * @param row_stride   bytes between rows of the raw plane.
 * @param pixel_stride bytes between pixels (normally 2).
 * @param cfa          CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT
 *                     (0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR); other values are rejected.
 * @param black        4 black levels in R, G-even, G-odd, B order.
 * @param white        white level (e.g. 1023 / 4095).
 * @param cp           as-shot white balance gains and colour matrix of the capture
 *                     (the same ones the ISP used), so colours match the photo.
 * @param natural      Natural colour stage, as in the saved JPEG. `look` is the camera colour
 *                     id (0 = off) and `look_percent` the intensity (100 = full). The DNG
 *                     preview must pass false and 0, because the DNG is never processed.
 * @return true on success.
 */
bool RawToBitmap(JNIEnv* env, jobject bitmap,
                 const uint8_t* raw, int row_stride, int pixel_stride,
                 int width, int height, int cfa,
                 const int black[4], int white, const ColorPipeline& cp, bool natural,
                 int look, int look_percent);

/** Same downscale formula as CameraController.thumbnailSize() in Kotlin. */
void ThumbnailSize(int width, int height, int* out_w, int* out_h);

}  // namespace cineraw
