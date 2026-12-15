//! Creative effects applied to the finished picture, after the develop pipeline (CPU or GPU) and
//! before the result is cached or encoded: views, thumbnails and exports all get them, the same way.
//!
//! In this order (see [`process`]):
//! - **Double exposure**: a second picture blended in (normal, screen, multiply, overlay, lighten,
//!   darken), moved and scaled.
//! - **Tonal contrast, drama, HDR look**: local contrast on log luminance at fine, medium and wide
//!   radii, weighted by tone (tonal contrast), or wide and strong (drama, the HDR look's compression).
//! - **Glow**: the bright parts, blurred, added back (warmer or cooler).
//! - **Lens blur** ([`lightcraft_develop::LensBlur`]): a sharp zone (an ellipse, or a band for a
//!   tilt-shift look) and a disc-shaped (bokeh) blur outside it, growing over the transition. The
//!   blur is worked in linear light so bright points bloom into discs, as through a lens.
//! - **Vintage, grunge, retro**: faded and toned looks; a procedural texture; light leaks and
//!   scratches (each style a different seed).
//! - **Text, frame, canvas**: words drawn on the picture; a border (plain, rounded, double, instant
//!   film, film strip, soft); the canvas expanded with a colour, the picture blurred, or a fill made
//!   from it (patch-based completion, no model).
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
    s.lens_blur.active() || !s.creative.is_default()
}

/// Apply `s`'s creative effects to `r` (its 8-bit picture, its high-bit-depth one if any, and the
/// histogram). Nothing happens when none is active. The canvas may make the picture larger.
pub fn apply(r: &mut Rendered, s: &DevelopSettings) {
    if !active(s) {
        return;
    }
    let img = &r.image;
    let (w, h) = (img.width, img.height);
    if w < 2 || h < 2 || img.data.len() != w * h {
        return;
    }
    let lut: Vec<f32> = (0..256).map(|i| srgb_to_linear(i as f32 / 255.0)).collect();
    let mut planes = Planes::new(w, h);
    let data = &img.data;
    planes.r.par_iter_mut().zip(planes.g.par_iter_mut()).zip(planes.b.par_iter_mut()).enumerate().for_each(|(i, ((r, g), b))| {
        let p = data[i];
        *r = lut[p[0] as usize];
        *g = lut[p[1] as usize];
        *b = lut[p[2] as usize];
    });
    let out = process(planes, s);
    r.image = lightcraft_raster::Rgba8 {
        width: out.w,
        height: out.h,
        data: (0..out.w * out.h)
            .into_par_iter()
            .map(|i| [to_u8(linear_to_srgb(out.r[i])), to_u8(linear_to_srgb(out.g[i])), to_u8(linear_to_srgb(out.b[i])), 255])
            .collect(),
    };
    r.histogram = Histogram::of_srgb8(&r.image);
    if let Some(deep) = r.deep.as_mut() {
        apply_deep(deep, s);
    }
}

/// The same effects on a high-bit-depth render: 16-bit samples are display-encoded (decoded with a
/// 2.2 power for the work), float samples linear.
fn apply_deep(deep: &mut lightcraft_pipeline::DeepImage, s: &DevelopSettings) {
    let (w, h) = (deep.width, deep.height);
    let n = w * h;
    let encoded = matches!(deep.samples, lightcraft_pipeline::DeepSamples::U16(_));
    let mut planes = Planes::new(w, h);
    match &deep.samples {
        lightcraft_pipeline::DeepSamples::U16(v) if v.len() == n * 3 => {
            for i in 0..n {
                planes.r[i] = (f32::from(v[i * 3]) / 65535.0).powf(2.2);
                planes.g[i] = (f32::from(v[i * 3 + 1]) / 65535.0).powf(2.2);
                planes.b[i] = (f32::from(v[i * 3 + 2]) / 65535.0).powf(2.2);
            }
        }
        lightcraft_pipeline::DeepSamples::F32(v) if v.len() == n * 3 => {
            for i in 0..n {
                planes.r[i] = v[i * 3];
                planes.g[i] = v[i * 3 + 1];
                planes.b[i] = v[i * 3 + 2];
            }
        }
        _ => return,
    }
    let out = process(planes, s);
    let m = out.w * out.h;
    deep.width = out.w;
    deep.height = out.h;
    deep.samples = if encoded {
        let enc = |v: f32| (v.max(0.0).powf(1.0 / 2.2).min(1.0) * 65535.0).round() as u16;
        lightcraft_pipeline::DeepSamples::U16((0..m).flat_map(|i| [enc(out.r[i]), enc(out.g[i]), enc(out.b[i])]).collect())
    } else {
        lightcraft_pipeline::DeepSamples::F32((0..m).flat_map(|i| [out.r[i], out.g[i], out.b[i]]).collect())
    };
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

    /// `f(x, y, pixel)` on every pixel, rows side by side on the cores.
    fn each(&mut self, f: impl Fn(usize, usize, &mut [f32; 3]) + Sync) {
        let w = self.w;
        self.r.par_chunks_mut(w).zip(self.g.par_chunks_mut(w)).zip(self.b.par_chunks_mut(w)).enumerate().for_each(|(y, ((r, g), b))| {
            for x in 0..w {
                let mut px = [r[x], g[x], b[x]];
                f(x, y, &mut px);
                r[x] = px[0];
                g[x] = px[1];
                b[x] = px[2];
            }
        });
    }
}

