# ADR-002 — NovaCamera RAW rendering pipeline

Status: phase 1 implemented as a reference (2026-12-19). Device validation is pending.

## Problem
Third-party ISP JPEGs on the S24 look flatter and softer than the stock camera. Fine texture smears in rain, fog and digital crops. Samsung's full pipeline isn't available to other apps; only NIGHT and BOKEH extensions are. Owning the rendering is the only path to a consistently better look.

## Physics and maths used
- **Sensor model.** Poisson–Gaussian noise, Var[x] = S·x + O, from `SENSOR_NOISE_PROFILE`. SNR = x/√(Sx+O). Averaging N aligned frames divides the variance by N (the basis for phase 3).
- **Order of operations.** Black/white normalisation → white-balance gains (Bayer) → demosaic (Malvar–He–Cutler) → denoise (linear camera space, where the noise model is valid) → camera→XYZ D50 → output primaries → tone mapping (log luminance) → gamut compression → OETF.
- **Colour.** This is the DNG model: ForwardMatrix, ColorMatrix and CalibrationTransform, interpolated linearly in mired at the CCT found by fixed-point iteration. The as-shot neutral maps exactly to D50 (tested). Output is Display P3 by default; the S24 advertises P3 JPEG capture, and the panel is wide-gamut.
- **Denoise.** Guided filter (He et al.) with eps = k·σ², so only structure below the noise floor is smoothed. Chroma is smoothed at half resolution, guided by luma. Texture with contrast above noise survives, which avoids watercolour foliage.
- **Tone.**
  - Global key: log-average luminance (Reinhard 2002), partially corrected so we trust the camera's AE.
  - Base/detail split: guided filter on downsampled log luminance. The base is compressed toward the key only when its 0.5–99.5 % range exceeds the target, so there are no halos (tested).
  - Mid-frequency detail gain; fine detail cored at 2σ before sharpening (no noise sharpening).
  - Filmic shoulder (Narkowicz ACES fit).
  - Hue-preserving gamut compression toward grey instead of per-channel clipping.
- **Precision.** Float32 planes; double for colour matrices and box-filter accumulators. Non-finite values are replaced at each boundary. The inverse refuses singular matrices.

## Engineering
- **Memory.** An untiled 12.5 MP render ran out of a 512 MB heap. The tiled version (512 px tiles, 24 px overlap, one global low-resolution pass) peaks at ~100 MB. Tiled and untiled output match within 2 codes (tested).
- **Speed (JVM, 4 cores, synthetic 4080×3060).** 2.7 s total; denoise 1.5 s, tone 0.7 s, demosaic 0.2 s. These are not phone numbers.

## Unknowns (to resolve with owner RAW+JPEG pairs from RAW mode)
1. Whether Samsung RAW is already **lens-shading corrected**. The shading map is not in the result keys. If it isn't, implement flat-field or self-calibration (RAW vs ISP JPEG low-frequency ratio).
2. Whether the RAW is linear, and whether the black level holds at high ISO (no dynamic black level).
3. Per-module colour consistency (UW, main and tele have different CFA phases and calibrations).
4. Default exposure key and look targets: tune against the ISP JPEG and the stock camera, using blinded preference.

## Phases
1. Reference single-frame renderer. **Done.**
2. Device integration as a **Nova** mode: RAW in memory → tiled render → JPEG (P3 ICC), with DNG fallback if rendering fails. Native/GPU port of the hot loops if phone timings require it.
3. Multi-frame RAW: burst at 33 ms → tile alignment (coarse-to-fine pyramid, L1/L2, sub-pixel; Hasinoff 2016) → robust Wiener-style merge weighted by the noise model and alignment residual (motion → reference frame) → phase-2 renderer.
4. HDR output: Ultra HDR gain map from scene-referred data. Multi-frame super-resolution for zoom (Wronski 2019): real extra samples, never invented detail.

## Reconsider when
Owner pairs show the ISP's demosaic or denoise beats ours at equal noise, or phone timings exceed ~1.5 s after native optimisation.
