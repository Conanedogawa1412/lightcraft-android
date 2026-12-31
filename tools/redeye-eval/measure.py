#!/usr/bin/env python3
"""Measure the red eye bench (`redeye_bench` example) and draw its before/after sheet.

For every case, three full-size exports of the same edit: corrected (`_after`), not corrected (`_before`) and the
reference pupil mask through the same crop (`_mask`). Two measures:

* redness left in the pupil: CIELAB a* (red) inside the reference mask (its edge included), and the share of its
  pixels still red (a* > 12, hue between -30 and 60 degrees);
* change outside the pupil: CIEDE2000 between corrected and not corrected, in the ring round each eye (iris, lids,
  skin: within 1.4 iris radii, the mask grown by 2 pixels and 15 % of the pupil's radius left out: the red fades out
  over the pupil's soft edge), with the share of its pixels changed visibly (dE > 2.5), and over the whole picture
  outside the mask.

The cases with no red eye (a red round object: ``redobject``, ``bigball``) pass only if no pixel changed.

    python3 tools/redeye-eval/measure.py <work folder> [--label NAME] [--no-fail | --strict]

Fails (exit 1) if a red object was changed or fewer than 20 cases could be measured; with --strict, also if a
case misses the quality marks.

Writes <work>/report/: sheet-*.png, results.md, results.json, SOURCES.md.
"""

import csv
import json
import math
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))

# pass marks
RED_LEFT_MAX = 0.05  # share of pupil pixels still red
A_MEAN_MAX = 6.0  # mean a* left in the pupil (a neutral pupil is about 0)
DE_RING_MAX = 1.0  # mean CIEDE2000 round the eye, outside the pupil
DE_IMAGE_MAX = 1.0  # mean CIEDE2000 over the picture outside the pupil
RING_CHANGED_MAX = 0.02  # share of the ring's pixels changed visibly (dE > 2.5)


def lab(rgb8: np.ndarray) -> np.ndarray:
    c = rgb8.astype(np.float64) / 255.0
    c = np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)
    m = np.array([[0.4124, 0.3576, 0.1805], [0.2126, 0.7152, 0.0722], [0.0193, 0.1192, 0.9505]])
    xyz = c @ m.T / np.array([0.95047, 1.0, 1.08883])
    f = np.where(xyz > (6 / 29) ** 3, np.cbrt(xyz), xyz / (3 * (6 / 29) ** 2) + 4 / 29)
    return np.stack([116 * f[..., 1] - 16, 500 * (f[..., 0] - f[..., 1]), 200 * (f[..., 1] - f[..., 2])], -1)


def ciede2000(l1: np.ndarray, l2: np.ndarray) -> np.ndarray:
    L1, a1, b1 = l1[..., 0], l1[..., 1], l1[..., 2]
    L2, a2, b2 = l2[..., 0], l2[..., 1], l2[..., 2]
    c1, c2 = np.hypot(a1, b1), np.hypot(a2, b2)
    cm = (c1 + c2) / 2
    g = 0.5 * (1 - np.sqrt(cm**7 / (cm**7 + 25.0**7)))
    a1p, a2p = (1 + g) * a1, (1 + g) * a2
    c1p, c2p = np.hypot(a1p, b1), np.hypot(a2p, b2)
    h1p = np.degrees(np.arctan2(b1, a1p)) % 360
    h2p = np.degrees(np.arctan2(b2, a2p)) % 360
    dL, dC = L2 - L1, c2p - c1p
    dh = h2p - h1p
    dh = np.where(dh > 180, dh - 360, np.where(dh < -180, dh + 360, dh))
    dh = np.where(c1p * c2p == 0, 0, dh)
    dH = 2 * np.sqrt(c1p * c2p) * np.sin(np.radians(dh / 2))
    Lm, cpm = (L1 + L2) / 2, (c1p + c2p) / 2
    hs = h1p + h2p
    hm = np.where(np.abs(h1p - h2p) > 180, np.where(hs < 360, (hs + 360) / 2, (hs - 360) / 2), hs / 2)
    hm = np.where(c1p * c2p == 0, hs, hm)
    t = 1 - 0.17 * np.cos(np.radians(hm - 30)) + 0.24 * np.cos(np.radians(2 * hm)) + 0.32 * np.cos(np.radians(3 * hm + 6)) - 0.20 * np.cos(np.radians(4 * hm - 63))
    sl = 1 + 0.015 * (Lm - 50) ** 2 / np.sqrt(20 + (Lm - 50) ** 2)
    sc = 1 + 0.045 * cpm
    sh = 1 + 0.015 * cpm * t
    rt = -2 * np.sqrt(cpm**7 / (cpm**7 + 25.0**7)) * np.sin(np.radians(60 * np.exp(-(((hm - 275) / 25) ** 2))))
    return np.sqrt((dL / sl) ** 2 + (dC / sc) ** 2 + (dH / sh) ** 2 + rt * (dC / sc) * (dH / sh))


