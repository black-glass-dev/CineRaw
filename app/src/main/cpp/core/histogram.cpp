#include "histogram.h"

#include <cstddef>
#include <cstring>

#include "neon_util.h"

namespace cineraw {
namespace {

inline uint8_t ClampU8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

// Approximate BT.601: coefficients scaled by 16 (good enough for a histogram).
inline void YuvToRgbScalar(uint8_t yv, uint8_t uv, uint8_t vv,
                           uint8_t& r, uint8_t& g, uint8_t& b) {
    const int c = static_cast<int>(yv);
    const int u = static_cast<int>(uv) - 128;
    const int v = static_cast<int>(vv) - 128;
    r = ClampU8(c + ((v * 22) >> 4));
    g = ClampU8(c - ((u * 6) >> 4) - ((v * 11) >> 4));
    b = ClampU8(c + ((u * 28) >> 4));
}

}  // namespace

void ComputeHistogram(const uint8_t* y, int y_row_stride,
                      const uint8_t* u, int u_row_stride, int u_pixel_stride,
                      const uint8_t* v, int v_row_stride, int v_pixel_stride,
                      int width, int height, int32_t* out) {
    std::memset(out, 0, sizeof(int32_t) * 1024);
    if (!y || !u || !v || width <= 0 || height <= 0) return;

    int32_t* luma = out;
    int32_t* rh = out + 256;
    int32_t* gh = out + 512;
    int32_t* bh = out + 768;

    // ---- luma histogram: every pixel --------------------------------------
    for (int row = 0; row < height; ++row) {
        const uint8_t* line = y + static_cast<ptrdiff_t>(row) * y_row_stride;
        int x = 0;
        for (; x + 8 <= width; x += 8) {
            // NEON loads are cheap even though bins are counted scalar-side;
            // the real NEON win is the RGB conversion below.
            uint8x8_t px = vld1_u8(line + x);
            uint8_t tmp[8];
            vst1_u8(tmp, px);
            for (int i = 0; i < 8; ++i) luma[tmp[i]]++;
        }
        for (; x < width; ++x) luma[line[x]]++;
    }

    // ---- RGB histogram: every other pixel, NEON conversion ----------------
    for (int row = 0; row < height; row += 2) {
        const uint8_t* yline = y + static_cast<ptrdiff_t>(row) * y_row_stride;
        const uint8_t* uline = u + static_cast<ptrdiff_t>(row >> 1) * u_row_stride;
        const uint8_t* vline = v + static_cast<ptrdiff_t>(row >> 1) * v_row_stride;

        int x = 0;
#if CINERAW_NEON
        for (; x + 8 <= width; x += 8) {
            uint8x8_t y8 = vld1_u8(yline + x);

            uint8_t ubuf[8], vbuf[8];
            for (int i = 0; i < 8; ++i) {
                ubuf[i] = uline[(x + i) * u_pixel_stride];
                vbuf[i] = vline[(x + i) * v_pixel_stride];
            }
            uint8x8_t u8 = vld1_u8(ubuf);
            uint8x8_t v8 = vld1_u8(vbuf);

            int16x8_t ys = vreinterpretq_s16_u16(vmovl_u8(y8));
            int16x8_t us = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(u8)),
                                     vdupq_n_s16(128));
            int16x8_t vs = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(v8)),
                                     vdupq_n_s16(128));

            // r = y + 1.402*v ; g = y - 0.344*u - 0.714*v ; b = y + 1.772*u
            // (x16 fixed point, then >> 4)
            int16x8_t r = vaddq_s16(ys, vshrq_n_s16(vmulq_n_s16(vs, 22), 4));
            int16x8_t g = vsubq_s16(
                vsubq_s16(ys, vshrq_n_s16(vmulq_n_s16(us, 6), 4)),
                vshrq_n_s16(vmulq_n_s16(vs, 11), 4));
            int16x8_t b = vaddq_s16(ys, vshrq_n_s16(vmulq_n_s16(us, 28), 4));

            // Saturating narrow s16 -> u8 (clamps to [0,255]).
            uint8x8_t rb = vqmovun_s16(r);
            uint8x8_t gb = vqmovun_s16(g);
            uint8x8_t bb = vqmovun_s16(b);

            uint8_t rt[8], gt[8], bt[8];
            vst1_u8(rt, rb);
            vst1_u8(gt, gb);
            vst1_u8(bt, bb);
            for (int i = 0; i < 8; ++i) {
                rh[rt[i]]++;
                gh[gt[i]]++;
                bh[bt[i]]++;
            }
        }
#endif
        for (; x < width; x += 2) {
            const int uo = x * u_pixel_stride;
            const int vo = x * v_pixel_stride;
            uint8_t r, g, b;
            YuvToRgbScalar(yline[x], uline[uo], vline[vo], r, g, b);
            rh[r]++;
            gh[g]++;
            bh[b]++;
        }
    }
}

}  // namespace cineraw
