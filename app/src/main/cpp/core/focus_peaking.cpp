#include "focus_peaking.h"

#include <algorithm>
#include <cstddef>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace cineraw {
namespace {

// Smallest accepted edge strength, |gx|+|gy| on the smoothed image (a step of
// about 12 grey levels). Below this the frame is treated as noise.
constexpr int kMinEdgeMagnitude = 48;
constexpr int kMagnitudeBins = 2048;   // |gx|+|gy| <= 4*255*2 = 2040

// Scratch memory reused across frames (analysis runs on one thread).
struct Scratch {
    std::vector<uint8_t> smooth;   // w*h
    std::vector<uint16_t> mag;     // w*h
    std::vector<uint8_t> dir;      // w*h, 0=horiz 1='/' 2=vert 3='\'
    std::vector<uint16_t> tmp;     // w*h, horizontal pass
    std::vector<int32_t> hist;     // kMagnitudeBins
};

Scratch& GetScratch(size_t pixels) {
    thread_local Scratch s;
    if (s.smooth.size() < pixels) {
        s.smooth.resize(pixels);
        s.mag.resize(pixels);
        s.dir.resize(pixels);
        s.tmp.resize(pixels);
    }
    if (s.hist.size() != kMagnitudeBins) s.hist.assign(kMagnitudeBins, 0);
    return s;
}

}  // namespace

