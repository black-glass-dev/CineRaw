#pragma once

// NEON availability helper. arm64 always has NEON; armeabi-v7a may too.
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
  #include <arm_neon.h>
  #define CINERAW_NEON 1
#else
  #define CINERAW_NEON 0
#endif
