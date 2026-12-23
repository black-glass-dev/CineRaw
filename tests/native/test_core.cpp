// Host-side checks for the native analysis core (no Android needed).
// Build & run: g++ -std=c++2b -O2 -Wall -Wextra -I app/src/main/cpp/core
// tests/native/test_core.cpp app/src/main/cpp/core/histogram.cpp
// app/src/main/cpp/core/focus_peaking.cpp -o /tmp/cineraw_tests && /tmp/cineraw_tests
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cmath>
#include <cstdlib>
#include <random>
#include <vector>

#include "focus_peaking.h"
#include "histogram.h"
#include "color_pipeline.h"
#include "pixel_order.h"
#include "wb_kelvin.h"
#include "zebra.h"

static int g_failures = 0;
#define CHECK(cond, ...)                                  \
    do {                                                  \
        if (!(cond)) {                                    \
            ++g_failures;                                 \
            std::printf("FAIL %s:%d: ", __FILE__, __LINE__); \
            std::printf(__VA_ARGS__);                     \
            std::printf("\n");                            \
        }                                                 \
    } while (0)

// ---------------------------------------------------------------- histogram
static void TestHistogramColour() {
    const int w = 64, h = 48;
    // Solid colour Y=128, U=128, V=200 -> R=229, G=77, B=128 (BT.601 full range).
    const uint8_t Y = 128, U = 128, V = 200;
    for (int layout = 0; layout < 2; ++layout) {
        // layout 0: planar I420 (pixel stride 1); layout 1: NV21 semi-planar (stride 2).
        const int ups = layout == 0 ? 1 : 2;
        std::vector<uint8_t> yp(w * h, Y);
        std::vector<uint8_t> up((w / 2) * (h / 2) * ups, U), vp((w / 2) * (h / 2) * ups, V);
        int32_t out[cineraw::kHistogramSize];
        cineraw::ComputeHistogram(yp.data(), w, up.data(), (w / 2) * ups, ups,
                                  vp.data(), (w / 2) * ups, ups, w, h, out);
        CHECK(out[128] == w * h, "luma bin 128 should hold all %d samples, got %d (layout %d)",
              w * h, out[128], layout);
        CHECK(out[256 + 229] > 0, "red bin 229 empty (layout %d)", layout);
        CHECK(out[512 + 77] > 0, "green bin 77 empty (layout %d)", layout);
        CHECK(out[768 + 128] > 0, "blue bin 128 empty (layout %d)", layout);
        CHECK(out[cineraw::kStatTotal] == w * h, "total %d (layout %d)", out[cineraw::kStatTotal], layout);
        CHECK(out[cineraw::kStatClipLow] == 0 && out[cineraw::kStatClipHigh] == 0, "no clipping expected");
        CHECK(out[cineraw::kStatSumLuma] == 128 * w * h, "luma sum %d", out[cineraw::kStatSumLuma]);
    }
}

static void TestHistogramClipping() {
    const int w = 32, h = 32;
    std::vector<uint8_t> yp(w * h), up((w / 2) * (h / 2), 128), vp((w / 2) * (h / 2), 128);
    for (int i = 0; i < w * h; ++i) yp[i] = (i % 4 == 0) ? 0 : ((i % 4 == 1) ? 255 : 100);
    int32_t out[cineraw::kHistogramSize];
    cineraw::ComputeHistogram(yp.data(), w, up.data(), w / 2, 1, vp.data(), w / 2, 1, w, h, out);
    CHECK(out[cineraw::kStatClipLow] == w * h / 4, "shadow clip count %d", out[cineraw::kStatClipLow]);
    CHECK(out[cineraw::kStatClipHigh] == w * h / 4, "highlight clip count %d", out[cineraw::kStatClipHigh]);
    CHECK(out[100] == w * h / 2, "mid bin %d", out[100]);
}

// ---------------------------------------------------------------- peaking
static int CountMarks(const std::vector<uint32_t>& out, int w, int h) {
    int n = 0;
    for (int i = 0; i < w * h; ++i) n += out[i] != 0;
    return n;
}

