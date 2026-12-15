//! Red eye and pet eye correction, in scene-linear light after white balance.
//!
//! The user draws an ellipse over the eye; inside it the pupil is found automatically on the
//! source image (resolution independent: a fixed grid of samples in normalized coordinates):
//!
//! - **red eye:** red-dominant pixels (`(R − max(G, B)) / (R + G + B)`) — flash light reflected by
//!   the retina;
//! - **pet eye:** the brightest pixels relative to the ellipse (the tapetum's glow, any colour).
//!
//! Their weighted centroid and area give the pupil disc, scaled by Pupil Size. Rendering (shared
//! by the CPU and the GPU kernel `redeye_k`): red eye neutralizes the red inside the disc (only
//! where it is red, so iris and catchlights stay) and darkens it; pet eye replaces the disc with a
//! dark pupil and can add a catchlight.
//!
//! An eye found by the face landmarks (or round a point touched) carries its pupil's outline instead
//! ([`RedEye::pupil`], from [`find_pupil`]): the red spot inside the iris, holes filled, never the lids, the
//! skin or the white of the eye. Inside it the red is brought down to the level of the green and blue (the
//! pupil keeps its texture), the pupil is darkened, a white catchlight stays white, and the edge fades over
//! about 1.5 output pixels.

use lightcraft_develop::{RED_EYE_CONTOUR, RedEye};
use lightcraft_geom::{Orientation, Point};
use lightcraft_raster::Rgb32f;

use crate::for_rows;
use crate::geometry::Frame;

/// Points of a pupil's outline.
pub const CONTOUR: usize = RED_EYE_CONTOUR;

/// `f32`s per eye in [`EyeK::words`] (the GPU parameter layout): 9, then whether the eye has an outline and its
/// [`CONTOUR`] radii.
pub const EYE_WORDS: usize = 10 + CONTOUR;

/// The width of an outlined pupil's soft edge (output pixels, each side of the outline).
const EDGE: f32 = 0.75;

/// Samples per axis of the detection grid over the ellipse's bounding box.
const GRID: usize = 40;

/// One eye resolved for rendering, in output pixels.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct EyeK {
    pub cx: f32,
    pub cy: f32,
    /// Pupil radius.
    pub r: f32,
    /// Darken 0..1.
    pub darken: f32,
    pub pet: bool,
    /// Catchlight disc (centre, radius), pet eye only.
    pub catchlight: Option<(f32, f32, f32)>,
    /// The pupil's outline (radii in output pixels round `cx, cy`), when it was found on the photo.
    pub contour: Option<[f32; CONTOUR]>,
}

impl EyeK {
    pub fn words(&self) -> [f32; EYE_WORDS] {
        let (lx, ly, lr) = self.catchlight.unwrap_or((0.0, 0.0, 0.0));
        let mut w = [0.0; EYE_WORDS];
        w[..10].copy_from_slice(&[
            self.cx,
            self.cy,
            self.r,
            self.darken,
            self.pet as u8 as f32,
            self.catchlight.is_some() as u8 as f32,
            lx,
            ly,
            lr,
            self.contour.is_some() as u8 as f32,
        ]);
        if let Some(c) = &self.contour {
            w[10..].copy_from_slice(c);
        }
        w
    }
}

/// A detected pupil: centre (normalized coordinates) and radius (long-edge units).
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Pupil {
    pub center: Point,
    pub radius: f64,
    /// Whether anything was found (else: the ellipse centre and a default radius).
    pub found: bool,
}

/// Normalized point of the user-oriented image → normalized point of the source (inverse of
/// `Rgb32f::oriented`: undo the quarter turns, then the flip).
pub fn oriented_to_source(o: Orientation, p: Point) -> Point {
    let (flip, turns) = o.to_parts();
    let (mut u, mut v) = (p.x, p.y);
    for _ in 0..turns {
        // a clockwise turn maps source (x, y) to (1 − y, x)
        (u, v) = (v, 1.0 - u);
    }
    if flip {
        u = 1.0 - u;
    }
    Point::new(u, v)
}

