# ADR-005 — Integrated Nova finishing on the ISP's Ultra HDR output

Status: accepted (2026-12-20).

**Problem.** The owner saw no visible difference from earlier releases, and HDR made little difference. The RAW renderer (ADR-002) is not yet validated on S24 RAW: lens shading is unknown, and the RAW path needs device data. Waiting on it would delay any visible quality improvement.

**Decision.** For Photo/Social, capture **Ultra HDR (JPEG_R)**, which the S24 supports natively. Reconstruct the scene-referred HDR from the gain map (Ultra HDR v1.1 formula), then apply Nova finishing:
- adaptive compression or expansion;
- haze veil removal;
- edge-aware clarity;
- a scene-white shoulder;
- styles with skin protection.

Re-encode a gain map, so HDR displays keep the extra range.

This is **not double processing of noise**: denoising and demosaicing stay with the ISP. Only tone and colour are re-rendered, from HDR data the ISP itself provided.

**Why it's visible.** The ISP's SDR clips or compresses highlights that the gain map still holds. Reconstructing them and tone-mapping our way recovers sky and window detail. Flat scenes get scene-adaptive contrast.

**Safety.**
- Processing runs on one background worker with a queue of at most 2.
- Any failure, or a busy queue, saves the original camera JPEG.
- EXIF is preserved and the orientation is written to the tag (pixels are not rotated: less memory, no resampling).

**Reconsider when** the RAW pipeline is validated on S24 data and beats this path in blinded comparisons. RAW then becomes the source for Photo, with this engine as its tone stage.
