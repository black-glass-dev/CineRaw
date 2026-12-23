// Host checks for the colour looks (JPEG and thumbnail only): Natural (ACES + highlight
// recovery) and the camera colour table, alone and stacked, with the intensity blend.
// Build & run (from the repo root), one line:
//   g++ -std=c++2b -O2 -Wall -Wextra -Werror -I app/src/main/cpp/core tests/native/test_look.cpp app/src/main/cpp/core/camera_look.cpp -o /tmp/cineraw_look_tests && /tmp/cineraw_look_tests
#include <cmath>
#include <cstdio>

#include "camera_look.h"
#include "color_pipeline.h"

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

inline float Luma(float r, float g, float b) { return 0.2126f * r + 0.7152f * g + 0.0722f * b; }

// Chroma: summed distance of each channel from luma (0 for neutral).
inline float Chroma(float r, float g, float b) {
    const float y = Luma(r, g, b);
    return std::fabs(r - y) + std::fabs(g - y) + std::fabs(b - y);
}

void TestOffIsIdentity() {
    double worst = 0.0;
    for (int i = 0; i <= 40; ++i) {
        for (int j = 0; j <= 40; ++j) {
            const float r = i / 40.0f, g = j / 40.0f, b = (i + j) / 80.0f;
            float R = r, G = g, B = b;
            cineraw::ApplyLooksSrgb(false, 0, 1.0f, R, G, B);
            worst = std::fmax(worst, std::fabs(R - r) + std::fabs(G - g) + std::fabs(B - b));
        }
    }
    CHECK(worst == 0.0, "no natural and no camera look must be an exact identity (%.7f)", worst);
    CHECK(!cineraw::LookActive(false, 0, 1.0f), "nothing selected must be inactive");
    CHECK(!cineraw::LookActive(true, 3, 0.0f), "zero strength must be inactive");
    CHECK(cineraw::GetLook(-3).saturation == 1.0f, "negative id must fall back to off");
    CHECK(cineraw::GetLook(cineraw::kLookCount + 4).saturation == 1.0f, "large id must fall back to off");
}

void TestRangeAndNoNaN() {
    bool ok = true;
    for (int natural = 0; natural <= 1; ++natural) {
        for (int id = 0; id < cineraw::kLookCount; ++id) {
            for (int i = 0; i <= 20; ++i) {
                for (int j = 0; j <= 20; ++j) {
                    for (int k = 0; k <= 20; ++k) {
                        float r = i / 20.0f, g = j / 20.0f, b = k / 20.0f;
                        cineraw::ApplyLooksSrgb(natural != 0, id, 1.0f, r, g, b);
                        if (!(r >= 0.0f && r <= 1.0f && g >= 0.0f && g <= 1.0f && b >= 0.0f && b <= 1.0f)) {
                            ok = false;
                        }
                    }
                }
            }
        }
    }
    CHECK(ok, "every look (with and without Natural) must stay in 0..1 (no NaN, no overflow)");
}

void TestGreyRampStaysOrdered() {
    // A grey ramp must not go down as it gets brighter, for Natural and for every camera look.
    for (int natural = 0; natural <= 1; ++natural) {
        for (int id = 0; id < cineraw::kLookCount; ++id) {
            float prev = -1.0f;
            float worst_drop = 0.0f;
            for (int i = 0; i <= 200; ++i) {
                float r = i / 200.0f, g = r, b = r;
                cineraw::ApplyLooksSrgb(natural != 0, id, 1.0f, r, g, b);
                const float y = Luma(r, g, b);
                if (prev >= 0.0f && prev - y > worst_drop) worst_drop = prev - y;
                prev = y;
            }
            CHECK(worst_drop < 0.02f, "natural %d, look %d: brightness drops by %.4f on a grey ramp",
                  natural, id, worst_drop);
        }
    }
}