static void TestPeakingEdge() {
    const int w = 240, h = 160;
    std::vector<uint8_t> y(w * h);
    for (int r = 0; r < h; ++r)
        for (int c = 0; c < w; ++c) y[r * w + c] = c < w / 2 ? 40 : 210;  // sharp step
    std::vector<uint32_t> out(w * h);
    const uint32_t amber = 0xFF4FD5FFu;
    cineraw::ComputeFocusPeaking(y.data(), w, w, h, 20, amber, out.data(), w);

    int near = 0, far = 0;
    for (int r = 4; r < h - 4; ++r)
        for (int c = 0; c < w; ++c) {
            if (!out[r * w + c]) continue;
            if (c >= w / 2 - 4 && c <= w / 2 + 4) ++near; else ++far;
            CHECK(out[r * w + c] == amber, "wrong colour at %d,%d", c, r);
        }
    CHECK(near > (h - 8) / 2, "sharp edge should be marked along its length (got %d)", near);
    CHECK(far == 0, "marks away from the edge: %d", far);
}

static void TestPeakingRampAndNoise() {
    const int w = 240, h = 160;
    std::vector<uint32_t> out(w * h);
    // Gentle ramp (about 1 grey level per 4 px): no real focus edge.
    std::vector<uint8_t> ramp(w * h);
    for (int r = 0; r < h; ++r)
        for (int c = 0; c < w; ++c) ramp[r * w + c] = static_cast<uint8_t>(20 + c / 4);
    cineraw::ComputeFocusPeaking(ramp.data(), w, w, h, 20, 0xFFFFFFFFu, out.data(), w);
    CHECK(CountMarks(out, w, h) == 0, "ramp should not be marked, got %d", CountMarks(out, w, h));

    // Pure sensor-like noise on a flat grey (sigma 4): must not light up the frame.
    std::mt19937 rng(7);
    std::normal_distribution<double> gauss(128.0, 4.0);
    std::vector<uint8_t> noise(w * h);
    for (auto& v : noise) v = static_cast<uint8_t>(std::clamp(gauss(rng), 0.0, 255.0));
    cineraw::ComputeFocusPeaking(noise.data(), w, w, h, 20, 0xFFFFFFFFu, out.data(), w);
    const int marks = CountMarks(out, w, h);
    std::printf("  noise marks: %d of %d pixels\n", marks, w * h);
    CHECK(marks < w * h / 100, "noise marked too much: %d", marks);
}

static void TestPeakingBuffersReusedAcrossSizes() {
    // Two different sizes in a row must not read stale scratch memory.
    for (int pass = 0; pass < 2; ++pass) {
        const int w = pass == 0 ? 120 : 200, h = pass == 0 ? 90 : 150;
        std::vector<uint8_t> y(w * h);
        for (int r = 0; r < h; ++r)
            for (int c = 0; c < w; ++c) y[r * w + c] = c < w / 2 ? 30 : 220;
        std::vector<uint32_t> out(w * h, 0xDEADBEEFu);
        cineraw::ComputeFocusPeaking(y.data(), w, w, h, 20, 0xFF4FD5FFu, out.data(), w);
        CHECK(CountMarks(out, w, h) > 0, "pass %d: no marks", pass);
        // Border row must stay transparent.
        for (int c = 0; c < w; ++c)
            CHECK(out[c] == 0, "pass %d: top border not cleared", pass);
    }
}

