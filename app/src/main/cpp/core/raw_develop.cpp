#include "raw_develop.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstring>
#include <thread>

namespace cineraw {
namespace {

// CFA colour index by (row & 1, col & 1): 0=R, 1=G, 2=B. Same table as raw_thumbnail.cpp.
constexpr uint8_t kCfa[4][2][2] = {
    {{0, 1}, {1, 2}},  // RGGB
    {{1, 0}, {2, 1}},  // GRBG
    {{1, 2}, {0, 1}},  // GBRG
    {{2, 1}, {1, 0}},  // BGGR
};

/**
 * Index into [0, n) by mirror reflection about the edge pixels. Reflection keeps the
 * Bayer parity (-1 maps to 1, n maps to n - 2), so the colour of a site never changes.
 */
inline int Mirror(int i, int n) {
    if (i < 0) i = -i;
    if (i >= n) i = 2 * (n - 1) - i;
    return std::clamp(i, 0, n - 1);
}

/** Linear 0..1 to sRGB 8-bit, indexed by a 16-bit linear code. */
const std::array<uint8_t, 65536>& SrgbLut() {
    static const std::array<uint8_t, 65536> lut = [] {
        std::array<uint8_t, 65536> t{};
        for (int i = 0; i < 65536; ++i) {
            const double l = i / 65535.0;
            const double s = l <= 0.0031308 ? 12.92 * l : 1.055 * std::pow(l, 1.0 / 2.4) - 0.055;
            t[static_cast<size_t>(i)] =
                static_cast<uint8_t>(std::clamp(static_cast<int>(s * 255.0 + 0.5), 0, 255));
        }
        return t;
    }();
    return lut;
}

inline uint8_t SrgbByte(float v) {
    const int code = static_cast<int>(std::clamp(v, 0.0f, 1.0f) * 65535.0f + 0.5f);
    return SrgbLut()[static_cast<size_t>(std::clamp(code, 0, 65535))];
}

inline uint8_t ClampByte(float v) {
    return static_cast<uint8_t>(std::clamp(static_cast<int>(v + 0.5f), 0, 255));
}

/** Runs fn(begin, end) over [0, rows) on up to 4 threads. */
template <class Fn>
void ParallelRows(int rows, Fn&& fn) {
    if (rows <= 0) return;
    unsigned n = std::thread::hardware_concurrency();
    n = std::clamp<unsigned>(n == 0 ? 1u : n, 1u, 4u);
    n = std::min<unsigned>(n, static_cast<unsigned>(rows));
    if (n <= 1) {
        fn(0, rows);
        return;
    }
    const int chunk = (rows + static_cast<int>(n) - 1) / static_cast<int>(n);
    std::vector<std::thread> workers;
    workers.reserve(n);
    for (unsigned t = 0; t < n; ++t) {
        const int begin = static_cast<int>(t) * chunk;
        const int end = std::min(begin + chunk, rows);
        if (begin >= end) break;
        workers.emplace_back([&fn, begin, end] { fn(begin, end); });
    }
    for (auto& w : workers) w.join();
}

/** Normalised linear Bayer samples and the per-pixel demosaic. */
class Mosaic {
public:
    explicit Mosaic(const DevelopParams& p) : p_(p) {
        for (int k = 0; k < 4; ++k) {
            black_[k] = static_cast<float>(p.black[k]);
            inv_[k] = 1.0f / static_cast<float>(std::max(1, p.white - p.black[k]));
        }
    }

    int Colour(int x, int y) const { return kCfa[p_.cfa][y & 1][x & 1]; }

    /** Black-subtracted, white-scaled sample 0..1 at a mirrored sensor position. */
    float S(int x, int y) const {
        x = Mirror(x, p_.width);
        y = Mirror(y, p_.height);
        const int k = (x & 1) + 2 * (y & 1);
        const uint8_t* ptr = p_.raw + static_cast<std::ptrdiff_t>(y) * p_.row_stride +
                             static_cast<std::ptrdiff_t>(x) * p_.pixel_stride;
        uint16_t v = 0;
        std::memcpy(&v, ptr, sizeof v);
        return std::clamp((static_cast<float>(v) - black_[k]) * inv_[k], 0.0f, 1.0f);
    }

    /**
     * Green at any site. Known at green sites. Elsewhere the gradient-corrected horizontal
     * and vertical estimates are blended by the smaller local gradient, so edges are not
     * averaged across.
     */
    float Green(int x, int y) const {
        if (Colour(x, y) == 1) return S(x, y);
        const float c = S(x, y);
        const float wl = S(x - 1, y), wr = S(x + 1, y);
        const float wll = S(x - 2, y), wrr = S(x + 2, y);
        const float tu = S(x, y - 1), td = S(x, y + 1);
        const float tuu = S(x, y - 2), tdd = S(x, y + 2);
        const float lap_h = 2.0f * c - wll - wrr;
        const float lap_v = 2.0f * c - tuu - tdd;
        const float gh = 0.5f * (wl + wr) + 0.25f * lap_h;
        const float gv = 0.5f * (tu + td) + 0.25f * lap_v;
        const float dh = std::fabs(wl - wr) + std::fabs(lap_h);
        const float dv = std::fabs(tu - td) + std::fabs(lap_v);
        float g;
        if (dh < dv) {
            g = gh;
        } else if (dv < dh) {
            g = gv;
        } else {
            g = 0.5f * (gh + gv);
        }
        return std::clamp(g, 0.0f, 1.0f);
    }

