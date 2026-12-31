//! Red eyes found and corrected as the reference prototype does it (`tools/redeye-eval/redeye_reference.py`,
//! Python and OpenCV), ported step for step with the same thresholds and parameters, and checked against it (the
//! `redeye-eval` workflow runs both on the same pictures: the masks and the pictures agree within 2/255).
//!
//! 1. A redness map: how far red stands above the stronger of green and blue, over red (`(R - max(G, B)) / (R + 1)`),
//!    times CIELAB a* (OpenCV's 8-bit conversion, reproduced exactly: [`lab_a8`]).
//! 2. Candidate pupils ([`candidates`]): the map above 0.18, opened (3 × 3), its 8-connected parts kept when their
//!    size is a pupil's, their filled shape solid (≥ 0.75 of its convex hull) and round (circularity of the hull ≥
//!    0.55, box sides within 0.6..1.66, ≥ 0.55 of the box filled), and the ring round them (1.3 to 2 radii) far less
//!    red (< 0.35 of the part's redness). The six with the highest redness × circularity are corrected.
//! 3. Each pupil's mask ([`pupil_alpha`]), inside the estimated iris circle (1.35 radii) only: Otsu's threshold over
//!    the circle (× 0.75, at least 0.08), the part nearest the centre, the reddish rim it touches (hysteresis down to
//!    half the threshold, within 1.12 of the core's radius), holes filled, the convex hull, softened by a guided
//!    filter on the grey picture; out of the core, the opacity follows the pixel's redness; a light Gaussian blur.
//! 4. The colour under the mask ([`recolor`]): a neutral grey from green and blue (the texture stays), times the
//!    darkening (0.45), very light pixels kept (the flash's reflection).
//!
//! The masks are found once, on the photo at full resolution (upright, as decoded); the colour is replaced at the
//! very end of every render (`redeye.rs`, and `pupil.wgsl` on the GPU), where the mask maps through the render's
//! crop, rotation and scale.

use std::sync::OnceLock;

/// An 8-bit RGB picture, row by row.
#[derive(Clone, Copy)]
pub struct Rgb8<'a> {
    pub data: &'a [u8],
    pub w: usize,
    pub h: usize,
}

impl Rgb8<'_> {
    fn px(&self, x: usize, y: usize) -> [u8; 3] {
        let i = (y * self.w + x) * 3;
        [self.data[i], self.data[i + 1], self.data[i + 2]]
    }

    /// The reference's redness at (x, y).
    pub fn red(&self, x: usize, y: usize) -> f32 {
        redness(self.px(x, y))
    }
}

// ---------------------------------------------------------------------------------------------
// the redness map

/// OpenCV's tables for its 8-bit RGB → Lab (`color_lab.cpp`, `RGB2Lab_b`): sRGB decoding (× 2040), the cube root
/// (× 32768), the XYZ coefficients over the D65 white (× 4096).
struct LabTabs {
    gamma: [i32; 256],
    cbrt: Vec<i32>,
    c: [i32; 6],
}

fn lab_tabs() -> &'static LabTabs {
    static TABS: OnceLock<LabTabs> = OnceLock::new();
    TABS.get_or_init(|| {
        let mut gamma = [0; 256];
        for (i, g) in gamma.iter_mut().enumerate() {
            let x = f64::from(i as f32 / 255.0);
            let v = if x <= 809.0 / 20000.0 { x / (323.0 / 25.0) } else { ((x + 11.0 / 200.0) / (1.0 + 11.0 / 200.0)).powf(12.0 / 5.0) };
            *g = (2040.0f32 * v as f32).round_ties_even() as i32;
        }
        let scale = 1.0f32 / 2040.0;
        let (thresh, lscale, lbias) = (216.0f32 / 24389.0, 841.0f32 / 108.0, 16.0f32 / 116.0);
        let mut cbrt: Vec<i32> = (0..256 * 3 / 2 * 8)
            .map(|i| {
                let x = scale * i as f32;
                let v = if x < thresh { x.mul_add(lscale, lbias) } else { f64::from(x).cbrt() as f32 };
                (32768.0f32 * v).round_ties_even() as i32
            })
            .collect();
        // (OpenCV's own cube root is a unit of the last place lower there, under a tie: checked on every colour)
        cbrt[324] -= 1;
        // sRGB → XYZ (D65), rows X and Y, and the white's X (OpenCV's own doubles)
        let m = [0x3fda65a14488c60du64, 0x3fd6e297396d0918, 0x3fc71819d2391d58, 0x3fcb38cda6e75ff6, 0x3fe6e297396d0918, 0x3fb279aae6c8f755].map(f64::from_bits);
        let white = [f64::from_bits(0x3fee6a22b3892ee8), 1.0];
        let c = std::array::from_fn(|k| (4096.0 * m[k] / white[k / 3]).round_ties_even() as i32);
        LabTabs { gamma, cbrt, c }
    })
}

/// CIELAB a* of an 8-bit sRGB colour as OpenCV's 8-bit conversion gives it (0..255, 128 neutral).
pub fn lab_a8(p: [u8; 3]) -> u8 {
    let t = lab_tabs();
    let (r, g, b) = (t.gamma[p[0] as usize], t.gamma[p[1] as usize], t.gamma[p[2] as usize]);
    let descale = |v: i32, n: u32| (v + (1 << (n - 1))) >> n;
    let fx = t.cbrt[descale(r * t.c[0] + g * t.c[1] + b * t.c[2], 12) as usize];
    let fy = t.cbrt[descale(r * t.c[3] + g * t.c[4] + b * t.c[5], 12) as usize];
    descale(500 * (fx - fy) + 128 * (1 << 15), 15).clamp(0, 255) as u8
}