fn luma3(px: &[f32; 3]) -> f32 {
    0.2126 * px[0] + 0.7152 * px[1] + 0.0722 * px[2]
}

fn process(mut p: Planes, s: &DevelopSettings) -> Planes {
    let c = &s.creative;
    if c.blend > 0.0 && !c.blend_file.is_empty() {
        double_exposure(&mut p, c);
    }
    if c.tonal_high > 0.0 || c.tonal_mid > 0.0 || c.tonal_low > 0.0 || c.drama > 0.0 || c.hdr > 0.0 || c.drama_saturation != 0.0 {
        local_contrast(&mut p, c);
    }
    if c.glow > 0.0 {
        glow(&mut p, c);
    }
    if s.lens_blur.active() {
        lens_blur(&mut p, &s.lens_blur);
    }
    if c.vintage > 0.0 || c.vintage_fade > 0.0 || c.vintage_warmth != 0.0 {
        vintage(&mut p, c);
    }
    if c.grunge > 0.0 {
        grunge(&mut p, c);
    }
    if c.leaks > 0.0 || c.scratches > 0.0 {
        retro(&mut p, c);
    }
    if !c.text.trim().is_empty() {
        text(&mut p, c);
    }
    if c.frame >= 0.5 {
        frame(&mut p, c);
    }
    if c.canvas > 0.0 {
        p = canvas(p, c);
    }
    p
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

// ------------------------------------------------------------------ shared helpers

/// One plane blurred over about `radius` pixels (a disc blur, computed shrunk and brought back up).
fn blur_plane(c: &[f32], w: usize, h: usize, radius: f32) -> Vec<f32> {
    if radius < 0.5 {
        return c.to_vec();
    }
    let factor = ((radius / DISC_MAX).ceil() as usize).max(1);
    let one = Planes { w, h, r: c.to_vec(), g: Vec::new(), b: Vec::new() };
    let small = shrink_one(&one.r, w, h, factor);
    let (sw, sh) = (w.div_ceil(factor), h.div_ceil(factor));
    let blurred = disc_blur(&small, sw, sh, radius / factor as f32);
    upsample(&blurred, sw, sh, factor, w, h)
}

fn shrink_one(c: &[f32], w: usize, h: usize, factor: usize) -> Vec<f32> {
    if factor <= 1 {
        return c.to_vec();
    }
    let (sw, sh) = (w.div_ceil(factor), h.div_ceil(factor));
    (0..sh)
        .into_par_iter()
        .flat_map_iter(|y| {
            (0..sw).map(move |x| {
                let (mut sum, mut n) = (0.0f32, 0u32);
                for yy in y * factor..((y + 1) * factor).min(h) {
                    for xx in x * factor..((x + 1) * factor).min(w) {
                        sum += c[yy * w + xx];
                        n += 1;
                    }
                }
                if n > 0 { sum / n as f32 } else { 0.0 }
            })
        })
        .collect()
}

fn upsample(c: &[f32], sw: usize, sh: usize, factor: usize, w: usize, h: usize) -> Vec<f32> {
    if factor <= 1 && sw == w && sh == h {
        return c.to_vec();
    }
    let f = factor as f32;
    (0..h)
        .into_par_iter()
        .flat_map_iter(|y| {
            (0..w).map(move |x| {
                let fx = ((x as f32 + 0.5) / f - 0.5).clamp(0.0, (sw - 1) as f32);
                let fy = ((y as f32 + 0.5) / f - 0.5).clamp(0.0, (sh - 1) as f32);
                let (x0, y0) = (fx as usize, fy as usize);
                let (x1, y1) = ((x0 + 1).min(sw - 1), (y0 + 1).min(sh - 1));
                let (tx, ty) = (fx - x0 as f32, fy - y0 as f32);
                let top = c[y0 * sw + x0] * (1.0 - tx) + c[y0 * sw + x1] * tx;
                let bottom = c[y1 * sw + x0] * (1.0 - tx) + c[y1 * sw + x1] * tx;
                top * (1.0 - ty) + bottom * ty
            })
        })
        .collect()
}

fn luma(p: &Planes, i: usize) -> f32 {
    0.2126 * p.r[i] + 0.7152 * p.g[i] + 0.0722 * p.b[i]
}

/// A repeatable pseudo-random value in 0..1 for integer cell `(x, y)` and `seed`.
fn hash01(x: i64, y: i64, seed: u64) -> f32 {
    let mut v = (x as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15) ^ (y as u64).wrapping_mul(0xC2B2_AE3D_27D4_EB4F) ^ seed.wrapping_mul(0x1656_67B1_9E37_79F9);
    v ^= v >> 33;
    v = v.wrapping_mul(0xFF51_AFD7_ED55_8CCD);
    v ^= v >> 33;
    (v >> 40) as f32 / (1u64 << 24) as f32
}

/// Smooth value noise at `(x, y)` (cells of 1), in 0..1.
fn value_noise(x: f32, y: f32, seed: u64) -> f32 {
    let (xi, yi) = (x.floor(), y.floor());
    let (tx, ty) = (smoothstep(x - xi), smoothstep(y - yi));
    let (xi, yi) = (xi as i64, yi as i64);
    let a = hash01(xi, yi, seed);
    let b = hash01(xi + 1, yi, seed);
    let c = hash01(xi, yi + 1, seed);
    let d = hash01(xi + 1, yi + 1, seed);
    (a + (b - a) * tx) * (1.0 - ty) + (c + (d - c) * tx) * ty
}

/// Fractal noise (four octaves) at `(x, y)`, in about 0..1.
fn fbm(x: f32, y: f32, seed: u64) -> f32 {
    let (mut sum, mut amp, mut f) = (0.0, 0.5, 1.0);
    for o in 0..4 {
        sum += amp * value_noise(x * f, y * f, seed.wrapping_add(o));
        amp *= 0.5;
        f *= 2.0;
    }
    sum / 0.9375
}

/// A pixel's channels encoded for display (0..1), and back to linear.
fn enc(v: f32) -> f32 {
    linear_to_srgb(v).clamp(0.0, 1.0)
}

fn dec(v: f32) -> f32 {
    srgb_to_linear(v.clamp(0.0, 1.0))
}

// ------------------------------------------------------------------ double exposure

/// The pictures double exposure reads, kept decoded (the last few, by file and size).
#[allow(clippy::type_complexity)]
fn blend_cache() -> &'static std::sync::Mutex<Vec<(String, usize, usize, std::sync::Arc<lightcraft_raster::Rgba8>)>> {
    static C: std::sync::OnceLock<std::sync::Mutex<Vec<(String, usize, usize, std::sync::Arc<lightcraft_raster::Rgba8>)>>> = std::sync::OnceLock::new();
    C.get_or_init(Default::default)
}

