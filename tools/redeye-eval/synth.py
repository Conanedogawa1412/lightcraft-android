#!/usr/bin/env python3
"""Generated test pictures for the red eye non-regression test: no photo of anyone, red pupils painted from a
known mask (written beside each picture as ``<name>_mask.png``, 255 inside the pupil).

* ``syn_eyes``: two eyes, light iris, red pupils with the flash's reflection;
* ``syn_small``: small pupils (a few pixels across) on a larger picture;
* ``syn_brown``: a brown iris round a dark red pupil on a warm skin (the hard case: iris and skin reddish too);
* ``syn_exif6.jpg``: ``syn_eyes`` stored on its side with EXIF orientation 6 (JPEG, quality 98, 4:4:4);
* ``syn_noredeye_ball``: no red eye, a red ball and dark eyes: nothing may change.

    python3 tools/redeye-eval/synth.py <output folder>
"""

import os
import sys

import numpy as np
from PIL import Image

W, H = 640, 400


def disk(h, w, cx, cy, r, soft=1.0):
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32) + 0.5
    d = np.hypot(xx - cx, yy - cy)
    return np.clip((r - d) / soft + 0.5, 0, 1)


def ellipse(h, w, cx, cy, rx, ry, soft=1.5):
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32) + 0.5
    d = np.hypot((xx - cx) / rx, (yy - cy) / ry)
    return np.clip((1 - d) * min(rx, ry) / soft + 0.5, 0, 1)


def over(img, a, color):
    a = a[..., None]
    return img * (1 - a) + np.asarray(color, np.float32) * a


def noise(h, w, seed, amp):
    return np.random.default_rng(seed).normal(0, amp, (h, w, 1)).astype(np.float32)


def face(w, h, skin, iris, pupil_r, iris_r, eyes, red, seed, red_pupils=True):
    """A face-like picture: skin, eye whites, irises, pupils (red or dark) with the flash's reflection."""
    img = np.full((h, w, 3), (70, 90, 120), np.float32)  # background
    cx, cy = w / 2, h / 2
    img = over(img, ellipse(h, w, cx, cy + 0.05 * h, 0.38 * w, 0.62 * h), skin)
    mask = np.zeros((h, w), np.uint8)
    for ex, ey in eyes:
        img = over(img, ellipse(h, w, ex, ey, 2.4 * iris_r, 1.25 * iris_r), (235, 232, 228))
        img = over(img, disk(h, w, ex, ey, iris_r), iris)
        # the iris's texture: darker rim, a few radial streaks
        rim = disk(h, w, ex, ey, iris_r) - disk(h, w, ex, ey, 0.85 * iris_r)
        img = over(img, np.clip(rim, 0, 1) * 0.5, (30, 25, 20))
        p = disk(h, w, ex, ey, pupil_r, soft=max(0.8, 0.15 * pupil_r))
        if red_pupils:
            yy, xx = np.mgrid[0:h, 0:w].astype(np.float32) + 0.5
            radial = 1.1 - 0.3 * np.clip(np.hypot(xx - ex, yy - ey) / pupil_r, 0, 1) ** 2
            col = np.stack([red[0] * radial, red[1] * radial, red[2] * radial], -1)
            img = img * (1 - p[..., None]) + col * p[..., None]
            mask[p >= 0.5] = 255
        else:
            img = over(img, p, (18, 14, 12))
        img = over(img, disk(h, w, ex - 0.3 * pupil_r, ey - 0.35 * pupil_r, max(0.8, 0.2 * pupil_r)), (250, 250, 250))
    img = img + noise(h, w, seed, 2.0)
    return np.clip(img + 0.5, 0, 255).astype(np.uint8), mask


def save(out, name, img, mask):
    Image.fromarray(img).save(os.path.join(out, f"{name}.png"))
    Image.fromarray(mask).save(os.path.join(out, f"{name}_mask.png"))


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    eyes, m = face(W, H, (225, 180, 150), (95, 125, 140), 9, 18, [(250, 170), (390, 170)], (235, 30, 30), 1)
    save(out, "syn_eyes", eyes, m)
    small, m = face(1200, 800, (220, 175, 145), (90, 120, 135), 3.2, 8, [(560, 340), (640, 340)], (230, 35, 30), 2)
    save(out, "syn_small", small, m)
    brown, m = face(W, H, (205, 140, 105), (120, 70, 40), 10, 20, [(245, 175), (395, 175)], (185, 35, 25), 3)
    save(out, "syn_brown", brown, m)
    # stored on its side as a camera held upright would (EXIF 6: rotate 90 degrees clockwise to view)
    exif = Image.Exif()
    exif[0x0112] = 6
    Image.fromarray(eyes).transpose(Image.Transpose.ROTATE_90).save(
        os.path.join(out, "syn_exif6.jpg"), quality=98, subsampling=0, exif=exif.tobytes())
    Image.fromarray(face(W, H, (225, 180, 150), (95, 125, 140), 9, 18, [(250, 170), (390, 170)], (235, 30, 30), 1)[1]).save(
        os.path.join(out, "syn_exif6_mask.png"))
    ball, _ = face(W, H, (225, 180, 150), (70, 55, 40), 8, 18, [(250, 170), (390, 170)], None, 4, red_pupils=False)
    ball = np.clip(over(ball.astype(np.float32), disk(H, W, 540, 320, 60, 1.5), (200, 20, 25)) + 0.5, 0, 255).astype(np.uint8)
    save(out, "syn_noredeye_ball", ball, np.zeros((H, W), np.uint8))
    print("written to", out)


if __name__ == "__main__":
    main()
