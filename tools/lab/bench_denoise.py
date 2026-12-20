#!/usr/bin/env python3
"""Denoise benchmark with a real low-noise reference: a single burst frame (the HDR+ reference
frame) versus the aligned+merged burst of the same scene (~6x lower noise variance, same geometry).
Tone mapping is neutralised (fixed gain, no local TM/detail/sharpen) so only noise handling differs.
Reports PSNR (dB) and SSIM in 8-bit sRGB."""
import json, os, subprocess, sys, numpy as np
from skimage.metrics import peak_signal_noise_ratio as psnr, structural_similarity as ssim

lab, repo = sys.argv[1:3]
PFX = os.environ.get("PREFIX", "s_")
scenes = [s for s in sorted(f[len(PFX):-5] for f in os.listdir(lab) if f.startswith(PFX) and f.endswith(".json"))
          if json.load(open(f"{lab}/{PFX}{s}.json")).get("noise") and os.path.exists(f"{lab}/m_{s}.json")]
neutral = {"output": "srgb", "localStrength": 0, "detail": 1, "sharpen": 0, "contrast": 1, "saturation": 1, "exposureGain": 2.5}
cands = json.loads(os.environ["DN_CANDS"]) if os.environ.get("DN_CANDS") else {
    "none": {"lumaDenoise": 0, "chromaDenoise": 0},
    "chroma only": {"lumaDenoise": 0, "chromaDenoise": 1},
    "default (luma 0.5, k 2)": {"lumaDenoise": 0.5, "chromaDenoise": 1, "denoiseK": 2},
    "luma 1.0, k 2": {"lumaDenoise": 1.0, "chromaDenoise": 1, "denoiseK": 2},
    "luma 1.0, k 4": {"lumaDenoise": 1.0, "chromaDenoise": 1, "denoiseK": 4},
    "luma 1.0, k 8": {"lumaDenoise": 1.0, "chromaDenoise": 1, "denoiseK": 8},
    "luma 0.7, k 4": {"lumaDenoise": 0.7, "chromaDenoise": 1, "denoiseK": 4},
}
jobs = []
for s in scenes:
    jobs.append(f"{lab}/m_{s} {lab}/dn_ref_{s}.rgb " + json.dumps(dict(neutral, lumaDenoise=0, chromaDenoise=0)))
    for i, (name, c) in enumerate(cands.items()):
        jobs.append(f"{lab}/{PFX}{s} {lab}/dn_{i}_{s}.rgb " + json.dumps(dict(neutral, **c)))
open(f"{lab}/dn_jobs.txt", "w").write("\n".join(jobs))
subprocess.run(["./gradlew", "--no-daemon", "-q", "-I", os.environ["INIT"], ":app:testDebugUnitTest", "--tests",
                "dev.novacamera.imaging.LabRunner", "--rerun"], cwd=repo, env=dict(os.environ, NOVA_LAB_JOBS=f"{lab}/dn_jobs.txt"),
               check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
def load(p):
    m = json.load(open(p + ".json")); return np.fromfile(p, np.uint8).reshape(m["height"], m["width"], 3).astype(np.float64)

def calibrate(out, ref):
    """Remove global per-channel gain/offset differences (the single frame and the merged burst
    carry slightly different white balance), so the metrics measure noise and detail only."""
    res = np.empty_like(out)
    for c in range(3):
        A = np.stack([out[..., c].ravel(), np.ones(out[..., c].size)], 1)
        coef, *_ = np.linalg.lstsq(A, ref[..., c].ravel(), rcond=None)
        res[..., c] = np.clip(out[..., c] * coef[0] + coef[1], 0, 255)
    return res
print(f"scenes: {len(scenes)}")
for i, name in enumerate(cands):
    ps, ss = [], []
    for s in scenes:
        ref = load(f"{lab}/dn_ref_{s}.rgb"); out = calibrate(load(f"{lab}/dn_{i}_{s}.rgb"), ref)
        ps.append(psnr(ref, out, data_range=255)); ss.append(ssim(ref, out, channel_axis=2, data_range=255))
    print(f"{name:26s} PSNR {np.mean(ps):6.2f} dB  SSIM {np.mean(ss):.4f}   per-scene PSNR {[round(p, 2) for p in ps]}")
