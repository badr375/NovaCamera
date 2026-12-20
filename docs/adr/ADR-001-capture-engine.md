# ADR-001 — Capture engine: CameraX with Camera2 interop

Status: accepted (2026-12-19).

**Problem.** We need reliable lifecycle, preview and still capture now, and room for RAW bursts and per-frame control later.

**Alternatives.**
1. CameraX only.
2. A direct Camera2 engine.
3. **CameraX plus Camera2 interop, with a Camera2 path added only where a measured need exists.**

**Evidence (owner S24, Android 17).**
- The logical back camera switches all three rear modules by zoom ratio.
- RAW_SENSOR at full size runs at 33 ms per frame, with one RAW buffer.
- The vendor extensions are NIGHT, BOKEH and FACE_RETOUCH.
- There is no PRIVATE reprocessing (so no CameraX ZSL); `CONTROL_ENABLE_ZSL` is accepted.

CameraX 1.5.3 exposes Ultra HDR, RAW+JPEG, extensions, physical-camera selection and capture-latency estimates.

**Decision.** Option 3. `CameraEngine` owns the session behind generation guards. Pure policy and physics live in testable modules.

**Reconsider when** a measured requirement can't be met through interop: RAW burst throughput, per-frame exposure bracketing, or frame-accurate ZSL selection. The likely trigger is the multi-frame pipeline (ADR-002, phase 3).