/// `file` decoded to fit `max_w × max_h` (display sRGB), from the cache or the file.
fn blend_picture(file: &str, max_w: usize, max_h: usize) -> Option<std::sync::Arc<lightcraft_raster::Rgba8>> {
    if let Ok(c) = blend_cache().lock()
        && let Some(hit) = c.iter().find(|(f, w, h, _)| f == file && *w == max_w && *h == max_h)
    {
        return Some(hit.3.clone());
    }
    let bytes = std::fs::read(file).ok()?;
    let (img, _) = lightcraft_codecs::decode_jpeg_srgb8_fit(&bytes, max_w as u32, max_h as u32).ok().flatten()?;
    let img = std::sync::Arc::new(img);
    if let Ok(mut c) = blend_cache().lock() {
        c.push((file.to_string(), max_w, max_h, img.clone()));
        if c.len() > 4 {
            c.remove(0);
        }
    }
    Some(img)
}

fn double_exposure(p: &mut Planes, c: &lightcraft_develop::Creative) {
    let (w, h) = (p.w, p.h);
    // decoded large enough to cover the picture at the largest scale
    let scale = 2f32.powf(c.blend_scale as f32 / 50.0);
    let want = ((w.max(h) as f32) * scale.max(1.0)).ceil() as usize;
    let Some(pic) = blend_picture(&c.blend_file, want.max(1), want.max(1)) else { return };
    let (pw, ph) = (pic.width as f32, pic.height as f32);
    if pw < 1.0 || ph < 1.0 {
        return;
    }
    // the second picture covers the first (scaled to fill), then scaled and moved as asked
    let cover = (w as f32 / pw).max(h as f32 / ph) * scale;
    let (ox, oy) = (c.blend_x as f32 / 100.0 * w as f32, c.blend_y as f32 / 100.0 * h as f32);
    let opacity = (c.blend as f32 / 100.0).clamp(0.0, 1.0);
    let mode = c.blend_mode.round() as i32;
    let lut: Vec<f32> = (0..256).map(|i| i as f32 / 255.0).collect();
    p.each(|x, y, px| {
        {
            let sx = ((x as f32 + 0.5 - w as f32 / 2.0 - ox) / cover + pw / 2.0).floor();
            let sy = ((y as f32 + 0.5 - h as f32 / 2.0 - oy) / cover + ph / 2.0).floor();
            if sx < 0.0 || sy < 0.0 || sx >= pw || sy >= ph {
                return;
            }
            let s = pic.data[sy as usize * pic.width + sx as usize];
            let base = [enc(px[0]), enc(px[1]), enc(px[2])];
            let mut out = [0.0f32; 3];
            for k in 0..3 {
                let (a, b) = (base[k], lut[s[k] as usize]);
                let m = match mode {
                    1 => 1.0 - (1.0 - a) * (1.0 - b),
                    2 => a * b,
                    3 => if a < 0.5 { 2.0 * a * b } else { 1.0 - 2.0 * (1.0 - a) * (1.0 - b) },
                    4 => a.max(b),
                    5 => a.min(b),
                    _ => b,
                };
                out[k] = a + (m - a) * opacity;
            }
            *px = [dec(out[0]), dec(out[1]), dec(out[2])];
        }
    });
}

