#pragma once

namespace cineraw {

/**
 * Converts a correlated color temperature (Kelvin) to Camera2
 * COLOR_CORRECTION_GAINS {R, Gb, Gr, B}, normalized so green is 1.0.
 * out_gains must have room for 4 floats.
 */
void KelvinToGains(float kelvin, float out_gains[4]);

}  // namespace cineraw