def grow(m: np.ndarray, n: int) -> np.ndarray:
    out = m.copy()
    for _ in range(n):
        g = out.copy()
        g[1:] |= out[:-1]
        g[:-1] |= out[1:]
        g[:, 1:] |= out[:, :-1]
        g[:, :-1] |= out[:, 1:]
        out = g
    return out


def shrink(m: np.ndarray, n: int) -> np.ndarray:
    return ~grow(~m, n)


def components(m: np.ndarray) -> list:
    """Connected pupils of the mask: (ys, xs) of each."""
    seen = np.zeros_like(m)
    h, w = m.shape
    out = []
    for y0, x0 in zip(*np.nonzero(m)):
        if seen[y0, x0]:
            continue
        stack, ys, xs = [(y0, x0)], [], []
        seen[y0, x0] = True
        while stack:
            y, x = stack.pop()
            ys.append(y)
            xs.append(x)
            for yy, xx in ((y + 1, x), (y - 1, x), (y, x + 1), (y, x - 1)):
                if 0 <= yy < h and 0 <= xx < w and m[yy, xx] and not seen[yy, xx]:
                    seen[yy, xx] = True
                    stack.append((yy, xx))
        if len(ys) >= 4:
            out.append((np.array(ys), np.array(xs)))
    return out


def load(path: str) -> np.ndarray:
    return np.asarray(Image.open(path).convert("RGB"))


def measure(work: str, case: dict, pupil: float) -> dict:
    name = case["name"]
    out = os.path.join(work, "out")
    before, after, mask_img = (load(os.path.join(out, f"{name}_{k}.png")) for k in ("before", "after", "mask"))
    if before.shape != after.shape or before.shape != mask_img.shape:
        return {"error": f"sizes differ {before.shape} {after.shape} {mask_img.shape}"}
    mask = mask_img[..., 0] >= 128
    pupils = components(mask)
    if case["variant"] in ("redobject", "bigball"):
        # no red eye: nothing may change
        changed = np.abs(before.astype(int) - after.astype(int)).max(-1) > 0
        h, w = mask.shape
        r = {"pupils": 0, "redness_before": 0.0, "redness_after": 0.0, "red_share_before": 0.0, "red_share_after": 0.0,
             "redness_left_pct": 0.0, "de_ring_mean": 0.0, "de_ring_p95": 0.0, "ring_changed": 0.0,
             "de_image_mean": round(float(ciede2000(lab(before), lab(after)).mean()), 4), "pixels_changed": int(changed.sum()),
             "_boxes": [(w / 2, h / 2, max(w, h) / 4.4)]}
        r["pass_redness"] = True
        r["pass_outside"] = r["pixels_changed"] == 0
        r["pass"] = r["pass_outside"]
        r["_imgs"] = (before, after, mask)
        return r
    if not pupils:
        return {"error": "the reference mask is empty after export"}
    lb, la = lab(before), lab(after)
    core = mask
    h, w = mask.shape
    yy, xx = np.mgrid[0:h, 0:w]
    near = np.zeros_like(mask)
    keep_out = np.zeros_like(mask)
    boxes = []
    for ys, xs in pupils:
        cy, cx = ys.mean(), xs.mean()
        rp = max(1.5, float(np.sqrt(((ys - cy) ** 2 + (xs - cx) ** 2).max())))
        iris = rp / max(pupil, 0.2)
        d2 = (yy - cy) ** 2 + (xx - cx) ** 2
        near |= d2 <= (1.4 * iris) ** 2
        keep_out |= d2 <= (rp + 2 + 0.15 * rp) ** 2
        boxes.append((cx, cy, iris))
    outside = ~grow(mask, 2) & ~keep_out
    ring = near & outside
    de = ciede2000(lb, la)

    def redness(l: np.ndarray) -> tuple:
        a, b = l[..., 1][core], l[..., 2][core]
        hue = np.degrees(np.arctan2(b, a))
        red = (a > 12) & (hue > -30) & (hue < 60)
        return float(np.maximum(a, 0).mean()), float(red.mean())

    (score_b, frac_b), (score_a, frac_a) = redness(lb), redness(la)
    r = {
        "pupils": len(pupils),
        "redness_before": round(score_b, 2),
        "redness_after": round(score_a, 2),
        "red_share_before": round(frac_b, 4),
        "red_share_after": round(frac_a, 4),
        "redness_left_pct": round(100 * score_a / score_b, 1) if score_b > 1e-6 else 0.0,
        "de_ring_mean": round(float(de[ring].mean()) if ring.any() else 0.0, 3),
        "de_ring_p95": round(float(np.percentile(de[ring], 95)) if ring.any() else 0.0, 3),
        "ring_changed": round(float((de[ring] > 2.5).mean()) if ring.any() else 0.0, 4),
        "de_image_mean": round(float(de[outside].mean()), 4),
        "de_image_max": round(float(de[outside].max()), 2),
        "_boxes": boxes,
    }
    r["pass_redness"] = frac_a <= RED_LEFT_MAX and score_a <= A_MEAN_MAX
    r["pass_outside"] = r["de_ring_mean"] < DE_RING_MAX and r["de_image_mean"] < DE_IMAGE_MAX and r["ring_changed"] <= RING_CHANGED_MAX
    r["pass"] = r["pass_redness"] and r["pass_outside"]
    r["_imgs"] = (before, after, mask)
    return r


