#include "raw_thumbnail.h"

#include "camera_look.h"
#include "color_pipeline.h"
#include "pixel_order.h"

#include <android/bitmap.h>

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <thread>
#include <vector>

namespace cineraw {
namespace {

// CFA colour index by (row & 1, col & 1): 0=R, 1=G, 2=B.
constexpr uint8_t kCfa[4][2][2] = {
    {{0, 1}, {1, 2}},  // RGGB: (0,0)R (0,1)Gr (1,0)Gb (1,1)B
    {{1, 0}, {2, 1}},  // GRBG: (0,0)Gr (0,1)R (1,0)B (1,1)Gb
    {{1, 2}, {0, 1}},  // GBRG: (0,0)Gb (0,1)B (1,0)R (1,1)Gr
    {{2, 1}, {1, 0}},  // BGGR: (0,0)B (0,1)Gb (1,0)Gr (1,1)R
};

/** Pure-native row range renderer — safe to call from worker threads. */
void RenderRows(uint32_t* out_base, int out_stride,
                const uint8_t* raw, int row_stride, int pixel_stride,
                int width, int height, int cfa, const int black[4], int white,
                const ColorPipeline& cp, const LookParams* look, float look_strength,
                int f, int out_w, int row_begin, int row_end) {
    const int green_black = (black[1] + black[2]) / 2;
    const int64_t denom = white > 0 ? white : 1023;

    for (int oy = row_begin; oy < row_end; ++oy) {
        const int y0 = oy * f;
        const int y1 = std::min(y0 + f, height);
        uint32_t* dst = out_base + static_cast<ptrdiff_t>(oy) * out_stride;

        for (int ox = 0; ox < out_w; ++ox) {
            const int x0 = ox * f;
            const int x1 = std::min(x0 + f, width);

            int64_t r_sum = 0, g_sum = 0, b_sum = 0;
            int64_t n_r = 0, n_g = 0, n_b = 0;

            for (int yy = y0; yy < y1; ++yy) {
                const uint8_t* row = raw + static_cast<ptrdiff_t>(yy) * row_stride;
                for (int xx = x0; xx < x1; ++xx) {
                    const uint16_t sample = *reinterpret_cast<const uint16_t*>(
                        row + static_cast<ptrdiff_t>(xx) * pixel_stride);
                    const int color = kCfa[cfa][yy & 1][xx & 1];
                    if (color == 0) {
                        int64_t v = static_cast<int64_t>(sample) - black[0];
                        if (v < 0) v = 0;
                        r_sum += v;
                        ++n_r;
                    } else if (color == 1) {
                        int64_t v = static_cast<int64_t>(sample) - green_black;
                        if (v < 0) v = 0;
                        g_sum += v;
                        ++n_g;
                    } else {
                        int64_t v = static_cast<int64_t>(sample) - black[3];
                        if (v < 0) v = 0;
                        b_sum += v;
                        ++n_b;
                    }
                }
            }

            // Linear 0..1 per channel, then white balance and colour matrix, then the same
            // sRGB encode and camera look as the saved JPEG, so the thumbnail matches it.
            const auto to_linear = [&](int64_t sum, int64_t n) -> float {
                if (n == 0) return 0.0f;
                return static_cast<float>(sum) / static_cast<float>(denom * n);
            };
            float lr = to_linear(r_sum, n_r);
            float lg = to_linear(g_sum, n_g);
            float lb = to_linear(b_sum, n_b);
            ApplyColorPipeline(cp, lr, lg, lb);
            float sr = SrgbEncode(lr);
            float sg = SrgbEncode(lg);
            float sb = SrgbEncode(lb);
            if (look != nullptr) ApplyLookSrgb(*look, look_strength, sr, sg, sb);

            const auto to_byte = [](float v) -> int {
                return std::clamp(static_cast<int>(v * 255.0f + 0.5f), 0, 255);
            };
            const int r = to_byte(sr);
            const int g = to_byte(sg);
            const int b = to_byte(sb);
            // Bitmap bytes are R,G,B,A; see pixel_order.h. Writing 0xAARRGGBB here
            // swapped red and blue in the last-capture thumbnail.
            dst[ox] = ArgbToBitmapPixel(0xFF000000u | (static_cast<uint32_t>(r) << 16) |
                                        (static_cast<uint32_t>(g) << 8) |
                                        static_cast<uint32_t>(b));
        }
    }
}

}  // namespace

void ThumbnailSize(int width, int height, int* out_w, int* out_h) {
    const int long_edge = width > height ? width : height;
    int f = (long_edge + 255) / 256;
    if (f < 2) f = 2;
    *out_w = (width + f - 1) / f;
    *out_h = (height + f - 1) / f;
}

bool RawToBitmap(JNIEnv* env, jobject bitmap,
                 const uint8_t* raw, int row_stride, int pixel_stride,
                 int width, int height, int cfa,
                 const int black[4], int white, const ColorPipeline& cp, int look,
                 int look_percent) {
    if (env == nullptr || bitmap == nullptr || raw == nullptr) return false;
    if (width <= 0 || height <= 0 || row_stride <= 0 || pixel_stride <= 0) return false;
    if (cfa < 0 || cfa > 3) return false;  // monochrome / uncommon CFA unsupported
    if (white <= 0) return false;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return false;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return false;

    int expected_w = 0, expected_h = 0;
    ThumbnailSize(width, height, &expected_w, &expected_h);
    if (static_cast<int>(info.width) != expected_w ||
        static_cast<int>(info.height) != expected_h) {
        return false;
    }

    // Lock once on this (JNI-attached) thread; workers only touch raw memory.
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
        pixels == nullptr) {
        return false;
    }

    const int out_stride = static_cast<int>(info.stride / 4);
    auto* out_base = static_cast<uint32_t*>(pixels);

    const int long_edge = width > height ? width : height;
    int f = (long_edge + 255) / 256;
    if (f < 2) f = 2;

    unsigned thread_count = std::min(4u, static_cast<unsigned>(expected_h));
    if (thread_count == 0) thread_count = 1;
    const int chunk =
        (expected_h + static_cast<int>(thread_count) - 1) / static_cast<int>(thread_count);

    const float look_strength = std::clamp(look_percent, 0, 150) * 0.01f;
    const LookParams* look_params =
        (look > 0 && look < kLookCount && look_strength > 0.0f) ? &GetLook(look) : nullptr;

    std::vector<std::thread> workers;
    workers.reserve(thread_count);
    for (unsigned t = 0; t < thread_count; ++t) {
        const int begin = static_cast<int>(t) * chunk;
        const int end = std::min(begin + chunk, expected_h);
        if (begin >= end) break;
        workers.emplace_back([=] {
            RenderRows(out_base, out_stride, raw, row_stride, pixel_stride,
                       width, height, cfa, black, white, cp, look_params, look_strength, f, expected_w,
                       begin, end);
        });
    }
    for (auto& w : workers) w.join();

    AndroidBitmap_unlockPixels(env, bitmap);
    return true;
}

}  // namespace cineraw
