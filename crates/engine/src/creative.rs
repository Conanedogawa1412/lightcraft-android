//! Creative effects applied to the finished picture, after the develop pipeline (CPU or GPU) and
//! before the result is cached or encoded: views, thumbnails and exports all get them, the same way.
//!
//! - **Lens blur** ([`lightcraft_develop::LensBlur`]): a sharp zone (an ellipse, or a band for a
//!   tilt-shift look) and a disc-shaped (bokeh) blur outside it, growing over the transition. The
//!   blur is worked in linear light so bright points bloom into discs, as through a lens.
//!
//! The blur of a pixel is interpolated between a few levels, each a disc blur of the whole picture at
//! one radius. A level is computed on a copy shrunk so that its disc is at most [`DISC_MAX`] pixels
//! across, with per-row prefix sums (each output pixel adds one span per row of the disc), so even a
//! wide blur on a full-size export stays a fraction of a second.

use lightcraft_develop::{DevelopSettings, LensBlur};
use lightcraft_pipeline::Rendered;
use lightcraft_raster::Histogram;
use rayon::prelude::*;

/// The largest disc radius (pixels) a level is computed at; larger blurs are computed shrunk.
const DISC_MAX: f32 = 6.0;
/// How many blur levels a pixel's blur is interpolated between (and the sharp picture).
const LEVELS: usize = 4;

/// Whether `s` asks for any creative effect (the render is then post-processed).
pub fn active(s: &DevelopSettings) -> bool {
    s.lens_blur.active()
}

/// Apply `s`'s creative effects to `r` (its 8-bit picture, its high-bit-depth one if any, and the
/// histogram). Nothing happens when none is active.
pub fn apply(r: &mut Rendered, s: &DevelopSettings) {
    if !active(s) {
        return;
    }
    let img = &mut r.image;
    let (w, h) = (img.width, img.height);
    if w < 2 || h < 2 || img.data.len() != w * h {
        return;
    }
    let lut: Vec<f32> = (0..256).map(|i| srgb_to_linear(i as f32 / 255.0)).collect();
    let mut planes = Planes::new(w, h);
    for (i, p) in img.data.iter().enumerate() {
        planes.r[i] = lut[p[0] as usize];
        planes.g[i] = lut[p[1] as usize];
        planes.b[i] = lut[p[2] as usize];
    }
    process(&mut planes, s);
    for (i, p) in img.data.iter_mut().enumerate() {
        p[0] = to_u8(linear_to_srgb(planes.r[i]));
        p[1] = to_u8(linear_to_srgb(planes.g[i]));
        p[2] = to_u8(linear_to_srgb(planes.b[i]));
    }
    r.histogram = Histogram::of_srgb8(&r.image);
    if let Some(deep) = r.deep.as_mut() {
        apply_deep(deep, s);
    }
}

/// The same effects on a high-bit-depth render: 16-bit samples are display-encoded (decoded with a
/// 2.2 power for the blur), float samples linear.
fn apply_deep(deep: &mut lightcraft_pipeline::DeepImage, s: &DevelopSettings) {
    let (w, h) = (deep.width, deep.height);
    let n = w * h;
    match &mut deep.samples {
        lightcraft_pipeline::DeepSamples::U16(v) if v.len() == n * 3 => {
            let mut planes = Planes::new(w, h);
            for i in 0..n {
                planes.r[i] = (f32::from(v[i * 3]) / 65535.0).powf(2.2);
                planes.g[i] = (f32::from(v[i * 3 + 1]) / 65535.0).powf(2.2);
                planes.b[i] = (f32::from(v[i * 3 + 2]) / 65535.0).powf(2.2);
            }
            process(&mut planes, s);
            for i in 0..n {
                v[i * 3] = (planes.r[i].max(0.0).powf(1.0 / 2.2).min(1.0) * 65535.0).round() as u16;
                v[i * 3 + 1] = (planes.g[i].max(0.0).powf(1.0 / 2.2).min(1.0) * 65535.0).round() as u16;
                v[i * 3 + 2] = (planes.b[i].max(0.0).powf(1.0 / 2.2).min(1.0) * 65535.0).round() as u16;
            }
        }
        lightcraft_pipeline::DeepSamples::F32(v) if v.len() == n * 3 => {
            let mut planes = Planes::new(w, h);
            for i in 0..n {
                planes.r[i] = v[i * 3];
                planes.g[i] = v[i * 3 + 1];
                planes.b[i] = v[i * 3 + 2];
            }
            process(&mut planes, s);
            for i in 0..n {
                v[i * 3] = planes.r[i];
                v[i * 3 + 1] = planes.g[i];
                v[i * 3 + 2] = planes.b[i];
            }
        }
        _ => {}
    }
}

