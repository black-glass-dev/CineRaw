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
  white balance (Kelvin shift on top of the AWB colour transform; lower K = warmer) · zoom (1×–8×)
- Grids: thirds · fourths · golden ratio · diagonals · center cross
- Frame guides: 1:1 · 3:2 · 4:3 · 16:9 · 21:9
- Live RGB+luma histogram and focus peaking (computed in C++/NEON)
- Tap to focus & meter, pinch zoom, torch, timer, and an auto-labeled lens picker
  (Rear/Main/Ultra-wide/Telephoto/Front where the device exposes that metadata)
- Full-resolution JPEG using the largest advertised still size and JPEG quality 100;
  the camera-produced JPEG bytes are saved without a second lossy encode
- Output to `DCIM/CineRaw/`

## v0.2.12 changes (settings groups, encoder fallback notes)

- **Settings has two groups, as asked.** "Photo & Video" holds Capture, Camera Colour, On-screen assist,
  Frame, Shutter sound, Timer and the Video card (container, colour, codec and bit depth, size, frame rate,
  bitrate, and what this phone reports). "Camera lens" holds the list of phone cameras with their Camera2
  hardware level, and Focus.
- **The encoder check keeps every refusal.** When the encoder refuses a setting, its name and the reason
  are kept. If all settings are refused, the status shows each one, not only the first.
- **No silent change.** A setting other than the first one the encoder accepts is reported on the video
  line. A lower bitrate says "Bitrate lowered to N Mb/s because the encoder refused the full rate."
- **Correction to v0.2.10 and v0.2.11 notes.** `EncoderVariants` (bitrate mode, level, lower bitrate) is
  wired into the video check through `VideoProbe.plan`. The earlier note saying it was not wired was wrong.
- **Source for P010:** the Android `ImageFormat` reference (`YCBCR_P010`, "Android YUV P010 format").

## v0.2.11 changes (video storage, Settings layout, zoom readout)

- **Saved videos are findable.** Each clip is written to `DCIM/CineRaw/VID_yyyyMMdd_HHmmss.<ext>`. When
  recording ends, the file is marked complete and the media scanner is told about it, as photos are. So it
  shows in Files and Gallery at once. The status line and the toast show the folder and file name.
- **Camera errors say what happened.** Camera2 error 1 (another app is using the camera) now reads "another
  app is using the camera. Close that app, then open CineRaw again." Other codes have plain-word messages.
- **Video panel is simple.** It only switches PHOTO / VIDEO and shows one status line, marked
  Experimental. Tapping the line opens Settings. Codec, 10-bit, size, frame rate and bitrate are no longer
  chips in the camera screen.
- **Settings has two groups.** "Photo & Video" holds the photo format, Camera Colour and the video card
  (container, colour, what this phone reports). "Camera lens" lists each phone camera with its Camera2
  hardware level: "Camera2 API level 3" for level 3, otherwise "App support: LIMITED / FULL / LEGACY".
- **Layout:** the value row (ISO, SPEED, EV, FOCUS, WB, TINT) sits directly above the 35 / 50 / 85 mm preset
  strip. ZOOM is no longer a chip in that row, because the preset strip and the drag handle zoom. The zoom
  value is still saved per lens.
- **Preset feedback:** the tapped preset lights up at once, before the zoom moves.
## v0.2.10 changes (experimental video, fix for "the encoder refused HEVC 10-bit")

- **The encoder check now tries every setting the phone reports.** Before, one format was tried, and
  VBR was forced. Now each combination of bitrate mode (VBR, CBR, or the encoder default), the
  encoder's highest level, and a lower bitrate is tried in order. The first one the encoder accepts is
  the one that records.
- **Smaller sizes before 8-bit.** If the chosen size is refused, the same codec and 10-bit are tried at
  each smaller size first. Only then 8-bit, then H.264. The status line says which size was used.