// ------------------------------------------------------------------ tonal contrast, drama, HDR look

fn local_contrast(p: &mut Planes, c: &lightcraft_develop::Creative) {
    let (w, h) = (p.w, p.h);
    let long = w.max(h) as f32;
    let n = w * h;
    let lg: Vec<f32> = (0..n).map(|i| (luma(p, i) + 1e-4).log2()).collect();
    let fine = blur_plane(&lg, w, h, 0.003 * long);
    let mid = blur_plane(&lg, w, h, 0.015 * long);
    let wide_r = 0.05 * long * 2f32.powf(c.hdr_detail as f32 / 50.0);
    let need_wide = c.drama > 0.0 || c.hdr > 0.0;
    let wide = if need_wide { blur_plane(&lg, w, h, wide_r) } else { Vec::new() };
    let mean = lg.iter().sum::<f32>() / n.max(1) as f32;
    let (th, tm, tl) = (c.tonal_high as f32 / 100.0, c.tonal_mid as f32 / 100.0, c.tonal_low as f32 / 100.0);
    let drama = c.drama as f32 / 100.0;
    let hdr = c.hdr as f32 / 100.0;
    let sat = 1.0 + c.drama_saturation as f32 / 100.0 * if c.drama_saturation > 0.0 { 0.6 } else { 1.0 };
    p.each(|x, yy, px| {
        let i = yy * w + x;
        let l0 = lg[i];
        let tone = (2f32.powf(l0)).powf(1.0 / 2.2).clamp(0.0, 1.0);
        let ws = 1.0 - smoothstep((tone - 0.1) / 0.3);
        let wh = smoothstep((tone - 0.5) / 0.35);
        let wm = (1.0 - ws - wh).max(0.0);
        let gain = (th * wh + tm * wm + tl * ws) * 1.6;
        let mut l = l0 + gain * ((l0 - fine[i]) * 0.7 + (fine[i] - mid[i]));
        if need_wide {
            let detail = l - wide[i];
            l += drama * 1.4 * detail;
            l = wide[i] + (mean - wide[i]) * hdr * 0.55 + detail * (1.0 + hdr * 1.1) + (l - wide[i] - detail);
        }
        let k = 2f32.powf(l - l0);
        let y = luma3(px) * k;
        for v in px.iter_mut() {
            let v0 = *v * k;
            *v = (y + (v0 - y) * sat).max(0.0);
        }
    });
}

// ------------------------------------------------------------------ glow

