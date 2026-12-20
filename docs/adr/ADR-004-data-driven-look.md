# ADR-004 — Data-driven rendering calibration on public RAW data

Status: accepted (2026-12-20). Evidence: real RAW data (public dataset) plus synthetic tests. Not device-verified on the S24.

## Data policy
- **Primary corpus: HDR+ Burst Photography Dataset** (Hasinoff et al., SIGGRAPH Asia 2016), CC-BY-SA, downloaded anonymously from `gs://hdrplusdata`.
  - Contents: real Camera2 DNG bursts from Nexus and Pixel phones, per-frame lens-shading maps, the aligned+merged RAW (`merged.dng`) and Google's finished JPEG.
  - Use is scientific: development and benchmarking in the sandbox only. **No dataset images or derived renders are committed or redistributed.** Only aggregate metrics and fitted scalar parameters enter the repository. The README asks for tasteful use and the paper citation, which we provide.
- **No licensed Galaxy S24 RAW samples exist publicly.** Samsung's Expert RAW and Pro-mode DNGs are processed, JPEG-XL-compressed linear DNGs, not sensor mosaics, so they're unsuitable even if they were available. S24 specifics come from model-level Camera2 metadata (the owner's report) and simulation.

## Findings
1. **Camera2 RAW is not lens-shading corrected.** The HDR+ sidecar maps reach 4.4× gain in the corners (> 2 stops), with channel-dependent colour shading. Rendering without them gives visibly dark, tinted corners. → `ShadingMap` support in normalisation and in the global pass (tested: a synthetic vignette is flattened to within 2 %).
   - **S24 open question:** the HAL lists the shading-map mode ON, but the map isn't in its result keys. Whether it delivers the map on request is the main hardware question for the next device session.
2. **Some DNGs carry only ColorMatrix + CameraCalibration** (no ForwardMatrix). → A DNG-spec ColorMatrix path with Bradford adaptation; the as-shot neutral maps to D50 (tested).
3. **The look was too flat.** Renders of the same `merged.dng` compared with the HDR+ final JPEG: mean CIEDE2000 after a σ = 1 blur at 480 px wide, which isolates tone and colour from noise and texture.

   | Setting | Train dE (5 scenes) | **Held-out dE (3 scenes)** |
   |---|---|---|
   | Previous defaults (key 0.18, sat 1.0, detail 1.15) | 10.5 | 9.18 |
   | Fit 1 (key 0.12, sat 1.3, detail 1.5) | 6.66 | **6.83** |
   | Fit 2, wider grid (key 0.08, sat 1.4, detail 2.5, contrast 0.9) | 5.22 | 9.61 ← **overfit, rejected** |
   | Fit 1 + edge-aware detail gain (adopted) | 6.67 | **6.81** |

4. **Detail 1.5 created a halo** at a 16:1 step: 27 vs 42 codes beside the edge. Blur-based colour metrics can't see halos; the rule-based test caught it. → Edge-aware detail gain g = 1 + (d−1)·τ²/(τ²+m²), τ = 0.25 log units. No halo, with an equal or better colour score.
5. **A single exposure key doesn't fit all scenes.** Dark and backlit scenes prefer a lower key, bright scenes a higher one. → Scene-adaptive exposure is the next tone item (key from the histogram or scene class, cross-validated).

6. **Denoise benchmark with a real reference.** The input is the reference burst frame. The reference is the aligned+merged burst (same geometry, ~6× lower noise variance). Tone is neutralised, and per-channel gain/offset is fitted out because single and merged frames carry slightly different white balance, which otherwise dominates PSNR. 3 real low-ISO scenes; 4 simulated high-ISO scenes (merged RAW plus Poisson–Gaussian noise, S = 2e-3, O = 2e-5).

   | Variant | Real PSNR / SSIM | Simulated PSNR / SSIM |
   |---|---|---|
   | No denoise | 37.77 / 0.956 | 20.45 / 0.415 |
   | Old chroma (cross-guided only) | 34.27 / 0.952 ← **destroyed real colour texture** | — |
   | Wiener chroma only | 37.76 / 0.963 | 22.49 / 0.501 |
   | Luma 1.0 k 2 + Wiener chroma | 38.21 / 0.970 | 25.07 / 0.600 |
   | **Luma 1.0 k 4 + Wiener chroma (adopted)** | 38.19 / 0.970 | **26.00 / 0.643** |
   | Luma 1.0 k 8 + Wiener chroma | 38.05 / 0.969 | 25.77 / 0.638 |

   Root cause of the old loss: a cross-guided filter models chroma as a local linear function of luminance, so colour texture uncorrelated with luminance is erased whatever eps is set to. Fix: **local Wiener (Lee) restoration** of the smoothed-away residual, g = max(0, v − n)/v. Single-frame denoising tops out near 26 dB at high ISO, which quantifies the case for multi-frame merging (ADR-002 phase 3).

## Decision
- Defaults (`Looks.SOCIAL`): key 0.12, saturation 1.3, detail 1.5 (edge-aware), local strength 0.6, contrast 1.0.
- `Looks.PHOTOGRAPHY` is more restrained: saturation 1.15, detail 1.3, sharpen 0.25. Its preference vs Social is to be validated by blinded pairwise tests.
- **The reference look (HDR+) is a benchmark, not a goal to copy.** It is one well-regarded rendering. We fit to it only to remove gross flatness, then diverge deliberately and with evidence.

## Tools (`tools/lab/`)
- `export_dng.py`: DNG → lab format (mosaic, metadata, shading map; `--half` same-CFA 2×2 binning).
- `LabRunner` (JVM test, skipped unless `NOVA_LAB_JOBS` is set): the production renderer on lab files.
- `rgb2png.py`: converts LabRunner output to PNG.
- `fit_look.py`: CIEDE2000 coordinate-descent fit with a train/test split.
- `bench_denoise.py`: PSNR/SSIM against merged bursts, real or simulated noise (`export_dng.py --sim=S,O`).

## Reconsider when
- S24 RAW+JPEG pairs or blinded owner preferences contradict the fitted look.
- A larger corpus (more of the 3640 bursts) changes the held-out optimum.
