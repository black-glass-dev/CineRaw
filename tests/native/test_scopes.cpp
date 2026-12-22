// Host tests for the scopes (waveform, RGB parade, vectorscope, false colour).
// Build (one line):
//   g++ -std=c++2b -O2 -Wall -Wextra -Werror -I app/src/main/cpp/core tests/native/test_scopes.cpp app/src/main/cpp/core/scopes.cpp -o /tmp/cineraw_scopes_tests
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <vector>

#include "scopes.h"

namespace {

int failures = 0;

void Check(bool ok, const char* what) {
    if (!ok) {
        std::printf("FAIL: %s\n", what);
        ++failures;
    }
}

inline uint8_t R(uint32_t px) { return static_cast<uint8_t>(px & 0xFF); }
inline uint8_t G(uint32_t px) { return static_cast<uint8_t>((px >> 8) & 0xFF); }
inline uint8_t B(uint32_t px) { return static_cast<uint8_t>((px >> 16) & 0xFF); }
inline uint8_t A(uint32_t px) { return static_cast<uint8_t>(px >> 24); }

// Builds a 4:2:0 frame from per-pixel callbacks.
struct Frame {
    int w, h;
    std::vector<uint8_t> y, u, v;
    Frame(int width, int height)
        : w(width), h(height), y(static_cast<size_t>(width) * height),
          u(static_cast<size_t>(width / 2) * (height / 2)), v(u.size()) {}
    cineraw::YuvPlanes planes() const {
        cineraw::YuvPlanes p;
        p.y = y.data();
        p.y_stride = w;
        p.u = u.data();
        p.u_stride = w / 2;
        p.u_pixel = 1;
        p.v = v.data();
        p.v_stride = w / 2;
        p.v_pixel = 1;
        p.width = w;
        p.height = h;
        return p;
    }
};

void TestWaveformLumaRow() {
    // Flat grey: Y = 128 everywhere. 128/255 of full scale -> the trace sits near 50 IRE.
    Frame f(64, 48);
    std::fill(f.y.begin(), f.y.end(), 128);
    std::fill(f.u.begin(), f.u.end(), 128);
    std::fill(f.v.begin(), f.v.end(), 128);
    const int W = 64, H = 64;
    std::vector<uint32_t> out(static_cast<size_t>(W) * H, 0);
    cineraw::ComputeWaveform(f.planes(), false, out.data(), W, H, W);

    const int row = (H - 1) - 128 * (H - 1) / 255;  // expected trace row
    const uint32_t px = out[static_cast<size_t>(row) * W + 10];
    Check(A(px) > 200, "waveform: trace is opaque at the grey level");
    Check(G(px) == 255 && R(px) == 0 && B(px) == 80, "waveform: green trace colour, RGBA byte order");

    // A row far from the trace (about 90 IRE) is graticule only (white, not green).
    const uint32_t far = out[static_cast<size_t>(10) * W + 10];
    Check(!(G(far) == 255 && R(far) == 0), "waveform: no trace away from the level");
}

void TestWaveformColumns() {
    // Left half black, right half white: black at the bottom-left, white at the top-right.
    Frame f(64, 48);
    for (int yy = 0; yy < f.h; ++yy) {
        for (int xx = 0; xx < f.w; ++xx) f.y[static_cast<size_t>(yy) * f.w + xx] = xx < 32 ? 0 : 255;
    }
    std::fill(f.u.begin(), f.u.end(), 128);
    std::fill(f.v.begin(), f.v.end(), 128);
    const int W = 64, H = 64;
    std::vector<uint32_t> out(static_cast<size_t>(W) * H, 0);
    cineraw::ComputeWaveform(f.planes(), false, out.data(), W, H, W);
    const uint32_t bottomLeft = out[static_cast<size_t>(H - 1) * W + 6];  // even columns are sampled
    const uint32_t topRight = out[0 * W + 60];
    Check(G(bottomLeft) == 255 && A(bottomLeft) > 200, "waveform: black sits at 0 IRE (bottom)");
    Check(G(topRight) == 255 && A(topRight) > 200, "waveform: white sits at 100 IRE (top)");
}

void TestParade() {
    // Pure neutral grey: R, G and B panels all show the same level.
    Frame f(64, 48);
    std::fill(f.y.begin(), f.y.end(), 128);
    std::fill(f.u.begin(), f.u.end(), 128);
    std::fill(f.v.begin(), f.v.end(), 128);
    const int W = 66, H = 64;  // 3 panels of 22 columns
    std::vector<uint32_t> out(static_cast<size_t>(W) * H, 0);
    cineraw::ComputeWaveform(f.planes(), true, out.data(), W, H, W);
    const int row = (H - 1) - 128 * (H - 1) / 255;
    const uint32_t r = out[static_cast<size_t>(row) * W + 5];
    const uint32_t g = out[static_cast<size_t>(row) * W + 27];
    const uint32_t b = out[static_cast<size_t>(row) * W + 49];
    Check(R(r) == 255 && G(r) == 64, "parade: red panel colour");
    Check(G(g) == 255 && R(g) == 64, "parade: green panel colour");
    Check(B(b) == 255 && R(b) == 80, "parade: blue panel colour");
}

void TestVectorscopeCentre() {
    // Neutral chroma (Cb = Cr = 128): all density in the centre, the I-line drawn outward.
    Frame f(64, 48);
    std::fill(f.y.begin(), f.y.end(), 128);
    std::fill(f.u.begin(), f.u.end(), 128);
    std::fill(f.v.begin(), f.v.end(), 128);
    const int S = 64;
    std::vector<uint32_t> out(static_cast<size_t>(S) * S, 0);
    cineraw::ComputeVectorscope(f.planes(), out.data(), S, S);
    const float c = (S - 1) * 0.5f;
    const uint32_t centre = out[static_cast<size_t>(std::lround(c)) * S + std::lround(c)];
    Check(A(centre) > 200 && G(centre) == 255, "vectorscope: neutral chroma at the centre");

    // Skin I-line: a point 0.25 S along 123 degrees from the centre (screen y grows downward).
    const float ang = 123.0f * 3.14159265f / 180.0f;
    const int ix = static_cast<int>(std::lround(c + 0.25f * S * std::cos(ang)));
    const int iy = static_cast<int>(std::lround(c - 0.25f * S * std::sin(ang)));
    const uint32_t line = out[static_cast<size_t>(iy) * S + ix];
    Check(R(line) == 255 && G(line) == 190 && B(line) == 60, "vectorscope: skin I-line colour");
}

void TestVectorscopeOffCentre() {
    // Pure red chroma (Cr high): density must land above the centre (smaller y).
    Frame f(64, 48);
    std::fill(f.y.begin(), f.y.end(), 128);
    std::fill(f.u.begin(), f.u.end(), 128);
    std::fill(f.v.begin(), f.v.end(), 220);
    const int S = 64;
    std::vector<uint32_t> out(static_cast<size_t>(S) * S, 0);
    cineraw::ComputeVectorscope(f.planes(), out.data(), S, S);
    const float c = (S - 1) * 0.5f;
    const int cx = static_cast<int>(std::lround(c));
    const int trace_y = static_cast<int>(std::lround(c - (220 - 128) / 255.0f * 0.9f * S));
    const uint32_t px = out[static_cast<size_t>(trace_y) * S + cx];
    Check(A(px) > 200 && G(px) == 255 && R(px) == 40, "vectorscope: high Cr plots above the centre");
}

void TestFalseColour() {
    Frame f(4, 1);
    const uint8_t levels[4] = {255, 102, 140, 128};
    for (int i = 0; i < 4; ++i) f.y[i] = levels[i];
    std::vector<uint32_t> out(4, 0);
    cineraw::ComputeFalseColor(f.y.data(), 4, 4, 1, out.data(), 4);
    Check(R(out[0]) == 255 && G(out[0]) == 20 && B(out[0]) == 20, "false colour: 100 IRE is red");
    Check(R(out[1]) == 0 && G(out[1]) == 200 && B(out[1]) == 60, "false colour: 40 IRE is green");
    Check(R(out[2]) == 255 && G(out[2]) == 110 && B(out[2]) == 200, "false colour: 55 IRE is pink");
    Check(R(out[3]) == 128 && G(out[3]) == 128 && B(out[3]) == 128 && A(out[3]) == 255,
          "false colour: 50 IRE stays grey and opaque");

    Frame g(2, 1);
    g.y[0] = 0;
    g.y[1] = 8;  // 3.1 IRE: the blue band (Y=5 is 2.0 IRE, purple)
    std::vector<uint32_t> out2(2, 0);
    cineraw::ComputeFalseColor(g.y.data(), 2, 2, 1, out2.data(), 2);
    Check(R(out2[0]) == 120 && B(out2[0]) == 255, "false colour: black is purple");
    Check(R(out2[1]) == 0 && B(out2[1]) == 255 && G(out2[1]) == 80, "false colour: 3 IRE is blue band");
}

}  // namespace

int main() {
    TestWaveformLumaRow();
    TestWaveformColumns();
    TestParade();
    TestVectorscopeCentre();
    TestVectorscopeOffCentre();
    TestFalseColour();
    if (failures == 0) {
        std::printf("ALL SCOPE TESTS PASSED\n");
        return 0;
    }
    std::printf("%d scope test(s) failed\n", failures);
    return 1;
}
