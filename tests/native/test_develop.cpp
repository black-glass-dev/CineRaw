// Host checks for the RAW develop core (demosaic, colour, rotation, chroma denoise).
// Build & run (from the repo root), one line:
//   g++ -std=c++2b -O2 -Wall -Wextra -Werror -I app/src/main/cpp/core tests/native/test_develop.cpp app/src/main/cpp/core/raw_develop.cpp app/src/main/cpp/core/camera_look.cpp -pthread -o /tmp/cineraw_develop_tests && /tmp/cineraw_develop_tests
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>

#include "raw_develop.h"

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

// Same CFA table as the native core: [cfa][row & 1][col & 1] -> 0=R, 1=G, 2=B.
const int kCfa[4][2][2] = {
    {{0, 1}, {1, 2}},
    {{1, 0}, {2, 1}},
    {{1, 2}, {0, 1}},
    {{2, 1}, {1, 0}},
};

struct Bayer {
    int w = 0, h = 0;
    std::vector<uint16_t> samples;  // 16-bit, little-endian in memory on all targets we build for
};

// Builds a Bayer mosaic from a per-channel linear function, scaled to 0..white.
template <class F>
Bayer MakeMosaic(int w, int h, int cfa, int white, F channel) {
    Bayer b;
    b.w = w;
    b.h = h;
    b.samples.resize(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const int c = kCfa[cfa][y & 1][x & 1];
            const double v = channel(c, x, y);
            b.samples[static_cast<size_t>(y) * w + x] =
                static_cast<uint16_t>(std::lround(std::fmin(1.0, std::fmax(0.0, v)) * white));
        }
    }
    return b;
}

cineraw::DevelopParams ParamsFor(const Bayer& b, int cfa, int white) {
    cineraw::DevelopParams p;
    p.raw = reinterpret_cast<const uint8_t*>(b.samples.data());
    p.row_stride = b.w * 2;
    p.pixel_stride = 2;
    p.width = b.w;
    p.height = b.h;
    p.cfa = cfa;
    p.black[0] = p.black[1] = p.black[2] = p.black[3] = 0;
    p.white = white;
    p.color.gain_r = p.color.gain_g = p.color.gain_b = 1.0f;
    p.chroma_sigma = 0.0f;
    return p;
}

}  // namespace

// The demosaic must reproduce a linear scene exactly in the interior, for every CFA.
static void TestDemosaicLinearExact() {
    const int W = 48, H = 40, white = 4095;
    auto channel = [](int c, int x, int y) -> double {
        if (c == 0) return 0.25 + 0.003 * x + 0.002 * y;   // red
        if (c == 1) return 0.35 + 0.002 * x + 0.003 * y;   // green
        return 0.15 + 0.004 * x + 0.001 * y;               // blue
    };
    for (int cfa = 0; cfa < 4; ++cfa) {
        const Bayer b = MakeMosaic(W, H, cfa, white, channel);
        const cineraw::DevelopParams p = ParamsFor(b, cfa, white);
        double worst = 0.0;
        for (int y = 6; y < H - 6; ++y) {
            for (int x = 6; x < W - 6; ++x) {
                float r, g, bl;
                cineraw::DemosaicLinear(p, x, y, r, g, bl);
                worst = std::fmax(worst, std::fabs(r - channel(0, x, y)));
                worst = std::fmax(worst, std::fabs(g - channel(1, x, y)));
                worst = std::fmax(worst, std::fabs(bl - channel(2, x, y)));
            }
        }
        CHECK(worst < 2e-3, "linear scene not reproduced (cfa %d): worst error %.5f", cfa, worst);
    }
}

// A flat grey scene must come out neutral: Cb and Cr stay at 128.
static void TestGreyStaysNeutral() {
    const int W = 32, H = 32, white = 1023;
    const Bayer b = MakeMosaic(W, H, 0, white, [](int, int, int) { return 0.5; });
    cineraw::DevelopParams p = ParamsFor(b, 0, white);
    cineraw::YccImage out;
    CHECK(cineraw::DevelopUpright(p, out), "develop failed");
    int worst = 0;
    for (size_t i = 0; i < out.data.size(); i += 3) {
        worst = std::max(worst, std::abs(int(out.data[i + 1]) - 128));
        worst = std::max(worst, std::abs(int(out.data[i + 2]) - 128));
    }
    CHECK(worst <= 1, "grey chroma drifted by %d", worst);
    CHECK(std::abs(int(out.data[0]) - 188) <= 2, "grey luma should be sRGB(0.5)=188, got %d", out.data[0]);
}