    /** Red = green + interpolated (red - green) from neighbouring red sites. */
    float Red(int x, int y) const {
        const int c = Colour(x, y);
        if (c == 0) return S(x, y);
        const float g = Green(x, y);
        float d;
        if (c == 1) {
            if (Colour(x - 1, y) == 0) {
                d = 0.5f * ((S(x - 1, y) - Green(x - 1, y)) + (S(x + 1, y) - Green(x + 1, y)));
            } else {
                d = 0.5f * ((S(x, y - 1) - Green(x, y - 1)) + (S(x, y + 1) - Green(x, y + 1)));
            }
        } else {
            d = 0.25f * ((S(x - 1, y - 1) - Green(x - 1, y - 1)) +
                         (S(x + 1, y - 1) - Green(x + 1, y - 1)) +
                         (S(x - 1, y + 1) - Green(x - 1, y + 1)) +
                         (S(x + 1, y + 1) - Green(x + 1, y + 1)));
        }
        return std::clamp(g + d, 0.0f, 1.0f);
    }

    /** Blue = green + interpolated (blue - green) from neighbouring blue sites. */
    float Blue(int x, int y) const {
        const int c = Colour(x, y);
        if (c == 2) return S(x, y);
        const float g = Green(x, y);
        float d;
        if (c == 1) {
            if (Colour(x - 1, y) == 2) {
                d = 0.5f * ((S(x - 1, y) - Green(x - 1, y)) + (S(x + 1, y) - Green(x + 1, y)));
            } else {
                d = 0.5f * ((S(x, y - 1) - Green(x, y - 1)) + (S(x, y + 1) - Green(x, y + 1)));
            }
        } else {
            d = 0.25f * ((S(x - 1, y - 1) - Green(x - 1, y - 1)) +
                         (S(x + 1, y - 1) - Green(x + 1, y - 1)) +
                         (S(x - 1, y + 1) - Green(x - 1, y + 1)) +
                         (S(x + 1, y + 1) - Green(x + 1, y + 1)));
        }
        return std::clamp(g + d, 0.0f, 1.0f);
    }

private:
    const DevelopParams& p_;
    float black_[4] = {0, 0, 0, 0};
    float inv_[4] = {1, 1, 1, 1};
};

/** Spatial and range weights for the chroma bilateral. */
struct NrTables {
    float spatial[25];
    std::vector<float> luma;    // index dY + 255
    std::vector<float> chroma;  // index dCb^2 + dCr^2, up to 2 * 255^2

