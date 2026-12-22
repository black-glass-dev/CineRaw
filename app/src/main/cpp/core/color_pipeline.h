#pragma once

#include <algorithm>

namespace cineraw {

/**
 * Colour processing that turns linear sensor RGB into linear sRGB, in the same
 * order the camera ISP uses: as-shot white balance gains, then the colour
 * correction matrix. Gains are normalised to green = 1.
 *
 * `ccm` is row-major: out[row] = sum over col of ccm[row*3+col] * in[col].
 */
struct ColorPipeline {
    float gain_r = 1.0f;
    float gain_g = 1.0f;
    float gain_b = 1.0f;
    float ccm[9] = {1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 1.0f};
};

inline float Clamp01(float v) { return std::clamp(v, 0.0f, 1.0f); }

/** Applies gains then the matrix to one linear RGB sample, clamping to 0..1. */
inline void ApplyColorPipeline(const ColorPipeline& cp, float& r, float& g, float& b) {
    r *= cp.gain_r;
    g *= cp.gain_g;
    b *= cp.gain_b;
    const float r2 = cp.ccm[0] * r + cp.ccm[1] * g + cp.ccm[2] * b;
    const float g2 = cp.ccm[3] * r + cp.ccm[4] * g + cp.ccm[5] * b;
    const float b2 = cp.ccm[6] * r + cp.ccm[7] * g + cp.ccm[8] * b;
    r = Clamp01(r2);
    g = Clamp01(g2);
    b = Clamp01(b2);
}

}  // namespace cineraw
