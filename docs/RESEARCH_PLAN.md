# NovaCamera research and engineering plan

This is the living plan derived from the master directive and the scientific directive. Each item carries its evidence state:

| State | Meaning |
|---|---|
| **R** | researched / designed |
| **S** | synthetic-validated |
| **B** | builds in CI |
| **D** | device-verified |

## Biggest weaknesses, ranked by user impact (2026-12-19)
1. **Rendering is flat and soft**, with smeared texture in fog, rain and crops. → ADR-002 RAW pipeline. Phase 1 is **S/B**; device integration is next.
2. **Catastrophic close-up/zoom artefacts.** → ADR-003: measurement plus live advice is **S/B**. A multi-frame zoom pipeline is planned.
3. **Shutter latency** (~0.16–0.22 s to capture-start) and **1.0–1.2 s save**. → True sensor-timestamp lag in Camera Lab (**B**). HAL ZSL hint (**B**, unmeasured). Measure, then choose the default mode.
4. **No objective evaluation loop.** → Camera Lab v2 with CI statistics and export (**B**). Next: guided test session, RAW+JPEG pair analysis tooling in the sandbox (Python/JVM).
5. Premium UI, AI Director and video: after the imaging foundation, in parallel where independent.

## Data strategy (owner directive, 2026-12-20)
Development uses public, appropriately licensed data and simulation, not the owner:
- the HDR+ burst dataset (real Camera2 DNG bursts, merged references, shading maps);
- an S24 sensor simulator (model-level CFA, 10-bit white level, Poisson–Gaussian noise).

No licensed S24 sensor-mosaic DNGs exist publicly (ADR-004). Device tests are requested only for hardware-specific questions, batched into single sessions (see below).

## Status of the imaging core (2026-12-20)
- Look calibrated on real RAW: held-out CIEDE2000 9.18 → 6.81. **R/S/B**, real-data validated.
- Lens shading correction plus the ColorMatrix colour path. **S/B**, real-data validated.
- Wiener-restored denoise: +0.4 dB at real low ISO, +5.6 dB at simulated high ISO. **S/B**, real-data validated.

## Pending hardware-only questions (batched into ONE future device session)
1. Does the S24 HAL deliver `STATISTICS_LENS_SHADING_CORRECTION_MAP` when the map mode is ON? Otherwise, is its RAW already shading-corrected?
2. The S24 noise profile values per ISO (read automatically from capture results; no manual work).
3. Phone timing of the tiled renderer and thermal behaviour.
4. Shutter lag: Fast vs Instant (HAL ZSL hint).
5. Which mode and zoom produced the blocky close-up.

All of these will be collected by one automated Camera Lab "device survey" run; that build is the next deliverable.

## Next actions (in order)
0. ~~Owner RAW session~~ replaced by public data plus simulation (above). Kept below only as the eventual device-confirmation step.
1. **Owner session (one sitting, ~10 min), later, automated.**
   - RAW mode: 3 scenes (bright outdoor, indoor, dim), plus one flat-field shot (overcast sky or white wall, defocused), at 0.6×, 1× and 3×.
   - 10 shots each in Fast and Instant.
   - Export the Lab session. Share the DNG+JPEG pairs privately.
2. Analyse the pairs in the sandbox:
   - shading present?
   - linearity and black level;
   - colour versus the ISP and the stock look.

   Then tune the RenderParams defaults.
3. Integrate the **Nova** mode on device: tiled render in a background executor, thermal-aware, with DNG fallback. Then measure timings.
4. Optimise the hot loops: denoise first (55 % of time). Options are a separable guided filter in NEON (NDK) or Vulkan compute.
5. Multi-frame RAW merge (ADR-002 phase 3). This needs the Camera2 burst path (ADR-001 trigger).

## Rules we hold ourselves to
- Synthetic validation is not device validation.
- No fabricated detail is presented as captured.
- Owner photos and reports never enter the repository.