- **The refusal shows the encoder's own message**, so the cause is visible on the phone.
- **The check runs in the background** and shows "Checking this phone…", so the screen does not freeze.
- **Honest limit:** the size and frame-rate chips still come from the phone's tables. The encoder is
  asked when video is switched on, so a size the tables list but the encoder refuses falls back with a
  note.
- **Zoom:** a preset that waited for a lens which then failed to open no longer fires later. The zoom
  dial hides after a camera error, so it does not show presets of a lens that is not open.
- JVM unit tests check the order of the encoder settings (CI step "Unit tests (JVM)").

## v0.2.9 changes (experimental video)

- **HLG is removed from the video code.** No HLG route, no HLG10 camera profile and no HLG colour tag
  remain. 10-bit HEVC does not depend on HLG10 output, so it is not gated on it.
- **Rec.2020** is still listed in Settings. Where the phone cannot give it, the clip is Rec.709 and the
  status line says so.
- **More sizes and frame rates to choose from.** Resolution: 4K, DCI 4K, 4K 4:3, 12 MP, 1440p, 1080p,
  720p. Frame rate: 24, 25, 30, 48, 50, 60, 90, 120 fps. Only the combinations this phone's encoder and
  camera accept are shown.
- **Default size is 4K**, the largest size most flagship encoders accept.
- Research notes are in `docs/VIDEO_RESEARCH.md`.

## v0.2.8 changes (experimental video)

- **Video is marked EXPERIMENTAL** in the video section and in Settings until it is solid on devices.
- **The phone is read, not guessed.** The hardware check lists what this phone's encoder and camera
  can record, option by option, and Settings shows the full list under "Phone capabilities".
- **Separate choices**, like MCPro24fps:
  - Codec: HEVC or H.264. H.264 is 8-bit only.
  - Bit depth: 8-bit or 10-bit, chosen separately (10-bit is HEVC only).
  - Resolution: 4K, DCI 4K, 1440p, 1080p, 720p. Only sizes the phone can record are shown.
  - Frame rate: 24, 25, 30, 50, 60. Only rates the phone can record at the chosen size are shown.
  - Bitrate: a slider from the encoder's minimum to its maximum, in Mb/s.
- **Storage gate:** 10 minutes must fit in free storage at the chosen bitrate, otherwise the bitrate
  is lowered and the clip says so. If even the lowest bitrate does not fit, video stays off.
- **Heat** blocks only the start of a recording when the phone reports severe heat. It no longer
  blocks entering video mode.
- **The encoder is tested for real.** Each chosen setup is created and configured once before
  recording, so an encoder that refuses it is reported instead of failing later.
- **Fallbacks are explained.** If 10-bit or the chosen size is not available, the nearest working
  option is used and the status line says what changed.
- The video section no longer shows HLG wording.

## v0.2.7 changes

- **10-bit video now works on phones that do not advertise HLG10.** The probe accepts the camera's
  10-bit P010 output as well. A P010 frame goes to the encoder through an `ImageWriter`, with no
  pixel copy in CineRaw. The HLG10 route is still used where the camera offers it.
- **Containers: MP4, MOV and MKV.** Choose in Settings > Video. MP4 uses the platform muxer. MOV and
  MKV are written by CineRaw: an `hvc1`/`avc1` QuickTime file with a `colr` box, and a streaming
  Matroska file with `V_MPEGH/ISO/HEVC` (or `V_MPEG4/ISO/AVC`). If the MediaStore video collection
  refuses MKV, the file is registered in the generic files collection.
- **Colour: Rec.709 or Rec.2020 HLG**, chosen in Settings. Rec.709 is used with 10-bit P010 frames (checked in the code, not yet on a device). Rec.2020
  HLG needs the camera's HLG10 output. Where that is missing, the clip is Rec.709 and the video
  section says so.
- **Highest bitrate that fits.** The bitrate is the encoder's upper limit, cut down only if free
  storage cannot hold 10 minutes at that rate. Nothing is capped at 200 Mb/s any more.
  Android has no lossless HEVC encoder, so "no loss" means the highest bitrate the phone gives.
- The HEVC 10 message no longer blames HLG when the real reason is missing P010 output.