fn glow(p: &mut Planes, c: &lightcraft_develop::Creative) {
    let (w, h) = (p.w, p.h);
    let long = w.max(h) as f32;
    let radius = 0.02 * long * 2f32.powf(c.glow_radius as f32 / 50.0);
    let amount = c.glow as f32 / 100.0 * 1.3;
    let warm = c.glow_warmth as f32 / 100.0;
    let n = w * h;
    let bright = |ch: &Vec<f32>, i: usize, l: f32| if l > 0.35 { ch[i] * ((l - 0.35) / l.max(1e-4)) } else { 0.0 };
    let ls: Vec<f32> = (0..n).map(|i| luma(p, i)).collect();
    let rb = blur_plane(&(0..n).map(|i| bright(&p.r, i, ls[i])).collect::<Vec<_>>(), w, h, radius);
    let gb = blur_plane(&(0..n).map(|i| bright(&p.g, i, ls[i])).collect::<Vec<_>>(), w, h, radius);
    let bb = blur_plane(&(0..n).map(|i| bright(&p.b, i, ls[i])).collect::<Vec<_>>(), w, h, radius);
    p.each(|x, y, px| {
        let i = y * w + x;
        px[0] += amount * rb[i] * (1.0 + 0.25 * warm);
        px[1] += amount * gb[i];
        px[2] += amount * bb[i] * (1.0 - 0.25 * warm);
    });
}

// ------------------------------------------------------------------ vintage, grunge, retro

fn vintage(p: &mut Planes, c: &lightcraft_develop::Creative) {
    let s = c.vintage as f32 / 100.0;
    let fade = c.vintage_fade as f32 / 100.0;
    let warm = c.vintage_warmth as f32 / 100.0;
    p.each(|_, _, px| {
        let (mut r, mut g, mut b) = (enc(px[0]), enc(px[1]), enc(px[2]));
        // the look: less colour, shadows to teal-green, highlights to cream
        let y = 0.299 * r + 0.587 * g + 0.114 * b;
        let (tr, tg, tb) = (y + (r - y) * 0.55, y + (g - y) * 0.55, y + (b - y) * 0.55);
        let shadow = (1.0 - y).powi(2);
        let light = y.powi(2);
        let (tr, tg, tb) = (tr - 0.04 * shadow + 0.06 * light, tg + 0.02 * shadow + 0.04 * light, tb + 0.03 * shadow - 0.06 * light);
        r += (tr - r) * s;
        g += (tg - g) * s;
        b += (tb - b) * s;
        // faded: blacks lifted, whites dimmed
        let f = |v: f32| fade * 0.22 + v * (1.0 - fade * 0.3);
        r = f(r) + warm * 0.07;
        g = f(g) + warm * 0.02;
        b = f(b) - warm * 0.07;
        *px = [dec(r), dec(g), dec(b)];
    });
}

fn grunge(p: &mut Planes, c: &lightcraft_develop::Creative) {
    let (w, h) = (p.w, p.h);
    let s = c.grunge as f32 / 100.0;
    let seed = c.grunge_style.round() as u64 + 11;
    let scale = 6.0 / w.max(h) as f32;
    p.each(|x, y, px| {
        {
            // a stained, worn texture: broad blotches and fine grit
            let blot = fbm(x as f32 * scale, y as f32 * scale, seed);
            let grit = hash01(x as i64, y as i64, seed ^ 0xA5);
            let t = (blot * 0.8 + grit * 0.2).clamp(0.0, 1.0);
            let (dx, dy) = (x as f32 / w as f32 - 0.5, y as f32 / h as f32 - 0.5);
            let edge = 1.0 - (dx * dx + dy * dy) * 1.6 * s;
            for v in px.iter_mut() {
                let a = enc(*v);
                let o = if t < 0.5 { 2.0 * a * t } else { 1.0 - 2.0 * (1.0 - a) * (1.0 - t) };
                let desat = a + (o - a) * s;
                *v = dec(desat * edge.max(0.0));
            }
            // a little less colour, as worn prints have
            let l = luma3(px);
            for v in px.iter_mut() {
                *v = l + (*v - l) * (1.0 - 0.35 * s);
            }
        }
    });
}