void ComputeFocusPeaking(const uint8_t* y, int y_row_stride,
                         int width, int height, int keep_permille,
                         uint32_t color, uint32_t* out, int out_stride) {
    if (!out || width <= 0 || height <= 0) return;

    // Clear the whole output first (border stays transparent).
    for (int row = 0; row < height; ++row) {
        std::memset(out + static_cast<ptrdiff_t>(row) * out_stride, 0,
                    sizeof(uint32_t) * static_cast<size_t>(width));
    }
    if (!y || width < 3 || height < 3) return;

    const int keep = std::clamp(keep_permille, 1, 500);
    const size_t npix = static_cast<size_t>(width) * height;
    Scratch& s = GetScratch(npix);
    uint8_t* __restrict smooth = s.smooth.data();
    uint16_t* __restrict mag = s.mag.data();
    uint8_t* __restrict dir = s.dir.data();

    // ---- 1+2. 3x3 binomial smoothing (separable [1 2 1], rounded) ----------
    // Horizontal pass reads the source plane directly into `tmp`; the vertical
    // pass writes the packed smoothed image back into `smooth`. Sums stay exact
    // (weights total 16) before the rounding shift.
    {
        uint16_t* tmp = s.tmp.data();
        for (int row = 0; row < height; ++row) {
            const uint8_t* src = y + static_cast<ptrdiff_t>(row) * y_row_stride;
            uint16_t* dst = tmp + static_cast<size_t>(row) * width;
            // Replicated borders: left neighbour of x=0 is x=0 itself.
            dst[0] = static_cast<uint16_t>(3u * src[0] + src[1]);
            dst[width - 1] = static_cast<uint16_t>(3u * src[width - 1] + src[width - 2]);
            for (int x = 1; x < width - 1; ++x) {
                dst[x] = static_cast<uint16_t>(src[x - 1] + 2u * src[x] + src[x + 1]);
            }
        }
        for (int row = 0; row < height; ++row) {
            const int up = row == 0 ? 0 : row - 1;
            const int down = row == height - 1 ? row : row + 1;
            const uint16_t* a = tmp + static_cast<size_t>(up) * width;
            const uint16_t* b = tmp + static_cast<size_t>(row) * width;
            const uint16_t* c = tmp + static_cast<size_t>(down) * width;
            uint8_t* dst = smooth + static_cast<size_t>(row) * width;
            for (int x = 0; x < width; ++x) {
                // Sum of 16 weights -> divide by 16 with rounding.
                dst[x] = static_cast<uint8_t>((a[x] + 2u * b[x] + c[x] + 8u) >> 4);
            }
        }
    }

    // ---- 3. Sobel gradients, magnitude, direction, magnitude histogram -----
    std::fill(s.hist.begin(), s.hist.end(), 0);
    int32_t* __restrict hist = s.hist.data();
    int32_t edge_count = 0;

    // Non-maximum suppression reads one ring of neighbours, so the magnitude
    // border (first/last row and column) must be zero, not stale from the last
    // frame.
    std::memset(mag, 0, sizeof(uint16_t) * static_cast<size_t>(width));
    std::memset(mag + static_cast<size_t>(height - 1) * width, 0,
                sizeof(uint16_t) * static_cast<size_t>(width));
    for (int row = 0; row < height; ++row) {
        mag[static_cast<size_t>(row) * width] = 0;
        mag[static_cast<size_t>(row) * width + width - 1] = 0;
    }

    for (int row = 1; row < height - 1; ++row) {
        const uint8_t* up = smooth + static_cast<size_t>(row - 1) * width;
        const uint8_t* cur = smooth + static_cast<size_t>(row) * width;
        const uint8_t* dn = smooth + static_cast<size_t>(row + 1) * width;
        uint16_t* mrow = mag + static_cast<size_t>(row) * width;
        uint8_t* drow = dir + static_cast<size_t>(row) * width;
        for (int x = 1; x < width - 1; ++x) {
            const int gx = (up[x + 1] + 2 * cur[x + 1] + dn[x + 1]) -
                           (up[x - 1] + 2 * cur[x - 1] + dn[x - 1]);
            const int gy = (dn[x - 1] + 2 * dn[x] + dn[x + 1]) -
                           (up[x - 1] + 2 * up[x] + up[x + 1]);
            const int ax = std::abs(gx);
            const int ay = std::abs(gy);
            const int m = ax + ay;
            mrow[x] = static_cast<uint16_t>(m);
            // Quantize the gradient direction to 4 neighbour pairs:
            // 0 = horizontal, 2 = vertical, 1 = '/', 3 = '\' (same sign of gx, gy).
            const uint8_t diag = static_cast<uint8_t>(((gx ^ gy) >= 0) ? 3 : 1);
            const uint8_t d = (2 * ay < ax) ? uint8_t{0}
                              : (2 * ax < ay) ? uint8_t{2}
                              : diag;
            drow[x] = d;
        }
    }

    // Percentile histogram on every other row and column (a quarter of the
    // pixels): the threshold only needs a quantile estimate. Kept as its own loop so the gradient loop above stays
    // free of scattered stores and can vectorize.
    for (int row = 1; row < height - 1; row += 2) {
        const uint16_t* mrow = mag + static_cast<size_t>(row) * width;
        for (int x = 1; x < width - 1; x += 2) {
            const int m = mrow[x];
            hist[m]++;
            edge_count += (m >= kMinEdgeMagnitude);
        }
    }

    // ---- 4. Adaptive threshold: keep the strongest `keep` permille ---------
    // The histogram holds every other row and column (1/4 of the pixels), so the
    // target count is scaled to match.
    const int32_t wanted = static_cast<int32_t>(
        std::max<int64_t>(1, static_cast<int64_t>(width - 2) * (height - 2) * keep / 4000));
    int threshold = kMinEdgeMagnitude;
    int32_t seen = 0;
    for (int m = kMagnitudeBins - 1; m >= kMinEdgeMagnitude; --m) {
        seen += hist[m];
        if (seen >= wanted) {
            threshold = std::max(threshold, m);
            break;
        }
    }
    if (edge_count == 0) return;

    // ---- 5. Non-maximum suppression + paint ---------------------------------
    for (int row = 1; row < height - 1; ++row) {
        const uint16_t* mrow = mag + static_cast<size_t>(row) * width;
        const uint8_t* drow = dir + static_cast<size_t>(row) * width;
        uint32_t* orow = out + static_cast<ptrdiff_t>(row) * out_stride;
        for (int x = 1; x < width - 1; ++x) {
            const int m = mrow[x];
            if (m < threshold) continue;

            int n1, n2;  // neighbours along the gradient
            switch (drow[x]) {
                case 0:  // horizontal gradient -> compare left/right
                    n1 = mrow[x - 1];
                    n2 = mrow[x + 1];
                    break;
                case 2:  // vertical gradient -> compare up/down
                    n1 = mrow[x - width];
                    n2 = mrow[x + width];
                    break;
                case 1:  // '/' diagonal -> up-right / down-left
                    n1 = mrow[x - width + 1];
                    n2 = mrow[x + width - 1];
                    break;
                default:  // '\' diagonal -> up-left / down-right
                    n1 = mrow[x - width - 1];
                    n2 = mrow[x + width + 1];
                    break;
            }
            // Strict on one side keeps exactly one pixel for plateaus.
            if (m < n1 || m <= n2) continue;

            orow[x] = color;
            orow[x + 1] = color;                       // thicken to ~2 px
            if (row + 1 < height - 1) {
                orow[x + out_stride] = color;
            }
        }
    }
}

}  // namespace cineraw