def tile(img: np.ndarray, box: tuple, size: int) -> Image.Image:
    x0, y0, x1, y1 = box
    return Image.fromarray(img[y0:y1, x0:x1]).resize((size * (x1 - x0) // max(1, y1 - y0), size), Image.LANCZOS)


def outline(img: np.ndarray, mask: np.ndarray) -> np.ndarray:
    edge = grow(mask, 1) & ~mask
    o = img.copy()
    o[edge] = (0, 255, 255)
    return o


def sheet(rows: list, path_base: str, label: str) -> list:
    """Before | after | after with the reference outline, one band per case (eyes of the case side by side)."""
    size, width = 150, 1500
    bands = []
    for name, case, r in rows:
        if "_imgs" not in r:
            continue
        before, after, mask = r["_imgs"]
        h, w = mask.shape
        cx0 = min(b[0] - 2.2 * b[2] for b in r["_boxes"])
        cx1 = max(b[0] + 2.2 * b[2] for b in r["_boxes"])
        cy0 = min(b[1] - 1.3 * b[2] for b in r["_boxes"])
        cy1 = max(b[1] + 1.3 * b[2] for b in r["_boxes"])
        # a group: the band covers every face's eyes; kept to a sane aspect
        box = (max(0, int(cx0)), max(0, int(cy0)), min(w, int(math.ceil(cx1))), min(h, int(math.ceil(cy1))))
        if (box[2] - box[0]) > 6 * (box[3] - box[1]):
            pad = ((box[2] - box[0]) // 6 - (box[3] - box[1])) // 2
            box = (box[0], max(0, box[1] - pad), box[2], min(h, box[3] + pad))
        tiles = [tile(before, box, size), tile(after, box, size), tile(outline(after, mask), box, size)]
        tw = sum(t.width for t in tiles) + 20
        k = min(1.0, (width - 10) / tw)
        tiles = [t.resize((max(1, int(t.width * k)), max(1, int(t.height * k)))) for t in tiles]
        band = Image.new("RGB", (width, tiles[0].height + 22), "white")
        x = 0
        for t in tiles:
            band.paste(t, (x, 20))
            x += t.width + 10
        d = ImageDraw.Draw(band)
        verdict = "OK" if r["pass"] else "FAIL"
        d.text(
            (4, 4),
            f"{name} [{case['variant']}, {case['people']}, iris {case.get('iris', '-')}]  red left {r['redness_left_pct']}% (a*/C* {r['redness_before']}->{r['redness_after']}, red px {100 * r['red_share_after']:.1f}%)  "
            f"dE ring {r['de_ring_mean']} (p95 {r['de_ring_p95']}, changed {100 * r['ring_changed']:.1f}%)  dE image {r['de_image_mean']}  {verdict}",
            fill=(0, 120, 0) if r["pass"] else (200, 0, 0),
        )
        bands.append(band)
    pages, page, height = [], [], 40
    for b in bands:
        if height + b.height > 9000 and page:
            pages.append(page)
            page, height = [], 40
        page.append(b)
        height += b.height + 6
    if page:
        pages.append(page)
    files = []
    for i, p in enumerate(pages):
        im = Image.new("RGB", (width, 40 + sum(b.height + 6 for b in p)), "white")
        ImageDraw.Draw(im).text((4, 10), f"LightCraft red eye bench - {label} - before | after | after with the reference pupil outlined (cyan)", fill="black")
        y = 40
        for b in p:
            im.paste(b, (0, y))
            y += b.height + 6
        f = f"{path_base}-{i + 1}.png"
        im.save(f)
        files.append(f)
    return files


def main() -> int:
    work = sys.argv[1]
    label = sys.argv[sys.argv.index("--label") + 1] if "--label" in sys.argv else "run"
    cases = json.load(open(os.path.join(work, "cases.json")))
    manifest = {r["name"]: r for r in csv.DictReader(open(os.path.join(HERE, "portraits.csv"), newline=""))}
    report = os.path.join(work, "report")
    os.makedirs(report, exist_ok=True)
    rows = []
    for c in cases:
        if c.get("skipped"):
            rows.append((c["name"], c, {"error": c["skipped"], "pass": False}))
            continue
        r = measure(work, c, float(c["pupil"]))
        r.setdefault("pass", False)
        r["ms"] = round(c.get("ms", 0.0))
        rows.append((c["name"], c, r))
    files = sheet(rows, os.path.join(report, "sheet"), label)
    measured = [r for _, _, r in rows if "error" not in r]
    lines = [
        f"# Red eye bench: {label}",
        "",
        f"{len(measured)} cases measured ({sum(r['pupils'] for r in measured)} pupils) of {len(rows)};",
        f"pass marks: red pupil pixels left <= {100 * RED_LEFT_MAX:.0f}% and mean a* <= {A_MEAN_MAX} ",
        f"mean CIEDE2000 round the eye outside the pupil < {DE_RING_MAX}, at most {100 * RING_CHANGED_MAX:.0f}% of its pixels changed visibly (dE > 2.5),",
        f"mean CIEDE2000 over the picture outside the pupil < {DE_IMAGE_MAX}.",
        "",
        "a case with no red eye (a red round object) passes only if no pixel changed.",
        "",
        "| case | variant | people | iris | pupils | redness before | after | left | red px after | dE ring mean | dE ring p95 | ring changed | dE image mean | ms | result |",
        "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|",
    ]
    for name, c, r in rows:
        if "error" in r:
            lines.append(f"| {name} | {c['variant']} | {c['people']} | - | - | - | - | - | - | - | - | - | - | - | {r['error']} |")
            continue
        lines.append(
            f"| {name} | {c['variant']} | {c['people']} | {c.get('iris', '-')} | {r['pupils']} | {r['redness_before']} | {r['redness_after']} | {r['redness_left_pct']}% | {100 * r['red_share_after']:.1f}% "
            f"| {r['de_ring_mean']} | {r['de_ring_p95']} | {100 * r['ring_changed']:.1f}% | {r['de_image_mean']} | {r['ms']} | {'pass' if r['pass'] else 'FAIL'} |"
        )
    eyes = [r for _, c, r in rows if "error" not in r and c["variant"] not in ("redobject", "bigball")]
    if eyes:
        avg = lambda k: sum(r[k] for r in eyes) / len(eyes)
        lines += [
            "",
            f"Averages: redness left {avg('redness_left_pct'):.1f}%, red pupil pixels left {100 * avg('red_share_after'):.2f}%, "
            f"dE ring {avg('de_ring_mean'):.3f} ({100 * avg('ring_changed'):.2f}% of its pixels changed), dE picture {avg('de_image_mean'):.4f}. "
            f"Passed: {sum(r['pass'] for r in measured)} of {len(rows)} (red eye cases: {sum(r['pass'] for r in eyes)} of {len(eyes)}; "
            f"red objects left alone: {sum(r['pass'] for r in measured if r['pupils'] == 0)} of {sum(1 for r in measured if r['pupils'] == 0)}).",
        ]
    open(os.path.join(report, "results.md"), "w").write("\n".join(lines) + "\n")
    clean = [{"name": n, "variant": c["variant"], **{k: v for k, v in r.items() if not k.startswith("_")}} for n, c, r in rows]
    json.dump(clean, open(os.path.join(report, "results.json"), "w"), indent=1)
    src = ["# Sources of the test portraits", "", "Open Images dataset (validation set); each photo under the licence named, by its author.", ""]
    for n, m in manifest.items():
        src.append(f"- {n}: \"{m['title']}\" by {m['author']} ({m['author_url']}), {m['source']}, licence {m['license']}")
    open(os.path.join(report, "SOURCES.md"), "w").write("\n".join(src) + "\n")
    print("\n".join(lines))
    print("sheets:", *files)
    # The gate: the red objects left alone and every case measured. The quality marks are reported, not gating:
    # the method is the reference script's, reproduced as it is (compare.py checks that, to 2/255).
    objects = [r for _, c, r in rows if c["variant"] in ("redobject", "bigball")]
    ok = bool(measured) and len(measured) >= 20 and all(r.get("pass") for r in objects)
    if "--strict" in sys.argv:
        ok = ok and all(r["pass"] for _, _, r in rows)
    return 0 if ok or "--no-fail" in sys.argv else 1


if __name__ == "__main__":
    sys.exit(main())
