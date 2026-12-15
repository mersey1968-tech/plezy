# Film cadence and native 2160p black-only investigation (source-only)

Base: B54 startup-recovery, commit 854d51c35499d3a4060016a8965457d657e4d107.
No APK or CI run requested. No changes to shaders, output formats, audio,
decoder selection, cadence scheduling, frame-rate matching, or native 4K.

## Finding: original midpoint scheduler
Pinned Shining V10 source ee34e2e963773ca3408dad198279365f968fd69b
generates scheduleMidpoint() only for srcH == 720 and 50 Hz.
Its successful 25 fps result cannot be assumed for 23.976 fps material.

## Phase 1: instrument, then diagnose
- Collect original media PTS deltas and Media3 scheduled release-time deltas.
  For 24000/1001 fps the expected interval is 41,708.333 microseconds.
  For 24.000 fps it is 41,666.667 microseconds; measure the mean rather
  than rounding the two rates to the same integer.
  Also instrument the following independent source rates (diagnostic reference
  only, not used in display or frame scheduling):
  
  | Source fps | Frame period (ms) | Clean 1:1/2:2 display target |
  | --- | ---: | --- |
  | 25 | 40.000000 | 50 Hz |
  | 29.97002997 (30000/1001) | 33.366667 | 59.94 Hz |
  | 30.000 | 33.333333 | 60 Hz |
  | 50 | 20.000000 | 50 Hz |
  | 59.94005994 (60000/1001) | 16.683333 | 59.94 Hz |
  | 60.000 | 16.666667 | 60 Hz |
  
  Keep fractional and integer families distinct; running 29.97/30 at the
  wrong 59.94/60 family can add periodic frame irregularities. Reset diagnostic
  counters when the reference period changes. The 25/50 path is a control
  and must retain its verified behavior.
- Read confirmed display mode and actual Hz, decoder output/drop counts.
- For the Shining GPU path, use the existing EGL frame-timestamp extension
  and native timing probe. Report actual presentation interval mean/min/max
  in nanoseconds and outliers. The report covers EGL buffer presentations
  (which may include duplicate frames), not necessarily unique decoded frames.
- Compare 120 seconds per rate (23.976, 24, 29.97, 30, 59.94, and 60; 25/50
  as controls) with Shining off/on where eligible, identical output mode. Playback-only logs appear at 30-second intervals, no per-frame
  log or extra on-screen overlay. Report statistics also via getStats().
- The native direct/tunneled path may not send per-frame metadata callbacks.
  Absent callbacks must be recorded as unavailable, not evidence of smooth
  playback. Native decoder scheduled release is NOT actual HDMI presentation.
  If needed, collect device-side SurfaceFlinger timing with a supported system
  diagnostic mechanism, without altering the native video path.
- No motion fix should be selected until the measurements distinguish
  metadata/rate mismatch, decoder release irregularity, GPU frame starvation,
  and compositor timing. A 24 Hz output for 23.976 fps differs by one full
  frame period every ~41.7s without clock adjustment. Constant irregularity
  suggests a different problem. Do not change working 25/50 and 24.000 paths.

## Phase 2: strict native 2160p black-only feasibility gate
The previously saved NativeYuvCapabilityProbe(1).kt tests extension
advertisement, shader compilation, and small FBO format allocation only.
It explicitly does NOT test actual decoded-frame YUV sampling, writeability,
or displayed precision. The earlier test.yuv experiment had judder and no
sharpening, so do not revive its alternate rendering path.

A fresh device-side proof must show:
1. An actual unprotected hardware-decoded 2160p HDR10 frame remains in
   native 10-bit YUV/P010, with a usable decoder-owned buffer access contract.
   An advertised extension or successful synthetic allocation is not enough.
2. The Y plane can be changed with synchronization and no extra frame copy,
   RGB intermediate, scaling, re-encoding, SDR conversion, or reduced output
   bit depth. Chroma samples and legal signal range must be preserved exactly.
3. The original HDR10 color space/transfer, mastering/static metadata and
   timing reach the display; a no-op pass produces identical frame values
   and presentation behavior. Do not touch Dolby Vision.
4. Only then evaluate a gentle monotonic near-black adjustment confined to the
   lowest luma values. Preserve black and identity above the selected range.
   Quantization can merge near-black 10-bit codes; validate with PLUGE and
   shadow ramps and reject visible banding or crushed detail.
5. Compare 120 seconds at 23.976 and 60 fps with processing off/on. No
   additional drops, missed cadence or sustained GPU/decoder overload.

Do not integrate a pixel modification yet: no actual Shield buffer capability
or display fidelity has been proven. The direct SurfaceView path is the
reference and remains unchanged if this gate fails.
