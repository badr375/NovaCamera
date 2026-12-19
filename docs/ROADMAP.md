# NovaCamera roadmap

Status as of 2026-12-19: bootstrap and planning only.

| Milestone | Deliverables / exit criteria | Status |
|---|---|---|
| M0 — S24 probe | Native Android project and reproducible CI debug APK; sanitized capability JSON export; basic preview and capture exercised on physical S24; documented limitations. | Next |
| M1 — Core camera | Permission/lifecycle, responsive viewfinder, reliable shutter, gallery saving, focus/exposure and verified lens selection. | Planned |
| M2 — Premium UI | Distinct visual identity, polished gestures/animations, accessible controls and lens transition behavior; device usability/latency tests. | Planned |
| M3 — Rendering | Controlled dataset and native baseline, independent color/tone research, photography/social looks, measurable regressions and A/B comparison. | Planned |
| M4 — Computational pipeline | Investigate RAW, frame fusion, HDR/night/noise/texture; enable only proven, robust implementations. | Planned |
| M5 — AI Director | On-device preview analysis, crop/rectangle and recommendation engine, confidence, live responsiveness and safe user-approved control. | Planned |
| M6 — Advanced modes | Evaluate portrait, video, stabilization and other modes per measured accessible capabilities. | Planned |
| M7 — Broader device support | Capability-gated rollout, per-device validation, regression suite and distribution strategy. | Planned |

## Priority
Do not start by building cosmetic controls for unsupported or untested modes. Establish the real camera engine and reliable test loop first.

A milestone is complete only after documented acceptance criteria and owner approval. Research may run in parallel on non-overlapping branches, but features are not merged solely because they look good in a mockup.