static void TestPeakingSharpVsBlurred() {
    // Left half: sharp 8px checkerboard (in focus). Right half: same pattern
    // box-blurred 9x9 (out of focus). Peaking must mark the sharp half far more.
    const int w = 256, h = 160, half = w / 2;
    std::vector<uint8_t> sharp(w * h), y(w * h);
    for (int r = 0; r < h; ++r)
        for (int c = 0; c < w; ++c) {
            const bool on = ((r / 8) + (c / 8)) & 1;
            sharp[r * w + c] = on ? 220 : 35;
        }
    for (int r = 0; r < h; ++r)
        for (int c = 0; c < w; ++c) {
            if (c < half) { y[r * w + c] = sharp[r * w + c]; continue; }
            int acc = 0, n = 0;
            for (int dr = -4; dr <= 4; ++dr)
                for (int dc = -4; dc <= 4; ++dc) {
                    int rr = std::clamp(r + dr, 0, h - 1), cc = std::clamp(c + dc, 0, w - 1);
                    acc += sharp[rr * w + cc]; ++n;
                }
            y[r * w + c] = static_cast<uint8_t>(acc / n);
        }
    std::vector<uint32_t> out(w * h);
    cineraw::ComputeFocusPeaking(y.data(), w, w, h, 20, 0xFF4FD5FFu, out.data(), w);
    int left = 0, right = 0;
    for (int r = 0; r < h; ++r)
        for (int c = 0; c < w; ++c) if (out[r * w + c]) (c < half ? left : right)++;
    std::printf("  sharp marks %d, blurred marks %d\n", left, right);
    CHECK(left > 200, "sharp texture not marked (%d)", left);
    CHECK(right * 5 < left, "blurred texture marked too much (%d vs %d)", right, left);
}

// ------------------------------------------------------------- pixel order
// An ARGB_8888 / RGBA_8888 bitmap stores bytes R,G,B,A. Writing 0xAARRGGBB as a
// uint32 puts B in the first byte, so red and blue swapped on device.
static void TestPixelOrder() {
    const uint32_t red = cineraw::ArgbToBitmapPixel(0xFFFF1744u);  // R=FF G=17 B=44
    const uint8_t* bytes = reinterpret_cast<const uint8_t*>(&red);
    // Little-endian Android: bytes[0]=R, [1]=G, [2]=B, [3]=A.
    CHECK(bytes[0] == 0xFF && bytes[1] == 0x17 && bytes[2] == 0x44 && bytes[3] == 0xFF,
          "pixel bytes %02x %02x %02x %02x", bytes[0], bytes[1], bytes[2], bytes[3]);
    CHECK(cineraw::ArgbToBitmapPixel(cineraw::ArgbToBitmapPixel(0x80123456u)) == 0x80123456u,
          "conversion must be an involution");
}

// ---------------------------------------------------------------- white balance
// UI convention: lower Kelvin = warmer picture. Warm must raise red and lower blue
// gain (the compensation is cool), so the output is warm, not green.
static void TestWbWarmIsWarm() {
    float warm[4], neutral[4], cool[4];
    cineraw::KelvinToGains(2500.0f, warm);
    cineraw::KelvinToGains(6500.0f, neutral);
    cineraw::KelvinToGains(10000.0f, cool);
    CHECK(warm[0] > 1.0f && warm[3] < 1.0f, "warm gains R=%.3f B=%.3f", warm[0], warm[3]);
    CHECK(cool[0] < 1.0f && cool[3] > 1.0f, "cool gains R=%.3f B=%.3f", cool[0], cool[3]);
    CHECK(std::abs(neutral[0] - 1.0f) < 1e-3f && std::abs(neutral[3] - 1.0f) < 1e-3f,
          "6500K should be neutral, got R=%.3f B=%.3f", neutral[0], neutral[3]);
    CHECK(warm[1] == 1.0f && warm[2] == 1.0f, "green gains must stay at 1");
}

