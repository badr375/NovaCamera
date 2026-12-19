# Product and engineering specification

## Goal
A premium, reliable Android camera for everyday photography, developed and validated first on the owner's Galaxy S24. Expand compatibility only after the reference experience is reliable. Design an original, visually distinct interface that feels fast and intuitive.

## Product modes
- **Photo:** responsive capture, accessible focus/exposure control and supported lens switching.
- **Photography:** prioritize faithful subject tones, highlight detail, texture, and restrained processing.
- **Social:** intentionally attractive but natural rendering and optional aspect ratios appropriate to social sharing; no forced edits, uploading, or appearance changes.
- **AI Director:** analyze low-resolution preview frames on-device, identify subjects/scene type and candidate compositions, score candidate framing choices using meaningful photographic criteria, and overlay a recommended rectangle with a confidence indication. User can accept, dismiss, or reframe. On acceptance choose feasible physical lens/digital crop and conservative exposure/focus requests, preserving the user's control.
- **Video, Portrait, Night and other modes:** staged after hardware diagnostics; only enable when supported or provide a clearly identified quality-tested fallback.

No feature may be described as guaranteed to select the universally “perfect” photograph. Recommendations depend on scene, aesthetic preferences, technical constraints, uncertainty, and user choice.

## Architecture proposal (subject to M0 design review)
- app/ui: native Kotlin Android UI, original controls and accessible touch targets; responsive preview separate from UI work.
- camera: camera discovery, permission and lifecycle, camera session/capture, lens selection, focus, exposure, stabilization and format capability checks; explicitly handle errors and disconnects.
- capabilities: immutable sanitized capability snapshot and feature-policy layer; support status = native, custom fallback, unsupported or unverified. Avoid identifying individual devices via serials/IDs.
- imaging: sensor-specific metadata and calibration, color conversion and white balance, tone curves, local tone mapping, noise/texture tradeoffs, optional multi-frame fusion/HDR. Evaluate native JPEG/HEIF/RAW outputs before any custom pipeline. Avoid double-processing ISP-rendered images. Preserve lifecycle and latency constraints; keep original capture where feasible.
- director: lightweight on-device scene/subject detection, candidate crop generation, composition scoring, temporal smoothing, confidence, and transformation from analysis to preview/capture coordinates; obey physical lens and crop bounds.
- quality: repeatable scene fixtures, unit/instrumentation tests, device logs, timings, baseline comparisons and regression summaries.
- media: Android storage/gallery integration; retain metadata only as needed and handle location permissions independently.

Use small interfaces and injectable backends. Keep processing decisions testable off-device where useful. Prefer robust capability detection to hardcoded marketing specifications. Do not assume Samsung's stock camera's proprietary pipelines are accessible.

## Image-quality research plan
1. Build a stable native capture baseline. Characterize actual accessible sensor/camera metadata and native output.
2. Collect controlled reference pairs with owner-provided phones/images under matched framing, exposure intent and lighting, with permission and repeatable protocol. Document sensor/camera settings, scene conditions, output format, and alignment tolerances.
3. Evaluate neutral/color-chart accuracy, skin-tone rendering (with consent), highlights/clipping, exposure consistency, detail/noise tradeoffs, motion/ghosting, shutter latency and user preference. Use objective metrics where appropriate and blinded side-by-side comparisons for aesthetic claims.
4. Iterate independent tone/color algorithms using licensed/public or owner-supplied data. Keep training/evaluation sets separate; test daylight, indoor mixed light, backlight, night, portraits, landscapes, moving subjects, high contrast and multiple lenses.
5. Validate results on the real target phone with reproducible measurements and honest limitations. Apple algorithms and private sensor/ISP pipelines are not accessible via ordinary Android APIs; exact equivalence is not promised.

## Device support and software evolution
- M0 targets the user's specific Galaxy S24, not assumptions about every S24 variant.
- Learn its API/OS release and exposed hardware via application runtime. A capability matrix gates features.
- Broaden devices incrementally with independent capability reports and physical testing.
- Monitor release notes and emerging camera features for inspiration; evaluate platform feasibility and independent design. No promise of instant replication when another vendor updates its app. Implement/test/release only when ready.

## Privacy and constraints
Camera and photo data stay on-device by default. Request only necessary Android permissions. No cloud inference, telemetry, dataset collection, API keys, paid subscriptions, tracking, or photo uploads without separate owner approval. Default diagnostic export excludes identifiers, exact location, image pixels, personal filenames and secrets. Let users review exports before sharing.

## Definition of success
First establish build, install, reliable preview and capture, then demonstrate measurable quality and stability improvements over the app's own baseline. Visual polish and algorithms are not substitutes for a reliable camera engine. User retains final control over framing and capture.
