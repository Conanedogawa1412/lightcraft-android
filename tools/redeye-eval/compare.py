#!/usr/bin/env python3
"""Non-regression check: the Rust port of the red-eye reference against the Python reference itself.

For each picture, the reference (``redeye_reference.py``, unchanged, OpenCV) and the Rust port give the corrected
picture and the opacity of every pixel (the most of the pupils'); the two must agree within 2/255 everywhere.

    compare.py --rust target/release/examples/redeye_ref_check --out work/compare pictures...

The Rust side is either the port alone (``redeye_ref_check``, on the same decoded pixels) or the whole app engine
(``redeye_bench``, which writes ``<name>_ref.png`` and ``<name>_alpha.f32`` itself from the original
file, EXIF orientation included): see ``--engine-dir``.

Writes ``compare.md`` and ``compare.json`` in ``--out``; exits 1 if a picture is off.
"""
import argparse
import json
import os
import subprocess
import sys

import cv2
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import redeye_reference as ref  # noqa: E402

TOL = 2  # out of 255


def reference(path, out_png):
    """The reference's picture (its own ``correct``, written losslessly) and opacity of every pixel."""
    n, cands = ref.correct(path, out_png)
    bgr = cv2.imread(path)
    red, _ = ref.redness_map(bgr)
    alpha = np.zeros(red.shape, np.float32)
    for c in sorted(ref.find_candidates(red, bgr.shape), key=lambda c: -c['score'])[:6]:
        res = ref.pupil_alpha(bgr, red, c)
        if res is None:
            continue
        (x0, y0, x1, y1), a = res
        alpha[y0:y1, x0:x1] = np.maximum(alpha[y0:y1, x0:x1], a)
    return cv2.imread(out_png)[..., ::-1], alpha, [(round(c['cx']), round(c['cy']), round(c['r'], 1)) for c in cands]


