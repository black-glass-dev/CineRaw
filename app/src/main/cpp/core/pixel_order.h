#pragma once

#include <cstdint>

namespace cineraw {

// Android bitmaps store ARGB_8888 / RGBA_8888 pixels as bytes in R,G,B,A order.
// Read as a little-endian uint32 that is 0xAABBGGRR. Code that builds colours
// as 0xAARRGGBB (the Java/Kotlin Color.argb layout) must convert first, or the
// red and blue channels swap. This caused the swapped thumbnail and the amber
// peaking that was really light blue.
constexpr uint32_t ArgbToBitmapPixel(uint32_t argb) {
    return (argb & 0xFF00FF00u) |
           ((argb >> 16) & 0x000000FFu) |
           ((argb & 0x000000FFu) << 16);
}

}  // namespace cineraw
