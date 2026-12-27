# Video research: MCPro24fps and Motion Cam Pro

Notes gathered on 2026-12-21 from public pages. This file keeps our own summary, not the source text.

## Sources read

- MCPro24fps: codec and container settings guide (mcpro24fps.com, settings-media/video-codec)
- MCPro24fps: full specification (mcpro24fps.com/full-specification)
- MCPro24fps: first-setup guide, Manuals+, Google Play listing, XDA and Reddit threads
- Motion Cam Pro: user guide 4.0.5, Epic Tutorials article (2026), Google Play listing, Reddit threads
- Android platform docs: Camera2 (`ImageFormat.YCBCR_P010`, "Android YUV P010 format", developer.android.com
  ImageFormat reference, checked 2026-12-27), MediaMuxer, HDR video capture,
  thermal headroom (`PowerManager.getThermalHeadroom`)

## What MCPro24fps does (from the guide)

1. Codec list shows only codecs with a hardware encoder on the phone.
2. 8-bit and 10-bit are separate. The 10-bit row is for HEVC only and is hidden when the phone
   cannot record it. The default is 8-bit.
3. 10-bit is limited by frame rate and frame size.
4. Bitrate is set from 1 to 500 Mbps (default 50). A value above the encoder's stated limit is shown in
   red but can still be chosen.
5. Bitrate modes come from what the encoder supports.
6. Container: MOV, MP4 (app muxer) or System (Android muxer).
7. Resolution and frame rate come from what the camera API reports.

## What Motion Cam Pro does (from the guide and listings)

1. Lens, resolution and frame rate are chosen from a bottom bar.
2. Frame rates the camera reports are shown as supported. "Show other frame rates" reveals the rest,
   marked as unsupported but still selectable.
3. The status overlay shows dropped frames.
4. Recording stops only when storage is nearly full.

## What this means for CineRaw

- Show only sizes and frame rates that this phone's encoder and camera accept, grouped by codec and
  bit depth. Keep the other combinations out of the list.
- 10-bit is a separate choice, shown only for HEVC.
- Bitrate defaults to the encoder's maximum. It is lowered only when free storage cannot hold 10
  minutes.
- Heat does not stop a running recording. Only free storage stops a clip.
- Rec.2020 is offered in Settings. Where the phone cannot give it, the clip is Rec.709 and the status
  line says so.
