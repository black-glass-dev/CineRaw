#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>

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

/** sRGB transfer function as a 16-bit table over linear 0..1, built once, thread-safe. */
inline const std::array<float, 65536>& SrgbFloatTable() {
    static const std::array<float, 65536> table = [] {
        std::array<float, 65536> t{};
        for (int i = 0; i < 65536; ++i) {
            const double l = i / 65535.0;
            const double s = l <= 0.0031308 ? 12.92 * l : 1.055 * std::pow(l, 1.0 / 2.4) - 0.055;
            t[static_cast<std::size_t>(i)] = static_cast<float>(s);
        }
        return t;
    }();
    return table;
}

/** Linear 0..1 to sRGB-encoded 0..1 (float). Shared by the JPEG develop and the thumbnail. */
inline float SrgbEncode(float linear) {
    const int code = static_cast<int>(Clamp01(linear) * 65535.0f + 0.5f);
    return SrgbFloatTable()[static_cast<std::size_t>(std::clamp(code, 0, 65535))];
}

/** sRGB-encoded 0..1 to linear 0..1 (exact transfer function). */
inline float SrgbDecode(float encoded) {
    const float s = Clamp01(encoded);
    return s <= 0.04045f ? s / 12.92f : std::pow((s + 0.055f) / 1.055f, 2.4f);
}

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
