#include "focus_peaking.h"

#include <cstddef>
#include <cstring>

#include "neon_util.h"

namespace cineraw {

void ComputeFocusPeaking(const uint8_t* y, int y_row_stride,
                         int width, int height, int threshold,
                         uint32_t color, uint32_t* out, int out_stride) {
    if (!y || !out || width < 3 || height < 3) {
        if (out && width > 0 && height > 0) {
            for (int row = 0; row < height; ++row) {
                std::memset(out + static_cast<ptrdiff_t>(row) * out_stride, 0,
                            static_cast<size_t>(width) * sizeof(uint32_t));
            }
        }
        return;
    }

    // Everything transparent first (borders stay transparent).
    for (int row = 0; row < height; ++row) {
        std::memset(out + static_cast<ptrdiff_t>(row) * out_stride, 0,
                    static_cast<size_t>(width) * sizeof(uint32_t));
    }

    const uint8_t thr = static_cast<uint8_t>(threshold < 0 ? 0
                                             : (threshold > 255 ? 255 : threshold));

    for (int row = 1; row < height - 1; ++row) {
        const uint8_t* prev = y + static_cast<ptrdiff_t>(row - 1) * y_row_stride;
        const uint8_t* cur = y + static_cast<ptrdiff_t>(row) * y_row_stride;
        const uint8_t* next = y + static_cast<ptrdiff_t>(row + 1) * y_row_stride;
        uint32_t* out_row = out + static_cast<ptrdiff_t>(row) * out_stride;

        int x = 1;
#if CINERAW_NEON
        // 16 pixels at a time; loads are offset so every lane has left/right
        // neighbours (loop stops 1 pixel before the right border).
        for (; x + 16 <= width - 1; x += 16) {
            uint8x16_t left = vld1q_u8(cur + x - 1);
            uint8x16_t right = vld1q_u8(cur + x + 1);
            uint8x16_t up = vld1q_u8(prev + x);
            uint8x16_t down = vld1q_u8(next + x);

            uint8x16_t gx = vabdq_u8(right, left);
            uint8x16_t gy = vabdq_u8(down, up);
            uint8x16_t mag = vqaddq_u8(gx, gy);  // saturating add

            uint8x16_t ge = vcgeq_u8(mag, vdupq_n_u8(thr));  // 0xFF where >= thr
            uint8_t m[16];
            vst1q_u8(m, ge);
            for (int i = 0; i < 16; i += 4) {
                uint32_t word;
                std::memcpy(&word, m + i, 4);
                out_row[x + i] = (word == 0xFFFFFFFFu) ? color : 0u;
            }
        }
#endif
        for (; x < width - 1; ++x) {
            const int gx = cur[x + 1] > cur[x - 1]
                               ? cur[x + 1] - cur[x - 1]
                               : cur[x - 1] - cur[x + 1];
            const int gy = next[x] > prev[x] ? next[x] - prev[x] : prev[x] - next[x];
            out_row[x] = (gx + gy) >= thr ? color : 0u;
        }
    }
}

}  // namespace cineraw