// White balance gains are applied: red gain above 1 and blue gain below 1 warm a grey scene.
static void TestWarmGainsWarmTheImage() {
    const int W = 32, H = 32, white = 1023;
    const Bayer b = MakeMosaic(W, H, 0, white, [](int, int, int) { return 0.4; });
    cineraw::DevelopParams p = ParamsFor(b, 0, white);
    p.color.gain_r = 1.3f;
    p.color.gain_b = 0.8f;
    cineraw::YccImage out;
    CHECK(cineraw::DevelopUpright(p, out), "develop failed");
    const int cb = out.data[1], cr = out.data[2];
    CHECK(cr >= 136, "warm scene should have Cr above neutral by ~12, got %d", cr);
    CHECK(cb <= 120, "warm scene should have Cb below neutral by ~12, got %d", cb);
}

// Bright patch at the sensor top-left. A clockwise quarter turn moves it to the top-right.
static void TestRotationSemantics() {
    const int W = 64, H = 48, white = 1023;
    // Bright quarter at the sensor's top-left corner.
    const Bayer b = MakeMosaic(W, H, 0, white, [](int, int x, int y) {
        return (x < W / 4 && y < H / 4) ? 0.9 : 0.1;
    });
    struct Case { int rot; int qx; int qy; const char* name; };
    // Expected bright quadrant in the upright image (0 = left/top, 1 = right/bottom).
    const Case cases[] = {
        {0, 0, 0, "0"},
        {90, 1, 0, "90"},
        {180, 1, 1, "180"},
        {270, 0, 1, "270"},
    };
    for (const Case& c : cases) {
        cineraw::DevelopParams p = ParamsFor(b, 0, white);
        p.rotation = c.rot;
        cineraw::YccImage out;
        CHECK(cineraw::DevelopUpright(p, out), "develop failed (rot %s)", c.name);
        const int uw = out.width, uh = out.height;
        double qs[2][2] = {{0, 0}, {0, 0}};
        int cnt[2][2] = {{0, 0}, {0, 0}};
        for (int y = 0; y < uh; ++y) {
            for (int x = 0; x < uw; ++x) {
                const int qx = x >= uw / 2 ? 1 : 0;
                const int qy = y >= uh / 2 ? 1 : 0;
                qs[qy][qx] += out.data[(static_cast<size_t>(y) * uw + x) * 3];
                cnt[qy][qx]++;
            }
        }
        double best = -1.0;
        int bx = -1, by = -1;
        for (int qy = 0; qy < 2; ++qy) {
            for (int qx = 0; qx < 2; ++qx) {
                const double m = qs[qy][qx] / cnt[qy][qx];
                if (m > best) {
                    best = m;
                    bx = qx;
                    by = qy;
                }
            }
        }
        CHECK(bx == c.qx && by == c.qy, "rotation %s: bright quadrant (%d,%d), expected (%d,%d)",
              c.name, bx, by, c.qx, c.qy);
        const int expected_w = (c.rot == 90 || c.rot == 270) ? H : W;
        CHECK(uw == expected_w, "rotation %s: width %d expected %d", c.name, uw, expected_w);
    }
}

// Crop origin and size are snapped to even numbers so the Bayer phase is kept.
static void TestCropEvenAlignment() {
    const int W = 64, H = 48, white = 1023;
    const Bayer b = MakeMosaic(W, H, 1, white, [](int, int, int) { return 0.3; });
    cineraw::DevelopParams p = ParamsFor(b, 1, white);
    p.crop_x = 3;
    p.crop_y = 5;
    p.crop_w = 21;
    p.crop_h = 31;
    cineraw::YccImage out;
    CHECK(cineraw::DevelopUpright(p, out), "develop failed");
    CHECK(out.width == 20 && out.height == 30, "crop snapped to %dx%d, expected 20x30", out.width, out.height);
}

