// Host checks for the camera looks (JPEG and thumbnail only).
// Build & run (from the repo root), one line:
//   g++ -std=c++2b -O2 -Wall -Wextra -Werror -I app/src/main/cpp/core tests/native/test_look.cpp app/src/main/cpp/core/camera_look.cpp -o /tmp/cineraw_look_tests && /tmp/cineraw_look_tests
#include <cmath>
#include <cstdio>

#include "camera_look.h"

static int g_failures = 0;
#define CHECK(cond, ...)                                       \
    do {                                                       \
        if (!(cond)) {                                         \
            ++g_failures;                                      \
            std::printf("FAIL %s:%d: ", __FILE__, __LINE__);   \
            std::printf(__VA_ARGS__);                          \
            std::printf("\n");                                 \
        }                                                      \
    } while (0)

namespace {

void TestOffIsIdentity() {
    double worst = 0.0;
    for (int i = 0; i <= 40; ++i) {
        for (int j = 0; j <= 40; ++j) {
            const float r = i / 40.0f, g = j / 40.0f, b = (i + j) / 80.0f;
            float R = r, G = g, B = b;
            cineraw::ApplyLookSrgb(cineraw::GetLook(0), 1.0f, R, G, B);
            worst = std::fmax(worst, std::fabs(R - r) + std::fabs(G - g) + std::fabs(B - b));
        }
    }
    CHECK(worst < 1e-5, "look 0 must be an identity, worst error %.7f", worst);
    CHECK(cineraw::GetLook(-3).saturation == 1.0f, "negative id must fall back to off");
    CHECK(cineraw::GetLook(cineraw::kLookCount + 4).saturation == 1.0f, "large id must fall back to off");
}

void TestRangeAndNoNaN() {
    bool ok = true;
    for (int id = 0; id < cineraw::kLookCount; ++id) {
        for (int i = 0; i <= 20; ++i) {
            for (int j = 0; j <= 20; ++j) {
                for (int k = 0; k <= 20; ++k) {
                    float r = i / 20.0f, g = j / 20.0f, b = k / 20.0f;
                    cineraw::ApplyLookSrgb(cineraw::GetLook(id), 1.0f, r, g, b);
                    if (!(r >= 0.0f && r <= 1.0f && g >= 0.0f && g <= 1.0f && b >= 0.0f && b <= 1.0f)) {
                        ok = false;
                    }
                }
            }
        }
    }
    CHECK(ok, "every look must stay in 0..1 (no NaN, no overflow)");
}

void TestGreyRampStaysOrdered() {
    // A grey ramp must not go down as it gets brighter. Small tolerance for the tints.
    for (int id = 0; id < cineraw::kLookCount; ++id) {
        float prev = -1.0f;
        float worst_drop = 0.0f;
        for (int i = 0; i <= 200; ++i) {
            float r = i / 200.0f, g = r, b = r;
            cineraw::ApplyLookSrgb(cineraw::GetLook(id), 1.0f, r, g, b);
            const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            if (prev >= 0.0f && prev - y > worst_drop) worst_drop = prev - y;
            prev = y;
        }
        CHECK(worst_drop < 0.02f, "look %d: brightness drops by %.4f along a grey ramp", id, worst_drop);
    }
}

void TestMonochromeIsNeutral() {
    float r = 0.8f, g = 0.3f, b = 0.1f;
    cineraw::ApplyLookSrgb(cineraw::GetLook(9), 1.0f, r, g, b);
    CHECK(std::fabs(r - g) < 1e-5f && std::fabs(g - b) < 1e-5f, "black and white must be neutral");
}

void TestSaturationDirection() {
    const float r0 = 0.7f, g0 = 0.35f, b0 = 0.25f;
    auto chroma = [](float r, float g, float b) {
        const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        return std::fabs(r - y) + std::fabs(g - y) + std::fabs(b - y);
    };
    float r = r0, g = g0, b = b0;
    cineraw::ApplyLookSrgb(cineraw::GetLook(8), 1.0f, r, g, b);  // Ektar, high saturation
    const float c_ektar = chroma(r, g, b);
    r = r0; g = g0; b = b0;
    cineraw::ApplyLookSrgb(cineraw::GetLook(5), 1.0f, r, g, b);  // Leica, low saturation
    const float c_leica = chroma(r, g, b);
    const float c_off = chroma(r0, g0, b0);
    CHECK(c_ektar > c_off, "Ektar must be more saturated than the original (%.3f vs %.3f)", c_ektar, c_off);
    CHECK(c_leica < c_off, "Leica must be less saturated than the original (%.3f vs %.3f)", c_leica, c_off);
}

void TestHighlightsRollOffBelowClip() {
    // Pure white must not be pushed past 1 and must not be dropped below the knee.
    for (int id = 1; id < cineraw::kLookCount; ++id) {
        float r = 1.0f, g = 1.0f, b = 1.0f;
        cineraw::ApplyLookSrgb(cineraw::GetLook(id), 1.0f, r, g, b);
        CHECK(r <= 1.0f && r > 0.85f, "look %d: white maps to %.4f", id, r);
    }
}


// The Natural look (default rendering) is more saturated than flat and keeps the order of
// a grey ramp. A strength of 0 must not change the colour; 1 is the full look.
void TestNaturalAndStrength() {
    CHECK(cineraw::kNaturalLookId == cineraw::kLookCount - 1, "natural must be the last look id");
    float flat_r = 0.8f, flat_g = 0.5f, flat_b = 0.3f;
    float nat_r = flat_r, nat_g = flat_g, nat_b = flat_b;
    cineraw::ApplyLookSrgb(cineraw::GetLook(cineraw::kNaturalLookId), 1.0f, nat_r, nat_g, nat_b);
    const auto chroma = [](float r, float g, float b) {
        const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        return std::fabs(r - y) + std::fabs(g - y) + std::fabs(b - y);
    };
    CHECK(chroma(nat_r, nat_g, nat_b) > chroma(flat_r, flat_g, flat_b),
          "natural must add colour over the flat input");

    float zr = 0.8f, zg = 0.5f, zb = 0.3f;
    cineraw::ApplyLookSrgb(cineraw::GetLook(cineraw::kNaturalLookId), 0.0f, zr, zg, zb);
    CHECK(std::fabs(zr - 0.8f) < 1e-6f && std::fabs(zg - 0.5f) < 1e-6f && std::fabs(zb - 0.3f) < 1e-6f,
          "strength 0 must leave the colour unchanged");

    // Strength blends linearly: half strength lands halfway between flat and full.
    float hr = 0.8f, hg = 0.5f, hb = 0.3f;
    cineraw::ApplyLookSrgb(cineraw::GetLook(cineraw::kNaturalLookId), 0.5f, hr, hg, hb);
    CHECK(std::fabs(hr - 0.5f * (0.8f + nat_r)) < 1e-4f, "strength 0.5 must be halfway (red)");
    CHECK(std::fabs(hg - 0.5f * (0.5f + nat_g)) < 1e-4f, "strength 0.5 must be halfway (green)");

    // Stronger than 1 still stays in range.
    float xr = 0.95f, xg = 0.4f, xb = 0.05f;
    cineraw::ApplyLookSrgb(cineraw::GetLook(cineraw::kNaturalLookId), 1.5f, xr, xg, xb);
    CHECK(xr >= 0.0f && xr <= 1.0f && xg >= 0.0f && xg <= 1.0f && xb >= 0.0f && xb <= 1.0f,
          "strength 1.5 must stay in 0..1");
}

}  // namespace

int main() {
    TestOffIsIdentity();
    TestRangeAndNoNaN();
    TestGreyRampStaysOrdered();
    TestMonochromeIsNeutral();
    TestSaturationDirection();
    TestHighlightsRollOffBelowClip();
    TestNaturalAndStrength();
    if (g_failures == 0) {
        std::printf("ALL LOOK TESTS PASSED\n");
        return 0;
    }
    std::printf("%d look test(s) failed\n", g_failures);
    return 1;
}