// ACES: 18 % grey stays at 18 % (sRGB 0.4614), display white stays white, shadows are not
// crushed, and neutrals stay neutral.
void TestAcesGreyWhiteShadows() {
    const float grey = 0.4614f;  // sRGB encoding of 18 % linear
    float r = grey, g = grey, b = grey;
    cineraw::ApplyNaturalSrgb(r, g, b);
    CHECK(std::fabs(r - grey) < 0.01f, "18 %% grey must stay near sRGB %.4f, got %.4f", grey, r);
    CHECK(std::fabs(r - g) < 1e-5f && std::fabs(g - b) < 1e-5f, "a neutral must stay neutral");

    r = g = b = 1.0f;
    cineraw::ApplyNaturalSrgb(r, g, b);
    CHECK(r > 0.99f && g > 0.99f && b > 0.99f, "display white must stay white, got %.4f", r);

    r = g = b = 0.2f;  // sRGB 0.2 is 3 % linear; the toe must not crush it below ~0.13
    cineraw::ApplyNaturalSrgb(r, g, b);
    CHECK(r > 0.13f && r < 0.2f, "shadow sRGB 0.2 must map to 0.13..0.2, got %.4f", r);
}

void TestNaturalIsMonotoneOnGreyRamp() {
    float prev = -1.0f;
    bool ok = true;
    for (int i = 0; i <= 1000; ++i) {
        float r = i / 1000.0f, g = r, b = r;
        cineraw::ApplyNaturalSrgb(r, g, b);
        if (r < prev - 1e-6f) ok = false;
        prev = r;
    }
    CHECK(ok, "Natural must be monotonic on a grey ramp");
}

// Highlight recovery: identity below the start level, luminance kept, clipped colour cast reduced.
void TestHighlightRecovery() {
    float r = 0.5f, g = 0.3f, b = 0.2f;
    cineraw::RecoverHighlightsSrgb(r, g, b);
    CHECK(r == 0.5f && g == 0.3f && b == 0.2f, "below the recovery start the colour must be unchanged");

    // A clipped red channel with some green and blue: the cast must shrink and linear luminance
    // must be kept (the mix is toward luminance, which conserves it).
    const float r0 = 1.0f, g0 = 0.6f, b0 = 0.6f;
    r = r0; g = g0; b = b0;
    cineraw::RecoverHighlightsSrgb(r, g, b);
    CHECK(r - g < r0 - g0, "clipped highlight must lose colour cast (R-G %.4f -> %.4f)", r0 - g0, r - g);
    const float ly0 = Luma(cineraw::SrgbDecode(r0), cineraw::SrgbDecode(g0), cineraw::SrgbDecode(b0));
    const float ly1 = Luma(cineraw::SrgbDecode(r), cineraw::SrgbDecode(g), cineraw::SrgbDecode(b));
    CHECK(std::fabs(ly1 - ly0) < 1e-4f, "highlight recovery must keep linear luminance (%.5f vs %.5f)", ly0, ly1);
    CHECK(r >= 0.0f && r <= 1.0f && g >= 0.0f && g <= 1.0f && b >= 0.0f && b <= 1.0f,
          "highlight recovery must stay in 0..1");
}

// Natural adds colour over the flat input, compared at the same input.
void TestNaturalAddsColour() {
    const float r0 = 0.8f, g0 = 0.5f, b0 = 0.3f;
    float r = r0, g = g0, b = b0;
    cineraw::ApplyLooksSrgb(true, 0, 1.0f, r, g, b);
    CHECK(Chroma(r, g, b) > Chroma(r0, g0, b0), "Natural must add colour over the flat input (%.3f vs %.3f)",
          Chroma(r, g, b), Chroma(r0, g0, b0));
}

void TestCameraLookRolloffAndMonochrome() {
    // Monochrome camera look (9, Black and white): neutral output.
    float r = 0.8f, g = 0.3f, b = 0.1f;
    cineraw::ApplyLooksSrgb(false, 9, 1.0f, r, g, b);
    CHECK(std::fabs(r - g) < 1e-5f && std::fabs(g - b) < 1e-5f, "black and white must be neutral");

    // Pure white must not be pushed past 1 nor dropped far below the knee.
    for (int id = 1; id < cineraw::kLookCount; ++id) {
        float wr = 1.0f, wg = 1.0f, wb = 1.0f;
        cineraw::ApplyLooksSrgb(false, id, 1.0f, wr, wg, wb);
        CHECK(wr <= 1.0f && wr > 0.85f, "look %d: white maps to %.4f", id, wr);
    }

    // Saturation direction: Ektar more saturated than the input, Leica less.
    const float s0 = 0.7f, t0 = 0.35f, u0 = 0.25f;
    r = s0; g = t0; b = u0;
    cineraw::ApplyLooksSrgb(false, 8, 1.0f, r, g, b);
    const float c_ektar = Chroma(r, g, b);
    r = s0; g = t0; b = u0;
    cineraw::ApplyLooksSrgb(false, 5, 1.0f, r, g, b);
    const float c_leica = Chroma(r, g, b);
    const float c_off = Chroma(s0, t0, u0);
    CHECK(c_ektar > c_off, "Ektar must be more saturated than the original (%.3f vs %.3f)", c_ektar, c_off);
    CHECK(c_leica < c_off, "Leica must be less saturated than the original (%.3f vs %.3f)", c_leica, c_off);
}

