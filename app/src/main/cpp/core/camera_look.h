#pragma once

namespace cineraw {

/**
 * Colour rendering for the saved JPEG and the last-capture thumbnail (never for the DNG).
 *
 * Two independent stages, applied in this order:
 *
 *  A. Natural (`natural` = true): the everyday rendering.
 *     1. Highlight recovery: where a channel is at or near clip, the pixel is partly
 *        desaturated toward its luminance. This removes the pink or green cast that a clipped
 *        channel leaves after white balance. Luminance is kept, the colour is not invented.
 *     2. ACES tone mapping (Stephen Hill's RRT + ODT fit, with the sRGB/AP1 input and output
 *        matrices). The exposure is set so 18 % grey stays 18 %, and the result is normalised so
 *        display white stays white. The result is mixed 60 % with the input so the toe does not
 *        crush shadows.
 *     3. A 10 % saturation lift (about luma) because the ACES curve is naturally restrained.
 *
 *  B. Camera colour (`camera_id` 1..10): a short fixed chain applied to the sRGB values
 *     after stage A, so it combines with Natural instead of replacing it.
 *     1. Tone: S-curve (smoothstep blend by `contrast`), then black lift.
 *     2. Per-channel gain: the colour character of the look (warm, cool, green, ...).
 *     3. Split tone: shadow and highlight tints, weighted by how dark or bright the pixel is.
 *     4. Saturation about Rec.709 luma (0 gives monochrome).
 *     5. Highlight roll-off above `knee` (tanh shoulder, monotonic, never reaches 1 before
 *        the clip).
 *
 * Camera colour ids are 1..10. Id 0 is off. The values are hand-set approximations of the
 * tendencies published for each look. They are not the manufacturers' profiles.
 */
inline constexpr int kLookCount = 11;  ///< camera colour ids 0 (off) .. 10

struct LookParams {
    float contrast;            ///< S-curve strength, 0 = linear
    float lift;                ///< black level, 0..0.1
    float saturation;          ///< 1 = unchanged, 0 = monochrome
    float channel_gain[3];     ///< R, G, B multipliers after the tone curve
    float shadow_tint[3];      ///< added where the image is dark (weight (1 - Y)^2)
    float highlight_tint[3];   ///< added where the image is bright (weight Y^2)
    float knee;                ///< highlight roll-off starts here, 1 = none
};

/** Parameters for a camera colour id. Unknown ids return the identity (off). */
const LookParams& GetLook(int id);

/** True when the look stack changes pixels at this strength. */
bool LookActive(bool natural, int camera_id, float strength);

/**
 * Highlight recovery on one sRGB sample (0..1), in place: below the start level the sample is
 * unchanged; near clip it is partly desaturated toward its linear luminance (luminance kept).
 */
void RecoverHighlightsSrgb(float& r, float& g, float& b);

/**
 * Natural stage alone (highlight recovery, ACES, saturation lift), in place on one sRGB
 * sample (0..1). Exposed for tests; the pipeline calls ApplyLooksSrgb.
 */
void ApplyNaturalSrgb(float& r, float& g, float& b);

/**
 * Applies the look stack to one display-referred sRGB sample (0..1), in place:
 * Natural (if `natural`) and then camera colour `camera_id` (if non-zero).
 * `strength` blends the whole stack over the input:
 *   out = in + strength * (stack(in) - in).
 * 1 is the full look, 0 is no change, values up to 1.5 push the look further.
 * Callers may skip the call when LookActive is false. Output is clamped to 0..1.
 */
void ApplyLooksSrgb(bool natural, int camera_id, float strength, float& r, float& g, float& b);

}  // namespace cineraw
