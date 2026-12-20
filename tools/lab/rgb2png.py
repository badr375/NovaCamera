#!/usr/bin/env python3
"""Convert LabRunner .rgb outputs to PNG (optionally rotated per EXIF orientation 6 = 90° CW)."""
import json, sys, numpy as np
from PIL import Image
for path in sys.argv[1:]:
    rot = 0
    if ":" in path: path, rot = path.split(":"); rot = int(rot)
    m = json.load(open(path + ".json"))
    a = np.fromfile(path, np.uint8).reshape(m["height"], m["width"], 3)
    img = Image.fromarray(a)
    if rot: img = img.rotate(-rot, expand=True)
    img.save(path[:-4] + ".png")
    img.resize((img.width // 4, img.height // 4), Image.LANCZOS).save(path[:-4] + "_small.png")