// Natural and a camera colour combine: the stack differs from either alone, and Natural alone
// equals ApplyNaturalSrgb.
void TestStackCombines() {
    const float r0 = 0.8f, g0 = 0.5f, b0 = 0.3f;

    float nr = r0, ng = g0, nb = b0;
    cineraw::ApplyLooksSrgb(true, 0, 1.0f, nr, ng, nb);
    float dr = r0, dg = g0, db = b0;
    cineraw::ApplyNaturalSrgb(dr, dg, db);
    CHECK(std::fabs(nr - dr) < 1e-6f && std::fabs(ng - dg) < 1e-6f && std::fabs(nb - db) < 1e-6f,
          "Natural alone must equal the Natural stage");

    float cr = r0, cg = g0, cb = b0;
    cineraw::ApplyLooksSrgb(false, 6, 1.0f, cr, cg, cb);  // Fujifilm alone

    float sr = r0, sg = g0, sb = b0;
    cineraw::ApplyLooksSrgb(true, 6, 1.0f, sr, sg, sb);   // Natural + Fujifilm
    CHECK(std::fabs(sr - cr) + std::fabs(sg - cg) + std::fabs(sb - cb) > 0.01f,
          "Natural + camera look must differ from the camera look alone");
    CHECK(std::fabs(sr - nr) + std::fabs(sg - ng) + std::fabs(sb - nb) > 0.01f,
          "Natural + camera look must differ from Natural alone");
}

void TestStrengthBlend() {
    const float r0 = 0.8f, g0 = 0.5f, b0 = 0.3f;

    float fr = r0, fg = g0, fb = b0;
    cineraw::ApplyLooksSrgb(true, 6, 1.0f, fr, fg, fb);  // full stack

    float zr = r0, zg = g0, zb = b0;
    cineraw::ApplyLooksSrgb(true, 6, 0.0f, zr, zg, zb);
    CHECK(zr == r0 && zg == g0 && zb == b0, "strength 0 must leave the colour unchanged");

    // Half strength lands halfway between the input and the full stack.
    float hr = r0, hg = g0, hb = b0;
    cineraw::ApplyLooksSrgb(true, 6, 0.5f, hr, hg, hb);
    CHECK(std::fabs(hr - 0.5f * (r0 + fr)) < 1e-4f, "strength 0.5 must be halfway (red)");
    CHECK(std::fabs(hg - 0.5f * (g0 + fg)) < 1e-4f, "strength 0.5 must be halfway (green)");
    CHECK(std::fabs(hb - 0.5f * (b0 + fb)) < 1e-4f, "strength 0.5 must be halfway (blue)");

    // Stronger than 1 still stays in range.
    float xr = 0.95f, xg = 0.4f, xb = 0.05f;
    cineraw::ApplyLooksSrgb(true, 6, 1.5f, xr, xg, xb);
    CHECK(xr >= 0.0f && xr <= 1.0f && xg >= 0.0f && xg <= 1.0f && xb >= 0.0f && xb <= 1.0f,
          "strength 1.5 must stay in 0..1");
}

}  // namespace

int main() {
    TestOffIsIdentity();
    TestRangeAndNoNaN();
    TestGreyRampStaysOrdered();
    TestAcesGreyWhiteShadows();
    TestNaturalIsMonotoneOnGreyRamp();
    TestHighlightRecovery();
    TestNaturalAddsColour();
    TestCameraLookRolloffAndMonochrome();
    TestStackCombines();
    TestStrengthBlend();
    if (g_failures == 0) {
        std::printf("ALL LOOK TESTS PASSED\n");
        return 0;
    }
    std::printf("%d look test(s) failed\n", g_failures);
    return 1;
}
