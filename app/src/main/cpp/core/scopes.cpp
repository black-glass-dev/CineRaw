#include "scopes.h"

#include <algorithm>
#include <cmath>
#include <vector>

namespace cineraw {
namespace {

// Bitmap pixel for RGBA_8888 (bytes R,G,B,A; read as little-endian uint32).
constexpr uint32_t Rgba(uint32_t r, uint32_t g, uint32_t b, uint32_t a = 255) {
    return r | (g << 8) | (b << 16) | (a << 24);
}

constexpr uint32_t AlphaOf(uint32_t px) { return px >> 24; }

inline int Clamp255(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

// Full-range JFIF YCbCr -> RGB, 8-bit.
inline void YuvToRgb(int y, int cb, int cr, int& r, int& g, int& b) {
    r = Clamp255(static_cast<int>(std::lround(y + 1.402f * (cr - 128))));
    g = Clamp255(static_cast<int>(std::lround(y - 0.344136f * (cb - 128) - 0.714136f * (cr - 128))));
    b = Clamp255(static_cast<int>(std::lround(y + 1.772f * (cb - 128))));
}

// Chroma sample for luma pixel (x, y) in 4:2:0.
inline int ChromaU(const YuvPlanes& p, int x, int y) {
    return p.u[static_cast<size_t>(y / 2) * p.u_stride + static_cast<size_t>(x / 2) * p.u_pixel];
}
inline int ChromaV(const YuvPlanes& p, int x, int y) {
    return p.v[static_cast<size_t>(y / 2) * p.v_stride + static_cast<size_t>(x / 2) * p.v_pixel];
}

void Clear(uint32_t* out, int w, int h, int stride) {
    for (int y = 0; y < h; ++y) {
        std::fill(out + static_cast<size_t>(y) * stride, out + static_cast<size_t>(y) * stride + w, 0u);
    }
}

// Writes `px` at (x, y) only where it is at least as opaque as what is there.
inline void Put(uint32_t* out, int stride, int x, int y, uint32_t px) {
    uint32_t& dst = out[static_cast<size_t>(y) * stride + x];
    if (AlphaOf(px) >= AlphaOf(dst)) dst = px;
}

}  // namespace

void ComputeWaveform(const YuvPlanes& p, bool parade, uint32_t* out, int W, int H, int stride) {
    if (out == nullptr || p.y == nullptr || p.width < 2 || p.height < 2) return;
    if (W < 8 || H < 8 || stride < W) return;
    if (parade && (p.u == nullptr || p.v == nullptr)) return;
    Clear(out, W, H, stride);

    // Graticule: 0 to 100 IRE every 10 (bottom is 0 IRE). 50 IRE and 0/100 are brighter.
    for (int k = 0; k <= 10; ++k) {
        const int row = (H - 1) - k * (H - 1) / 10;
        const uint32_t a = (k == 0 || k == 10) ? 150u : (k == 5 ? 90u : 45u);
        for (int x = 0; x < W; ++x) Put(out, stride, x, row, Rgba(255, 255, 255, a));
    }

    const int panels = parade ? 3 : 1;
    const int pw = W / panels;
    if (pw < 4) return;

    const size_t cells = static_cast<size_t>(panels) * pw * H;
    std::vector<uint32_t> counts(cells, 0);
    uint64_t samples = 0;
    const int step = 2;  // every other pixel: enough for a stable trace, a quarter of the work

    for (int y = 0; y < p.height; y += step) {
        const uint8_t* yrow = p.y + static_cast<size_t>(y) * p.y_stride;
        for (int x = 0; x < p.width; x += step) {
            const int Y = yrow[x];
            const int col = x * pw / p.width;
            if (!parade) {
                const int row = (H - 1) - Y * (H - 1) / 255;
                ++counts[static_cast<size_t>(col) * H + row];
            } else {
                int r = 0, g = 0, b = 0;
                YuvToRgb(Y, ChromaU(p, x, y), ChromaV(p, x, y), r, g, b);
                const int vals[3] = {r, g, b};
                for (int i = 0; i < 3; ++i) {
                    const int row = (H - 1) - vals[i] * (H - 1) / 255;
                    ++counts[(static_cast<size_t>(i) * pw + col) * H + row];
                }
            }
            ++samples;
        }
    }

    // Density -> opacity. `norm` is the typical count of one column's samples, so a flat
    // image saturates and a spread image stays faint.
    const uint64_t norm = std::max<uint64_t>(1, samples / static_cast<uint64_t>(pw));
    const uint32_t trace_luma = Rgba(0, 255, 80);
    const uint32_t trace_parade[3] = {Rgba(255, 64, 64), Rgba(64, 255, 64), Rgba(80, 140, 255)};

    for (int i = 0; i < panels; ++i) {
        const uint32_t colour = parade ? trace_parade[i] : trace_luma;
        for (int c = 0; c < pw; ++c) {
            for (int row = 0; row < H; ++row) {
                const uint32_t n = counts[(static_cast<size_t>(i) * pw + c) * H + row];
                if (n == 0) continue;
                uint32_t a = static_cast<uint32_t>(std::min<uint64_t>(255, uint64_t{n} * 2040u / norm));
                a = std::max<uint32_t>(a, 40u);
                Put(out, stride, i * pw + c, row, (colour & 0x00FFFFFFu) | (a << 24));
            }
        }
    }
}

void ComputeVectorscope(const YuvPlanes& p, uint32_t* out, int S, int stride) {
    if (out == nullptr || p.u == nullptr || p.v == nullptr || p.width < 2 || p.height < 2) return;
    if (S < 32 || stride < S) return;
    Clear(out, S, S, stride);

    const float c = (S - 1) * 0.5f;
    const float scale = 0.9f * S;  // normalised chroma +-0.5 maps to +-0.45 S (the 100 % circle)
    const float radius = 0.45f * S;
    std::vector<uint32_t> counts(static_cast<size_t>(S) * S, 0);
    uint64_t samples = 0;
    const int step = 2;

    for (int y = 0; y < p.height; y += step) {
        for (int x = 0; x < p.width; x += step) {
            const float u = (ChromaU(p, x, y) - 128) / 255.0f;
            const float v = (ChromaV(p, x, y) - 128) / 255.0f;
            const int ix = static_cast<int>(std::lround(c + u * scale));
            const int iy = static_cast<int>(std::lround(c - v * scale));
            if (ix >= 0 && ix < S && iy >= 0 && iy < S) {
                ++counts[static_cast<size_t>(iy) * S + ix];
            }
            ++samples;
        }
    }

    // Density trace, green like a broadcast vectorscope.
    const uint64_t norm = std::max<uint64_t>(1, samples / 64);
    for (int yy = 0; yy < S; ++yy) {
        for (int xx = 0; xx < S; ++xx) {
            const uint32_t n = counts[static_cast<size_t>(yy) * S + xx];
            if (n == 0) continue;
            const uint32_t a = std::max<uint32_t>(
                40u, static_cast<uint32_t>(std::min<uint64_t>(255, uint64_t{n} * 2040u / norm)));
            Put(out, stride, xx, yy, Rgba(40, 255, 90, a));
        }
    }

    // Graticule: 100 % and 75 % circles, axes.
    for (int step_deg = 0; step_deg < 720; ++step_deg) {
        const float t = step_deg * 0.5f * 3.14159265f / 180.0f;
        for (int k = 0; k < 2; ++k) {
            const float r = k == 0 ? radius : 0.75f * radius;
            const int x = static_cast<int>(std::lround(c + r * std::cos(t)));
            const int y = static_cast<int>(std::lround(c - r * std::sin(t)));
            if (x >= 0 && x < S && y >= 0 && y < S) Put(out, stride, x, y, Rgba(255, 255, 255, k == 0 ? 130u : 70u));
        }
    }
    for (int i = 0; i < S; ++i) {
        Put(out, stride, i, static_cast<int>(c), Rgba(255, 255, 255, 40));
        Put(out, stride, static_cast<int>(c), i, Rgba(255, 255, 255, 40));
    }

    // Rec.709 colour targets (R, G, B, Cy, Mg, Yl) at 75 % saturation, as small boxes.
    struct Target { float r, g, b; uint32_t colour; };
    const Target targets[6] = {
        {1, 0, 0, Rgba(255, 0, 0)}, {0, 1, 0, Rgba(0, 255, 0)}, {0, 0, 1, Rgba(0, 0, 255)},
        {0, 1, 1, Rgba(0, 255, 255)}, {1, 0, 1, Rgba(255, 0, 255)}, {1, 1, 0, Rgba(255, 255, 0)},
    };
    for (const Target& t : targets) {
        const float cb = -0.1146f * t.r - 0.3854f * t.g + 0.5f * t.b;
        const float cr = 0.5f * t.r - 0.4542f * t.g - 0.0458f * t.b;
        const int bx = static_cast<int>(std::lround(c + 0.75f * cb * scale));
        const int by = static_cast<int>(std::lround(c - 0.75f * cr * scale));
        // 5 x 5 outline around the target point.
        for (int d = -2; d <= 2; ++d) {
            Put(out, stride, bx + d, by - 2, t.colour);
            Put(out, stride, bx + d, by + 2, t.colour);
            Put(out, stride, bx - 2, by + d, t.colour);
            Put(out, stride, bx + 2, by + d, t.colour);
        }
    }

    // Skin-tone I-line at 123 degrees (atan2(Cr, Cb)), drawn from the centre to the 100 % circle.
    const float ang = 123.0f * 3.14159265f / 180.0f;
    const float dx = std::cos(ang), dy = -std::sin(ang);  // screen y grows downwards
    for (int i = 4; i <= static_cast<int>(radius); ++i) {  // starts clear of the density hub
        const int x = static_cast<int>(std::lround(c + i * dx));
        const int y = static_cast<int>(std::lround(c + i * dy));
        if (x >= 0 && x < S && y >= 0 && y < S) {
            out[static_cast<size_t>(y) * stride + x] = Rgba(255, 190, 60, 230);
        }
    }
}

void ComputeFalseColor(const uint8_t* y, int y_stride, int w, int h, uint32_t* out, int out_stride) {
    if (y == nullptr || out == nullptr || w <= 0 || h <= 0 || out_stride < w) return;

    // One colour per luma code: the bands depend on IRE only, so a table is exact.
    uint32_t table[256];
    for (int Y = 0; Y < 256; ++Y) {
        const float ire = Y * 100.0f / 255.0f;
        uint32_t px;
        if (ire < 2.5f) {
            px = Rgba(120, 0, 255);
        } else if (ire < 4.0f) {
            px = Rgba(0, 80, 255);
        } else if (ire >= 99.0f) {
            px = Rgba(255, 20, 20);
        } else if (ire >= 97.0f) {
            px = Rgba(255, 235, 0);
        } else if (ire >= 52.0f && ire <= 56.0f) {
            px = Rgba(255, 110, 200);
        } else if (ire >= 38.0f && ire <= 42.0f) {
            px = Rgba(0, 200, 60);
        } else {
            px = Rgba(static_cast<uint32_t>(Y), static_cast<uint32_t>(Y), static_cast<uint32_t>(Y));
        }
        table[Y] = px;
    }

    for (int row = 0; row < h; ++row) {
        const uint8_t* src = y + static_cast<size_t>(row) * y_stride;
        uint32_t* dst = out + static_cast<size_t>(row) * out_stride;
        for (int x = 0; x < w; ++x) dst[x] = table[src[x]];
    }
}

}  // namespace cineraw