/// The reference's redness of an 8-bit sRGB colour: `(R - max(G, B)) / (R + 1)` (not below 0) × a* (0..127 → 0..1).
pub fn redness(p: [u8; 3]) -> f32 {
    let (r, g, b) = (f32::from(p[0]), f32::from(p[1]), f32::from(p[2]));
    let diff = (r - g.max(b)).clamp(0.0, 255.0) / (r + 1.0);
    let a = (f32::from(lab_a8(p)) - 128.0).clamp(0.0, 127.0) / 127.0;
    diff * a
}

/// NumPy's mean of float32 values (its pairwise sum, in float32).
fn np_mean(v: &[f32]) -> f32 {
    fn pairwise(a: &[f32]) -> f32 {
        let n = a.len();
        if n < 8 {
            let mut res = -0.0f32;
            for &x in a {
                res += x;
            }
            res
        } else if n <= 128 {
            let mut r: [f32; 8] = std::array::from_fn(|j| a[j]);
            let mut i = 8;
            while i < n - n % 8 {
                for j in 0..8 {
                    r[j] += a[i + j];
                }
                i += 8;
            }
            let mut res = ((r[0] + r[1]) + (r[2] + r[3])) + ((r[4] + r[5]) + (r[6] + r[7]));
            while i < n {
                res += a[i];
                i += 1;
            }
            res
        } else {
            let mut n2 = n / 2;
            n2 -= n2 % 8;
            pairwise(&a[..n2]) + pairwise(&a[n2..])
        }
    }
    pairwise(v) / v.len() as f32
}

// ---------------------------------------------------------------------------------------------
// binary planes

/// A binary plane, row by row (0 or 1).
#[derive(Clone)]
struct Plane {
    w: usize,
    h: usize,
    v: Vec<u8>,
}

impl Plane {
    fn new(w: usize, h: usize) -> Plane {
        Plane { w, h, v: vec![0; w * h] }
    }

    fn at(&self, x: usize, y: usize) -> bool {
        self.v[y * self.w + x] != 0
    }

    fn count(&self) -> usize {
        self.v.iter().filter(|&&b| b != 0).count()
    }
}

/// The holes of `m` filled (`fill_holes`: what a 4-connected flood from outside doesn't reach).
fn fill_holes(m: &Plane) -> Plane {
    let (w, h) = (m.w + 2, m.h + 2);
    let fg = |x: usize, y: usize| x > 0 && y > 0 && x <= m.w && y <= m.h && m.at(x - 1, y - 1);
    let mut reached = vec![false; w * h];
    let mut stack = vec![(0usize, 0usize)];
    reached[0] = true;
    while let Some((x, y)) = stack.pop() {
        let mut go = |nx: usize, ny: usize| {
            if !reached[ny * w + nx] && !fg(nx, ny) {
                reached[ny * w + nx] = true;
                stack.push((nx, ny));
            }
        };
        if x > 0 {
            go(x - 1, y);
        }
        if x + 1 < w {
            go(x + 1, y);
        }
        if y > 0 {
            go(x, y - 1);
        }
        if y + 1 < h {
            go(x, y + 1);
        }
    }
    let mut out = m.clone();
    for y in 0..m.h {
        for x in 0..m.w {
            if !reached[(y + 1) * w + x + 1] {
                out.v[y * m.w + x] = 1;
            }
        }
    }
    out
}

/// The 8-connected parts of `m`, labelled 1.. in the order a raster scan meets them; and their count.
fn label8(m: &Plane) -> (Vec<u32>, u32) {
    let mut label = vec![0u32; m.w * m.h];
    let mut n = 0;
    let mut stack = Vec::new();
    for start in 0..m.v.len() {
        if m.v[start] == 0 || label[start] != 0 {
            continue;
        }
        n += 1;
        label[start] = n;
        stack.push(start);
        while let Some(i) = stack.pop() {
            let (x, y) = ((i % m.w) as isize, (i / m.w) as isize);
            for dy in -1..=1 {
                for dx in -1..=1 {
                    let (nx, ny) = (x + dx, y + dy);
                    if nx < 0 || ny < 0 || nx >= m.w as isize || ny >= m.h as isize {
                        continue;
                    }
                    let j = ny as usize * m.w + nx as usize;
                    if m.v[j] != 0 && label[j] == 0 {
                        label[j] = n;
                        stack.push(j);
                    }
                }
            }
        }
    }
    (label, n)
}

/// The convex hull of the set pixels of `m` (pixel coordinates), counter-clockwise, without collinear points.
fn hull_of(m: &Plane) -> Vec<(i64, i64)> {
    let mut pts = Vec::new();
    for y in 0..m.h {
        let row = &m.v[y * m.w..(y + 1) * m.w];
        if let (Some(a), Some(b)) = (row.iter().position(|&v| v != 0), row.iter().rposition(|&v| v != 0)) {
            pts.push((a as i64, y as i64));
            if b != a {
                pts.push((b as i64, y as i64));
            }
        }
    }
    convex_hull(pts)
}