// ------------------------------------------------------------ colour pipeline
// Thumbnail colour must follow the capture's white balance and colour matrix.
static void TestColorPipeline() {
    // Identity leaves the sample unchanged.
    float r = 0.2f, g = 0.4f, b = 0.6f;
    cineraw::ColorPipeline id;
    cineraw::ApplyColorPipeline(id, r, g, b);
    CHECK(std::abs(r - 0.2f) < 1e-6f && std::abs(g - 0.4f) < 1e-6f && std::abs(b - 0.6f) < 1e-6f,
          "identity changed the sample");

    // A neutral grey under a warm (red-heavy) capture: gains R=1.5, B=0.7 bring it back to neutral.
    cineraw::ColorPipeline wb;
    wb.gain_r = 1.5f;
    wb.gain_b = 0.7f;
    r = 0.2f; g = 0.2f; b = 0.2f * 1.0f / 0.7f;  // blue reads high on this sensor
    cineraw::ApplyColorPipeline(wb, r, g, b);
    CHECK(std::abs(r - 0.3f) < 1e-5f && std::abs(g - 0.2f) < 1e-5f && std::abs(b - 0.2f) < 1e-5f,
          "white balance gains: got %.4f %.4f %.4f", r, g, b);

    // Matrix is row-major: out[0] = m0*r + m1*g + m2*b.
    cineraw::ColorPipeline mx;
    mx.ccm[0] = 0.0f; mx.ccm[1] = 1.0f; mx.ccm[2] = 0.0f;   // out R = in G
    mx.ccm[3] = 1.0f; mx.ccm[4] = 0.0f; mx.ccm[5] = 0.0f;   // out G = in R
    mx.ccm[6] = 0.0f; mx.ccm[7] = 0.0f; mx.ccm[8] = 1.0f;
    r = 0.1f; g = 0.5f; b = 0.25f;
    cineraw::ApplyColorPipeline(mx, r, g, b);
    CHECK(std::abs(r - 0.5f) < 1e-6f && std::abs(g - 0.1f) < 1e-6f && std::abs(b - 0.25f) < 1e-6f,
          "matrix order: got %.3f %.3f %.3f", r, g, b);

    // Clamping keeps output in range.
    cineraw::ColorPipeline hot;
    hot.gain_r = 4.0f;
    r = 0.9f; g = 0.1f; b = 0.1f;
    cineraw::ApplyColorPipeline(hot, r, g, b);
    CHECK(r == 1.0f, "highlight must clamp to 1, got %.3f", r);
}

// ---------------------------------------------------------------- zebra
static void TestZebraThresholdAndStripes() {
    const int w = 32, h = 4, stride = 32;
    std::vector<uint8_t> y(stride * h);
    // Left half below the threshold, right half at/above it.
    for (int r = 0; r < h; ++r)
        for (int x = 0; x < w; ++x) y[r * stride + x] = x < 16 ? 100 : 242;
    std::vector<uint32_t> out(w * h, 0xDEADBEEFu);
    cineraw::ComputeZebra(y.data(), stride, w, h, 242, 0xFFAABBCCu, out.data(), w);

    int transparent_left = 0, stripes_right = 0, transparent_right = 0;
    for (int r = 0; r < h; ++r)
        for (int x = 0; x < w; ++x) {
            uint32_t p = out[r * w + x];
            if (x < 16) {
                if (p == 0u) ++transparent_left;
            } else {
                if (p == 0xFFAABBCCu) ++stripes_right;
                if (p == 0u) ++transparent_right;
            }
        }
    CHECK(transparent_left == w / 2 * h, "below-threshold pixels must be transparent");
    CHECK(stripes_right > 0 && transparent_right > 0, "above threshold must alternate stripes");
    CHECK(stripes_right + transparent_right == w / 2 * h, "every pixel is stripe or clear");
    // Bands are 8 px wide: on row 0, x=16 sits in a clear band and x=24 in a stripe.
    CHECK(out[16] == 0u && out[24] == 0xFFAABBCCu, "bands must alternate every 8 px");
}

static void TestZebraNoFalseMarksOnDarkFrame() {
    const int w = 64, h = 8;
    std::vector<uint8_t> y(w * h, 30);
    std::vector<uint32_t> out(w * h, 1u);
    cineraw::ComputeZebra(y.data(), w, w, h, 242, 0xFFFFFFFFu, out.data(), w);
    bool all_clear = true;
    for (uint32_t p : out) all_clear = all_clear && p == 0u;
    CHECK(all_clear, "a dark frame must produce no zebra");
}

int main() {
    TestHistogramColour();
    TestHistogramClipping();
    TestPeakingEdge();
    TestPixelOrder();
    TestWbWarmIsWarm();
    TestColorPipeline();
    TestZebraThresholdAndStripes();
    TestZebraNoFalseMarksOnDarkFrame();
    TestPeakingRampAndNoise();
    TestPeakingBuffersReusedAcrossSizes();
    TestPeakingSharpVsBlurred();
    if (g_failures == 0) std::printf("all native checks passed\n");
    return g_failures == 0 ? 0 : 1;
}
