#!/usr/bin/env python3
"""Export a Bayer DNG (+ optional Camera2/HDR+ lens-shading TIFF) into the NovaCamera lab format:
<name>.bin  little-endian uint16 mosaic (width*height)
<name>.json metadata consumed by the Kotlin lab runner (LabRunner test).
Research tooling only; data never enters the repository."""
import json, sys, numpy as np, rawpy, tifffile

def rationals(v):
    v = list(v)
    return [v[i] / v[i + 1] for i in range(0, len(v), 2)]

def tags(path):
    with tifffile.TiffFile(path) as t:
        out = {}
        for page in t.pages:
            for tg in page.tags.values():
                out.setdefault(tg.name, tg.value)
        return out

def bin2(mosaic):
    """Half-resolution Bayer mosaic with the same CFA phase: each output photosite averages the
    four same-colour photosites of a 4x4 block. Shot noise drops by 2x, like a 2x2-binned sensor."""
    h, w = (mosaic.shape[0] // 4) * 4, (mosaic.shape[1] // 4) * 4
    m = mosaic[:h, :w].astype(np.float32)
    out = np.zeros((h // 2, w // 2), np.float32)
    for dy in range(2):
        for dx in range(2):
            plane = m[dy::2, dx::2]  # one CFA colour, (h/2, w/2)
            avg = (plane[0::2, 0::2] + plane[1::2, 0::2] + plane[0::2, 1::2] + plane[1::2, 1::2]) / 4
            out[dy::2, dx::2] = avg
    return np.round(out).astype(np.uint16)

def export(dng, out, shading=None, scale=1, sim_noise=None):
    t = tags(dng)
    with rawpy.imread(dng) as r:
        mosaic = r.raw_image_visible.astype(np.uint16)
        if scale == 2: mosaic = bin2(mosaic)
        pattern = r.raw_pattern  # 2x2 indices into r.color_desc
        desc = r.color_desc.decode()
        # LibRaw resolves BlackLevel/WhiteLevel wherever the DNG stores them (IFD0 or SubIFD).
        black_by_index = [float(b) for b in r.black_level_per_channel]
        black_pos = [black_by_index[pattern[dy][dx]] for dy in range(2) for dx in range(2)]
        white = float(r.white_level)
    colors = [desc[i] for i in pattern.flatten()]  # e.g. ['B','G','G','R']
    code = {"RGGB": 0, "GRBG": 1, "GBRG": 2, "BGGR": 3}["".join(c if c != 'G' else 'G' for c in colors).replace("G", "G")]
    black = black_pos
    meta = {
        "width": int(mosaic.shape[1]), "height": int(mosaic.shape[0]), "cfa": code,
        "black": black[:4], "white": white,
        "neutral": rationals(t["AsShotNeutral"]),
        "cm1": rationals(t["ColorMatrix1"]), "cm2": rationals(t.get("ColorMatrix2", t["ColorMatrix1"])),
        "cc1": rationals(t["CameraCalibration1"]) if "CameraCalibration1" in t else None,
        "cc2": rationals(t["CameraCalibration2"]) if "CameraCalibration2" in t else None,
        "fm1": rationals(t["ForwardMatrix1"]) if "ForwardMatrix1" in t else None,
        "fm2": rationals(t["ForwardMatrix2"]) if "ForwardMatrix2" in t else None,
        "illum1": int(t.get("CalibrationIlluminant1", 21)), "illum2": int(t.get("CalibrationIlluminant2", 17)),
        "noise": ([t["NoiseProfile"][0] / scale**2, t["NoiseProfile"][1] / scale**2] if "NoiseProfile" in t else None),
    }
    if shading:
        m = tifffile.imread(shading).astype(np.float32)  # rows x cols x 4 [R, Gr, Gb, B]
        meta["shading"] = {"rows": int(m.shape[0]), "columns": int(m.shape[1]), "gains": m.flatten().tolist()}
    if sim_noise:
        # Simulate a noisier capture of the same scene: Poisson-Gaussian noise added in normalised
        # units on top of the (nearly clean) merged mosaic, then re-quantised to the container.
        S, O = sim_noise
        black_arr = np.array(black[:4], np.float64).reshape(2, 2)
        bl = np.tile(black_arr, (mosaic.shape[0] // 2 + 1, mosaic.shape[1] // 2 + 1))[:mosaic.shape[0], :mosaic.shape[1]]
        rng_ = white - bl
        x = np.clip((mosaic - bl) / rng_, 0, None)
        rng = np.random.default_rng(1234)
        noisy = rng.poisson(x / S) * S + rng.normal(0, np.sqrt(O), x.shape)
        mosaic = np.clip(np.round(noisy * rng_ + bl), 0, 65535).astype(np.uint16)
        meta["noise"] = [S, O]
        meta["simulated"] = {"S": S, "O": O}
    mosaic.astype("<u2").tofile(out + ".bin")
    json.dump(meta, open(out + ".json", "w"))
    return meta

if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    sim = next((a.split("=")[1] for a in sys.argv if a.startswith("--sim=")), None)
    m = export(args[0], args[1], args[2] if len(args) > 2 and args[2] != "-" else None, 2 if "--half" in sys.argv else 1,
               tuple(float(v) for v in sim.split(",")) if sim else None)
    print({k: v for k, v in m.items() if k != "shading"})