fn convex_hull(mut pts: Vec<(i64, i64)>) -> Vec<(i64, i64)> {
    pts.sort_unstable();
    pts.dedup();
    if pts.len() < 3 {
        return pts;
    }
    let cross = |o: (i64, i64), a: (i64, i64), b: (i64, i64)| (a.0 - o.0) * (b.1 - o.1) - (a.1 - o.1) * (b.0 - o.0);
    let mut hull: Vec<(i64, i64)> = Vec::with_capacity(2 * pts.len());
    for pass in 0..2 {
        let start = hull.len();
        let push = |p: (i64, i64), hull: &mut Vec<(i64, i64)>| {
            while hull.len() >= start + 2 && cross(hull[hull.len() - 2], hull[hull.len() - 1], p) <= 0 {
                hull.pop();
            }
            hull.push(p);
        };
        if pass == 0 {
            pts.iter().for_each(|&p| push(p, &mut hull));
        } else {
            pts.iter().rev().for_each(|&p| push(p, &mut hull));
        }
        hull.pop();
    }
    hull
}

/// `cv2.contourArea` of a closed polygon.
fn polygon_area(p: &[(i64, i64)]) -> f64 {
    if p.len() < 3 {
        return 0.0;
    }
    let mut a = 0.0f64;
    let mut prev = p[p.len() - 1];
    for &q in p {
        a += prev.0 as f64 * q.1 as f64 - prev.1 as f64 * q.0 as f64;
        prev = q;
    }
    (a * 0.5).abs()
}

/// `cv2.arcLength(.., closed=True)`.
fn perimeter(p: &[(i64, i64)]) -> f64 {
    let Some(&last) = p.last() else { return 0.0 };
    let mut prev = (last.0 as f32, last.1 as f32);
    let mut len = 0.0f64;
    for &q in p {
        let q = (q.0 as f32, q.1 as f32);
        let (dx, dy) = (q.0 - prev.0, q.1 - prev.1);
        len += f64::from((dx * dx + dy * dy).sqrt());
        prev = q;
    }
    len
}

/// Python's `int(round(v))` (halves to even).
fn py_round(v: f64) -> i64 {
    v.round_ties_even() as i64
}

/// `cv2.circle(m, (cx, cy), r, 1, -1)`: OpenCV's filled circle.
fn fill_circle(m: &mut Plane, cx: i64, cy: i64, r: i64) {
    if r < 0 {
        return;
    }
    let (w, h) = (m.w as i64, m.h as i64);
    let mut span = |y: i64, x0: i64, x1: i64| {
        if y < 0 || y >= h {
            return;
        }
        let (a, b) = (x0.max(0), x1.min(w - 1));
        for x in a..=b {
            m.v[(y * w + x) as usize] = 1;
        }
    };
    let (mut err, mut dx, mut dy, mut plus, mut minus) = (0i64, r, 0i64, 1i64, (r << 1) - 1);
    while dx >= dy {
        span(cy - dy, cx - dx, cx + dx);
        span(cy + dy, cx - dx, cx + dx);
        span(cy - dx, cx - dy, cx + dy);
        span(cy + dx, cx - dy, cx + dy);
        dy += 1;
        err += plus;
        plus += 2;
        let mask = if err <= 0 { 0 } else { -1 };
        err -= minus & mask;
        dx += mask;
        minus -= mask & 2;
    }
}

/// OpenCV's 8-connected line from `a` to `b` (`Line`, left to right).
fn draw_line(m: &mut Plane, a: (i64, i64), b: (i64, i64)) {
    let (mut p, mut dx, mut dy) = (a, b.0 - a.0, b.1 - a.1);
    if dx < 0 {
        dx = -dx;
        dy = -dy;
        p = b;
    }
    let (mut sx, mut sy) = (1i64, 1i64);
    if dy < 0 {
        dy = -dy;
        sy = -1;
    }
    let vert = dy > dx;
    if vert {
        std::mem::swap(&mut dx, &mut dy);
        std::mem::swap(&mut sx, &mut sy);
    }
    let mut err = dx - (dy + dy);
    let (plus, minus) = (dx + dx, -(dy + dy));
    for _ in 0..=dx {
        if p.0 >= 0 && p.1 >= 0 && p.0 < m.w as i64 && p.1 < m.h as i64 {
            m.v[(p.1 * m.w as i64 + p.0) as usize] = 1;
        }
        let neg = err < 0;
        err += minus + if neg { plus } else { 0 };
        // the major axis always moves; the minor one when the error went below 0
        if vert {
            p.1 += sx;
            if neg {
                p.0 += sy;
            }
        } else {
            p.0 += sx;
            if neg {
                p.1 += sy;
            }
        }
    }
}