def band(name, row, before, py, rs, alpha, cands, width=1600):
    """One band of the sheet: before | Python reference | Rust | Rust with its mask's outline (green) and the
    search circles of the candidates (yellow); round the pupils found, the whole picture if none."""
    h, w = before.shape[:2]
    if cands:
        xs = [c[0] for c in cands]
        ys = [c[1] for c in cands]
        r = max(max(c[2] for c in cands) * 6, 40)
        x0, x1 = int(max(0, min(xs) - r)), int(min(w, max(xs) + r))
        y0, y1 = int(max(0, min(ys) - r)), int(min(h, max(ys) + r))
        if (x1 - x0) > 5 * (y1 - y0):
            pad = ((x1 - x0) // 5 - (y1 - y0)) // 2
            y0, y1 = max(0, y0 - pad), min(h, y1 + pad)
    else:
        x0, y0, x1, y1 = 0, 0, w, h
    outlined = rs.copy()
    m = (alpha > 0.5).astype(np.uint8)
    contours, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    cv2.drawContours(outlined, contours, -1, (0, 255, 0), 1)
    for c in cands:
        cv2.circle(outlined, (int(c[0]), int(c[1])), int(round(c[2] * 1.35)), (0, 255, 255), 1)
    tiles = [t[y0:y1, x0:x1] for t in (before, py, rs, outlined)]
    th = 200
    k = th / max(1, y1 - y0)
    tw = max(1, int((x1 - x0) * k))
    if 4 * tw + 30 > width:
        tw = (width - 30) // 4
        th = max(1, int((y1 - y0) * tw / max(1, x1 - x0)))
    tiles = [cv2.resize(t, (tw, th), interpolation=cv2.INTER_NEAREST if k > 2 else cv2.INTER_AREA) for t in tiles]
    out = np.full((th + 24, width, 3), 255, np.uint8)
    for i, t in enumerate(tiles):
        out[24:, i * (tw + 10):i * (tw + 10) + tw] = t
    verdict = 'pass' if row['ok'] else 'FAIL'
    text = f"{name}: {row['pupils']} pupil(s), max difference {row['img_max']}/255, mask {row['alpha_max']}/255 - {verdict}"
    cv2.putText(out, text, (4, 17), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (0, 120, 0) if row['ok'] else (0, 0, 200), 1, cv2.LINE_AA)
    return out


def write_sheets(bands, base):
    """The before/after sheet(s): pages of bands under a title."""
    if not bands:
        return
    title = 'LightCraft red eye - before | Python reference | Rust (app) | Rust, mask outline (green), search circle (yellow)'
    pages, page, height = [], [], 40
    for b in bands:
        if height + b.shape[0] > 8000 and page:
            pages.append(page)
            page, height = [], 40
        page.append(b)
        height += b.shape[0] + 6
    pages.append(page)
    for i, p in enumerate(pages):
        im = np.full((40 + sum(b.shape[0] + 6 for b in p), p[0].shape[1], 3), 255, np.uint8)
        cv2.putText(im, title, (4, 26), cv2.FONT_HERSHEY_SIMPLEX, 0.55, (0, 0, 0), 1, cv2.LINE_AA)
        y = 40
        for b in p:
            im[y:y + b.shape[0]] = b
            y += b.shape[0] + 6
        cv2.imwrite(f'{base}-{i + 1}.png', im)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('pictures', nargs='+')
    ap.add_argument('--rust', help='redeye_ref_check binary (the port on the same decoded pixels)')
    ap.add_argument('--engine-dir', help='directory where the engine wrote <name>_after.png and <name>_alpha.f32')
    ap.add_argument('--out', required=True)
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    rows, failed, bands = [], 0, []
    for path in args.pictures:
        name = os.path.splitext(os.path.basename(path))[0]
        decode = None
        src = path
        if args.engine_dir:
            # the same pixels on both sides: the photo as the app decoded it (upright); the decoding itself is
            # checked against OpenCV's (EXIF orientation applied) on its own
            src = os.path.join(args.engine_dir, f'{name}_before.png')
            mine, theirs = cv2.imread(src), cv2.imread(path)
            if mine.shape != theirs.shape:
                decode = dict(error=f'upright size {mine.shape[:2]} vs OpenCV {theirs.shape[:2]}')
            else:
                d = np.abs(mine.astype(int) - theirs.astype(int))
                decode = dict(max=int(d.max()), mean=round(float(d.mean()), 3))
        py_img, py_alpha, cands = reference(src, os.path.join(args.out, f'{name}_py.png'))
        h, w = py_alpha.shape
        if args.engine_dir:
            rs_png = os.path.join(args.engine_dir, f'{name}_ref.png')
            rs_alpha_path = os.path.join(args.engine_dir, f'{name}_alpha.f32')
        else:
            rs_png = os.path.join(args.out, f'{name}_rs.png')
            rs_alpha_path = os.path.join(args.out, f'{name}_rs_alpha.f32')
            subprocess.run([args.rust, path, rs_png, rs_alpha_path], check=True, stdout=subprocess.DEVNULL)
        rs_img = cv2.imread(rs_png)[..., ::-1]
        rs_alpha = np.fromfile(rs_alpha_path, np.float32)
        if rs_alpha.size == 0:  # (no correction: no mask written)
            rs_alpha = np.zeros(w * h, np.float32)
        if rs_img.shape != py_img.shape or rs_alpha.size != w * h:
            rows.append(dict(name=name, error=f'size {rs_img.shape} vs {py_img.shape}'))
            failed += 1
            continue
        rs_alpha = rs_alpha.reshape(h, w)
        d_img = np.abs(rs_img.astype(int) - py_img.astype(int))
        d_alpha = np.abs(rs_alpha - py_alpha) * 255
        changed = int((np.abs(py_img.astype(int) - cv2.imread(src)[..., ::-1].astype(int)).max(-1) > 0).sum())
        row = dict(name=name, w=w, h=h, pupils=len(cands), cands=cands, changed_px=changed,
                   img_max=int(d_img.max()), img_over=int((d_img.max(-1) > TOL).sum()),
                   alpha_max=round(float(d_alpha.max()), 3), alpha_over=int((d_alpha > TOL).sum()),
                   mask_iou=None, decode=decode)
        a, b = py_alpha > 0.5, rs_alpha > 0.5
        if a.any() or b.any():
            row['mask_iou'] = round(float((a & b).sum() / max(1, (a | b).sum())), 4)
        # (the decoders may round a pixel differently; the picture must be the same one, the same way up)
        row['ok'] = row['img_max'] <= TOL and row['alpha_max'] <= TOL and (decode is None or decode.get('mean', 99) < 1.0)
        if 'noredeye' in name and row['changed_px']:
            # a picture with no red eye (a red round object): the reference must leave it as it is
            row['ok'] = False
        failed += 0 if row['ok'] else 1
        rows.append(row)
        bands.append(band(name, row, cv2.imread(src), py_img[..., ::-1], rs_img[..., ::-1], rs_alpha, cands))
    write_sheets(bands, os.path.join(args.out, 'sheet'))
    with open(os.path.join(args.out, 'compare.json'), 'w') as f:
        json.dump(rows, f, indent=1)
    def dec(d):
        if d is None:
            return '-'
        return d['error'] if 'error' in d else f"{d['max']} / {d['mean']}"

    lines = ['| picture | size | pupils (reference) | pixels changed | max picture difference (/255) | pixels over 2/255 '
             '| max mask difference (/255) | mask IoU (opacity > 0.5) | decoding vs OpenCV (max / mean) | result |', '|---|---|---|---|---|---|---|---|---|---|']
    for r in rows:
        if 'error' in r:
            lines.append(f"| {r['name']} | {r['error']} | | | | | | | | FAIL |")
            continue
        lines.append(f"| {r['name']} | {r['w']}×{r['h']} | {r['pupils']} | {r['changed_px']} | {r['img_max']} | {r['img_over']} "
                     f"| {r['alpha_max']} | {r['mask_iou'] if r['mask_iou'] is not None else '-'} | {dec(r['decode'])} | {'pass' if r['ok'] else 'FAIL'} |")
    lines.append('')
    lines.append(f'{len(rows) - failed} of {len(rows)} pictures agree with the reference within {TOL}/255 (picture and mask).')
    with open(os.path.join(args.out, 'compare.md'), 'w') as f:
        f.write('\n'.join(lines) + '\n')
    print('\n'.join(lines))
    sys.exit(1 if failed else 0)


if __name__ == '__main__':
    main()
