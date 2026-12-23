#pragma once

namespace cineraw {

/**
 * Camera looks for the saved JPEG and the last-capture thumbnail (never for the DNG).
 *
 * Each look is a short, fixed chain applied to display-referred sRGB values in float:
 *   1. Tone: S-curve (smoothstep blend by `contrast`), then black lift.
 *   2. Per-channel gain: the colour character of the look (warm, cool, green, ...).
 *   3. Split tone: shadow and highlight tints, weighted by how dark or bright the pixel is.
 *   4. Saturation about Rec.709 luma (0 gives monochrome).
 *   5. Highlight roll-off above `knee` (tanh shoulder, monotonic, never reaches 1 before
 *      the clip), so highlight detail is compressed instead of cut off.
 * Id 0 is off and is an exact identity. The values are hand-set approximations of the
 * tendencies published for each look. They are not the manufacturers' profiles.
 */
inline constexpr int kLookCount = 11;

struct LookParams {
    float contrast;            ///< S-curve strength, 0 = linear
    float lift;                ///< black level, 0..0.1
    float saturation;          ///< 1 = unchanged, 0 = monochrome
    float channel_gain[3];     ///< R, G, B multipliers after the tone curve
    float shadow_tint[3];      ///< added where the image is dark (weight (1 - Y)^2)
    float highlight_tint[3];   ///< added where the image is bright (weight Y^2)
    float knee;                ///< highlight roll-off starts here, 1 = none
};

/** Parameters for a look id. Unknown ids return the identity (off). */
const LookParams& GetLook(int id);

/** Applies a look to one display-referred sRGB sample (0..1), in place. */
void ApplyLookSrgb(const LookParams& look, float& r, float& g, float& b);

}  // namespace cineraw
