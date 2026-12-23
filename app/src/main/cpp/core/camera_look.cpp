#include "camera_look.h"

#include <algorithm>
#include <cmath>

namespace cineraw {
namespace {

// Order must match CameraLooks in Kotlin (id = index).
constexpr LookParams kLooks[kLookCount] = {
    // 0 Off: identity.
    {0.0f, 0.0f, 1.0f, {1.0f, 1.0f, 1.0f}, {0.0f, 0.0f, 0.0f}, {0.0f, 0.0f, 0.0f}, 1.0f},
    // 1 Sony: neutral, clean and punchy, slightly cool shadows.
    {0.22f, 0.004f, 1.00f, {1.00f, 1.00f, 1.02f}, {-0.004f, 0.0f, 0.008f}, {0.0f, 0.0f, 0.0f}, 0.88f},
    // 2 Canon: warm skin, stronger reds, a little warmth in the highlights.
    {0.14f, 0.010f, 1.06f, {1.03f, 1.00f, 0.96f}, {0.006f, 0.0f, -0.004f}, {0.012f, 0.006f, -0.012f}, 0.90f},
    // 3 Nikon: true colour, a little more depth in blues and greens.
    {0.18f, 0.000f, 1.04f, {0.99f, 1.00f, 1.02f}, {0.0f, 0.0f, 0.006f}, {0.0f, 0.0f, 0.0f}, 0.90f},
    // 4 Panasonic: neutral and restrained.
    {0.08f, 0.000f, 0.97f, {1.00f, 1.00f, 1.00f}, {0.0f, 0.0f, 0.0f}, {0.0f, 0.0f, 0.0f}, 0.92f},
    // 5 Leica: soft contrast, creamy shadows, gentle warm highlights.
    {0.06f, 0.020f, 0.92f, {1.01f, 1.00f, 0.99f}, {0.006f, 0.003f, 0.0f}, {0.010f, 0.005f, 0.0f}, 0.93f},
    // 6 Fujifilm: vivid greens and blues, shadows lifted a touch.
    {0.16f, 0.012f, 1.10f, {0.99f, 1.02f, 1.00f}, {0.0f, 0.005f, 0.008f}, {0.0f, 0.0f, 0.0f}, 0.90f},
    // 7 Kodak Portra (film): soft, muted, skin-friendly, lifted blacks.
    {0.06f, 0.030f, 0.88f, {1.02f, 1.00f, 0.96f}, {0.012f, 0.006f, 0.0f}, {0.012f, 0.006f, 0.0f}, 0.94f},
    // 8 Kodak Ektar (film): high saturation, reds and yellows forward.
    {0.16f, 0.000f, 1.18f, {1.03f, 1.00f, 0.97f}, {0.0f, 0.0f, 0.0f}, {0.006f, 0.003f, 0.0f}, 0.90f},
    // 9 Black and white (film): luma only, classic tone curve.
    {0.20f, 0.010f, 0.00f, {1.00f, 1.00f, 1.00f}, {0.0f, 0.0f, 0.0f}, {0.0f, 0.0f, 0.0f}, 0.90f},
    // 10 Cinematic: teal shadows, orange highlights.
    {0.20f, 0.020f, 0.94f, {1.00f, 1.00f, 1.00f}, {-0.010f, 0.015f, 0.030f}, {0.035f, 0.015f, -0.020f}, 0.90f},
    // 11 Natural (default): camera-like everyday colour. A firm but gentle S-curve, fuller
    // saturation, a touch of warmth in skin tones and a soft highlight shoulder.
    {0.24f, 0.000f, 1.20f, {1.02f, 1.00f, 0.98f}, {0.0f, 0.0f, 0.0f}, {0.004f, 0.002f, 0.0f}, 0.92f},
};

inline float Clamp01(float v) { return std::clamp(v, 0.0f, 1.0f); }

inline float Luma(float r, float g, float b) {
    return 0.2126f * r + 0.7152f * g + 0.0722f * b;
}

/** Highlight roll-off: identity below the knee, smooth and monotonic above it. */
inline float Shoulder(float x, float knee) {
    if (x <= knee) return x;
    const float span = 1.0f - knee;
    if (span <= 0.0f) return 1.0f;
    return knee + span * std::tanh((x - knee) / span);
}

}  // namespace

const LookParams& GetLook(int id) {
    if (id < 0 || id >= kLookCount) return kLooks[0];
    return kLooks[id];
}

void ApplyLookSrgb(const LookParams& look, float strength, float& r, float& g, float& b) {
    const float in_r = r;
    const float in_g = g;
    const float in_b = b;

    // 1 and 2: S-curve, black lift and channel gain.
    const auto tone = [&look](float x, int c) {
        x = Clamp01(x);
        const float s = x * x * (3.0f - 2.0f * x);
        x = x + look.contrast * (s - x);
        x = look.lift + x * (1.0f - look.lift);
        return x * look.channel_gain[c];
    };
    r = tone(r, 0);
    g = tone(g, 1);
    b = tone(b, 2);

    // 3: split tone, weighted by brightness of the pixel.
    const float y0 = Clamp01(Luma(r, g, b));
    const float ws = (1.0f - y0) * (1.0f - y0);
    const float wh = y0 * y0;
    r += look.shadow_tint[0] * ws + look.highlight_tint[0] * wh;
    g += look.shadow_tint[1] * ws + look.highlight_tint[1] * wh;
    b += look.shadow_tint[2] * ws + look.highlight_tint[2] * wh;

    // 4: saturation about luma.
    const float y = Luma(r, g, b);
    r = y + look.saturation * (r - y);
    g = y + look.saturation * (g - y);
    b = y + look.saturation * (b - y);

    // 5: highlight roll-off, then clamp to the displayable range.
    r = Clamp01(Shoulder(std::max(0.0f, r), look.knee));
    g = Clamp01(Shoulder(std::max(0.0f, g), look.knee));
    b = Clamp01(Shoulder(std::max(0.0f, b), look.knee));

    // Blend the look over the input by strength; the result stays in 0..1.
    r = Clamp01(in_r + strength * (r - in_r));
    g = Clamp01(in_g + strength * (g - in_g));
    b = Clamp01(in_b + strength * (b - in_b));
}

}  // namespace cineraw