## v0.2.6 changes

- **Photo / Video mode switch**, in the Samsung style: a PHOTO | VIDEO strip above the shutter.
  In VIDEO the shutter records, a tap starts or stops, and the red timer shows the length. Hold-to-burst
  is off in video.
- **Video codecs:** HEVC 10-bit (the target), HEVC 8-bit and H.264. Only codecs with a hardware
  encoder are offered. Container is MP4 for now. MOV needs its own muxer and is not in this build.
- **10-bit path:** the camera's HLG10 output goes straight into a Main10 encoder through a surface.
  CineRaw adds no colour processing to the video. The camera's own ISP still runs, as it does for
  any Camera2 stream. If the camera refuses 10-bit, recording falls back to HEVC 8-bit and says so.
- **Hardware check (10-minute gate).** Before video is enabled, the phone is checked for: a hardware
  encoder with the Main10 profile at the chosen size and frame rate; the camera's 10-bit HLG10
  output (HEVC 10); free storage for bitrate x 600 s plus a 10% margin; and thermal state (severe
  heat, or a 60 s throttling forecast). Android has no API for maximum recording length, so this
  is an estimate. If nothing passes, video stays off and the reason is shown.
- The bitrate is the encoder's upper limit, capped at 200 Mb/s. Video has no audio yet
  (no microphone permission in this build).

## v0.2.5 changes

- **Zoom presets corrected: 35 / 50 / 85 mm** (the third preset was 80 mm in v0.2.4). Nothing else changed.

## v0.2.4 changes

- **Shutter sounds, redesigned.** The four built-in sounds are lighter and quieter, with a
  natural leaf-shutter character. Each is two small events (open, then close) rather than one
  hard click. They peak around -14 dBFS (earlier builds peaked near full scale), and the energy
  above 4 kHz is kept low, so they stay out of the way. Off, Classic, Soft, Crisp, Samsung-style
  and System are still selectable in Settings. Every capture, burst shots included, plays the
  sound and gives a light tick.
- **Zoom presets: 35 / 50 / 85 mm.** A row above the shutter, in the Samsung style. Each
  framing is worked out from the lens list: a lens's 1x framing is its own focal length, so
  35 mm on a 24 mm lens is a 1.5x crop. The sharpest lens that can frame a preset is used. A
  preset that the current lens cannot reach switches to the lens that can, and a preset no lens
  can reach is shown dimmed. Tap a preset to zoom to it. The readout shows millimetres first,
  then the multiplier (1.5×) after a short pause. Dragging zooms continuously. While the finger
  moves the readout shows the multiplier, and after it rests it shows millimetres. A light
  detent tick fires each time a drag crosses 35, 50 or 85 mm.
- **Focus marker, redesigned.** A tap now plays a lens-iris sequence: the bracket settles
  in, six blades close on a spring with a click, and the iris holds open before the marker fades.
  The bracket and blades use the same spring physics as the rest of the UI.

## v0.2.3 changes

- **Capture queue.** Every tap queues a shot and the preview keeps running. JPEG and DNG are
  written in the background. Up to 8 shots can wait, and 3 are in flight at once (the RAW buffer
  depth), so a fast tap run is never blocked by the previous save. A red badge beside the
  thumbnail counts the shots still being written. The thumbnail dims while work is pending, and
  each new shot pops the badge.
- **Fly-in.** A copy of the live preview leaves the shutter and glides into the thumbnail on a spring.
- **Hold for burst.** Hold the shutter for about 0.3 s to burst (about 9 frames a second, 30 at most).
  Slide down during the hold to lock the burst, so it continues after you lift your finger. A tap
  stops it. A label above the shutter shows shots taken and shots left. While locked, the button
  morphs into a stop square.
- **Shutter sound.** Settings > Shutter sound: Off, Classic, Soft, Crisp, Samsung-style, or System.
  The built-in sounds are original syntheses (`tools/gen_shutter_sounds.py`) and follow the media
  volume. System plays the platform shutter sound, which ignores the volume keys. Burst frames
  play the sound too.
