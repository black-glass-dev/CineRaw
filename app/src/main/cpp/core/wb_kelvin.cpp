#include "wb_kelvin.h"

#include <cmath>

namespace cineraw {
namespace {

float Clamp(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

}  // namespace

void KelvinToGains(float kelvin, float out_gains[4]) {
    // Tanner Helland's black-body approximation, valid 1000K..40000K.
    const float t = Clamp(kelvin, 1000.0f, 40000.0f) / 100.0f;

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

    r = Clamp(r, 1.0f, 255.0f);
    g = Clamp(g, 1.0f, 255.0f);
    b = Clamp(b, 1.0f, 255.0f);

    // Gains = inverse of the illuminant, normalized to green.
    out_gains[0] = Clamp(g / r, 0.05f, 20.0f);  // R
    out_gains[1] = 1.0f;                        // G even
    out_gains[2] = 1.0f;                        // G odd
    out_gains[3] = Clamp(g / b, 0.05f, 20.0f);  // B
}

}  // namespace cineraw