/// A picture as three planes of linear light.
pub(crate) struct Planes {
    pub w: usize,
    pub h: usize,
    pub r: Vec<f32>,
    pub g: Vec<f32>,
    pub b: Vec<f32>,
}

impl Planes {
    pub fn new(w: usize, h: usize) -> Planes {
        Planes { w, h, r: vec![0.0; w * h], g: vec![0.0; w * h], b: vec![0.0; w * h] }
    }

    fn channels_mut(&mut self) -> [&mut Vec<f32>; 3] {
        [&mut self.r, &mut self.g, &mut self.b]
    }

    fn channels(&self) -> [&Vec<f32>; 3] {
        [&self.r, &self.g, &self.b]
    }
}

fn process(p: &mut Planes, s: &DevelopSettings) {
    if s.lens_blur.active() {
        lens_blur(p, &s.lens_blur);
    }
}

// ------------------------------------------------------------------ lens blur

/// How much of the blur pixel `(x, y)` gets (0 sharp … 1 the full blur), for `lb` on a `w × h` picture.
fn blur_weight(lb: &LensBlur, w: usize, h: usize) -> impl Fn(usize, usize) -> f32 + Sync + use<> {
    let (wf, hf) = (w as f32, h as f32);
    let short = wf.min(hf);
    let cx = (0.5 + lb.x as f32 / 100.0) * wf;
    let cy = (0.5 + lb.y as f32 / 100.0) * hf;
    let radius = 0.25 * short * 2f32.powf(lb.size as f32 / 50.0);
    let feather = (radius / 3.0 * 2f32.powf(lb.transition as f32 / 50.0)).max(1.0);
    let (sin, cos) = (lb.angle as f32).to_radians().sin_cos();
    let band = lb.shape >= 0.5;
    move |x, y| {
        let (dx, dy) = (x as f32 + 0.5 - cx, y as f32 + 0.5 - cy);
        // in the zone's own axes: u along it, v across
        let u = dx * cos + dy * sin;
        let v = -dx * sin + dy * cos;
        let outside = if band {
            // a band as wide as the zone's diameter's half on either side of its line
            (v.abs() - radius * 0.5).max(0.0)
        } else {
            // an ellipse a third wider than tall
            let (rx, ry) = (radius * 1.3, radius);
            let d = ((u / rx).powi(2) + (v / ry).powi(2)).sqrt();
            ((d - 1.0) * ry).max(0.0)
        };
        smoothstep((outside / feather).min(1.0))
    }
}

