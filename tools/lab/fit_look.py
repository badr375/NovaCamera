#!/usr/bin/env python3
"""Fit NovaCamera's global look parameters to a reference rendering by minimising mean
CIEDE2000 colour difference at low resolution (texture/noise blurred away, so only tone and
colour are compared). Train/test split over scenes guards against overfitting.

Usage: fit_look.py <labout dir> <hdrplus dir> <repo dir>
Reference used here: HDR+ final.jpg (Hasinoff et al. 2016 dataset, CC-BY-SA) rendered from the
same merged.dng we render, so geometry and noise are matched and only the look differs."""
import json, os, subprocess, sys, numpy as np, tifffile
from PIL import Image
from skimage.color import rgb2lab, deltaE_ciede2000
from skimage.filters import gaussian

lab, data, repo = sys.argv[1:4]
scenes = sorted(f[2:-5] for f in os.listdir(lab) if f.startswith("m_") and f.endswith(".json"))
train, test = scenes[:5], scenes[5:]
init = os.environ.get("SCRIPT_INIT")
W = 480

def orientation(scene):
    with tifffile.TiffFile(f"{data}/results_20171023/{scene}/merged.dng") as t:
        return {1: 0, 6: 90, 8: 270, 3: 180}.get(int(t.pages[0].tags.get("Orientation").value) if t.pages[0].tags.get("Orientation") else 1, 0)

ROT = {s: orientation(s) for s in scenes}
REF = {}
def ref(scene):
    if scene not in REF:
        im = Image.open(f"{data}/results_20171023/{scene}/final.jpg").convert("RGB")
        im = im.resize((W, int(im.height * W / im.width)), Image.LANCZOS)
        REF[scene] = rgb2lab(gaussian(np.asarray(im) / 255.0, 1, channel_axis=2))
    return REF[scene]

def ours(path, scene):
    m = json.load(open(path + ".json"))
    a = np.fromfile(path, np.uint8).reshape(m["height"], m["width"], 3)
    im = Image.fromarray(a)
    if ROT[scene]: im = im.rotate(-ROT[scene], expand=True)
    r = ref(scene)
    im = im.resize((r.shape[1], r.shape[0]), Image.LANCZOS)
    return rgb2lab(gaussian(np.asarray(im) / 255.0, 1, channel_axis=2))

def render(jobs):
    jf = f"{lab}/fit_jobs.txt"
    open(jf, "w").write("\n".join(f"{lab}/m_{s} {out} {json.dumps(p)}" for s, out, p in jobs))
    env = dict(os.environ, NOVA_LAB_JOBS=jf)
    subprocess.run(["./gradlew", "--no-daemon", "-q", "-I", os.environ["INIT"], ":app:testDebugUnitTest",
                    "--tests", "dev.novacamera.imaging.LabRunner", "--rerun"],
                   cwd=repo, env=env, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

def score(params_list, scene_set):
    jobs = [(s, f"{lab}/fit_{i}_{s}.rgb", dict(p, output="srgb")) for i, p in enumerate(params_list) for s in scene_set]
    render(jobs)
    res = []
    for i, _ in enumerate(params_list):
        de = [float(np.mean(deltaE_ciede2000(ref(s), ours(f"{lab}/fit_{i}_{s}.rgb", s)))) for s in scene_set]
        res.append((float(np.mean(de)), de))
    return res

best = {"targetKey": 0.18, "contrast": 1.0, "saturation": 1.0, "localStrength": 0.6, "detail": 1.15}
if os.environ.get("FIT_START"): best = json.loads(os.environ["FIT_START"])
grid = json.loads(os.environ["FIT_GRID"]) if os.environ.get("FIT_GRID") else {"targetKey": [0.12, 0.15, 0.18, 0.22, 0.27], "contrast": [0.9, 1.0, 1.15, 1.3, 1.5],
        "saturation": [0.9, 1.0, 1.15, 1.3, 1.45], "localStrength": [0.0, 0.3, 0.6, 0.9],
        "detail": [1.0, 1.15, 1.3, 1.5]}
baseline = score([best], scenes)[0]
print("baseline", round(baseline[0], 3), [round(x, 2) for x in baseline[1]], flush=True)
for rnd in range(int(os.environ.get("FIT_ROUNDS", "2"))):
    for k, values in grid.items():
        cands = [dict(best, **{k: v}) for v in values]
        res = score(cands, train)
        i = int(np.argmin([r[0] for r in res]))
        best = cands[i]
        print(f"round {rnd} {k}={values[i]} train dE={res[i][0]:.3f}", flush=True)
final_train = score([best], train)[0]; final_test = score([best], test)[0]
base_test = np.mean([baseline[1][scenes.index(s)] for s in test])
print(json.dumps({"best": best, "train_dE": round(final_train[0], 3), "test_dE": round(final_test[0], 3),
                  "baseline_test_dE": round(float(base_test), 3), "test_scenes": test}), flush=True)
