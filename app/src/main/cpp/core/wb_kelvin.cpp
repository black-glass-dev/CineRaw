#include "wb_kelvin.h"

#include <algorithm>
#include <cmath>

namespace cineraw {
namespace {

constexpr float kNeutralK = 6500.0f;  // daylight: gains are exactly 1.0 here
constexpr float kMinShift = 0.5f;     // never ask the sensor for extreme gains
constexpr float kMaxShift = 2.0f;

struct Rgb {
    float r, g, b;
};

// Tanner Helland's black-body approximation, valid 1000K..40000K.
Rgb BlackBody(float kelvin) {
    const float t = std::clamp(kelvin, 1000.0f, 40000.0f) / 100.0f;
    float r, g, b;
    if (t <= 66.0f) {
        r = 255.0f;
        g = 99.4708025861f * std::log(t) - 161.1195681661f;
    } else {
        r = 329.698727446f * std::pow(t - 60.0f, -0.1332047592f);
        g = 288.1221695283f * std::pow(t - 60.0f, -0.0755148492f);
    }
    if (t >= 66.0f) {
        b = 255.0f;
    } else if (t <= 19.0f) {
        b = 0.0f;
    } else {
        b = 138.5177312231f * std::log(t - 10.0f) - 305.0447927307f;
    }
    return {std::clamp(r, 1.0f, 255.0f), std::clamp(g, 1.0f, 255.0f),
            std::clamp(b, 1.0f, 255.0f)};
}

}  // namespace

void KelvinToGains(float kelvin, float out_gains[4]) {
    // UI convention (same as the slider): LOWER Kelvin = WARMER picture,
    // HIGHER Kelvin = COOLER picture. The compensation illuminant is mirrored
    // around the 6500K neutral point so 2500K warms and 10000K cools.
    // Previously the mapping was the opposite of what users expect, and the
    // cool/blue end pushed the blue gain to its clamp, which read as green.
    const float mirrored = std::clamp(2.0f * kNeutralK - kelvin, 3000.0f, 10500.0f);

    const Rgb ref = BlackBody(kNeutralK);
    const Rgb ill = BlackBody(mirrored);

    // Gains that neutralise the compensation illuminant, normalised to green,
    // then divided by the same quantity at neutral so 6500K is exactly 1.0.
    const float red_abs = ill.g / ill.r;
    const float blue_abs = ill.g / ill.b;
    const float red_ref = ref.g / ref.r;
    const float blue_ref = ref.g / ref.b;

    out_gains[0] = std::clamp(red_abs / red_ref, kMinShift, kMaxShift);   // R
    out_gains[1] = 1.0f;                                                   // Gb
    out_gains[2] = 1.0f;                                                   // Gr
    out_gains[3] = std::clamp(blue_abs / blue_ref, kMinShift, kMaxShift);  // B
}

}  // namespace cineraw
