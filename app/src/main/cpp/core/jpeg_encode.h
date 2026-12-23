#pragma once

#include <cstdint>
#include <vector>

namespace cineraw {

/**
 * Encodes interleaved 8-bit YCbCr (JFIF, full range) as a baseline JPEG with NO chroma
 * subsampling (4:4:4) and optimised Huffman tables. Quality 100 uses all-ones quantisation
 * tables, so the only loss is the DCT rounding. Returns false on any libjpeg error.
 */
bool EncodeYcc444(const uint8_t* ycc, int width, int height, int quality,
                  std::vector<uint8_t>& out);

}  // namespace cineraw