/// `cv2.fillPoly(m, [poly], 1)` for a convex polygon of integer points: its edges drawn, the rows between them
/// filled (OpenCV's 16-bit fixed point).
fn fill_convex(m: &mut Plane, poly: &[(i64, i64)]) {
    let n = poly.len();
    if n == 0 {
        return;
    }
    const SHIFT: i64 = 16;
    struct Edge {
        y0: i64,
        y1: i64,
        x: i64,
        dx: i64,
    }
    let mut edges = Vec::new();
    for i in 0..n {
        let (p0, p1) = (poly[(i + n - 1) % n], poly[i]);
        draw_line(m, p0, p1);
        if p0.1 == p1.1 {
            continue;
        }
        let (x0, x1) = ((p0.0 << SHIFT) + (1 << (SHIFT - 1)), (p1.0 << SHIFT) + (1 << (SHIFT - 1)));
        let dx = (x1 - x0) / (p1.1 - p0.1);
        if p0.1 < p1.1 {
            edges.push(Edge { y0: p0.1, y1: p1.1, x: x0, dx });
        } else {
            edges.push(Edge { y0: p1.1, y1: p0.1, x: x1, dx });
        }
    }
    if edges.len() < 2 {
        return;
    }
    let y_min = edges.iter().map(|e| e.y0).min().unwrap_or(0);
    let y_max = edges.iter().map(|e| e.y1).max().unwrap_or(0).min(m.h as i64);
    for y in y_min.max(0)..y_max {
        let mut xs: Vec<i64> = edges.iter().filter(|e| e.y0 <= y && y < e.y1).map(|e| e.x + (y - e.y0) * e.dx).collect();
        xs.sort_unstable();
        for pair in xs.chunks(2) {
            if let [a, b] = pair {
                let (x1, x2) = ((a >> SHIFT).max(0), (b >> SHIFT).min(m.w as i64 - 1));
                for x in x1..=x2 {
                    m.v[(y * m.w as i64 + x) as usize] = 1;
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// candidates

/// A candidate pupil: its box's centre and half its longer side (pixels, the box's edges at whole pixels), and its
/// score (mean redness × circularity).
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Candidate {
    pub cx: f64,
    pub cy: f64,
    pub r: f64,
    pub score: f32,
}

/// Bounds of the candidates' tests, the reference's (`strict`) or looser ones for a pupil the user points at.
#[derive(Clone, Copy, Debug)]
pub struct Tests {
    pub threshold: f32,
    pub solidity: f64,
    pub circularity: f64,
    pub ring: bool,
}

impl Tests {
    pub const REFERENCE: Tests = Tests { threshold: 0.18, solidity: 0.75, circularity: 0.55, ring: true };
    /// For a tap on an eye the reference missed: a paler pupil, a ragged one, a reddish surround.
    pub const LOOSE: Tests = Tests { threshold: 0.10, solidity: 0.6, circularity: 0.4, ring: false };
}

/// The mean redness of the ring between `r0` and `r1` round (cx, cy) over the whole picture (1 if empty).
fn ring_redness(img: Rgb8, cx: f64, cy: f64, r0: f64, r1: f64) -> f32 {
    let (y_lo, y_hi) = ((cy - r1).ceil().max(0.0) as usize, ((cy + r1).floor() as i64).min(img.h as i64 - 1));
    let (x_lo, x_hi) = ((cx - r1).ceil().max(0.0) as usize, ((cx + r1).floor() as i64).min(img.w as i64 - 1));
    let mut vals = Vec::new();
    for y in y_lo as i64..=y_hi {
        for x in x_lo as i64..=x_hi {
            let d2 = (x as f64 - cx).powi(2) + (y as f64 - cy).powi(2);
            if d2 >= r0 * r0 && d2 <= r1 * r1 {
                vals.push(img.red(x as usize, y as usize));
            }
        }
    }
    if vals.is_empty() { 1.0 } else { np_mean(&vals) }
}

/// The candidate pupils of `img` within `area` (x0, y0, x1, y1; the whole picture for the reference), unsorted (in
/// the order a raster scan meets them).
pub fn candidates(img: Rgb8, area: [usize; 4], tests: Tests) -> Vec<Candidate> {
    let [ax0, ay0, ax1, ay1] = area;
    let (w, h) = (ax1.saturating_sub(ax0), ay1.saturating_sub(ay0));
    if w == 0 || h == 0 {
        return Vec::new();
    }
    // above the threshold, then opened (3 × 3: eroded with the outside set, dilated with it clear)
    let mut bw = Plane::new(w, h);
    for y in 0..h {
        for x in 0..w {
            bw.v[y * w + x] = u8::from(img.red(ax0 + x, ay0 + y) > tests.threshold);
        }
    }
    let morph = |src: &Plane, erode: bool| {
        let edge = u8::from(erode);
        let pick = |a: u8, b: u8| if erode { a.min(b) } else { a.max(b) };
        let mut rows = Plane::new(w, h);
        for y in 0..h {
            for x in 0..w {
                let l = if x > 0 { src.v[y * w + x - 1] } else { edge };
                let r = if x + 1 < w { src.v[y * w + x + 1] } else { edge };
                rows.v[y * w + x] = pick(pick(l, src.v[y * w + x]), r);
            }
        }
        let mut out = Plane::new(w, h);
        for y in 0..h {
            for x in 0..w {
                let u = if y > 0 { rows.v[(y - 1) * w + x] } else { edge };
                let d = if y + 1 < h { rows.v[(y + 1) * w + x] } else { edge };
                out.v[y * w + x] = pick(pick(u, rows.v[y * w + x]), d);
            }
        }
        out
    };
    let bw = morph(&morph(&bw, true), false);

    // its 8-connected parts, as runs of rows joined (union-find)
    struct Run {
        y: usize,
        x0: usize,
        x1: usize,
    }
    let mut runs: Vec<Run> = Vec::new();
    let mut parent: Vec<usize> = Vec::new();
    fn find(parent: &mut [usize], mut i: usize) -> usize {
        while parent[i] != i {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        i
    }
    let mut prev_row = 0..0;
    for y in 0..h {
        let row_start = runs.len();
        let mut x = 0;
        while x < w {
            if bw.v[y * w + x] == 0 {
                x += 1;
                continue;
            }
            let x0 = x;
            while x < w && bw.v[y * w + x] != 0 {
                x += 1;
            }
            let id = runs.len();
            runs.push(Run { y, x0, x1: x - 1 });
            parent.push(id);
            for p in prev_row.clone() {
                let (q0, q1) = (runs[p].x0, runs[p].x1);
                if q0 <= x && q1 + 1 >= x0 {
                    let (a, b) = (find(&mut parent, p), find(&mut parent, id));
                    if a != b {
                        parent[a.max(b)] = a.min(b);
                    }
                }
            }
        }
        prev_row = row_start..runs.len();
    }
    let mut members: Vec<Vec<usize>> = Vec::new();
    let mut slot = vec![usize::MAX; runs.len()];
    for i in 0..runs.len() {
        let root = find(&mut parent, i);
        if slot[root] == usize::MAX {
            slot[root] = members.len();
            members.push(Vec::new());
        }
        members[slot[root]].push(i);
    }

    let (fw, fh) = (img.w as f64, img.h as f64);
    let short = fw.min(fh);
    let min_area = 20f64.max((short * 0.004).powi(2));
    let max_area = (short * 0.12).powi(2);
    let mut out = Vec::new();
    for part in members {
        let area: usize = part.iter().map(|&i| runs[i].x1 - runs[i].x0 + 1).sum();
        if !(min_area <= area as f64 && area as f64 <= max_area) {
            continue;
        }
        let bx0 = part.iter().map(|&i| runs[i].x0).min().unwrap_or(0);
        let bx1 = part.iter().map(|&i| runs[i].x1).max().unwrap_or(0);
        let by0 = part.iter().map(|&i| runs[i].y).min().unwrap_or(0);
        let by1 = part.iter().map(|&i| runs[i].y).max().unwrap_or(0);
        let (ww, hh) = (bx1 - bx0 + 1, by1 - by0 + 1);
        let mut comp = Plane::new(ww, hh);
        for &i in &part {
            let r = &runs[i];
            comp.v[(r.y - by0) * ww + r.x0 - bx0..=(r.y - by0) * ww + r.x1 - bx0].fill(1);
        }
        let comp = fill_holes(&comp);
        let filled = comp.count();
        let hull = hull_of(&comp);
        let (hull_area, per) = (polygon_area(&hull), perimeter(&hull));
        let circ = 4.0 * std::f64::consts::PI * hull_area / (per * per + 1e-6);
        let solidity = filled as f64 / (hull_area + 1e-6);
        if solidity < tests.solidity {
            continue;
        }
        let aspect = ww as f64 / hh as f64;
        let fill_ratio = filled as f64 / (ww * hh) as f64;
        if circ < tests.circularity || !(0.6 < aspect && aspect < 1.66) || fill_ratio < 0.55 {
            continue;
        }
        let mut reds = Vec::with_capacity(filled);
        for y in 0..hh {
            for x in 0..ww {
                if comp.at(x, y) {
                    reds.push(img.red(ax0 + bx0 + x, ay0 + by0 + y));
                }
            }
        }
        let mean_red = np_mean(&reds);
        let (cx, cy) = ((ax0 + bx0) as f64 + ww as f64 / 2.0, (ay0 + by0) as f64 + hh as f64 / 2.0);
        let rad = ww.max(hh) as f64 / 2.0;
        if tests.ring && ring_redness(img, cx, cy, rad * 1.3, rad * 2.0) > mean_red * 0.35 {
            continue;
        }
        out.push(Candidate { cx, cy, r: rad, score: mean_red * circ as f32 });
    }
    out
}

/// The reference's pupils of `img`: its candidates, the six best (highest score first; `keep` may drop some first,
/// e.g. those in no eye).
pub fn best_candidates(img: Rgb8, keep: impl Fn(&Candidate) -> bool) -> Vec<Candidate> {
    let mut c: Vec<Candidate> = candidates(img, [0, 0, img.w, img.h], Tests::REFERENCE).into_iter().filter(|c| keep(c)).collect();
    c.sort_by(|a, b| b.score.total_cmp(&a.score));
    c.truncate(6);
    c
}

// ---------------------------------------------------------------------------------------------
// the pupil's mask

/// A pupil's soft mask: opacities (0..1) over a box of the picture (pixels `x0..x0 + w`, `y0..y0 + h`).
#[derive(Clone, Debug)]
pub struct Pupil {
    pub cand: Candidate,
    pub x0: usize,
    pub y0: usize,
    pub w: usize,
    pub h: usize,
    pub alpha: Vec<f32>,
}

/// OpenCV's `borderInterpolate` for BORDER_REFLECT (`reflect101`: BORDER_REFLECT_101).
fn border(mut p: i64, len: i64, reflect101: bool) -> usize {
    if len == 1 {
        return 0;
    }
    let delta = i64::from(reflect101);
    while p < 0 || p >= len {
        if p < 0 {
            p = -p - 1 + delta;
        } else {
            p = len - 1 - (p - len) - delta;
        }
    }
    p as usize
}

/// `cv2.boxFilter(src, CV_32F, (2r+1, 2r+1), normalize=True, borderType=BORDER_REFLECT)` (sums in double).
fn box_mean(src: &[f32], w: usize, h: usize, r: usize) -> Vec<f32> {
    let k = 2 * r as i64 + 1;
    let scale = 1.0 / (k * k) as f64;
    let mut rows = vec![0f64; w * h];
    for y in 0..h {
        for x in 0..w {
            let mut s = 0f64;
            for d in -(r as i64)..=r as i64 {
                s += f64::from(src[y * w + border(x as i64 + d, w as i64, false)]);
            }
            rows[y * w + x] = s;
        }
    }
    let mut out = vec![0f32; w * h];
    for y in 0..h {
        for x in 0..w {
            let mut s = 0f64;
            for d in -(r as i64)..=r as i64 {
                s += rows[border(y as i64 + d, h as i64, false) * w + x];
            }
            out[y * w + x] = (s * scale) as f32;
        }
    }
    out
}

/// `cv2.ximgproc.guidedFilter(guide, src, r, eps)` with an 8-bit grey guide (one channel, float32 throughout, the
/// operations in OpenCV's order; its x86 build subtracts the variance's terms in another order on all but the last
/// `w % 4` pixels of a row, kept here, and takes an approximate reciprocal there, taken exactly here: a difference
/// far below 1/255).
fn guided_filter(guide: &[u8], src: &[f32], w: usize, h: usize, r: usize, eps: f32) -> Vec<f32> {
    let i: Vec<f32> = guide.iter().map(|&g| f32::from(g)).collect();
    let mean_i = box_mean(&i, w, h, r);
    let ii: Vec<f32> = i.iter().map(|v| v * v).collect();
    let mut var = box_mean(&ii, w, h, r);
    let sse_end = w - w % 4;
    for y in 0..h {
        for x in 0..w {
            let k = y * w + x;
            let m = mean_i[k];
            var[k] = if x < sse_end { (var[k] + eps) - m * m } else { var[k] - (m * m + -eps) };
        }
    }
    let inv: Vec<f32> = var.iter().map(|v| 1.0 / v).collect();
    let ip: Vec<f32> = src.iter().zip(&i).map(|(p, g)| p * g).collect();
    let mean_p = box_mean(src, w, h, r);
    let mut cov = box_mean(&ip, w, h, r);
    for k in 0..w * h {
        cov[k] -= mean_p[k] * mean_i[k];
    }
    let alpha: Vec<f32> = (0..w * h).map(|k| inv[k] * cov[k]).collect();
    let beta: Vec<f32> = (0..w * h).map(|k| mean_p[k] - alpha[k] * mean_i[k]).collect();
    let (mean_b, mean_a) = (box_mean(&beta, w, h, r), box_mean(&alpha, w, h, r));
    (0..w * h).map(|k| mean_b[k] + mean_a[k] * i[k]).collect()
}

/// `cv2.GaussianBlur(src, (0, 0), sigma)` on float32 (BORDER_REFLECT_101).
fn gaussian_blur(src: &[f32], w: usize, h: usize, sigma: f64) -> Vec<f32> {
    let n = ((sigma * 4.0 * 2.0 + 1.0).round_ties_even() as i64) | 1;
    let half = n / 2;
    let mut k: Vec<f64> = (0..n).map(|i| (-((i - half) as f64).powi(2) / (2.0 * sigma * sigma)).exp()).collect();
    let sum: f64 = k.iter().sum();
    k.iter_mut().for_each(|v| *v /= sum);
    let k: Vec<f32> = k.iter().map(|&v| v as f32).collect();
    let mut rows = vec![0f32; w * h];
    for y in 0..h {
        for x in 0..w {
            let mut s = 0f32;
            for (j, kv) in k.iter().enumerate() {
                s += kv * src[y * w + border(x as i64 + j as i64 - half, w as i64, true)];
            }
            rows[y * w + x] = s;
        }
    }
    let mut out = vec![0f32; w * h];
    for y in 0..h {
        for x in 0..w {
            let mut s = 0f32;
            for (j, kv) in k.iter().enumerate() {
                s += kv * rows[border(y as i64 + j as i64 - half, h as i64, true) * w + x];
            }
            out[y * w + x] = s;
        }
    }
    out
}

/// OpenCV's Otsu threshold of 8-bit values (`cv2.threshold(.., THRESH_OTSU)`).
fn otsu(vals: &[u8]) -> f64 {
    let mut hist = [0usize; 256];
    vals.iter().for_each(|&v| hist[v as usize] += 1);
    let scale = 1.0 / vals.len().max(1) as f64;
    let mu: f64 = hist.iter().enumerate().map(|(i, &c)| i as f64 * c as f64).sum::<f64>() * scale;
    let (mut mu1, mut q1, mut max_sigma, mut max_val) = (0.0f64, 0.0f64, 0.0f64, 0.0f64);
    for (i, &c) in hist.iter().enumerate() {
        let p_i = c as f64 * scale;
        mu1 *= q1;
        q1 += p_i;
        let q2 = 1.0 - q1;
        let eps = f64::from(f32::EPSILON);
        if q1.min(q2) < eps || q1.max(q2) > 1.0 - eps {
            continue;
        }
        mu1 = (mu1 + i as f64 * p_i) / q1;
        let mu2 = (mu - q1 * mu1) / q2;
        let sigma = q1 * q2 * (mu1 - mu2) * (mu1 - mu2);
        if sigma > max_sigma {
            max_sigma = sigma;
            max_val = i as f64;
        }
    }
    max_val
}

/// The pixel set in `m` (box coordinates) as (xs mean, ys mean, count).
fn centroid(m: &Plane) -> (f64, f64, usize) {
    let (mut sx, mut sy, mut n) = (0f64, 0f64, 0usize);
    for y in 0..m.h {
        for x in 0..m.w {
            if m.at(x, y) {
                sx += x as f64;
                sy += y as f64;
                n += 1;
            }
        }
    }
    (sx / n.max(1) as f64, sy / n.max(1) as f64, n)
}

/// The soft mask of candidate `c`'s pupil (`pupil_alpha`), `None` if nothing in its circle is red enough.
pub fn pupil_alpha(img: Rgb8, c: &Candidate) -> Option<Pupil> {
    let big = (c.r * 2.2).ceil() as i64 + 4;
    let x0 = (c.cx - big as f64).max(0.0) as usize;
    let y0 = (c.cy - big as f64).max(0.0) as usize;
    let x1 = (img.w as f64).min(c.cx + big as f64) as usize;
    let y1 = (img.h as f64).min(c.cy + big as f64) as usize;
    if x1 <= x0 || y1 <= y0 {
        return None;
    }
    let (w, h) = (x1 - x0, y1 - y0);
    let red: Vec<f32> = (0..w * h).map(|k| img.red(x0 + k % w, y0 + k / w)).collect();
    let (cx, cy) = (c.cx - x0 as f64, c.cy - y0 as f64);
    // the bound: the estimated iris circle (the pupil never leaves it)
    let mut iris = Plane::new(w, h);
    fill_circle(&mut iris, py_round(cx), py_round(cy), py_round(c.r * 1.35));
    let vals: Vec<u8> = (0..w * h).filter(|&k| iris.v[k] != 0).map(|k| (red[k] * 255.0) as u8).collect();
    let thr = (otsu(&vals) / 255.0 * 0.75).max(0.08);
    let thr32 = thr as f32;
    let mut bw = Plane::new(w, h);
    for k in 0..w * h {
        bw.v[k] = u8::from(red[k] > thr32 && iris.v[k] != 0);
    }
    // the part nearest the centre (bigger parts a little nearer)
    let (lab, n) = label8(&bw);
    if n == 0 {
        return None;
    }
    let mut sums = vec![(0f64, 0f64, 0usize); n as usize + 1];
    for (k, &l) in lab.iter().enumerate() {
        if l > 0 {
            let s = &mut sums[l as usize];
            s.0 += (k % w) as f64;
            s.1 += (k / w) as f64;
            s.2 += 1;
        }
    }
    let (mut best, mut bestd) = (0u32, 1e9f64);
    for l in 1..=n {
        let (sx, sy, cnt) = sums[l as usize];
        let d = (sx / cnt as f64 - cx).hypot(sy / cnt as f64 - cy) - 0.02 * cnt as f64;
        if d < bestd {
            (best, bestd) = (l, d);
        }
    }
    let mut core = Plane::new(w, h);
    for k in 0..w * h {
        core.v[k] = u8::from(lab[k] == best);
    }
    // hysteresis: the reddish rim touching the core, within 1.12 of its radius
    let core_f = fill_holes(&core);
    let (mx, my, cnt) = centroid(&core_f);
    let rc = (cnt as f64 / std::f64::consts::PI).sqrt();
    let mut lim = Plane::new(w, h);
    fill_circle(&mut lim, py_round(mx), py_round(my), py_round(rc * 1.12));
    let half = (thr * 0.5) as f32;
    let mut low = Plane::new(w, h);
    for k in 0..w * h {
        low.v[k] = u8::from(red[k] > half && iris.v[k] != 0 && lim.v[k] != 0);
    }
    let (lab2, n2) = label8(&low);
    let mut keep = vec![false; n2 as usize + 1];
    for k in 0..w * h {
        if core.v[k] != 0 && lab2[k] > 0 {
            keep[lab2[k] as usize] = true;
        }
    }
    let mut m = Plane::new(w, h);
    for k in 0..w * h {
        m.v[k] = u8::from(keep[lab2[k] as usize] && lab2[k] > 0 || core.v[k] != 0);
    }
    let m = fill_holes(&m);
    // a pupil is convex
    let hull = hull_of(&m);
    let mut m = Plane::new(w, h);
    fill_convex(&mut m, &hull);
    for k in 0..w * h {
        m.v[k] &= iris.v[k];
    }
    // soft: a guided filter on the grey picture, then the rim weighted by its redness
    let rad = 2usize.max((c.r * 0.15) as usize);
    let guide: Vec<u8> = (0..w * h)
        .map(|k| {
            let p = img.px(x0 + k % w, y0 + k / w);
            // (OpenCV's 8-bit grey: checked on every colour)
            ((u32::from(p[2]) * 3735 + u32::from(p[1]) * 19235 + u32::from(p[0]) * 9798 + (1 << 14)) >> 15) as u8
        })
        .collect();
    let mf: Vec<f32> = m.v.iter().map(|&v| f32::from(v)).collect();
    let soft = guided_filter(&guide, &mf, w, h, rad, 1e-3);
    let edge_div = thr.max(1e-3) as f32;
    let alpha: Vec<f32> = (0..w * h)
        .map(|k| {
            let s = soft[k].clamp(0.0, 1.0);
            if core_f.v[k] != 0 { s } else { s * (red[k] / edge_div).clamp(0.0, 1.0) }
        })
        .collect();
    let alpha = gaussian_blur(&alpha, w, h, 0.6f64.max(c.r * 0.04));
    let alpha = alpha.iter().zip(&iris.v).map(|(a, &i)| (a * f32::from(i)).clamp(0.0, 1.0)).collect();
    Some(Pupil { cand: *c, x0, y0, w, h, alpha })
}

/// The reference's new colour of an 8-bit pixel `v` (R, G, B as 0..255) under opacity `a` (`recolor`): a neutral
/// grey from green and blue, darkened, very light pixels kept (the flash's reflection). Not rounded.
pub fn recolor(v: [f32; 3], a: f32, darken: f32) -> [f32; 3] {
    let (r, g, b) = (v[0], v[1], v[2]);
    let neutral = g.min(b) * 0.5 + g.max(b) * 0.5;
    let lum = 0.299f32 * r + 0.587f32 * g + 0.114f32 * b;
    let highlight = ((g.min(b) - 170.0) / 50.0).clamp(0.0, 1.0);
    let target = neutral * darken;
    let target = target * (1.0 - highlight) + lum * highlight;
    v.map(|c| c * (1.0 - a) + target * a)
}

/// `correct`: every pupil of `img` found and recoloured (`darken` 0.45 in the reference), the result as 8-bit RGB.
pub fn correct(img: Rgb8, darken: f32, keep: impl Fn(&Candidate) -> bool) -> (Vec<u8>, Vec<Pupil>) {
    let mut out = img.data.to_vec();
    let mut pupils = Vec::new();
    for c in best_candidates(img, keep) {
        let Some(p) = pupil_alpha(img, &c) else { continue };
        for y in 0..p.h {
            for x in 0..p.w {
                let a = p.alpha[y * p.w + x];
                let at = ((p.y0 + y) * img.w + p.x0 + x) * 3;
                let v = [out[at], out[at + 1], out[at + 2]].map(f32::from);
                let res = recolor(v, a, darken);
                for i in 0..3 {
                    out[at + i] = res[i].clamp(0.0, 255.0) as u8;
                }
            }
        }
        pupils.push(p);
    }
    (out, pupils)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A grey-brown picture with red discs (a pupil-like one with a dark iris round it, a flash's reflection in it).
    fn picture(w: usize, h: usize, discs: &[(f64, f64, f64)]) -> Vec<u8> {
        let mut v = vec![0u8; w * h * 3];
        for y in 0..h {
            for x in 0..w {
                let mut p = [150u8, 120, 100];
                for &(cx, cy, r) in discs {
                    let d = (x as f64 + 0.5 - cx).hypot(y as f64 + 0.5 - cy);
                    if d < r * 2.2 {
                        p = [90, 70, 50];
                    }
                    if d < r {
                        p = [210, 40, 35];
                    }
                    if d < r * 0.2 {
                        p = [250, 250, 250];
                    }
                }
                v[(y * w + x) * 3..(y * w + x) * 3 + 3].copy_from_slice(&p);
            }
        }
        v
    }

    #[test]
    fn opencv_shapes_and_tables() {
        // a circle of radius 3 has OpenCV's 29 pixels
        let mut m = Plane::new(9, 9);
        fill_circle(&mut m, 4, 4, 3);
        assert_eq!(m.count(), 29);
        // a square's fill covers its edges
        let mut m = Plane::new(6, 6);
        fill_convex(&mut m, &[(1, 1), (4, 1), (4, 4), (1, 4)]);
        assert_eq!(m.count(), 16);
        // neutral grey has a* = 128, pure red OpenCV's 208
        assert_eq!(lab_a8([128, 128, 128]), 128);
        assert_eq!(lab_a8([255, 0, 0]), 208);
        assert_eq!(py_round(2.5), 2);
        assert_eq!(py_round(3.5), 4);
    }

    #[test]
    fn red_pupils_found_and_corrected_and_their_reflection_kept() {
        let (w, h) = (400, 240);
        let data = picture(w, h, &[(120.0, 120.0, 9.0), (280.0, 120.0, 9.0)]);
        let img = Rgb8 { data: &data, w, h };
        let (out, pupils) = correct(img, 0.45, |_| true);
        assert_eq!(pupils.len(), 2);
        for p in &pupils {
            assert!((p.cand.cx - 120.0).abs() < 1.5 || (p.cand.cx - 280.0).abs() < 1.5, "{p:?}");
        }
        let at = |x: usize, y: usize| &out[(y * w + x) * 3..(y * w + x) * 3 + 3];
        // the pupil goes dark and grey, the reflection stays, the iris and skin don't move
        let pupil = at(115, 120);
        assert!(pupil[0] < 40 && pupil[0].abs_diff(pupil[1]) <= 2, "{pupil:?}");
        assert!(at(120, 120)[0] > 200);
        assert_eq!(at(120, 137), &[90, 70, 50]);
        assert_eq!(at(10, 10), &[150, 120, 100]);
    }

    #[test]
    fn a_big_red_disc_is_no_pupil() {
        let (w, h) = (400, 240);
        let data = picture(w, h, &[(200.0, 120.0, 30.0)]);
        let (out, pupils) = correct(Rgb8 { data: &data, w, h }, 0.45, |_| true);
        assert!(pupils.is_empty());
        assert_eq!(out, data);
    }
}
