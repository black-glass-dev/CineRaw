#include "jpeg_encode.h"

#include <csetjmp>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include <jpeglib.h>

namespace cineraw {
namespace {

struct ErrorState {
    jpeg_error_mgr pub;
    std::jmp_buf jump;
};

[[noreturn]] void OnError(j_common_ptr info) {
    auto* err = reinterpret_cast<ErrorState*>(info->err);
    std::longjmp(err->jump, 1);
}

/** Heap-held output so the buffer pointer survives a longjmp. */
struct MemDest {
    unsigned char* data = nullptr;
    unsigned long size = 0;
};

}  // namespace

bool EncodeYcc444(const uint8_t* ycc, int width, int height, int quality,
                  std::vector<uint8_t>& out) {
    out.clear();
    if (ycc == nullptr || width <= 0 || height <= 0) return false;
    if (quality < 1) quality = 1;
    if (quality > 100) quality = 100;

    jpeg_compress_struct cinfo{};
    ErrorState jerr{};
    MemDest* dest = new MemDest();

    cinfo.err = jpeg_std_error(&jerr.pub);
    jerr.pub.error_exit = OnError;

    if (setjmp(jerr.jump) != 0) {
        jpeg_destroy_compress(&cinfo);
        std::free(dest->data);
        delete dest;
        return false;
    }

    jpeg_create_compress(&cinfo);
    jpeg_mem_dest(&cinfo, &dest->data, &dest->size);

    cinfo.image_width = static_cast<JDIMENSION>(width);
    cinfo.image_height = static_cast<JDIMENSION>(height);
    cinfo.input_components = 3;
    cinfo.in_color_space = JCS_YCbCr;  // our buffer is already YCbCr: libjpeg must not convert
    jpeg_set_defaults(&cinfo);
    jpeg_set_colorspace(&cinfo, JCS_YCbCr);
    jpeg_set_quality(&cinfo, quality, TRUE);
    // 4:4:4: every component at full resolution, so no chroma is averaged away.
    for (int i = 0; i < 3; ++i) {
        cinfo.comp_info[i].h_samp_factor = 1;
        cinfo.comp_info[i].v_samp_factor = 1;
    }
    cinfo.optimize_coding = TRUE;
    cinfo.dct_method = JDCT_ISLOW;
    cinfo.write_JFIF_header = TRUE;
    cinfo.JFIF_major_version = 1;
    cinfo.JFIF_minor_version = 2;
    cinfo.density_unit = 0;
    cinfo.X_density = 1;
    cinfo.Y_density = 1;

    jpeg_start_compress(&cinfo, TRUE);
    const size_t row_bytes = static_cast<size_t>(width) * 3;
    while (cinfo.next_scanline < cinfo.image_height) {
        JSAMPROW row = const_cast<JSAMPROW>(
            ycc + static_cast<size_t>(cinfo.next_scanline) * row_bytes);
        jpeg_write_scanlines(&cinfo, &row, 1);
    }
    jpeg_finish_compress(&cinfo);

    out.assign(dest->data, dest->data + dest->size);
    std::free(dest->data);
    delete dest;
    jpeg_destroy_compress(&cinfo);
    return true;
}

}  // namespace cineraw