fn lens_blur(p: &mut Planes, lb: &LensBlur) {
    let (w, h) = (p.w, p.h);
    let long = w.max(h) as f32;
    let rmax = (lb.amount.clamp(0.0, 100.0) as f32 / 100.0) * 0.03 * long;
    if rmax < 0.5 {
        return;
    }
    let weight = blur_weight(lb, w, h);
    let weights: Vec<f32> = (0..h).into_par_iter().flat_map_iter(|y| (0..w).map(move |x| (x, y))).map(|(x, y)| weight(x, y)).collect();
    // bright points bloom: the light the blur spreads is boosted above a threshold (in blurred parts only,
    // as the sharp picture is kept as it is)
    let boost = lb.bokeh.clamp(0.0, 100.0) as f32 / 100.0;
    let mut src = Planes { w, h, r: p.r.clone(), g: p.g.clone(), b: p.b.clone() };
    if boost > 0.0 {
        for i in 0..w * h {
            let l = 0.2126 * src.r[i] + 0.7152 * src.g[i] + 0.0722 * src.b[i];
            if l > 0.6 {
                let k = 1.0 + boost * 6.0 * ((l - 0.6) / 0.4).min(1.5).powi(2);
                src.r[i] *= k;
                src.g[i] *= k;
                src.b[i] *= k;
            }
        }
    }
    let levels: Vec<Level> = (1..=LEVELS).map(|k| Level::blurred(&src, rmax * k as f32 / LEVELS as f32)).collect();
    let vignette = lb.vignette.clamp(0.0, 100.0) as f32 / 100.0 * 0.6;
    let (r0, g0, b0) = (&p.r, &p.g, &p.b);
    let out: Vec<[f32; 3]> = (0..h)
        .into_par_iter()
        .flat_map_iter(|y| {
            let levels = &levels;
            let weights = &weights;
            (0..w).map(move |x| {
                let i = y * w + x;
                let wgt = weights[i];
                if wgt <= 0.0 {
                    return [r0[i], g0[i], b0[i]];
                }
                let t = wgt * LEVELS as f32;
                let lo = t.floor() as usize;
                let f = t - lo as f32;
                let at = |k: usize| if k == 0 { [r0[i], g0[i], b0[i]] } else { levels[(k - 1).min(LEVELS - 1)].sample(x, y, w, h) };
                let a = at(lo);
                let b = if f > 0.0 { at(lo + 1) } else { a };
                let dark = 1.0 - vignette * wgt;
                [(a[0] + (b[0] - a[0]) * f) * dark, (a[1] + (b[1] - a[1]) * f) * dark, (a[2] + (b[2] - a[2]) * f) * dark]
            })
        })
        .collect();
    for (i, v) in out.into_iter().enumerate() {
        p.r[i] = v[0];
        p.g[i] = v[1];
        p.b[i] = v[2];
    }
}

/// One blur level: the picture shrunk by `factor`, disc-blurred.
struct Level {
    planes: Planes,
    factor: usize,
}

impl Level {
    fn blurred(src: &Planes, radius: f32) -> Level {
        let factor = ((radius / DISC_MAX).ceil() as usize).max(1);
        let small = shrink(src, factor);
        let r = radius / factor as f32;
        let mut out = Planes::new(small.w, small.h);
        for (dst, s) in out.channels_mut().into_iter().zip(small.channels()) {
            *dst = disc_blur(s, small.w, small.h, r);
        }
        Level { planes: out, factor }
    }

    /// The level at full-size pixel `(x, y)` (bilinear between the shrunk pixels).
    fn sample(&self, x: usize, y: usize, _w: usize, _h: usize) -> [f32; 3] {
        let p = &self.planes;
        let f = self.factor as f32;
        let fx = ((x as f32 + 0.5) / f - 0.5).clamp(0.0, (p.w - 1) as f32);
        let fy = ((y as f32 + 0.5) / f - 0.5).clamp(0.0, (p.h - 1) as f32);
        let (x0, y0) = (fx as usize, fy as usize);
        let (x1, y1) = ((x0 + 1).min(p.w - 1), (y0 + 1).min(p.h - 1));
        let (tx, ty) = (fx - x0 as f32, fy - y0 as f32);
        let mix = |c: &Vec<f32>| {
            let top = c[y0 * p.w + x0] * (1.0 - tx) + c[y0 * p.w + x1] * tx;
            let bottom = c[y1 * p.w + x0] * (1.0 - tx) + c[y1 * p.w + x1] * tx;
            top * (1.0 - ty) + bottom * ty
        };
        [mix(&p.r), mix(&p.g), mix(&p.b)]
    }
}

/// `src` averaged over `factor × factor` blocks.
fn shrink(src: &Planes, factor: usize) -> Planes {
    if factor <= 1 {
        return Planes { w: src.w, h: src.h, r: src.r.clone(), g: src.g.clone(), b: src.b.clone() };
    }
    let (w, h) = (src.w.div_ceil(factor), src.h.div_ceil(factor));
    let mut out = Planes::new(w, h);
    for (dst, s) in out.channels_mut().into_iter().zip(src.channels()) {
        *dst = (0..h)
            .into_par_iter()
            .flat_map_iter(|y| {
                (0..w).map(move |x| {
                    let (mut sum, mut n) = (0.0f32, 0u32);
                    for yy in y * factor..((y + 1) * factor).min(src.h) {
                        for xx in x * factor..((x + 1) * factor).min(src.w) {
                            sum += s[yy * src.w + xx];
                            n += 1;
                        }
                    }
                    if n > 0 { sum / n as f32 } else { 0.0 }
                })
            })
            .collect();
    }
    out
}