fn retro(p: &mut Planes, c: &lightcraft_develop::Creative) {
    let (w, h) = (p.w, p.h);
    let (wf, hf) = (w as f32, h as f32);
    let seed = c.retro_style.round() as u64 + 3;
    let leaks = c.leaks as f32 / 100.0;
    // two or three warm leaks from the edges, as light got into the camera
    let colours = [[1.0, 0.45, 0.1], [1.0, 0.2, 0.3], [1.0, 0.8, 0.3], [0.9, 0.3, 0.8]];
    let spots: Vec<(f32, f32, f32, [f32; 3])> = (0..3)
        .map(|k| {
            let side = (hash01(k, 1, seed) * 4.0) as i32;
            let t = hash01(k, 2, seed);
            let (x, y) = match side {
                0 => (0.0, t * hf),
                1 => (wf, t * hf),
                2 => (t * wf, 0.0),
                _ => (t * wf, hf),
            };
            let r = (0.25 + 0.35 * hash01(k, 3, seed)) * wf.max(hf);
            (x, y, r, colours[(hash01(k, 4, seed) * 4.0) as usize % 4])
        })
        .collect();
    let scratches = c.scratches as f32 / 100.0;
    let lines: Vec<(f32, f32, f32)> = (0..(scratches * 24.0) as i64)
        .map(|k| (hash01(k, 7, seed) * wf, hash01(k, 8, seed), 0.5 + hash01(k, 9, seed)))
        .collect();
    p.each(|x, y, px| {
        {
            let (mut r, mut g, mut b) = (enc(px[0]), enc(px[1]), enc(px[2]));
            if leaks > 0.0 {
                for &(sx, sy, sr, col) in &spots {
                    let d = (((x as f32 - sx).powi(2) + (y as f32 - sy).powi(2)).sqrt() / sr).min(1.0);
                    let a = leaks * 0.85 * (1.0 - smoothstep(d)).powi(2);
                    r = 1.0 - (1.0 - r) * (1.0 - a * col[0]);
                    g = 1.0 - (1.0 - g) * (1.0 - a * col[1]);
                    b = 1.0 - (1.0 - b) * (1.0 - a * col[2]);
                }
            }
            if scratches > 0.0 {
                for &(lx, phase, strength) in &lines {
                    let d = (x as f32 - lx).abs();
                    if d < 1.5 {
                        // a scratch comes and goes along its length
                        let on = value_noise(y as f32 / hf * 6.0 + phase * 10.0, lx, seed) > 0.45;
                        if on {
                            let a = scratches * 0.5 * strength * (1.0 - d / 1.5);
                            r += (0.92 - r) * a;
                            g += (0.9 - g) * a;
                            b += (0.85 - b) * a;
                        }
                    }
                }
                // dust
                if hash01(x as i64, y as i64, seed ^ 0x51) > 1.0 - scratches * 0.0006 {
                    r *= 0.4;
                    g *= 0.4;
                    b *= 0.4;
                }
            }
            *px = [dec(r), dec(g), dec(b)];
        }
    });
}

// ------------------------------------------------------------------ text, frame, canvas

/// A colour from hue (degrees), saturation (0..100) and darkness (0..100, 0 white), linear.
fn hsd(hue: f64, sat: f64, dark: f64) -> [f32; 3] {
    let l = (1.0 - dark / 100.0) as f32;
    let s = (sat / 100.0) as f32;
    let hf = ((hue.rem_euclid(360.0)) / 60.0) as f32;
    let x = 1.0 - (hf % 2.0 - 1.0).abs();
    let (r, g, b) = match hf as i32 {
        0 => (1.0, x, 0.0),
        1 => (x, 1.0, 0.0),
        2 => (0.0, 1.0, x),
        3 => (0.0, x, 1.0),
        4 => (x, 0.0, 1.0),
        _ => (1.0, 0.0, x),
    };
    let mix = |v: f32| dec(l * (1.0 - s + s * v));
    [mix(r), mix(g), mix(b)]
}

fn text(p: &mut Planes, c: &lightcraft_develop::Creative) {
    let (w, h) = (p.w, p.h);
    let px = 0.07 * w.min(h) as f32 * 2f32.powf(c.text_size as f32 / 50.0);
    let font = c.text_font.round() as i32;
    let Some(mut layout) = crate::text::TextLayout::new_styled(c.text.trim(), px, false, font != 0, crate::fonts::CRAFT_FONTS) else { return };
    if font == 2 {
        layout = layout.slanted(0.2, px);
    }
    let colour = hsd(c.text_hue, c.text_saturation, c.text_dark);
    let opacity = (1.0 - c.text_transparency as f32 / 100.0).clamp(0.0, 1.0);
    let cx = (0.5 + c.text_x as f32 / 100.0) * w as f32;
    let cy = (0.5 + c.text_y as f32 / 100.0) * h as f32;
    let (ox, oy) = (cx - layout.width / 2.0, cy - layout.height / 2.0);
    layout.draw_in(ox, oy, w as f32, h as f32, |gx, gy, cov| {
        if gx < 0 || gy < 0 || gx as usize >= w || gy as usize >= h {
            return;
        }
        let i = gy as usize * w + gx as usize;
        let a = (cov * opacity).clamp(0.0, 1.0);
        p.r[i] += (colour[0] - p.r[i]) * a;
        p.g[i] += (colour[1] - p.g[i]) * a;
        p.b[i] += (colour[2] - p.b[i]) * a;
    });
}

