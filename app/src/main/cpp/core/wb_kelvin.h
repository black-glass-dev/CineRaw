#pragma once

namespace cineraw {

/**
 * Converts the white-balance slider value (Kelvin) into a relative
 * COLOR_CORRECTION_GAINS shift {R, Gb, Gr, B}. 6500K returns exactly
 * {1, 1, 1, 1}; lower values warm the picture, higher values cool it.
 * The caller multiplies these onto the AWB result so the scene stays
 * correctly balanced. out_gains must have room for 4 floats.
 */
void KelvinToGains(float kelvin, float out_gains[4]);

}  // namespace cineraw