- Haptics on press, on the burst lock, and when a full queue refuses a shot.

## v0.2.2 changes

- **Natural is now ACES tone mapping with highlight recovery.** The JPEG Natural stage works in
  linear light. Near clip, a pixel is partly desaturated toward its luminance, so a clipped
  channel does not leave a colour cast. Then the ACES fit (Stephen Hill's RRT and ODT, with the
  standard input and output matrices) is applied. Exposure keeps 18 % grey at 18 %, display
  white stays white, and the result is blended 60 % with the input so shadows are not crushed.
  A 10 % saturation lift follows, because ACES is naturally restrained.
- **Natural and Camera Colour combine.** Natural is applied first. A chosen Camera Colour look
  is then applied on top, so both work together. The v0.2.1 rule that Camera Colour replaces
  Natural is gone. The Natural switch and the Camera Colour switch are independent.
- **Intensity covers the whole stack.** The 0 to 150 percent slider blends the combined result
  over the flat JPEG, so 0 is flat and 100 is the full stack.
- JPEG and last-capture thumbnail only. The DNG is never changed, and the flat JPEG (both
  switches off) is still the edit-ready output.
- Host checks for the ACES stage (grey, white, shadows, neutrality and monotonicity), highlight
  recovery (identity below the start level, luminance kept), and stacking and intensity.

## v0.2.1 changes

- **Natural colour (default on).** JPEGs now get a camera-like rendering: a firmer S-curve,
  fuller saturation and a soft highlight shoulder. It is the look called Natural. Turn the
  switch off in Settings → Colour to get the flat, edit-ready output back.
- **Colour intensity.** A slider from 0 to 150 percent sets how strongly the active look is
  applied (100 is the full look). It applies to Natural and to Camera Colour.
- **Camera Colour wins over Natural.** When its switch is on and a look is chosen, that look
  is used. Otherwise Natural applies when it is on, and otherwise the JPEG is flat.
- **New interface.** A near-black theme with one amber accent for manual and locked values
  (white means AUTO), as on cinema cameras. Glass chips and a bottom panel. The top bar keeps
  only the essentials: settings, format, torch and lens. The toggles (grid, ratio, timer,
  histogram, peaking, zebra, scope, false colour, anamorphic, shutter angle) moved into one
  overlays sheet, opened by the three-dot button.
- **Physics-based motion.** Presses scale a control to about 0.94 on a spring and spring back
  with a little overshoot. The overlays sheet, the value bars and the settings sections all
  move on springs (stiffness and damping in the same range Apple uses for UI motion). Each
  motion is short. Motion is skipped when the system turns animations off.
- **Haptics.** Taps on controls, a context click on the shutter, and a tick on each step of a
  manual value drag.
- Not yet verified on a device.

## v0.2.0 changes

- **Settings persist.** Menu toggles and the capture format were already saved. Now the manual
  controls (ISO, shutter, EV, focus, white balance, tint, zoom) are saved per lens, and the
  torch is saved too. Reopening the app restores the lens exactly as it was left.
- **Gear icon.** The SET text button is now a settings gear.
- **Settings screen.** Grouped cards (Capture, Camera Colour, On-screen assist, Focus, Frame,
  Timer). Each card fades and rises in briefly (about 220 ms, staggered by 35 ms). The
  animation is skipped when the system has animations turned off.
- **Camera Colour.** A switch turns it on or off. A single-select list sets the look: Sony,
  Canon, Nikon, Panasonic, Leica, Fujifilm, Kodak Portra, Kodak Ektar, Black and white,
  Cinematic. The look applies to JPEG output only, and RAW (DNG) files are never changed.
  The looks are hand-set approximations of each brand or film, not manufacturer profiles.
  Cameras without RAW keep the camera's own JPEG, so no look is applied there.