fn frame(p: &mut Planes, c: &lightcraft_develop::Creative) {
    let (w, h) = (p.w, p.h);
    let short = w.min(h) as f32;
    let t = 0.035 * short * 2f32.powf(c.frame_size as f32 / 50.0);
    let colour = hsd(0.0, 0.0, c.frame_dark);
    let style = c.frame.round() as i32;
    let (wf, hf) = (w as f32, h as f32);
    for y in 0..h {
        for x in 0..w {
            let (fx, fy) = (x as f32 + 0.5, y as f32 + 0.5);
            let (l, r, top, bottom) = (fx, wf - fx, fy, hf - fy);
            let a: f32 = match style {
                // plain
                1 => if l.min(r).min(top).min(bottom) < t { 1.0 } else { 0.0 },
                // rounded: the photo's corners rounded inside the border
                2 => {
                    let rr = t * 2.0;
                    let (dx, dy) = ((t + rr - fx).max(fx - (wf - t - rr)).max(0.0), (t + rr - fy).max(fy - (hf - t - rr)).max(0.0));
                    let corner = (dx * dx + dy * dy).sqrt() - rr;
                    if l.min(r).min(top).min(bottom) < t || corner > 0.0 { 1.0 } else { 0.0 }
                }
                // double: a border and a thin line inside it
                3 => {
                    let d = l.min(r).min(top).min(bottom);
                    if d < t * 0.6 || (d > t * 0.9 && d < t * 1.05) { 1.0 } else { 0.0 }
                }
                // instant film: a wide foot
                4 => if l.min(r).min(top) < t || bottom < t * 3.5 { 1.0 } else { 0.0 },
                // film strip: dark bands with sprocket holes
                5 => {
                    let band = top.min(bottom) < t * 1.6;
                    let hole = band && (top.min(bottom) > t * 0.45 && top.min(bottom) < t * 1.15) && (fx / (t * 1.4)).fract() < 0.5;
                    if band && !hole { 1.0 } else if hole { -1.0 } else { 0.0 }
                }
                // soft: the edges fade to the colour
                _ => {
                    let d = l.min(r).min(top).min(bottom);
                    (1.0 - smoothstep(d / (t * 2.5))).clamp(0.0, 1.0)
                }
            };
            if a == 0.0 {
                continue;
            }
            let i = y * w + x;
            let col = if style == 5 { if a < 0.0 { [0.85, 0.85, 0.85] } else { [0.01, 0.01, 0.01] } } else { colour };
            let a = a.abs();
            p.r[i] += (col[0] - p.r[i]) * a;
            p.g[i] += (col[1] - p.g[i]) * a;
            p.b[i] += (col[2] - p.b[i]) * a;
        }
    }
}

/// The margin the canvas adds on each side (pixels) for a `w × h` picture.
pub fn canvas_margin(c: &lightcraft_develop::Creative, w: usize, h: usize) -> usize {
    (c.canvas.clamp(0.0, 100.0) / 100.0 * 0.25 * w.max(h) as f64).round() as usize
}