/// A disc blur of radius `r` (pixels) of one `w × h` plane, edges clamped: each row's prefix sums,
/// then for each pixel one span per row of the disc.
fn disc_blur(c: &[f32], w: usize, h: usize, r: f32) -> Vec<f32> {
    if r < 0.5 {
        return c.to_vec();
    }
    let prefix: Vec<f64> = {
        let mut p = vec![0.0f64; (w + 1) * h];
        for y in 0..h {
            for x in 0..w {
                p[y * (w + 1) + x + 1] = p[y * (w + 1) + x] + f64::from(c[y * w + x]);
            }
        }
        p
    };
    let ri = r.ceil() as isize;
    let spans: Vec<(isize, isize)> = (-ri..=ri).map(|dy| (dy, ((r * r - (dy * dy) as f32).max(0.0)).sqrt().floor() as isize)).collect();
    (0..h)
        .into_par_iter()
        .flat_map_iter(|y| {
            let prefix = &prefix;
            let spans = &spans;
            (0..w).map(move |x| {
                let (mut sum, mut n) = (0.0f64, 0isize);
                for &(dy, hw) in spans {
                    let yy = (y as isize + dy).clamp(0, h as isize - 1) as usize;
                    let x0 = (x as isize - hw).max(0) as usize;
                    let x1 = (x as isize + hw).min(w as isize - 1) as usize;
                    let row = yy * (w + 1);
                    sum += prefix[row + x1 + 1] - prefix[row + x0];
                    n += (x1 - x0 + 1) as isize;
                }
                if n > 0 { (sum / n as f64) as f32 } else { 0.0 }
            })
        })
        .collect()
}

fn smoothstep(t: f32) -> f32 {
    let t = t.clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

fn srgb_to_linear(v: f32) -> f32 {
    if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) }
}

fn linear_to_srgb(v: f32) -> f32 {
    let v = v.max(0.0);
    if v <= 0.003_130_8 { v * 12.92 } else { 1.055 * v.powf(1.0 / 2.4) - 0.055 }
}

fn to_u8(v: f32) -> u8 {
    (v.clamp(0.0, 1.0) * 255.0).round() as u8
}

#[cfg(test)]
mod tests {
    use super::*;
    use lightcraft_raster::Rgba8;

    fn rendered(w: usize, h: usize, f: impl Fn(usize, usize) -> [u8; 4]) -> Rendered {
        let data = (0..h).flat_map(|y| (0..w).map(move |x| (x, y))).map(|(x, y)| f(x, y)).collect();
        let image = Rgba8 { width: w, height: h, data };
        let histogram = Histogram::of_srgb8(&image);
        Rendered { image, histogram, deep: None }
    }

    #[test]
    fn no_lens_blur_leaves_the_picture_alone() {
        let mut r = rendered(40, 30, |x, y| [(x * 6) as u8, (y * 8) as u8, 100, 255]);
        let before = r.image.clone();
        apply(&mut r, &DevelopSettings::default());
        assert_eq!(r.image, before);
    }

    #[test]
    fn lens_blur_keeps_the_centre_sharp_and_blurs_the_edges() {
        // a checkerboard: blurred, its squares go grey; sharp, they stay black and white
        let mut r = rendered(200, 150, |x, y| if (x / 2 + y / 2) % 2 == 0 { [255, 255, 255, 255] } else { [0, 0, 0, 255] });
        let mut s = DevelopSettings::default();
        s.lens_blur.amount = 100.0;
        apply(&mut r, &s);
        let at = |x: usize, y: usize| r.image.data[y * 200 + x][0];
        let centre = (98..102).map(|x| at(x, 75)).collect::<Vec<_>>();
        assert!(centre.iter().any(|&v| v > 240) && centre.iter().any(|&v| v < 15), "centre stays sharp: {centre:?}");
        let corner = (0..6).map(|x| at(x, 2)).collect::<Vec<_>>();
        assert!(corner.iter().all(|&v| (60..230).contains(&v)), "corner is blurred: {corner:?}");
    }

    #[test]
    fn a_disc_blur_keeps_a_flat_picture_flat() {
        let c = vec![0.5f32; 30 * 20];
        let out = disc_blur(&c, 30, 20, 4.0);
        assert!(out.iter().all(|v| (v - 0.5).abs() < 1e-5));
    }
}
