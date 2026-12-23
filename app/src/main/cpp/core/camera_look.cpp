#include "camera_look.h"

#include <algorithm>
#include <cmath>

#include "color_pipeline.h"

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
};

// ---- Natural stage ---------------------------------------------------------------------------

// ACES RRT + ODT fit (Stephen Hill), input and output matrices. Column-major use is avoided:
// rows are written as they multiply the column vector.
constexpr float kAcesIn[9] = {0.59719f, 0.35458f, 0.04823f,
                              0.07600f, 0.90834f, 0.01566f,
                              0.02840f, 0.13383f, 0.83777f};
constexpr float kAcesOut[9] = {1.60475f, -0.53108f, -0.07367f,
                               -0.10208f, 1.10813f, -0.00605f,
                               -0.00327f, -0.07276f, 1.07602f};

// Exposure so that 18 % grey is kept by the curve, and the white normalisation that maps
// display white to 1. Both were solved once for this fit (see tests/native/test_look.cpp,
// which checks that grey stays at 0.18 and white at 1).
constexpr float kAcesExposure = 1.0579917f;
constexpr float kAcesWhite = 0.6372208f;   // ACES output for a neutral kAcesExposure input
constexpr float kAcesMix = 0.6f;           // share of ACES; the rest is the input (no toe crush)
constexpr float kNaturalSaturation = 1.10f;
constexpr float kRecoveryStart = 0.92f;    // sRGB level where highlight recovery begins
constexpr float kRecoveryMax = 0.75f;      // largest desaturation toward luma at clip

inline float Luma(float r, float g, float b) {
    return 0.2126f * r + 0.7152f * g + 0.0722f * b;
}

/** ACES RRT + ODT on one linear sample; unclamped output. */
inline void AcesFit(float r, float g, float b, float& or_, float& og, float& ob) {
    // Input matrix.
    const float ir = kAcesIn[0] * r + kAcesIn[1] * g + kAcesIn[2] * b;
    const float ig = kAcesIn[3] * r + kAcesIn[4] * g + kAcesIn[5] * b;
    const float ib = kAcesIn[6] * r + kAcesIn[7] * g + kAcesIn[8] * b;
    // RRT + ODT fit, per channel.
    const auto fit = [](float v) {
        const float a = v * (v + 0.0245786f) - 0.000090537f;
        const float c = v * (0.983729f * v + 0.432951f) + 0.238081f;
        return a / c;
    };
    const float tr = fit(ir);
    const float tg = fit(ig);
    const float tb = fit(ib);
    // Output matrix.
    or_ = kAcesOut[0] * tr + kAcesOut[1] * tg + kAcesOut[2] * tb;
    og = kAcesOut[3] * tr + kAcesOut[4] * tg + kAcesOut[5] * tb;
    ob = kAcesOut[6] * tr + kAcesOut[7] * tg + kAcesOut[8] * tb;
}

/** Highlight roll-off for the camera stage: identity below the knee, monotonic above it. */
inline float Shoulder(float x, float knee) {
    if (x <= knee) return x;
    const float span = 1.0f - knee;
    if (span <= 0.0f) return 1.0f;
    return knee + span * std::tanh((x - knee) / span);
}

/** Camera colour chain on sRGB values, in place, without blending. */
void ApplyCameraChain(const LookParams& look, float& r, float& g, float& b) {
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
}

}  // namespace

const LookParams& GetLook(int id) {
    if (id < 0 || id >= kLookCount) return kLooks[0];
    return kLooks[id];
}

bool LookActive(bool natural, int camera_id, float strength) {
    if (strength <= 0.0f) return false;
    return natural || (camera_id > 0 && camera_id < kLookCount);
}

void RecoverHighlightsSrgb(float& r, float& g, float& b) {
    // The weight is a smoothstep on the largest sRGB channel, so it starts at kRecoveryStart
    // and reaches kRecoveryMax at clip. Mixing toward the luminance keeps the linear luminance.
    const float top = Clamp01(std::max(r, std::max(g, b)));
    float w = Clamp01((top - kRecoveryStart) / (1.0f - kRecoveryStart));
    w = w * w * (3.0f - 2.0f * w) * kRecoveryMax;
    if (w <= 0.0f) return;
    const float lr = SrgbDecode(r);
    const float lg = SrgbDecode(g);
    const float lb = SrgbDecode(b);
    const float y = Luma(lr, lg, lb);
    r = SrgbEncode(lr + (y - lr) * w);
    g = SrgbEncode(lg + (y - lg) * w);
    b = SrgbEncode(lb + (y - lb) * w);
}

void ApplyNaturalSrgb(float& r, float& g, float& b) {
    // 1. Highlight recovery (display-referred sRGB in, linear light from here on).
    RecoverHighlightsSrgb(r, g, b);
    float lr = SrgbDecode(r);
    float lg = SrgbDecode(g);
    float lb = SrgbDecode(b);

    // 2. ACES tone mapping, normalised so display white stays white, then mixed with the input.
    float ar, ag, ab;
    AcesFit(lr * kAcesExposure, lg * kAcesExposure, lb * kAcesExposure, ar, ag, ab);
    ar = Clamp01(ar / kAcesWhite);
    ag = Clamp01(ag / kAcesWhite);
    ab = Clamp01(ab / kAcesWhite);
    lr = lr + (ar - lr) * kAcesMix;
    lg = lg + (ag - lg) * kAcesMix;
    lb = lb + (ab - lb) * kAcesMix;

    // 3. Saturation lift about luma (linear light).
    const float y = Luma(lr, lg, lb);
    lr = y + kNaturalSaturation * (lr - y);
    lg = y + kNaturalSaturation * (lg - y);
    lb = y + kNaturalSaturation * (lb - y);

    r = SrgbEncode(Clamp01(lr));
    g = SrgbEncode(Clamp01(lg));
    b = SrgbEncode(Clamp01(lb));
}

void ApplyLooksSrgb(bool natural, int camera_id, float strength, float& r, float& g, float& b) {
    if (!LookActive(natural, camera_id, strength)) return;

    const float in_r = r;
    const float in_g = g;
    const float in_b = b;

    if (natural) ApplyNaturalSrgb(r, g, b);
    if (camera_id > 0 && camera_id < kLookCount) ApplyCameraChain(kLooks[camera_id], r, g, b);

    // Blend the whole stack over the input by strength; the result stays in 0..1.
    r = Clamp01(in_r + strength * (r - in_r));
    g = Clamp01(in_g + strength * (g - in_g));
    b = Clamp01(in_b + strength * (b - in_b));
}

}  // namespace cineraw