    NrTables(float sigma_c, float sigma_y) : luma(511), chroma(2 * 255 * 255 + 1) {
        const float sy = std::max(sigma_y, 1.0f);
        const float sc = std::max(sigma_c, 0.5f);
        const float ss = 1.5f;
        for (int dy = -2; dy <= 2; ++dy) {
            for (int dx = -2; dx <= 2; ++dx) {
                spatial[(dy + 2) * 5 + (dx + 2)] =
                    std::exp(-static_cast<float>(dx * dx + dy * dy) / (2.0f * ss * ss));
            }
        }
        for (int d = -255; d <= 255; ++d) {
            luma[static_cast<size_t>(d + 255)] =
                std::exp(-static_cast<float>(d * d) / (2.0f * sy * sy));
        }
        for (int d2 = 0; d2 < static_cast<int>(chroma.size()); ++d2) {
            chroma[static_cast<size_t>(d2)] =
                std::exp(-static_cast<float>(d2) / (2.0f * sc * sc));
        }
    }
};

void DenoiseRows(const uint8_t* src, uint8_t* dst, int w, int h, const NrTables& t,
                 int y0, int y1) {
    for (int y = y0; y < y1; ++y) {
        for (int x = 0; x < w; ++x) {
            const uint8_t* c = src + (static_cast<size_t>(y) * w + x) * 3;
            const int yc = c[0];
            const int cbc = c[1];
            const int crc = c[2];
            float acc_cb = 0.0f, acc_cr = 0.0f, wsum = 0.0f;
            for (int dy = -2; dy <= 2; ++dy) {
                const int yy = Mirror(y + dy, h);
                for (int dx = -2; dx <= 2; ++dx) {
                    const int xx = Mirror(x + dx, w);
                    const uint8_t* q = src + (static_cast<size_t>(yy) * w + xx) * 3;
                    const int dY = q[0] - yc;
                    const int dCb = q[1] - cbc;
                    const int dCr = q[2] - crc;
                    const float wgt = t.spatial[(dy + 2) * 5 + (dx + 2)] *
                                      t.luma[static_cast<size_t>(dY + 255)] *
                                      t.chroma[static_cast<size_t>(dCb * dCb + dCr * dCr)];
                    acc_cb += wgt * q[1];
                    acc_cr += wgt * q[2];
                    wsum += wgt;
                }
            }
            uint8_t* o = dst + (static_cast<size_t>(y) * w + x) * 3;
            o[0] = c[0];  // luma is never filtered
            o[1] = ClampByte(acc_cb / wsum);
            o[2] = ClampByte(acc_cr / wsum);
        }
    }
}

}  // namespace

void UprightSize(int rotation, int crop_w, int crop_h, int& out_w, int& out_h) {
    if (rotation == 90 || rotation == 270) {
        out_w = crop_h;
        out_h = crop_w;
    } else {
        out_w = crop_w;
        out_h = crop_h;
    }
}

void UprightToCrop(int rotation, int crop_w, int crop_h, int ux, int uy, int& sx, int& sy) {
    switch (rotation) {
        case 90:  // clockwise quarter turn: top-left of the crop lands top-right
            sx = uy;
            sy = crop_h - 1 - ux;
            break;
        case 180:
            sx = crop_w - 1 - ux;
            sy = crop_h - 1 - uy;
            break;
        case 270:  // counter-clockwise quarter turn: top-left lands bottom-left
            sx = crop_w - 1 - uy;
            sy = ux;
            break;
        default:
            sx = ux;
            sy = uy;
            break;
    }
}

void DemosaicLinear(const DevelopParams& p, int x, int y, float& r, float& g, float& b) {
    const Mosaic m(p);
    r = m.Red(x, y);
    g = m.Green(x, y);
    b = m.Blue(x, y);
}

bool DevelopUpright(const DevelopParams& p, YccImage& out) {
    if (p.raw == nullptr || p.width < 2 || p.height < 2) return false;
    if (p.row_stride <= 0 || p.pixel_stride < 2) return false;
    if (p.cfa < 0 || p.cfa > 3 || p.white <= 0) return false;
    if (p.rotation != 0 && p.rotation != 90 && p.rotation != 180 && p.rotation != 270) {
        return false;
    }

    // Even origin and size keep the Bayer phase, so each site keeps its colour.
    const int cx = std::clamp(p.crop_x & ~1, 0, p.width - 2);
    const int cy = std::clamp(p.crop_y & ~1, 0, p.height - 2);
    int cw = p.crop_w > 0 ? (p.crop_w & ~1) : ((p.width - cx) & ~1);
    int ch = p.crop_h > 0 ? (p.crop_h & ~1) : ((p.height - cy) & ~1);
    cw = std::min(cw, (p.width - cx) & ~1);
    ch = std::min(ch, (p.height - cy) & ~1);
    if (cw < 2 || ch < 2) return false;

    int uw = 0, uh = 0;
    UprightSize(p.rotation, cw, ch, uw, uh);
    out.width = uw;
    out.height = uh;
    out.data.assign(static_cast<size_t>(uw) * static_cast<size_t>(uh) * 3, 0);

    const Mosaic m(p);
    const ColorPipeline& cp = p.color;
    uint8_t* base = out.data.data();

    ParallelRows(uh, [&](int y0, int y1) {
        for (int uy = y0; uy < y1; ++uy) {
            uint8_t* dst = base + static_cast<size_t>(uy) * uw * 3;
            for (int ux = 0; ux < uw; ++ux) {
                int sx = 0, sy = 0;
                UprightToCrop(p.rotation, cw, ch, ux, uy, sx, sy);
                const int X = cx + sx;
                const int Y = cy + sy;
                float r = m.Red(X, Y);
                float g = m.Green(X, Y);
                float b = m.Blue(X, Y);
                ApplyColorPipeline(cp, r, g, b);
                const int R8 = SrgbByte(r);
                const int G8 = SrgbByte(g);
                const int B8 = SrgbByte(b);
                // JFIF full-range YCbCr from the sRGB-encoded values.
                const float fr = static_cast<float>(R8);
                const float fg = static_cast<float>(G8);
                const float fb = static_cast<float>(B8);
                uint8_t* o = dst + static_cast<size_t>(ux) * 3;
                o[0] = ClampByte(0.299f * fr + 0.587f * fg + 0.114f * fb);
                o[1] = ClampByte(128.0f - 0.168736f * fr - 0.331264f * fg + 0.5f * fb);
                o[2] = ClampByte(128.0f + 0.5f * fr - 0.418688f * fg - 0.081312f * fb);
            }
        }
    });

    DenoiseChromaInPlace(out, p.chroma_sigma, p.luma_guard);
    return true;
}

void DenoiseChromaInPlace(YccImage& img, float sigma_c, float luma_guard) {
    if (sigma_c <= 0.0f || img.width <= 0 || img.height <= 0) return;
    const int w = img.width;
    const int h = img.height;
    const NrTables tables(sigma_c, luma_guard);
    std::vector<uint8_t> dst(img.data.size());
    const uint8_t* src = img.data.data();
    uint8_t* out = dst.data();
    ParallelRows(h, [&](int y0, int y1) { DenoiseRows(src, out, w, h, tables, y0, y1); });
    img.data.swap(dst);
}

}  // namespace cineraw
