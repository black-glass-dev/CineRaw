# CineRaw

**Pro-style RAW camera app for Android** — full manual control, composition
grids, DNG (RAW) capture. The image-processing core (histogram, focus peaking,
white-balance math, RAW thumbnails) is written in **C++23** and built with the
**Android NDK (r30)** for maximum performance.

> বাংলায়: এটি একটি RAW ক্যাপচার ক্যামেরা অ্যাপ। সম্পূর্ণ ম্যানুয়াল কন্ট্রোল
> (ISO, শাটার, EV, ফোকাস, WB, জুম), সব ধরনের গ্রিড ওভারলে, হিস্টোগ্রাম,
> ফোকাস পিকিং ও DNG সেভ। বিস্তারিত পরিকল্পনা দেখুন [PLAN.md](PLAN.md)।

## Features (v0.1)

- RAW (DNG) + JPEG capture via Camera2 `DngCreator` (lens-shading map enabled)
- Manual controls: ISO · shutter speed · EV · manual focus distance ·
  white balance (Kelvin → native RGB gains) · zoom (1×–8×)
- Grids: thirds · fourths · golden ratio · diagonals · center cross
- Frame guides: 1:1 · 3:2 · 4:3 · 16:9 · 21:9
- Live RGB+luma histogram and focus peaking (computed in C++/NEON)
- Tap to focus & meter, pinch zoom, torch, timer, and an auto-labeled lens picker
  (Rear/Main/Ultra-wide/Telephoto/Front where the device exposes that metadata)
- Full-resolution JPEG using the largest advertised still size and JPEG quality 100;
  the camera-produced JPEG bytes are saved without a second lossy encode
- Output to `DCIM/CineRaw/`

## v0.1.1 fixes

- Corrected the portrait preview crop matrix that placed 90°/270° camera frames
  outside the viewfinder (causing a black screen).
- Converted capture degrees to EXIF orientation constants before writing DNG;
  invalid orientation values now fall back safely to normal orientation.
- Fixed the neutral EV slider mapping (it previously started at +2 EV on common
  cameras) and disabled EV while manual ISO/shutter makes AE compensation inactive.
- Prevented the horizontal slider scroller from stealing seekbar drags and
  bounded zoom to the selected camera's advertised digital-zoom capability.
- Added a labeled per-camera lens picker and guarded still captures against
  session fallbacks that did not configure a requested RAW/JPEG output.
- Made capture timeouts account for long manual exposures and always release
  RAW `ImageReader` buffers after save errors so later shots do not stall.

## Tech stack

| Piece | Version |
|---|---|
| Android Gradle Plugin | 9.5.0 (built-in Kotlin) |
| Gradle | 9.6.0 |
| NDK | r30 (30.0.16248370) |
| CMake | 3.31.5 |
| C++ | C++23, `-O3`, NEON SIMD |
| compileSdk / targetSdk / minSdk | 36 / 36 / 24 |

## Building an APK

CI is the source of truth: **GitHub → Actions → “Build & Release APK” →
Run workflow** (choose *publish*). The signed APK lands in the repository
**Releases** section (tag `latest`). Pushing a `v*` tag creates a versioned
release.

Locally (requires Android SDK/NDK):

```bash
./gradlew :app:assembleRelease   # falls back to debug signing without CI secrets
```

## Project layout

```
app/src/main/cpp/     C++ core: histogram, focus peaking, WB, RAW thumbnail, JNI
app/src/main/java/    Camera2 session state machine, UI, saving (Kotlin)
.github/workflows/    release-apk.yml — build + sign + publish
PLAN.md               Full research & roadmap (বাংলায়)
```