fn canvas(p: Planes, c: &lightcraft_develop::Creative) -> Planes {
    let (w, h) = (p.w, p.h);
    let m = canvas_margin(c, w, h);
    if m == 0 {
        return p;
    }
    let (nw, nh) = (w + 2 * m, h + 2 * m);
    let mode = c.canvas_mode.round() as i32;
    let mut out = Planes::new(nw, nh);
    match mode {
        // the picture itself, scaled to fill and blurred, a little darker
        1 => {
            let k = (nw as f32 / w as f32).max(nh as f32 / h as f32);
            let radius = 0.04 * nw.max(nh) as f32;
            for (dst, src) in out.channels_mut().into_iter().zip(p.channels()) {
                let scaled: Vec<f32> = (0..nh)
                    .flat_map(|y| (0..nw).map(move |x| (x, y)))
                    .map(|(x, y)| {
                        let sx = (((x as f32 + 0.5 - nw as f32 / 2.0) / k + w as f32 / 2.0) as usize).min(w - 1);
                        let sy = (((y as f32 + 0.5 - nh as f32 / 2.0) / k + h as f32 / 2.0) as usize).min(h - 1);
                        src[sy * w + sx] * 0.75
                    })
                    .collect();
                *dst = blur_plane(&scaled, nw, nh, radius);
            }
        }
        // a fill made from the picture (patch-based completion), worked small and brought up
        2 => {
            let long = nw.max(nh);
            let f = long.div_ceil(640).max(1);
            let (sw, sh) = (nw.div_ceil(f), nh.div_ceil(f));
            let (sm, sw0, sh0) = (m.div_ceil(f), w / f, h / f);
            let mut img = vec![0.0f32; sw * sh * 3];
            let mut hole = vec![true; sw * sh];
            for y in 0..sh0.min(sh.saturating_sub(sm)) {
                for x in 0..sw0.min(sw.saturating_sub(sm)) {
                    let (ox, oy) = ((x * f + f / 2).min(w - 1), (y * f + f / 2).min(h - 1));
                    let j = (y + sm) * sw + x + sm;
                    let i = oy * w + ox;
                    img[j * 3] = enc(p.r[i]);
                    img[j * 3 + 1] = enc(p.g[i]);
                    img[j * 3 + 2] = enc(p.b[i]);
                    hole[j] = false;
                }
            }
            let filled = lightcraft_inpaint::complete(sw, sh, 3, &img, &hole, &lightcraft_inpaint::CompleteParams::default())
                .unwrap_or_else(|| lightcraft_inpaint::membrane_fill(sw, sh, 3, &img, &hole));
            for k in 0..3 {
                let small: Vec<f32> = (0..sw * sh).map(|j| filled[j * 3 + k]).collect();
                let up = upsample(&small, sw, sh, f, nw, nh);
                let plane = match k {
                    0 => &mut out.r,
                    1 => &mut out.g,
                    _ => &mut out.b,
                };
                *plane = up.into_iter().map(dec).collect();
            }
        }
        // a plain colour
        _ => {
            let col = hsd(0.0, 0.0, c.canvas_dark);
            out.r.fill(col[0]);
            out.g.fill(col[1]);
            out.b.fill(col[2]);
        }
    }
    for y in 0..h {
        let (s, d) = (y * w, (y + m) * nw + m);
        out.r[d..d + w].copy_from_slice(&p.r[s..s + w]);
        out.g[d..d + w].copy_from_slice(&p.g[s..s + w]);
        out.b[d..d + w].copy_from_slice(&p.b[s..s + w]);
    }
    out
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

    fn scene(w: usize, h: usize) -> Rendered {
        rendered(w, h, |x, y| [(x * 255 / w) as u8, (y * 255 / h) as u8, (((x / 7 + y / 5) % 2) * 200) as u8, 255])
    }

    #[test]
    fn every_effect_changes_the_picture() {
        let set: Vec<(&str, Box<dyn Fn(&mut lightcraft_develop::Creative)>)> = vec![
            ("glow", Box::new(|c| c.glow = 80.0)),
            ("tonal", Box::new(|c| c.tonal_mid = 80.0)),
            ("drama", Box::new(|c| c.drama = 80.0)),
            ("hdr", Box::new(|c| c.hdr = 80.0)),
            ("vintage", Box::new(|c| c.vintage = 80.0)),
            ("grunge", Box::new(|c| c.grunge = 80.0)),
            ("leaks", Box::new(|c| c.leaks = 80.0)),
            ("scratches", Box::new(|c| c.scratches = 100.0)),
            ("text", Box::new(|c| c.text = "LightCraft".into())),
            ("frame", Box::new(|c| c.frame = 1.0)),
        ];
        for (name, f) in set {
            let mut r = scene(160, 120);
            let before = r.image.clone();
            let mut s = DevelopSettings::default();
            f(&mut s.creative);
            apply(&mut r, &s);
            assert_eq!((r.image.width, r.image.height), (160, 120), "{name} keeps the size");
            assert_ne!(r.image, before, "{name} changes the picture");
        }
    }

    #[test]
    fn the_canvas_grows_the_picture_and_keeps_it_in_the_middle() {
        for mode in [0.0, 1.0, 2.0] {
            let mut r = scene(80, 60);
            let before = r.image.clone();
            let mut s = DevelopSettings::default();
            s.creative.canvas = 40.0;
            s.creative.canvas_mode = mode;
            apply(&mut r, &s);
            let m = canvas_margin(&s.creative, 80, 60);
            assert_eq!((r.image.width, r.image.height), (80 + 2 * m, 60 + 2 * m), "mode {mode}");
            assert_eq!(r.image.data[m * r.image.width + m], before.data[0], "mode {mode}: the photo sits inside the margin");
        }
    }

    #[test]
    fn a_disc_blur_keeps_a_flat_picture_flat() {
        let c = vec![0.5f32; 30 * 20];
        let out = disc_blur(&c, 30, 20, 4.0);
        assert!(out.iter().all(|v| (v - 0.5).abs() < 1e-5));
    }
}
