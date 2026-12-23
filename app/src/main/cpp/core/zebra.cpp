#include "zebra.h"

#include <algorithm>
#include <cstddef>

namespace cineraw {

void ComputeZebra(const uint8_t* y, int y_row_stride, int width, int height,
                  int threshold, uint32_t color, uint32_t* out, int out_stride) {
    if (y == nullptr || out == nullptr || width <= 0 || height <= 0) return;
    const auto thr = static_cast<uint8_t>(std::clamp(threshold, 0, 255));
    for (int row = 0; row < height; ++row) {
        const uint8_t* src = y + static_cast<std::ptrdiff_t>(row) * y_row_stride;
        uint32_t* dst = out + static_cast<std::ptrdiff_t>(row) * out_stride;
        for (int x = 0; x < width; ++x) {
            // Diagonal bands: (x + row) / 8 alternates, which gives the classic zebra look.
            const bool stripe = ((x + row) >> 3) & 1;
            dst[x] = (src[x] >= thr && stripe) ? color : 0u;
        }
    }
}

}  // namespace cineraw