- **JPG processing (RAW cameras).**
  1. The full-resolution Bayer RAW is read directly, with no crop before processing.
  2. Linear demosaic, with no sharpening and no gamma before colour work.
  3. White balance gains and the colour correction matrix, in float.
  4. sRGB encode in float, through a 65536-entry table.
  5. Camera Colour look in float, only when a look is selected. Look Off is an identity.
  6. One rounding to 8 bits, then JFIF Y/Cb/Cr at 4:4:4 and quality 100.
  7. Chroma-only denoise (Cb and Cr, with a luma guard). Y is never filtered.
  8. Direct JPG output with EXIF. No ISP re-encode on RAW cameras.
  Lossless limit: step 6 is the single 8-bit rounding that the JPEG format requires. The DNG
  is 16-bit RAW and is not affected.
- **Thumbnail colour.** The on-screen thumbnail uses the same sRGB encode and the same look as
  the JPG, so it matches the saved file.
- Not yet verified on a device.

## v0.1.9 changes

- **DNG is full-frame.** Unchanged in intent from v0.1.8, restated: no crop tags, the
  whole RAW frame is written. Only the JPEG takes the aspect ratio.
- **Aspect picker order.** The top entry is the device's open gate: the largest still the
  camera captures (RAW, or JPEG on a camera without RAW), read per device. Ready-made
  ratios follow in their groups. Custom stays last. A line at the top shows what the sensor
  reports: photosites, output, and binning.
- **Landscape follows the physical phone.** The window now rotates with the device
  (`fullUser`) instead of staying portrait-locked. The viewfinder, the mask, the JPEG crop
  and the JPEG orientation all use the display's real rotation, which is re-read on every
  rotation.
- **Real megapixels.** The app no longer uses the largest JPEG size when a RAW size
  exists. Labels come from the captured still's pixel count, so a binned 50 MP sensor
  reads as its 12.5 MP output. The sensor and binning figures are read from
  `SENSOR_INFO_PIXEL_ARRAY_SIZE` and the output size. Full-readout capture (the higher
  size some phones list) is detected and reported, but not captured yet.
- **JPEG from RAW, colour noise only.** The JPEG keeps full quality (q100, 4:4:4) and the
  whole RAW information. The only processing that is not a conversion step is colour-noise
  removal on Cb and Cr. Luma is never filtered, and there is no sharpening or tone curve.
- **Scopes (live, from the analysis stream).** SCOPE cycles the waveform (luma in IRE),
  the RGB parade, the vectorscope with Rec.709 targets and the skin tone line, and off.
  Computed in C++ at about 10 Hz. Not yet shown on a device.
- **False colour.** FALSE toggles an ARRI-style exposure map on the luma. Purple below
  2.5 IRE, blue to 4 IRE, green at 38–42 IRE (middle grey), pink at 52–56 IRE (skin),
  yellow at 97–99 IRE and red at 99 IRE and above (clipping). Computed in C++.
- **Shutter angle.** SHUT steps through 45°, 90°, 144°, 172.8°, 180° and 270°, then AUTO.
  The angle shows next to the shutter speed in the HUD. A long press on SHUT changes the
  frame rate used for the angle (24, 25, 30, 48, 50, 60 fps).
- **Anamorphic preview.** ANA cycles the preview squeeze: 1.25×, 1.33×, 1.5×, 1.8×, 2× and
  off. The squeeze follows the sensor's width axis, so it is horizontal in landscape. The
  preview and mask are widened for display only. Saved files stay squeezed.
- Not yet verified on a device. The release notes for each build say which parts were
  tested.

## v0.1.8 changes

- **DNG is not cropped.** The DNG always holds the full sensor frame, with no
  DefaultCrop tags. This reverses the v0.1.7 DNG crop. The aspect ratio now affects
  only the saved JPEG.
- **JPEG is developed from the RAW frame.** When the camera has RAW, the JPEG comes from
  the same full frame, in native C++: black and white levels, edge-directed demosaic,
  as-shot white balance and colour matrix, sRGB, colour-only noise reduction on Cb and
  Cr (luma is never filtered), then crop and rotation, then one libjpeg-turbo encode at
  quality 100 with 4:4:4 chroma. The camera's own JPEG is no longer re-encoded. The
  ISP JPEG is used only on a camera without RAW.