#[inline]
fn smooth(e0: f32, e1: f32, x: f32) -> f32 {
    let t = ((x - e0) / (e1 - e0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// Find the pupil inside `eye`'s ellipse on `src` (the EXIF-oriented source; `o` = the user
/// orientation, `ow × oh` = the oriented image size in any unit).
pub fn detect(src: &Rgb32f, o: Orientation, ow: f64, oh: f64, eye: &RedEye) -> Pupil {
    let long = ow.max(oh);
    let (rx, ry) = (eye.rx.max(1e-4), eye.ry.max(1e-4));
    let fallback = Pupil { center: eye.center, radius: 0.5 * rx.min(ry), found: false };
    if src.width == 0 || src.height == 0 {
        return fallback;
    }
    // samples inside the ellipse: (normalized point, colour)
    let mut samples = Vec::with_capacity(GRID * GRID);
    for j in 0..GRID {
        for i in 0..GRID {
            let (dx, dy) = ((i as f64 + 0.5) / GRID as f64 * 2.0 - 1.0, (j as f64 + 0.5) / GRID as f64 * 2.0 - 1.0);
            if dx * dx + dy * dy > 1.0 {
                continue;
            }
            let n = Point::new(eye.center.x + dx * rx * long / ow, eye.center.y + dy * ry * long / oh);
            if !(0.0..1.0).contains(&n.x) || !(0.0..1.0).contains(&n.y) {
                continue;
            }
            let s = oriented_to_source(o, n);
            let (px, py) = ((s.x * src.width as f64) as usize, (s.y * src.height as f64) as usize);
            samples.push((n, src.data[py.min(src.height - 1) * src.width + px.min(src.width - 1)]));
        }
    }
    if samples.is_empty() {
        return fallback;
    }
    let lum = |c: [f32; 3]| lightcraft_color::luminance_2020(c);
    let weights: Vec<f32> = if eye.pet {
        let ymax = samples.iter().map(|(_, c)| lum(*c)).fold(0.0f32, f32::max);
        let mean = samples.iter().map(|(_, c)| lum(*c)).sum::<f32>() / samples.len() as f32;
        if ymax <= 1e-6 || ymax < 1.5 * mean {
            return fallback;
        }
        samples.iter().map(|(_, c)| smooth(0.5, 0.8, lum(*c) / ymax)).collect()
    } else {
        samples
            .iter()
            .map(|(_, c)| {
                let s = (c[0] - c[1].max(c[2])) / (c[0] + c[1] + c[2] + 1e-6);
                if c[0] > 1e-3 { smooth(0.22, 0.42, s) } else { 0.0 }
            })
            .collect()
    };
    let total: f32 = weights.iter().sum();
    if total < 3.0 {
        return fallback;
    }
    let (mut x, mut y) = (0.0, 0.0);
    for ((n, _), w) in samples.iter().zip(&weights) {
        x += n.x * *w as f64;
        y += n.y * *w as f64;
    }
    let frac = total as f64 / samples.len() as f64;
    Pupil { center: Point::new(x / total as f64, y / total as f64), radius: (frac * rx * ry).sqrt(), found: true }
}

/// Resolve the eyes for a `w × h` render of `frame` (`ppl` = output pixels per long-edge unit).
pub fn resolve(src: &Rgb32f, eyes: &[RedEye], orientation: Orientation, frame: &Frame, w: usize, h: usize, ppl: f64) -> Vec<EyeK> {
    if eyes.is_empty() {
        return Vec::new();
    }
    let to_out = frame.norm_to_out(w, h);
    eyes.iter()
        .take(lightcraft_develop::MAX_RED_EYES)
        .map(|e| {
            if let Some(radii) = e.pupil.filter(|_| !e.pet) {
                // found on the photo: its outline, scaled by Pupil Size (50 = as found)
                let k = (0.5 + e.pupil_size.clamp(0.0, 100.0) / 100.0) * ppl;
                let c = to_out.apply(e.center);
                let contour = radii.map(|r| (f64::from(r) * k) as f32);
                let r = contour.iter().copied().fold(0.5f32, f32::max);
                return EyeK {
                    cx: c.x as f32,
                    cy: c.y as f32,
                    r,
                    darken: (e.darken.clamp(0.0, 100.0) / 100.0) as f32,
                    pet: false,
                    catchlight: None,
                    contour: Some(contour),
                };
            }
            let p = detect(src, orientation, frame.ow, frame.oh, e);
            let r = (p.radius * (0.5 + e.pupil_size.clamp(0.0, 100.0) / 100.0)).min(e.rx.max(e.ry) * 1.1);
            let c = to_out.apply(p.center);
            let r_px = (r * ppl) as f32;
            let catchlight = e.catchlight.filter(|_| e.pet).map(|off| ((c.x + off.x * r * ppl) as f32, (c.y + off.y * r * ppl) as f32, (0.22 * r_px).max(0.5)));
            EyeK {
                cx: c.x as f32,
                cy: c.y as f32,
                r: r_px.max(0.5),
                darken: (e.darken.clamp(0.0, 100.0) / 100.0) as f32,
                pet: e.pet,
                catchlight,
                contour: None,
            }
        })
        .collect()
}

/// One pixel (pixel centre `(x, y)` in output pixels) through every eye.
#[inline]
pub fn eye_pixel(c: [f32; 3], x: f32, y: f32, eyes: &[EyeK]) -> [f32; 3] {
    let mut c = c;
    for e in eyes {
        if let Some(radii) = &e.contour {
            c = outlined_pupil(c, x - e.cx, y - e.cy, radii, e.darken);
            continue;
        }
        let d = ((x - e.cx) * (x - e.cx) + (y - e.cy) * (y - e.cy)).sqrt() / e.r;
        // red: generous disc (the red gate protects the iris); pet: the disc itself is replaced
        let m = if e.pet { 1.0 - smooth(0.95, 1.2, d) } else { 1.0 - smooth(1.0, 1.35, d) };
        if m > 0.0 {
            if e.pet {
                let k = lightcraft_color::luminance_2020(c).min(0.04) * (1.0 - 0.85 * e.darken);
                c = c.map(|v| v + (k - v) * m);
            } else {
                let red = (c[0] - c[1].max(c[2])) / c[0].max(1e-6);
                let a = m * smooth(0.25, 0.5, red);
                let n = 0.5 * (c[1] + c[2]) * (1.0 - 0.9 * e.darken);
                c = c.map(|v| v + (n - v) * a);
            }
        }
        if let Some((lx, ly, lr)) = e.catchlight {
            let dc = ((x - lx) * (x - lx) + (y - ly) * (y - ly)).sqrt() / lr;
            let mc = 1.0 - smooth(0.5, 1.0, dc);
            if mc > 0.0 {
                c = c.map(|v| v + (0.9 - v) * mc);
            }
        }
    }
    c
}

/// The outline's radius in the direction `(dx, dy)` (linear between its points).
#[inline]
fn contour_radius(dx: f32, dy: f32, radii: &[f32; CONTOUR]) -> f32 {
    let t = (dy.atan2(dx) / std::f32::consts::TAU).rem_euclid(1.0) * CONTOUR as f32;
    let i = (t.floor() as usize).min(CONTOUR - 1);
    let f = t - i as f32;
    radii[i] * (1.0 - f) + radii[(i + 1) % CONTOUR] * f
}

/// One pixel at `(dx, dy)` from an outlined pupil's centre: inside, the red down to the green and blue's level,
/// darkened by `darken` except where it is a white catchlight, fading out over [`EDGE`] pixels each side of the
/// outline. Shared with the GPU kernel `redeye_k`.
#[inline]
pub fn outlined_pupil(c: [f32; 3], dx: f32, dy: f32, radii: &[f32; CONTOUR], darken: f32) -> [f32; 3] {
    let d = (dx * dx + dy * dy).sqrt();
    let rc = contour_radius(dx, dy, radii);
    let m = 1.0 - smooth(rc - EDGE, rc + EDGE, d);
    if m <= 0.0 {
        return c;
    }
    // neutral, at the green and blue's level: the pupil keeps its texture, not a tint
    let level = 0.5 * (c[1] + c[2]);
    let fixed = [c[0].min(level), level, level];
    // a catchlight is as bright in green and blue as in red: it keeps its light
    let white = smooth(0.55, 0.8, c[1].min(c[2]) / c[0].max(c[1]).max(c[2]).max(1e-6));
    let k = 1.0 - 0.85 * darken.clamp(0.0, 1.0) * (1.0 - white);
    [c[0] + (fixed[0] * k - c[0]) * m, c[1] + (fixed[1] * k - c[1]) * m, c[2] + (fixed[2] * k - c[2]) * m]
}

/// Where a red pupil may be, in picture pixels.
#[derive(Clone, Copy, Debug)]
pub enum PupilRegion<'a> {
    /// Inside the iris (centre, radius) and between the lids (the eye opening's outline): from the face landmarks.
    Iris { cx: f32, cy: f32, r: f32, lids: &'a [(f32, f32)] },
    /// Anywhere within `r` of a point touched: the roundest red spot there.
    Around { cx: f32, cy: f32, r: f32 },
}

/// A pupil found in a picture (pixels): its centre and outline ([`CONTOUR`] radii, evenly round, the first to
/// the right, turning clockwise on screen).
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct FoundPupil {
    pub cx: f32,
    pub cy: f32,
    pub radii: [f32; CONTOUR],
}

/// Samples of a region: a grid fine enough for small eyes (at least about 16 samples across).
struct Grid {
    x0: f32,
    y0: f32,
    step: f32,
    n: usize,
}

impl Grid {
    fn over(cx: f32, cy: f32, r: f32) -> Grid {
        let step = (r / 8.0).clamp(0.125, 1.0);
        let n = ((2.0 * r / step).ceil() as usize + 1).min(512);
        Grid { x0: cx - r, y0: cy - r, step, n }
    }

    fn at(&self, i: usize, j: usize) -> (f32, f32) {
        (self.x0 + i as f32 * self.step, self.y0 + j as f32 * self.step)
    }
}

/// Bilinear 8-bit sample at pixel position `(x, y)` (pixel centres at `.5`), edges clamped.
fn sample(rgb: &[u8], w: usize, h: usize, x: f32, y: f32) -> [f32; 3] {
    let (x, y) = ((x - 0.5).clamp(0.0, (w - 1) as f32), (y - 0.5).clamp(0.0, (h - 1) as f32));
    let (x0, y0) = (x.floor() as usize, y.floor() as usize);
    let (x1, y1) = ((x0 + 1).min(w - 1), (y0 + 1).min(h - 1));
    let (fx, fy) = (x - x0 as f32, y - y0 as f32);
    let px = |xx: usize, yy: usize, c: usize| f32::from(rgb[(yy * w + xx) * 3 + c]);
    std::array::from_fn(|c| {
        let a = px(x0, y0, c) * (1.0 - fx) + px(x1, y0, c) * fx;
        let b = px(x0, y1, c) * (1.0 - fx) + px(x1, y1, c) * fx;
        a * (1.0 - fy) + b * fy
    })
}

fn inside_polygon(p: (f32, f32), poly: &[(f32, f32)]) -> bool {
    let mut inside = false;
    let mut j = poly.len().wrapping_sub(1);
    for i in 0..poly.len() {
        let ((xi, yi), (xj, yj)) = (poly[i], poly[j]);
        if (yi > p.1) != (yj > p.1) && p.0 < (xj - xi) * (p.1 - yi) / (yj - yi) + xi {
            inside = !inside;
        }
        j = i;
    }
    inside
}

/// How red: red well above both green and blue (0 to 1), none when it is too dark to tell.
fn redness(c: [f32; 3]) -> f32 {
    // (a flash's red is a lit red: a dark brown pupil or iris in warm light is not a red eye)
    if c[0] < 70.0 { 0.0 } else { ((c[0] - c[1].max(c[2])) / c[0]).max(0.0) }
}

/// Otsu's threshold of `values` (0 to 1): the cut that best splits them in two.
fn otsu(values: &[f32]) -> f32 {
    const BINS: usize = 64;
    let mut hist = [0usize; BINS];
    for v in values {
        hist[((v.clamp(0.0, 1.0) * (BINS - 1) as f32).round() as usize).min(BINS - 1)] += 1;
    }
    let total = values.len() as f64;
    let sum: f64 = hist.iter().enumerate().map(|(i, n)| i as f64 * *n as f64).sum();
    let (mut w0, mut s0, mut best, mut cut) = (0.0, 0.0, -1.0, 0usize);
    for (i, n) in hist.iter().enumerate() {
        w0 += *n as f64;
        s0 += i as f64 * *n as f64;
        let w1 = total - w0;
        if w0 == 0.0 || w1 == 0.0 {
            continue;
        }
        let between = w0 * w1 * (s0 / w0 - (sum - s0) / w1).powi(2);
        if between > best {
            best = between;
            cut = i;
        }
    }
    (cut as f32 + 0.5) / (BINS - 1) as f32
}

/// 4-connected components of `mask` (`n × n`): a label per cell (0 = none) and each component's cells.
fn components(mask: &[bool], n: usize) -> (Vec<usize>, Vec<Vec<usize>>) {
    let mut label = vec![0usize; mask.len()];
    let mut comps = Vec::new();
    for start in 0..mask.len() {
        if !mask[start] || label[start] != 0 {
            continue;
        }
        let id = comps.len() + 1;
        let mut cells = vec![start];
        label[start] = id;
        let mut k = 0;
        while k < cells.len() {
            let c = cells[k];
            k += 1;
            let (i, j) = (c % n, c / n);
            let near = [(i > 0).then(|| c - 1), (i + 1 < n).then(|| c + 1), (j > 0).then(|| c - n), (j + 1 < n).then(|| c + n)];
            for d in near.into_iter().flatten() {
                if mask[d] && label[d] == 0 {
                    label[d] = id;
                    cells.push(d);
                }
            }
        }
        comps.push(cells);
    }
    (label, comps)
}

/// `mask` (`n × n`) dilated then eroded by one cell (8 neighbours): gaps of one cell closed.
fn close(mask: &[bool], n: usize) -> Vec<bool> {
    let pass = |src: &[bool], grow: bool| -> Vec<bool> {
        (0..n * n)
            .map(|c| {
                let (i, j) = ((c % n) as isize, (c / n) as isize);
                let mut any = false;
                let mut all = true;
                for dj in -1..=1 {
                    for di in -1..=1 {
                        let (x, y) = (i + di, j + dj);
                        let v = x >= 0 && y >= 0 && (x as usize) < n && (y as usize) < n && src[y as usize * n + x as usize];
                        any |= v;
                        all &= v;
                    }
                }
                if grow { any } else { all }
            })
            .collect()
    };
    let grown = pass(mask, true);
    pass(&grown, false)
}

/// `cells` with the holes inside them filled (a catchlight, a dark fleck): every cell no path of other cells
/// joins to the grid's edge.
fn fill_holes(cells: &[usize], n: usize) -> Vec<usize> {
    let mut solid = vec![false; n * n];
    for &c in cells {
        solid[c] = true;
    }
    let mut outside = vec![false; n * n];
    let mut stack: Vec<usize> = (0..n * n).filter(|&c| !solid[c] && (c % n == 0 || c % n == n - 1 || c / n == 0 || c / n == n - 1)).collect();
    for &c in &stack {
        outside[c] = true;
    }
    while let Some(c) = stack.pop() {
        let (i, j) = (c % n, c / n);
        let near = [(i > 0).then(|| c - 1), (i + 1 < n).then(|| c + 1), (j > 0).then(|| c - n), (j + 1 < n).then(|| c + n)];
        for d in near.into_iter().flatten() {
            if !solid[d] && !outside[d] {
                outside[d] = true;
                stack.push(d);
            }
        }
    }
    (0..n * n).filter(|&c| !outside[c]).collect()
}

/// The outline of `cells` (grid cells) round their centroid: [`CONTOUR`] radii (pixels) to their convex hull, so a
/// catchlight's notch at the pupil's edge is bridged (a pupil is round, or cut straight by a lid).
fn outline(cells: &[usize], g: &Grid) -> FoundPupil {
    let n = g.n;
    let pts: Vec<(f32, f32)> = cells.iter().map(|&c| g.at(c % n, c / n)).collect();
    let (mx, my) = pts.iter().fold((0.0, 0.0), |(x, y), p| (x + p.0, y + p.1));
    let (mx, my) = (mx / pts.len() as f32, my / pts.len() as f32);
    let hull = convex_hull(pts);
    let raw: [f32; CONTOUR] = std::array::from_fn(|k| {
        let a = k as f32 / CONTOUR as f32 * std::f32::consts::TAU;
        let (ux, uy) = (a.cos(), a.sin());
        let mut best = f32::MAX;
        for i in 0..hull.len() {
            let (p, q) = (hull[i], hull[(i + 1) % hull.len()]);
            // the edge's outward normal (the hull turns anticlockwise in x-right, y-down terms: clockwise on screen)
            let (ex, ey) = (q.0 - p.0, q.1 - p.1);
            let len = (ex * ex + ey * ey).sqrt();
            if len < 1e-6 {
                continue;
            }
            let (nx, ny) = (ey / len, -ex / len);
            let (nx, ny) = if nx * (p.0 - mx) + ny * (p.1 - my) < 0.0 { (-nx, -ny) } else { (nx, ny) };
            let along = nx * ux + ny * uy;
            if along > 1e-6 {
                best = best.min((nx * (p.0 - mx) + ny * (p.1 - my)) / along);
            }
        }
        // (to the far side of the outermost samples)
        (if best == f32::MAX { 0.0 } else { best.max(0.0) }) + g.step * 0.5
    });
    FoundPupil { cx: mx, cy: my, radii: raw }
}

/// The convex hull of `pts` (monotone chain), in order round it.
fn convex_hull(mut pts: Vec<(f32, f32)>) -> Vec<(f32, f32)> {
    pts.sort_by(|a, b| a.0.total_cmp(&b.0).then(a.1.total_cmp(&b.1)));
    pts.dedup();
    if pts.len() < 3 {
        return pts;
    }
    let cross = |o: (f32, f32), a: (f32, f32), b: (f32, f32)| (a.0 - o.0) * (b.1 - o.1) - (a.1 - o.1) * (b.0 - o.0);
    let mut hull: Vec<(f32, f32)> = Vec::with_capacity(pts.len() * 2);
    for pass in 0..2 {
        let start = hull.len();
        let iter: Box<dyn Iterator<Item = &(f32, f32)>> = if pass == 0 { Box::new(pts.iter()) } else { Box::new(pts.iter().rev()) };
        for &p in iter {
            while hull.len() >= start + 2 && cross(hull[hull.len() - 2], hull[hull.len() - 1], p) <= 0.0 {
                hull.pop();
            }
            hull.push(p);
        }
        hull.pop();
    }
    hull
}

/// Find the red pupil in `region` of the 8-bit sRGB picture `rgb` (`w × h`): red pixels (red well above both
/// green and blue, cut at a threshold adapted to the eye), holes filled, the spot at the centre (in the iris) or
/// the roundest near the point (around a touch). `None`: no red there.
pub fn find_pupil(rgb: &[u8], w: usize, h: usize, region: PupilRegion) -> Option<FoundPupil> {
    if w == 0 || h == 0 || rgb.len() != w * h * 3 {
        return None;
    }
    let (cx, cy, r, lids) = match region {
        PupilRegion::Iris { cx, cy, r, lids } => (cx, cy, r.max(1.0), Some(lids)),
        PupilRegion::Around { cx, cy, r } => (cx, cy, r.max(2.0), None),
    };
    if !(cx.is_finite() && cy.is_finite() && r.is_finite()) {
        return None;
    }
    let g = Grid::over(cx, cy, r);
    let n = g.n;
    let mut allowed = vec![false; n * n];
    let mut red = vec![0.0f32; n * n];
    for j in 0..n {
        for i in 0..n {
            let (x, y) = g.at(i, j);
            if (x - cx).powi(2) + (y - cy).powi(2) > r * r || x < 0.0 || y < 0.0 || x >= w as f32 || y >= h as f32 {
                continue;
            }
            if lids.is_some_and(|poly| poly.len() >= 3 && !inside_polygon((x, y), poly)) {
                continue;
            }
            allowed[j * n + i] = true;
            red[j * n + i] = redness(sample(rgb, w, h, x, y));
        }
    }
    let values: Vec<f32> = (0..n * n).filter(|&c| allowed[c]).map(|c| red[c]).collect();
    // skin and brown irises are reddish too (about 0.3 to 0.45): the cut is made among the reddish values only,
    // where a red pupil stands out from them
    let reddish: Vec<f32> = values.iter().copied().filter(|v| *v > 0.25).collect();
    let t = if reddish.len() >= 8 { otsu(&reddish).clamp(0.5, 0.75) } else { 0.5 };
    let strong = values.iter().filter(|v| **v >= t.max(0.55)).count();
    if values.len() < 4 || strong < 3.max(values.len() / 50) {
        return None;
    }
    let mask: Vec<bool> = (0..n * n).map(|c| allowed[c] && red[c] >= t).collect();
    // closed (a gap of a sample, where a catchlight's edge blends into the red, is bridged), kept to the region
    let mask: Vec<bool> = close(&mask, n).into_iter().zip(&allowed).map(|(m, a)| m && *a).collect();
    let (_, comps) = components(&mask, n);
    let centre = |cells: &[usize]| {
        let (mut x, mut y) = (0.0, 0.0);
        for &c in cells {
            let p = g.at(c % n, c / n);
            x += p.0;
            y += p.1;
        }
        (x / cells.len() as f32, y / cells.len() as f32)
    };
    let best = comps.into_iter().filter(|c| c.len() >= 3).max_by(|a, b| {
        let score = |cells: &Vec<usize>| {
            let (mx, my) = centre(cells);
            let off = ((mx - cx).powi(2) + (my - cy).powi(2)).sqrt() / r;
            // roundness: the area against the disc reaching its farthest cell
            let far = cells.iter().map(|&c| {
                let p = g.at(c % n, c / n);
                (p.0 - mx).powi(2) + (p.1 - my).powi(2)
            });
            let far = far.fold(0.0f32, f32::max).sqrt() + g.step * 0.5;
            let area = cells.len() as f32 * g.step * g.step;
            let round = (area / (std::f32::consts::PI * far * far)).min(1.0);
            if lids.is_some() { area.sqrt() / (1.0 + 3.0 * off) } else { round * round * area.sqrt() / (1.0 + 2.0 * off) }
        };
        score(a).total_cmp(&score(b))
    })?;
    Some(outline(&fill_holes(&best, n), &g))
}

/// A pet's eye glow (green, yellow or white: the tapetum's light) around a point touched: the roundest bright
/// spot within `r` of `(cx, cy)`, as a centre and a radius in pixels. For an eye with no red.
pub fn find_glow(rgb: &[u8], w: usize, h: usize, cx: f32, cy: f32, r: f32) -> Option<(f32, f32, f32)> {
    if w == 0 || h == 0 || rgb.len() != w * h * 3 || !(cx.is_finite() && cy.is_finite() && r.is_finite()) {
        return None;
    }
    let g = Grid::over(cx, cy, r.max(2.0));
    let n = g.n;
    let mut allowed = vec![false; n * n];
    let mut lum = vec![0.0f32; n * n];
    for j in 0..n {
        for i in 0..n {
            let (x, y) = g.at(i, j);
            if (x - cx).powi(2) + (y - cy).powi(2) > r * r || x < 0.0 || y < 0.0 || x >= w as f32 || y >= h as f32 {
                continue;
            }
            let c = sample(rgb, w, h, x, y);
            allowed[j * n + i] = true;
            lum[j * n + i] = (0.25 * c[0] + 0.6 * c[1] + 0.15 * c[2]) / 255.0;
        }
    }
    let values: Vec<f32> = (0..n * n).filter(|&c| allowed[c]).map(|c| lum[c]).collect();
    let max = values.iter().copied().fold(0.0f32, f32::max);
    let mean = values.iter().sum::<f32>() / values.len().max(1) as f32;
    if values.len() < 4 || max < 0.35 || max < 1.6 * mean {
        return None;
    }
    let t = otsu(&values).max(0.5 * max);
    let mask: Vec<bool> = (0..n * n).map(|c| allowed[c] && lum[c] >= t).collect();
    let (_, comps) = components(&mask, n);
    let best = comps.into_iter().filter(|c| c.len() >= 3).max_by_key(|c| c.len())?;
    let p = outline(&fill_holes(&best, n), &g);
    let radius = p.radii.iter().sum::<f32>() / CONTOUR as f32;
    Some((p.cx, p.cy, radius))
}

/// Apply the eyes to `img` (output resolution), in place.
pub fn apply(img: &mut Rgb32f, eyes: &[EyeK]) {
    if eyes.is_empty() {
        return;
    }
    let w = img.width;
    for_rows(&mut img.data, w, |y, row| {
        for (x, px) in row.iter_mut().enumerate() {
            *px = eye_pixel(*px, x as f32 + 0.5, y as f32 + 0.5, eyes);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn orientation_inverse_matches_raster() {
        let img = Rgb32f::from_fn(5, 3, |x, y| [x as f32, y as f32, 0.0]);
        use Orientation::*;
        for o in [Normal, Rotate90, Rotate180, Rotate270, FlipH, Transverse, FlipV, Transpose] {
            let r = img.oriented(o);
            for y in 0..r.height {
                for x in 0..r.width {
                    let n = Point::new((x as f64 + 0.5) / r.width as f64, (y as f64 + 0.5) / r.height as f64);
                    let s = oriented_to_source(o, n);
                    let (sx, sy) = ((s.x * 5.0) as usize, (s.y * 3.0) as usize);
                    assert_eq!(r.get(x, y), img.get(sx, sy), "{o:?} at {x},{y}");
                }
            }
        }
    }

    /// A skin-coloured patch with a red pupil of radius `pr` at (cx, cy) (pixels).
    fn eye_image(w: usize, h: usize, cx: f32, cy: f32, pr: f32, pupil: [f32; 3]) -> Rgb32f {
        Rgb32f::from_fn(w, h, |x, y| {
            let d = ((x as f32 + 0.5 - cx).powi(2) + (y as f32 + 0.5 - cy).powi(2)).sqrt();
            if d < pr {
                pupil
            } else if d < pr * 2.0 {
                [0.12, 0.1, 0.08] // iris
            } else {
                [0.45, 0.3, 0.22]
            }
        })
    }

    #[test]
    fn detects_the_red_pupil_off_centre() {
        let img = eye_image(200, 100, 90.0, 52.0, 6.0, [0.5, 0.04, 0.04]);
        // ellipse centred off the pupil (long edge 200: rx 0.1 = 20 px)
        let eye = RedEye { center: Point::new(0.48, 0.5), rx: 0.1, ry: 0.08, pupil_size: 50.0, darken: 50.0, pet: false, catchlight: None, pupil: None };
        let p = detect(&img, Orientation::Normal, 200.0, 100.0, &eye);
        assert!(p.found);
        assert!((p.center.x - 0.45).abs() < 0.01 && (p.center.y - 0.52).abs() < 0.02, "{p:?}");
        assert!((p.radius * 200.0 - 6.0).abs() < 1.5, "{}", p.radius * 200.0);
        // nothing red: fallback
        let plain = eye_image(200, 100, 90.0, 52.0, 6.0, [0.03, 0.03, 0.03]);
        assert!(!detect(&plain, Orientation::Normal, 200.0, 100.0, &eye).found);
    }

    #[test]
    fn at_most_max_red_eyes_render() {
        // a sidecar, preset or agent can hold any number; each one costs a pass over every pixel (issue #2556)
        let src = eye_image(40, 20, 18.0, 10.0, 2.0, [0.5, 0.04, 0.04]);
        let s = lightcraft_develop::DevelopSettings { red_eye: vec![RedEye::default(); 10_000], ..Default::default() };
        let frame = Frame::new(40, 20, &s, true);
        let eyes = resolve(&src, &s.red_eye, Orientation::Normal, &frame, 40, 20, 40.0);
        assert_eq!(eyes.len(), lightcraft_develop::MAX_RED_EYES);
    }

    #[test]
    fn renders_fix_the_red_pupil_at_any_size() {
        use crate::{RenderRequest, SourceInfo, render};
        let src = eye_image(400, 200, 180.0, 104.0, 12.0, [0.5, 0.04, 0.04]);
        let mut s = lightcraft_develop::DevelopSettings::default();
        s.red_eye.push(RedEye { center: Point::new(0.47, 0.5), rx: 0.1, ry: 0.08, ..Default::default() });
        let info = SourceInfo::default();
        for size in [400, 160] {
            let img = render(&src, &info, &s, &RenderRequest::fit(size, size)).image;
            let (x, y) = ((0.45 * img.width as f64) as usize, (0.52 * img.height as f64) as usize);
            let p = img.data[y * img.width + x];
            assert!(p[0] < 90 && p[0].abs_diff(p[1]) < 12, "size {size}: pupil {p:?}");
            // skin outside the ellipse is untouched
            let q = img.data[(img.height / 2) * img.width + img.width / 10];
            let plain = render(&src, &info, &Default::default(), &RenderRequest::fit(size, size)).image;
            assert_eq!(q, plain.data[(img.height / 2) * img.width + img.width / 10]);
        }
    }

    #[test]
    fn pet_eye_finds_the_glow_darkens_it_and_adds_a_catchlight() {
        use crate::{RenderRequest, SourceInfo, render};
        // a green-yellow tapetum glow (any colour: pet eyes are found by brightness)
        let src = eye_image(400, 200, 210.0, 96.0, 14.0, [0.5, 0.7, 0.3]);
        let eye = RedEye { center: Point::new(0.52, 0.5), rx: 0.1, ry: 0.09, pet: true, ..Default::default() };
        let p = detect(&src, Orientation::Normal, 400.0, 200.0, &eye);
        assert!(p.found && (p.center.x - 0.525).abs() < 0.01 && (p.center.y - 0.48).abs() < 0.02, "{p:?}");
        assert!((p.radius * 400.0 - 14.0).abs() < 3.0, "{}", p.radius * 400.0);
        // a red pupil is not a glow candidate for red-eye detection when it's green
        assert!(!detect(&src, Orientation::Normal, 400.0, 200.0, &RedEye { pet: false, ..eye }).found);
        let info = SourceInfo::default();
        let mut s = lightcraft_develop::DevelopSettings::default();
        s.red_eye.push(eye);
        let img = render(&src, &info, &s, &RenderRequest::fit(400, 400)).image;
        let at = |img: &lightcraft_raster::Rgba8, x: f64, y: f64| img.data[(y * 200.0) as usize * 400 + (x * 400.0) as usize];
        let c = at(&img, 0.525, 0.48);
        assert!(c[1] < 70 && c[0].abs_diff(c[1]) < 4, "dark neutral pupil: {c:?}");
        // catchlight up-left of the centre
        s.red_eye[0].catchlight = Some(Point::new(-0.35, -0.35));
        let img = render(&src, &info, &s, &RenderRequest::fit(400, 400)).image;
        let r = 14.0 / 400.0;
        let l = at(&img, 0.525 - 0.35 * r, 0.48 - 0.35 * r * 2.0);
        assert!(l[0] > 200 && l[1] > 200 && l[2] > 200, "catchlight {l:?}");
        assert!(at(&img, 0.525 + 0.4 * r, 0.48 + 0.4 * r * 2.0)[1] < 70, "rest of the pupil stays dark");
    }

    #[test]
    fn red_pupil_is_neutralized_and_darkened_iris_kept() {
        let eyes = [EyeK { cx: 50.0, cy: 50.0, r: 10.0, darken: 0.5, pet: false, catchlight: None, contour: None }];
        let red = eye_pixel([0.5, 0.04, 0.05], 50.0, 50.0, &eyes);
        assert!((red[0] - red[1]).abs() < 0.01 && red[0] < 0.05, "{red:?}");
        let iris = [0.12, 0.1, 0.08];
        let o = eye_pixel(iris, 52.0, 50.0, &eyes);
        assert!(o.iter().zip(&iris).all(|(a, b)| (a - b).abs() < 0.02), "not red: barely touched {o:?}");
        let far = eye_pixel([0.5, 0.04, 0.05], 80.0, 50.0, &eyes);
        assert_eq!(far, [0.5, 0.04, 0.05]);
        // darker with more Darken
        let dark = eye_pixel([0.5, 0.2, 0.2], 50.0, 50.0, &[EyeK { darken: 1.0, ..eyes[0] }]);
        let light = eye_pixel([0.5, 0.2, 0.2], 50.0, 50.0, &[EyeK { darken: 0.0, ..eyes[0] }]);
        assert!(dark[1] < light[1]);
    }

    /// A synthetic eye (8-bit): reddish skin, a white between the lids, a brown iris of radius `ir`, a red pupil
    /// of radius `pr` with a white catchlight.
    fn painted_eye(w: usize, h: usize, cx: f32, cy: f32, ir: f32, pr: f32) -> Vec<u8> {
        let mut v = Vec::with_capacity(w * h * 3);
        for y in 0..h {
            for x in 0..w {
                let (dx, dy) = (x as f32 + 0.5 - cx, y as f32 + 0.5 - cy);
                let d = (dx * dx + dy * dy).sqrt();
                let lid = (dx / (2.6 * ir)).powi(2) + (dy / (1.1 * ir)).powi(2) <= 1.0;
                let c = if !lid {
                    [205, 120, 100] // skin, quite red
                } else if ((dx + 0.35 * pr).powi(2) + (dy + 0.35 * pr).powi(2)).sqrt() < 0.3 * pr {
                    [250, 250, 250] // the flash's catchlight
                } else if d < pr {
                    [190, 35, 30]
                } else if d < ir {
                    [95, 60, 40]
                } else {
                    [235, 230, 225]
                };
                v.extend(c);
            }
        }
        v
    }

    fn lids(cx: f32, cy: f32, ir: f32) -> Vec<(f32, f32)> {
        (0..16).map(|k| k as f32 / 16.0 * std::f32::consts::TAU).map(|a| (cx + 2.6 * ir * a.cos(), cy + 1.1 * ir * a.sin())).collect()
    }

    #[test]
    fn the_pupil_is_found_inside_the_iris_only() {
        for (ir, pr) in [(12.0f32, 5.0f32), (12.0, 9.0), (3.0, 1.6), (40.0, 15.0)] {
            let (w, h) = ((ir * 8.0) as usize, (ir * 6.0) as usize);
            let (cx, cy) = (w as f32 / 2.0 + 0.3, h as f32 / 2.0 - 0.2);
            let img = painted_eye(w, h, cx, cy, ir, pr);
            let poly = lids(cx, cy, ir);
            let p = find_pupil(&img, w, h, PupilRegion::Iris { cx, cy, r: ir, lids: &poly }).unwrap_or_else(|| panic!("no pupil ({ir}, {pr})"));
            assert!((p.cx - cx).abs() < 0.2 * pr + 0.3 && (p.cy - cy).abs() < 0.2 * pr + 0.3, "{ir}/{pr}: centre {:?}", (p.cx, p.cy));
            for r in p.radii {
                // the catchlight is filled in, the iris and the skin left out
                assert!(r > 0.75 * pr && r < 1.25 * pr + 0.5 && r < ir, "{ir}/{pr}: radius {r}");
            }
        }
        // no red: nothing
        let (w, h) = (96, 72);
        let mut img = painted_eye(w, h, 48.0, 36.0, 12.0, 5.0);
        for px in img.as_chunks_mut::<3>().0 {
            if px[0] == 190 {
                px.copy_from_slice(&[20, 18, 18]);
            }
        }
        assert_eq!(find_pupil(&img, w, h, PupilRegion::Iris { cx: 48.0, cy: 36.0, r: 12.0, lids: &lids(48.0, 36.0, 12.0) }), None);
    }

    #[test]
    fn a_touch_finds_the_roundest_red_spot() {
        let (w, h) = (120, 90);
        let img = painted_eye(w, h, 60.0, 45.0, 12.0, 6.0);
        // (a touch a little off the eye; the skin around is reddish but not round)
        let p = find_pupil(&img, w, h, PupilRegion::Around { cx: 64.0, cy: 41.0, r: 20.0 }).unwrap_or_else(|| panic!("no spot"));
        assert!((p.cx - 60.0).abs() < 1.5 && (p.cy - 45.0).abs() < 1.5, "{:?}", (p.cx, p.cy));
        assert!(p.radii.iter().all(|r| *r > 4.0 && *r < 8.0), "{:?}", p.radii);
    }

    #[test]
    fn a_pets_glow_is_found_round_a_touch() {
        let (w, h) = (100, 100);
        let mut img = vec![40u8; w * h * 3];
        for y in 0..h {
            for x in 0..w {
                let d = ((x as f32 + 0.5 - 52.0).powi(2) + (y as f32 + 0.5 - 47.0).powi(2)).sqrt();
                if d < 9.0 {
                    img[(y * w + x) * 3..][..3].copy_from_slice(&[170, 230, 90]);
                }
            }
        }
        let (x, y, r) = find_glow(&img, w, h, 50.0, 50.0, 25.0).unwrap_or_else(|| panic!("no glow"));
        assert!((x - 52.0).abs() < 1.0 && (y - 47.0).abs() < 1.0 && (r - 9.0).abs() < 1.5, "{x} {y} {r}");
        assert_eq!(find_glow(&vec![40u8; w * h * 3], w, h, 50.0, 50.0, 25.0), None);
    }

    #[test]
    fn an_outlined_pupil_keeps_the_catchlight_skin_and_white() {
        let radii = [10.0; CONTOUR];
        let red = outlined_pupil([0.5, 0.05, 0.04], 2.0, 1.0, &radii, 0.6);
        assert!(red[0] < 0.05 && red[0] <= red[1].max(red[2]) + 1e-6, "{red:?}");
        assert!(red[1] < 0.05, "darkened: {red:?}");
        // a catchlight inside stays bright
        let light = outlined_pupil([0.9, 0.88, 0.86], -3.0, -3.0, &radii, 1.0);
        assert!(light[1] > 0.8, "{light:?}");
        // outside the outline (and its 0.75 px edge): untouched
        assert_eq!(outlined_pupil([0.6, 0.3, 0.25], 11.0, 0.0, &radii, 1.0), [0.6, 0.3, 0.25]);
        // on the edge: half way
        let edge = outlined_pupil([0.5, 0.05, 0.05], 10.0, 0.0, &radii, 0.0);
        assert!(edge[0] > 0.2 && edge[0] < 0.35, "{edge:?}");
    }
}