// Chroma noise is reduced, and luma is never changed.
static void TestChromaDenoiseReducesNoise() {
    const int W = 64, H = 64;
    std::mt19937 rng(11);
    std::normal_distribution<float> nd(0.0f, 5.0f);
    cineraw::YccImage img;
    img.width = W;
    img.height = H;
    img.data.resize(static_cast<size_t>(W) * H * 3);
    for (size_t i = 0; i < img.data.size(); i += 3) {
        img.data[i] = 128;
        img.data[i + 1] = static_cast<uint8_t>(std::lround(std::fmin(255.0f, std::fmax(0.0f, 128 + nd(rng)))));
        img.data[i + 2] = static_cast<uint8_t>(std::lround(std::fmin(255.0f, std::fmax(0.0f, 128 + nd(rng)))));
    }
    auto stddev = [&](int ch) {
        double s = 0, s2 = 0;
        const int n = W * H;
        for (int i = 0; i < n; ++i) {
            const double v = img.data[static_cast<size_t>(i) * 3 + ch];
            s += v;
            s2 += v * v;
        }
        return std::sqrt(s2 / n - (s / n) * (s / n));
    };
    const double before_cb = stddev(1), before_cr = stddev(2);
    const cineraw::YccImage original = img;
    cineraw::DenoiseChromaInPlace(img, 8.0f, 14.0f);
    const double after_cb = stddev(1), after_cr = stddev(2);
    CHECK(after_cb < 0.6 * before_cb, "Cb noise not reduced: %.2f -> %.2f", before_cb, after_cb);
    CHECK(after_cr < 0.6 * before_cr, "Cr noise not reduced: %.2f -> %.2f", before_cr, after_cr);
    bool luma_same = true;
    for (size_t i = 0; i < img.data.size(); i += 3) luma_same &= img.data[i] == original.data[i];
    CHECK(luma_same, "luma changed by chroma denoise");
}

// A colour edge that lines up with a luma edge must stay sharp (no bleed across it).
static void TestChromaDenoiseKeepsColourEdge() {
    const int W = 64, H = 16;
    cineraw::YccImage img;
    img.width = W;
    img.height = H;
    img.data.resize(static_cast<size_t>(W) * H * 3);
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            uint8_t* p = &img.data[(static_cast<size_t>(y) * W + x) * 3];
            const bool right = x >= 32;
            p[0] = right ? 190 : 60;   // luma step
            p[1] = right ? 160 : 100;  // blue-difference step at the same place
            p[2] = 128;
        }
    }
    cineraw::DenoiseChromaInPlace(img, 8.0f, 14.0f);
    const int left = img.data[(8 * W + 30) * 3 + 1];
    const int right = img.data[(8 * W + 33) * 3 + 1];
    CHECK(std::abs(left - 100) <= 1, "left colour bled: %d", left);
    CHECK(std::abs(right - 160) <= 1, "right colour bled: %d", right);
}

// sigma 0 leaves the chroma exactly as developed.
static void TestDenoiseDisabled() {
    cineraw::YccImage img;
    img.width = 8;
    img.height = 8;
    img.data.assign(8 * 8 * 3, 0);
    for (size_t i = 0; i < img.data.size(); ++i) img.data[i] = static_cast<uint8_t>(i * 7);
    const auto before = img.data;
    cineraw::DenoiseChromaInPlace(img, 0.0f, 14.0f);
    CHECK(img.data == before, "sigma 0 must not change the image");
}

// The camera look changes the developed JPEG; look 0 leaves it exactly as developed.
static void TestLookOnlyChangesJpegWhenOn() {
    const int W = 32, H = 32, white = 1023;
    const Bayer b = MakeMosaic(W, H, 0, white, [](int c, int, int) {
        return c == 0 ? 0.6 : (c == 1 ? 0.35 : 0.2);  // a warm-ish skin-like colour
    });
    cineraw::DevelopParams off = ParamsFor(b, 0, white);
    cineraw::YccImage a, a2, c;
    CHECK(cineraw::DevelopUpright(off, a), "develop (off) failed");
    CHECK(cineraw::DevelopUpright(off, a2), "develop (off, again) failed");
    CHECK(a.data == a2.data, "same input and look 0 must give the same JPEG bytes");
    cineraw::DevelopParams on = ParamsFor(b, 0, white);
    on.look = 6;  // Fujifilm style
    CHECK(cineraw::DevelopUpright(on, c), "develop (look) failed");
    CHECK(c.data != a.data, "a camera look must change the developed JPEG");
    // A look only changes colour and tone, never the size of the frame.
    CHECK(c.width == a.width && c.height == a.height, "look must not change the frame size");
}

int main() {
    TestDemosaicLinearExact();
    TestGreyStaysNeutral();
    TestWarmGainsWarmTheImage();
    TestRotationSemantics();
    TestCropEvenAlignment();
    TestChromaDenoiseReducesNoise();
    TestChromaDenoiseKeepsColourEdge();
    TestDenoiseDisabled();
    TestLookOnlyChangesJpegWhenOn();
    if (g_failures == 0) {
        std::printf("ALL DEVELOP TESTS PASSED\n");
        return 0;
    }
    std::printf("%d FAILURE(S)\n", g_failures);
    return 1;
}
