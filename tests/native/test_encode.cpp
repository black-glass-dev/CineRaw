// Round trip for the JPEG encoder: EncodeYcc444 -> libjpeg decode, checking 4:4:4 sampling,
// the quality 100 error bound and the quality order. Needs libjpeg-turbo headers and library
// (for example apt libjpeg-turbo8-dev, or the build tree from FetchContent). Not run in CI.
// Build (one line):
//   g++ -std=c++2b -O2 -Wall -Wextra -I <jpeglib dir> -I app/src/main/cpp/core tests/native/test_encode.cpp app/src/main/cpp/core/jpeg_encode.cpp -ljpeg -o /tmp/cineraw_encode_test && /tmp/cineraw_encode_test
#include <cstdio>
#include <cstdlib>
#include <cmath>
#include <random>
#include <vector>
#include <csetjmp>
#include <jpeglib.h>
#include "jpeg_encode.h"

struct Err { jpeg_error_mgr pub; std::jmp_buf jb; };
static void OnErr(j_common_ptr c) { std::longjmp(reinterpret_cast<Err*>(c->err)->jb, 1); }

int main() {
    const int W = 613, H = 421;  // odd sizes exercise partial MCUs
    std::vector<uint8_t> ycc(size_t(W) * H * 3);
    std::mt19937 rng(7);
    std::normal_distribution<float> nd(0.0f, 3.0f);
    for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
        uint8_t* p = &ycc[(size_t(y) * W + x) * 3];
        float Y = 16 + 200.0f * x / W + 30.0f * std::sin(y * 0.05f);
        float Cb = 128 + 60.0f * std::sin(x * 0.02f) + nd(rng);
        float Cr = 128 + 50.0f * std::cos(y * 0.03f) + nd(rng);
        p[0] = uint8_t(std::fmin(255, std::fmax(0, Y)));
        p[1] = uint8_t(std::fmin(255, std::fmax(0, Cb)));
        p[2] = uint8_t(std::fmin(255, std::fmax(0, Cr)));
    }
    std::vector<uint8_t> jpg;
    if (!cineraw::EncodeYcc444(ycc.data(), W, H, 100, jpg)) { std::printf("FAIL encode\n"); return 1; }
    std::printf("encoded %zu bytes (%.2f bpp)\n", jpg.size(), jpg.size() * 8.0 / (double(W) * H));

    // Decode with libjpeg, keeping YCbCr so we compare the exact coded samples.
    jpeg_decompress_struct d{}; Err je{};
    d.err = jpeg_std_error(&je.pub); je.pub.error_exit = OnErr;
    if (setjmp(je.jb)) { std::printf("FAIL decode error\n"); return 1; }
    jpeg_create_decompress(&d);
    jpeg_mem_src(&d, jpg.data(), jpg.size());
    jpeg_read_header(&d, TRUE);
    int fails = 0;
    if (d.image_width != (unsigned)W || d.image_height != (unsigned)H) { std::printf("FAIL size\n"); fails++; }
    if (d.num_components != 3) { std::printf("FAIL comps\n"); fails++; }
    for (int i = 0; i < 3; ++i) {
        if (d.comp_info[i].h_samp_factor != 1 || d.comp_info[i].v_samp_factor != 1) {
            std::printf("FAIL sampling comp %d = %dx%d\n", i, d.comp_info[i].h_samp_factor, d.comp_info[i].v_samp_factor);
            fails++;
        }
    }
    d.out_color_space = JCS_YCbCr;
    jpeg_start_decompress(&d);
    std::vector<uint8_t> back(size_t(W) * H * 3);
    while (d.output_scanline < d.output_height) {
        JSAMPROW row = &back[size_t(d.output_scanline) * W * 3];
        jpeg_read_scanlines(&d, &row, 1);
    }
    jpeg_finish_decompress(&d);
    jpeg_destroy_decompress(&d);
    int maxe = 0; double sum = 0;
    for (size_t i = 0; i < ycc.size(); ++i) { int e = std::abs(int(ycc[i]) - int(back[i])); if (e > maxe) maxe = e; sum += e; }
    std::printf("q100 4:4:4 max abs error %d, mean %.3f\n", maxe, sum / ycc.size());
    if (maxe > 3) { std::printf("FAIL error too large\n"); fails++; }

    // Quality 90 must be smaller than quality 100 for the same content.
    std::vector<uint8_t> jpg90;
    cineraw::EncodeYcc444(ycc.data(), W, H, 90, jpg90);
    std::printf("q90 size %zu, q100 size %zu\n", jpg90.size(), jpg.size());
    if (jpg90.size() >= jpg.size()) { std::printf("FAIL quality order\n"); fails++; }
    std::printf(fails ? "FAILURES %d\n" : "ENCODER OK\n", fails);
    return fails;
}