- **White balance, colour matrix and sRGB stay in the JPEG.** Without them the colours
  would not match the preview or the thumbnail. Nothing else is applied: no sharpening,
  no tone curve, no luma noise reduction.
- **Landscape crop and mask.** Superseded in v0.1.9. The window now follows the device
  rotation, and the accelerometer-based `DeviceOrientation` was removed.
- **Real resolution.** The open gate (top entry in the RATIO picker) is the largest still
  the camera captures. The picker shows the sensor's photosite count, the output
  megapixels, the binning factor, and any higher readout the camera lists but the app
  does not use yet. Labels show megapixels, not marketing values. Ready-made ratios
  are listed only when they give at least 1 MP on this sensor, under the open gate.
  Custom stays last.
- **EXIF.** The developed JPEG gets Make, Model, Software, time, sensitivity, exposure,
  aperture and focal length.
- Not yet verified on a device. The release notes for each build say which parts were
  tested.

## v0.1.7 changes

- App icon: the CineRaw icon from `CRAW_Improved_Android.zip` (adaptive icon with
  background, foreground and monochrome layers, plus legacy PNGs for every density and
  a round icon).
- Last-capture thumbnail colour: the RAW thumbnail had no white balance and no colour
  matrix, so it did not match the photo. It now applies the capture's own gains and
  colour matrix (`core/color_pipeline.h`), then gamma. JPEG thumbnails already come
  from the camera's processed JPEG.
- Sliders: ISO, shutter, focus and WB have AUTO as a separate state. Tapping the value
  toggles AUTO and manual. Dragging to the minimum stays manual (the old code treated
  the minimum as AUTO).
- Aspect ratio: a RATIO button opens a grouped picker (cinema and widescreen, photo and
  film, vertical and social, panoramic, custom). Each row shows the frame shape, the
  name, the largest resolution at that ratio for this camera, and its common use.
  Added 1.37:1 (Academy), 21:9, 2:1 (6×12), 2:3, 3:4, 6:7, and 32:9. Open gate is the
  full sensor, shown as the sensor's own shape.
- The viewfinder mask can dim, hide (black), or show frame lines only (Settings).
  Correction: the landscape crop and mask were NOT fixed in v0.1.7. They were fixed in
  v0.1.8 (see above).
- Saved JPEGs are cropped to the chosen ratio at quality 100. The crop is rotated
  upright, because re-encoding drops the EXIF orientation tag. In landscape the crop
  still used the portrait ratio (fixed in v0.1.8).
- ~~DNG files are cropped to the chosen ratio~~ (reversed in v0.1.8: the DNG is never
  cropped). The DefaultCrop tags were removed.
- Zebra stripes (ZEB button): stripes on pixels at or above 95 % luma. Native code,
  about 66 ms per frame. The threshold is fixed at 95 % for now.
- Horizon level (Settings, off by default): a line that rotates with the device roll
  and turns green within 1°. Uses the accelerometer.

## v0.1.6 changes

- Last-capture thumbnail colour: the RAW thumbnail had no white balance and no colour
  matrix, so it did not match the photo. It now applies the capture's own gains and
  colour matrix (`core/color_pipeline.h`), then gamma. JPEG thumbnails already come
  from the camera's processed JPEG.
- Aspect ratio: a RATIO button sets the frame. Choices include open gate (full sensor),
  1:1, 4:5, 5:4, 7:6, 4:3, 3:2, 1.43:1 (IMAX), 1.66:1, 16:9, 1.85:1, 1.90:1, 2:1,
  2.20:1 (70mm), 2.35:1, 2.39:1 (scope), 2.76:1 (Ultra Panavision), 9:16, 3:1, and custom
  width:height. Each choice lists its common use and the largest resolution at that
  ratio for this camera.
- The viewfinder mask follows the preview rotation. Outside the frame it can dim, hide
  (black), or show frame lines only (Settings).
