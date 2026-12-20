# ADR-003 — Close-up/zoom artefacts and physics-based capture advice

Status: accepted (2026-12-19). Evidence level: hypothesis + model; device confirmation pending.

## Problem
A close-up eye photo from the owner's S24 shows severe blocky artefacts (smooth patches with hard block edges, a lattice of roughly 60–80 px in the 4080 px original). Rain and fog shots show smeared distant texture.

## Physics and evidence
- **Module geometry** (Camera2, model-level). The main module is 5.4 mm on an 8.16×6.12 mm sensor (≈23 mm eq., OIS, closest focus 10 cm). The ultra-wide is 2.2 mm on 5.6×4.2 mm (≈14 mm eq., fixed focus). The telephoto is 7 mm on 3.65×2.74 mm (≈66 mm eq., OIS, closest focus **50 cm**). From these, the native zoom ratios are 0.59× and 2.9×.
- **Lens choice is made by the logical camera.** In daylight, 3× used the telephoto. Below the telephoto's 50 cm closest focus, a logical camera must serve 3–10× from the **main** module. The crop factor is then zoom/1, so at 10× only 1/c² = **1 %** of the main sensor's pixels reach a 12 MP JPEG: 100× upsampling.
- **Upsampling explains the artefact size.** Upsampling by c magnifies the source-pixel grid and the ISP's tile-based denoise and sharpening by c. At c ≈ 8–10, 8-pixel processing tiles become 64–80 px blocks, which matches the observed lattice. Shot noise (SNR ∝ √N per pixel) is unchanged by cropping, but the visible noise grain is magnified c times, so the ISP smooths harder. The result is flat patches with hard edges.
- **The 30 fps preview at 1/50 s and ISO 250 indoors** (report) also puts close-up handheld shots near the motion-blur limit once cropped. The equivalent focal length scales with crop.

**Most likely cause:** a very close subject plus a high zoom ratio → main-module crop with extreme upsampling, possibly combined with focus at the closest-focus limit. JPEG quantisation alone cannot produce 64 px blocks. Night or Portrait multi-frame processing at the focus limit is the alternative hypothesis. The owner is asked which mode and zoom were used.

## Decision
1. Measure, don't guess. Each capture records the active physical module, the **crop factor** (zoom ÷ module native ratio), AF state, focus distance (diopters), ISO, exposure and the true **press→exposure shutter lag** (`SENSOR_TIMESTAMP` on the REALTIME clock). These go to Camera Lab and its private export.
2. Show live advice with hysteresis (3 samples to show, 5 to hide):
   - *Too close to focus*: focus ≥ 97 % of the closest distance and AF cannot focus;
   - *Hold steady*: exposure t > k/f_eq, with k = 4 with OIS and 1 without, and f_eq including the crop;
   - *Digital zoom — move closer*: crop ≥ 2.5, i.e. less than 1/6 of the pixels are used.
3. Don't fabricate detail. A future zoom pipeline may use multi-frame super-resolution, the only method that adds real samples (Wronski et al. 2019). Single-image "enhancement" must be labelled as an estimate.

## Reconsider when
Device data shows the artefact with a crop factor below 2.5, or with focus confirmed (AF state 4). Then investigate the extension processing path or an intermediate buffer.
