"""Prototype de correction des yeux rouges (sans modèle d'IA).

Étapes :
1. carte de rougeur (CIELAB a* + écart R - max(G,B))
2. détection des pupilles candidates (taches rouges, rondes, entourées de non-rouge)
3. masque précis par pupille (seuil d'Otsu local + croissance de région + bouchage des trous)
4. masque doux (filtre guidé) limité au cercle de l'iris estimé
5. remplacement : chroma -> 0, luminosité assombrie, reflet du flash conservé
"""
import sys
import cv2
import numpy as np


def redness_map(bgr):
    f = bgr.astype(np.float32)
    b, g, r = f[..., 0], f[..., 1], f[..., 2]
    # écart du rouge par rapport au plus fort des deux autres canaux, normalisé
    diff = np.clip(r - np.maximum(g, b), 0, 255) / (r + 1.0)
    lab = cv2.cvtColor(bgr, cv2.COLOR_BGR2LAB).astype(np.float32)
    a = np.clip(lab[..., 1] - 128.0, 0, 127) / 127.0
    return (diff * a).astype(np.float32), lab


def find_candidates(red, img_shape):
    h, w = img_shape[:2]
    thr = 0.18
    bw = (red > thr).astype(np.uint8)
    bw = cv2.morphologyEx(bw, cv2.MORPH_OPEN, np.ones((3, 3), np.uint8))
    n, lab, stats, cent = cv2.connectedComponentsWithStats(bw, 8)
    cands = []
    min_area = max(20, (min(h, w) * 0.004) ** 2)
    max_area = (min(h, w) * 0.12) ** 2
    for i in range(1, n):
        x, y, ww, hh, area = stats[i]
        if not (min_area <= area <= max_area):
            continue
        comp = (lab[y:y + hh, x:x + ww] == i).astype(np.uint8)
        comp = fill_holes(comp)
        filled = comp.sum()
        cnts, _ = cv2.findContours(comp, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
        # circularité mesurée sur l'enveloppe convexe : robuste aux bords dentelés (cils, reflet)
        hull = cv2.convexHull(cnts[0])
        per = cv2.arcLength(hull, True)
        circ = 4 * np.pi * cv2.contourArea(hull) / (per * per + 1e-6)
        solidity = filled / (cv2.contourArea(hull) + 1e-6)
        if solidity < 0.75:
            continue
        aspect = ww / float(hh)
        fill_ratio = filled / float(ww * hh)
        mean_red = red[y:y + hh, x:x + ww][comp > 0].mean()
        if circ < 0.55 or not (0.6 < aspect < 1.66) or fill_ratio < 0.55:
            continue
        # l'entourage (anneau) doit être nettement moins rouge : iris / blanc de l'œil
        cx, cy = x + ww / 2, y + hh / 2
        rad = max(ww, hh) / 2
        ring = ring_mask((h, w), cx, cy, rad * 1.3, rad * 2.0)
        ring_red = red[ring > 0].mean() if ring.any() else 1
        if ring_red > mean_red * 0.35:
            continue
        cands.append(dict(cx=cx, cy=cy, r=rad, score=mean_red * circ))
    return cands


def fill_holes(m):
    m = m.copy().astype(np.uint8)
    h, w = m.shape
    pad = np.zeros((h + 2, w + 2), np.uint8)
    pad[1:-1, 1:-1] = m
    flood = pad.copy()
    mask = np.zeros((h + 4, w + 4), np.uint8)
    cv2.floodFill(flood, mask, (0, 0), 1)
    holes = (flood == 0).astype(np.uint8)
    return (pad | holes)[1:-1, 1:-1]


def ring_mask(shape, cx, cy, r0, r1):
    yy, xx = np.ogrid[:shape[0], :shape[1]]
    d2 = (xx - cx) ** 2 + (yy - cy) ** 2
    return ((d2 >= r0 * r0) & (d2 <= r1 * r1)).astype(np.uint8)


def pupil_alpha(bgr, red, cand):
    h, w = red.shape
    R = int(np.ceil(cand['r'] * 2.2)) + 4
    x0, y0 = int(max(0, cand['cx'] - R)), int(max(0, cand['cy'] - R))
    x1, y1 = int(min(w, cand['cx'] + R)), int(min(h, cand['cy'] + R))
    roi_red = red[y0:y1, x0:x1]
    roi = bgr[y0:y1, x0:x1]
    cx, cy = cand['cx'] - x0, cand['cy'] - y0
    # limite : cercle de l'iris estimé (la pupille n'en sort jamais)
    iris = np.zeros(roi_red.shape, np.uint8)
    cv2.circle(iris, (int(round(cx)), int(round(cy))), int(round(cand['r'] * 1.35)), 1, -1)
    vals = (roi_red[iris > 0] * 255).astype(np.uint8)
    otsu, _ = cv2.threshold(vals, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    thr = max(otsu / 255.0 * 0.75, 0.08)
    bw = ((roi_red > thr) & (iris > 0)).astype(np.uint8)
    # croissance de région depuis le pixel le plus rouge proche du centre
    n, lab = cv2.connectedComponents(bw, connectivity=8)
    if n <= 1:
        return None
    best, bestd = 0, 1e9
    for i in range(1, n):
        ys, xs = np.nonzero(lab == i)
        d = np.hypot(xs.mean() - cx, ys.mean() - cy) - 0.02 * len(xs)
        if d < bestd:
            best, bestd = i, d
    core = (lab == best).astype(np.uint8)
    # hystérésis : on récupère le halo rougeâtre du bord s'il touche le cœur de la pupille
    # le halo ne peut pas dépasser ~12 % du rayon de la pupille (sinon on mange l'iris)
    core_f = fill_holes(core)
    ys, xs = np.nonzero(core_f)
    rc = np.sqrt(len(xs) / np.pi)
    lim = np.zeros_like(core)
    cv2.circle(lim, (int(round(xs.mean())), int(round(ys.mean()))), int(round(rc * 1.12)), 1, -1)
    low = ((roi_red > thr * 0.5) & (iris > 0) & (lim > 0)).astype(np.uint8)
    n2, lab2 = cv2.connectedComponents(low, connectivity=8)
    keep = np.unique(lab2[core > 0])
    keep = keep[keep > 0]
    m = fill_holes(np.isin(lab2, keep).astype(np.uint8) | core)
    # une pupille est convexe : on lisse le contour avec l'enveloppe convexe
    cnts, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    big = max(cnts, key=cv2.contourArea)
    m = np.zeros_like(m)
    cv2.fillPoly(m, [cv2.convexHull(big)], 1)
    m = m & iris
    # masque doux : filtre guidé sur l'image, puis pondéré par la rougeur au bord
    rad = max(2, int(cand['r'] * 0.15))
    guide = cv2.cvtColor(roi, cv2.COLOR_BGR2GRAY)
    soft = cv2.ximgproc.guidedFilter(guide, m.astype(np.float32), rad, 1e-3)
    soft = np.clip(soft, 0, 1)
    edge_w = np.clip(roi_red / max(thr, 1e-3), 0, 1)
    # hors du cœur, l'effet décroît avec la rougeur réelle du pixel (pas d'assombrissement de l'iris)
    alpha = np.where(core_f > 0, soft, soft * edge_w)
    alpha = cv2.GaussianBlur(alpha, (0, 0), max(0.6, cand['r'] * 0.04))
    alpha *= iris
    return (x0, y0, x1, y1), np.clip(alpha, 0, 1).astype(np.float32)


def recolor(bgr, box, alpha, darken=0.55):
    x0, y0, x1, y1 = box
    roi = bgr[y0:y1, x0:x1].astype(np.float32)
    b, g, r = roi[..., 0], roi[..., 1], roi[..., 2]
    # base neutre : on remplace le rouge par le niveau des autres canaux (texture conservée)
    neutral = np.minimum(g, b) * 0.5 + np.maximum(g, b) * 0.5
    lum = 0.299 * r + 0.587 * g + 0.114 * b
    # reflet du flash : pixels très clairs ET peu rouges -> conservés
    highlight = np.clip((np.minimum(g, b) - 170) / 50.0, 0, 1)
    target = neutral * darken
    target = target * (1 - highlight) + lum * highlight
    out = roi.copy()
    for c in range(3):
        out[..., c] = target
    a = alpha[..., None]
    res = roi * (1 - a) + out * a
    bgr[y0:y1, x0:x1] = np.clip(res, 0, 255).astype(np.uint8)


def correct(path_in, path_out, debug_out=None, darken=0.45):
    bgr = cv2.imread(path_in)
    red, _ = redness_map(bgr)
    cands = find_candidates(red, bgr.shape)
    cands = sorted(cands, key=lambda c: -c['score'])[:6]
    out = bgr.copy()
    dbg = bgr.copy()
    for c in cands:
        res = pupil_alpha(bgr, red, c)
        if res is None:
            continue
        box, alpha = res
        recolor(out, box, alpha, darken)
        x0, y0, x1, y1 = box
        cnts, _ = cv2.findContours((alpha > 0.5).astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
        for cn in cnts:
            cn = cn + np.array([[x0, y0]])
            cv2.drawContours(dbg, [cn], -1, (0, 255, 0), max(1, bgr.shape[1] // 800))
        cv2.circle(dbg, (int(c['cx']), int(c['cy'])), int(c['r'] * 1.35), (255, 200, 0), max(1, bgr.shape[1] // 1000))
    cv2.imwrite(path_out, out, [cv2.IMWRITE_JPEG_QUALITY, 95])
    if debug_out:
        cv2.imwrite(debug_out, dbg, [cv2.IMWRITE_JPEG_QUALITY, 90])
    return len(cands), cands


if __name__ == '__main__':
    n, c = correct(sys.argv[1], sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else None)
    print(n, [(round(x['cx']), round(x['cy']), round(x['r'], 1)) for x in c])