- Saved JPEGs are cropped to the chosen ratio (quality 100). DNG files keep the full
  sensor frame, so the ratio is a crop in your editor.
- Focus lock: long-press the preview to lock AF and AE at the current focus. A tap
  releases the lock and meters the new point. The HUD shows LOCK while it is on.

## v0.1.5 changes

- Thumbnail colours: the last-capture thumbnail and focus peaking wrote 0xAARRGGBB
  into RGBA_8888 bitmaps, which swapped red and blue. Pixels are now converted to
  bitmap byte order in one place (`core/pixel_order.h`). This is also why peaking
  showed as amber when its colour was light blue.
- ISO: the ladder comes from the device's own SENSOR_INFO_SENSITIVITY_RANGE, so a
  device with a minimum of 12 offers 12.
- Focus: LENS_FOCUS_DISTANCE is in diopters on calibrated lenses. The UI now shows
  distance as 1/diopters (cm or m) and shows raw values on uncalibrated lenses. The
  slider uses 256 steps. The AF status readout used the wrong CONTROL_AF_STATE
  codes; it now matches the Camera2 values.
- Sliders: only manual controls show a slider. Tapping the value switches to manual
  and reveals the slider. Tapping again, or dragging back to neutral, returns to AUTO.
  This applies to ISO, shutter, focus, WB, EV, tint and zoom.
- Tint: a new G/M control next to WB. It scales green against red and blue.
- Focus peaking: shown only in manual focus. Settings add colour (yellow, red,
  green, blue, white) and behaviour (always in manual focus, or only while the focus
  control is being adjusted).
- Warm white balance: unit test confirms 2500K gives R > 1 and B < 1 (warm, not green).
- Animations: slider reveal, peaking overlay and histogram fade in and out.

## v0.1.4 fixes

- Viewfinder orientation: the camera framework already rotates TextureView frames
  by the sensor angle. The app had applied that rotation a second time, so the
  preview was 90 degrees off and stretched. The TextureView now uses the
  sensor-corrected aspect and only the display rotation (Camera2 reference
  approach). Peaking, which is fed raw frames, uses the full sensor + display angle.
  JPEG/DNG orientation tags are unchanged.
- Tap-to-focus maps the tapped point back to the raw sensor frame.
- Histogram rewritten: correct chroma indexing (the previous RGB curves read the
  wrong chroma samples), full-range BT.601, 256-bin luma and RGB curves, log scale,
  quarter-tone grid, clipping markers, and mean / clipped-share readout.
- Focus peaking rewritten: 3x3 smoothing before Sobel, an adaptive threshold
  (strongest 3% of pixels, with a noise floor), non-maximum suppression for thin
  ridges, reused native scratch buffers, and a double-buffered overlay view.
- Native checks: `tests/native/test_core.cpp` (host build, no Android needed).

## v0.1.3 fixes

- Viewfinder rebuilt without a TextureView matrix: the preview is laid out at the
  sensor's own aspect ratio and rotated with `View.setRotation`, then centred
  (letterboxed). The whole frame is shown, unstretched, matching the saved photo.
- Preview stream now uses the sensor's aspect ratio (4:3 on most phones). A
  screen-shaped stream made the camera crop the sensor, so the viewfinder framed a
  different area than the DNG/JPEG.
- Histogram and focus peaking receive frames again: the repeating request now
  targets the analysis stream whenever the session includes it.
- Focus peaking colour corrected (amber). Tap-to-focus uses buffer-aligned
  coordinates, so focus and metering land on the same point the sensor sees.

## v0.1.2 fixes

- The viewfinder now shows the **whole sensor frame** (letterboxed) instead of a
  centre crop, so framing matches the saved photo and the stock camera more closely.
- White balance direction is now intuitive: **lower Kelvin = warmer**, higher =
  cooler, with 6500K neutral. The manual value is a shift on top of the live AWB
  colour transform and gains, which removes the green cast from warm settings.
- Histogram and focus peaking are on by default and try more camera-stream
  combinations before giving up; if the mode truly can't provide them, a toast says so.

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
