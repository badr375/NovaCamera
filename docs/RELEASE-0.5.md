# NovaCamera 0.5 — the first NovaCamera, not a diagnostic camera

## What you'll see
- **New camera interface (original design).**
  - Top bar: flash, **HDR Auto/On/Off**, **timer** (off/3 s/10 s), **aspect ratio** (3:4, 9:16, 1:1, 4:5) and **photographic style**.
  - A full-width viewfinder with a **live level**, optional **grid** and **face brackets**.
  - Lens chips (0.6× · 1× · 2× · 3× · 10×): tap for a smooth, log-interpolated zoom, or **drag across them as a zoom dial**, with haptic ticks at each lens.
  - A centred **mode carousel**: tap, or **swipe on the viewfinder**.
  - A gallery thumbnail with a processing ring, the shutter, and flip.
- **Modes:**
  - **Photo**: Nova finishing in your chosen style.
  - **Social**: Vivid style, 4:5 by default.
  - **Portrait**: device bokeh.
  - **Night**: device multi-frame night.
  - **Video**: 4K when available, stabilised, with sound.
  - **RAW**: DNG + JPEG.
- **Nova finishing on every Photo/Social shot**, integrated in capture.
  - The phone captures **Ultra HDR**. NovaCamera reconstructs the scene's HDR radiance from the gain map and applies its own tone mapping:
    - halo-free highlight and shadow compression in high-contrast scenes;
    - contrast expansion and haze removal in flat light;
    - edge-aware clarity;
    - a scene-adaptive highlight shoulder, so recovered skies keep gradation;
    - colour with **skin-tone protection**.
  - It re-encodes a new gain map, so the result is still **Ultra HDR** on HDR screens.
  - A camera JPEG is saved instead if processing fails or falls behind, so no shot is lost.
- **Photographic styles** with live preview in the viewfinder: Natural, Vivid, Warm, Cool, Dramatic, Mono.
- **Automatic HDR:** the live scene analysis measures dynamic range, clipped highlights and backlight. The HDR chip lights when HDR is doing real work, and its strength adapts per shot.
- **AI Director:**
  - scene recognition (People, Night, Backlit, High contrast, Close-up, Landscape), using EV100 from aperture, shutter speed and ISO plus scene statistics;
  - guidance with hysteresis: level the horizon, headroom, subject cut by the edge, backlit subject, low light (**tap to switch to Night**), hold steady, too close to focus, move closer instead of digital zoom.
- **Gallery:** swipe, pinch or double-tap to zoom, share, delete, and an info sheet (exposure, ISO, lens, Nova processing). The window runs in **HDR colour mode**, so Ultra HDR photos display their extra highlight range on the S24.
- **Pro controls:** tap to focus and meter, hold to lock, drag for exposure, double-tap to reset, volume keys as shutter, and capture priority (Fast/Quality/Instant) in Settings. Camera Lab and Diagnostics remain under Settings.

## Evidence
- **Finishing engine:** 7 tests, including HDR highlight recovery, skin protection and tile invariance. The before/after on the owner's flat overcast S24 photos (sandbox only) shows richer greens, crisper fronds and more depth.
- **Director:** 7 tests (EV equation, backlight, scene and HDR decisions, guidance priority, face mapping, log zoom).
- Totals: **70 unit and Robolectric tests**, lint with 0 errors. The UI layout was rendered with Robolectric native graphics for design review.

## Honest limits (need the phone)
- Ultra HDR in-memory capture, the gain-map round trip, processing time (~1–2 s expected), and face detection through CameraX interop on the S24 are all untested on hardware. Fallbacks are in place for each.
- Zoom stops at the HAL's 10×. NovaCamera doesn't fake longer zoom.
- Night and Portrait use Samsung's processing, plus Nova colour only.

## One device check (about 10 minutes)
1. Photo in a **backlit** scene (window behind a person): does the HDR chip light? Compare the shot with Samsung's camera.
2. Each style once. Does the viewfinder preview roughly match the saved photo?
3. **Gallery:** do HDR photos look brighter in the highlights than in Samsung Gallery?
4. **Video:** 20 s while walking. Is it stable, with sound?
5. Swipe between modes, and use the zoom dial. Report anything that stutters or fails.
