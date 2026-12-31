//! Red eye correction applied: at the very end of the development, on the finished picture in its output encoding
//! (after white balance, exposure, tone, saturation, HSL, curves, grading, noise reduction and sharpening, so that
//! nothing after it brings a colour back into the pupil), for the screen and the export alike. The CPU
//! ([`apply_rgba8`], [`apply_deep`]) and the GPU (`pupil.wgsl`) do the same per pixel.
//!
//! Each eye carries the pupil's soft mask found once on the photo at full resolution by the reference method
//! ([`crate::redeye_ref`]): opacities over a box of the upright uncropped photo, in its pixels. Every render maps its
//! output pixels there through its own frame (EXIF orientation, crop, straighten, flips, the zoomed window), at
//! whatever resolution; at full resolution without crop each output pixel lands on a mask pixel, so the export is
//! the reference's own picture. Under the mask the colour is the reference's ([`crate::redeye_ref::recolor`]).

use std::sync::Arc;

use lightcraft_develop::{MAX_RED_EYES, RedEye};
use lightcraft_geom::{Affine, Point};
use lightcraft_raster::Rgba8;

use crate::geometry::Frame;
use crate::output::{DeepImage, DeepSamples, OutputTrc};
use crate::redeye_ref::recolor;

/// Parameter words of one eye in the GPU kernel (`pupil.wgsl`, [`Fix::words`]).
pub const PUPIL_WORDS: usize = 16;

/// An eye's opacities as they render (pupil size and edge softness applied): `w × h` values over pixels
/// `x0..x0 + w`, `y0..y0 + h` of the upright photo found at `img_w × img_h`.
#[derive(Clone, Debug)]
pub struct Grid {
    pub img_w: f64,
    pub img_h: f64,
    pub x0: f64,
    pub y0: f64,
    pub w: usize,
    pub h: usize,
    pub alpha: Arc<[f32]>,
}

impl Grid {
    /// The opacity at pixel coordinates (x, y) of the photo found (pixel edges at whole numbers), bilinear.
    pub fn at(&self, x: f32, y: f32) -> f32 {
        let fx = x - self.x0 as f32 - 0.5;
        let fy = y - self.y0 as f32 - 0.5;
        let (ix, iy) = (fx.floor(), fy.floor());
        let (tx, ty) = (fx - ix, fy - iy);
        let (w, h) = (self.w as f32, self.h as f32);
        let get = |x: f32, y: f32| if x < 0.0 || y < 0.0 || x >= w || y >= h { 0.0 } else { self.alpha[y as usize * self.w + x as usize] };
        let top = if tx == 0.0 { get(ix, iy) } else { get(ix, iy) * (1.0 - tx) + get(ix + 1.0, iy) * tx };
        if ty == 0.0 {
            return top;
        }
        let bottom = if tx == 0.0 { get(ix, iy + 1.0) } else { get(ix, iy + 1.0) * (1.0 - tx) + get(ix + 1.0, iy + 1.0) * tx };
        top * (1.0 - ty) + bottom * ty
    }
}

/// A separable Gaussian blur of `a` (`w × h`), zero outside.
fn blur(a: &[f32], w: usize, h: usize, sigma: f32) -> Vec<f32> {
    let half = (sigma * 3.0).ceil() as isize;
    let k: Vec<f32> = (-half..=half).map(|i| (-(i * i) as f32 / (2.0 * sigma * sigma)).exp()).collect();
    let sum: f32 = k.iter().sum();
    let pass = |src: &[f32], horizontal: bool| {
        let mut out = vec![0f32; w * h];
        for y in 0..h as isize {
            for x in 0..w as isize {
                let mut s = 0.0;
                for (j, kv) in k.iter().enumerate() {
                    let d = j as isize - half;
                    let (sx, sy) = if horizontal { (x + d, y) } else { (x, y + d) };
                    if sx >= 0 && sy >= 0 && sx < w as isize && sy < h as isize {
                        s += kv * src[sy as usize * w + sx as usize];
                    }
                }
                out[y as usize * w + x as usize] = s / sum;
            }
        }
        out
    };
    pass(&pass(a, true), false)
}

/// Eye `e`'s opacities as they render: its mask with its edge softness (50: as found; above, blurred up to a
/// quarter of the pupil's radius; below, steeper), or for a correction of 1.0.1 and before a soft disc on a
/// `frame_w × frame_h` photo. `None`: nothing to apply.
pub fn grid_of(e: &RedEye, frame_w: f64, frame_h: f64) -> Option<Grid> {
    let feather = e.feather.clamp(0.0, 100.0) as f32;
    let (mut g, r_px) = match &e.mask {
        Some(m) => {
            let alpha: Vec<f32> = m.alpha.iter().map(|&v| f32::from(v) / 65535.0).collect();
            let g = Grid {
                img_w: f64::from(m.img_w),
                img_h: f64::from(m.img_h),
                x0: f64::from(m.x0),
                y0: f64::from(m.y0),
                w: m.w as usize,
                h: m.h as usize,
                alpha: alpha.into(),
            };
            (g, (e.rx * f64::from(m.img_w)) as f32)
        }
        None => {
            let r = (e.rx.max(e.ry) * frame_w.max(frame_h)).max(1.0);
            if !r.is_finite() || r > 2048.0 {
                return None;
            }
            let (cx, cy) = (e.center.x * frame_w, e.center.y * frame_h);
            let (x0, y0) = ((cx - r - 2.0).floor(), (cy - r - 2.0).floor());
            let n = (2.0 * r + 5.0).ceil() as usize;
            let alpha: Vec<f32> = (0..n * n)
                .map(|k| {
                    let d = (x0 + (k % n) as f64 + 0.5 - cx).hypot(y0 + (k / n) as f64 + 0.5 - cy);
                    (r - d + 0.5).clamp(0.0, 1.0) as f32
                })
                .collect();
            (Grid { img_w: frame_w, img_h: frame_h, x0, y0, w: n, h: n, alpha: alpha.into() }, r as f32)
        }
    };
    if feather > 50.0 {
        let sigma = ((feather - 50.0) / 50.0 * 0.25 * r_px.max(1.0)).max(0.3);
        let pad = (sigma * 3.0).ceil() as usize;
        let (w, h) = (g.w + 2 * pad, g.h + 2 * pad);
        let mut a = vec![0f32; w * h];
        for y in 0..g.h {
            a[(y + pad) * w + pad..(y + pad) * w + pad + g.w].copy_from_slice(&g.alpha[y * g.w..(y + 1) * g.w]);
        }
        g = Grid { x0: g.x0 - pad as f64, y0: g.y0 - pad as f64, w, h, alpha: blur(&a, w, h, sigma).into(), ..g };
    } else if feather < 50.0 {
        let k = 1.0 + 3.0 * (50.0 - feather) / 50.0;
        let a: Vec<f32> = g.alpha.iter().map(|&v| if v <= 0.0 { 0.0 } else { ((v - 0.5) * k + 0.5).clamp(0.0, 1.0) }).collect();
        g = Grid { alpha: a.into(), ..g };
    }
    Some(g)
}

/// The pupil size's scale of the mask (0..100 → 0.85..1.15).
pub fn pupil_scale(e: &RedEye) -> f64 {
    0.85 + 0.30 * e.pupil_size.clamp(0.0, 100.0) / 100.0
}

/// An eye's correction resolved for one render.
#[derive(Clone, Debug)]
pub struct Fix {
    /// Output pixel (its centre at +0.5) → pixel coordinates of the photo the mask was found on.
    pub to_px: [f32; 6],
    /// Output pixels it may touch: x0, y0, x1, y1 (exclusive).
    pub bbox: [usize; 4],
    pub grid: Grid,
    /// The pupil's centre (photo pixels) and 1 / the pupil size's scale.
    pub center: [f32; 2],
    pub inv_scale: f32,
    /// 0..1.
    pub darken: f32,
}

impl Fix {
    /// The parameter words of this eye in the GPU kernel ([`PUPIL_WORDS`]); `offset`: where its grid starts in the
    /// grids' buffer.
    pub fn words(&self, offset: usize) -> [f32; PUPIL_WORDS] {
        let [a, b, c, d, e, f] = self.to_px;
        let g = &self.grid;
        [a, b, c, d, e, f, self.center[0], self.center[1], self.inv_scale, self.darken, g.x0 as f32, g.y0 as f32, g.w as f32, g.h as f32, offset as f32, 0.0]
    }

    /// The opacity at output pixel (x, y) (`x`, `y`: the pixel's centre).
    pub fn alpha(&self, x: f32, y: f32) -> f32 {
        let [a, b, c, d, e, f] = self.to_px;
        let (px, py) = (x * a + y * c + e, x * b + y * d + f);
        let qx = self.center[0] + (px - self.center[0]) * self.inv_scale;
        let qy = self.center[1] + (py - self.center[1]) * self.inv_scale;
        self.grid.at(qx, qy)
    }
}

/// The eyes of `eyes` that render (on, the first [`MAX_RED_EYES`]) resolved for a `w × h` output of `frame`.
pub fn resolve(eyes: &[RedEye], frame: &Frame, w: usize, h: usize) -> Vec<Fix> {
    let out_to_norm = frame.out_to_norm(w, h);
    let mut fixes = Vec::new();
    for e in eyes.iter().take(MAX_RED_EYES).filter(|e| e.enabled) {
        let Some(grid) = grid_of(e, frame.ow, frame.oh) else { continue };
        let to_px = Affine::scale(grid.img_w, grid.img_h) * out_to_norm;
        let Some(from_px) = to_px.inverse() else { continue };
        let scale = pupil_scale(e);
        let (cx, cy) = (e.center.x * grid.img_w, e.center.y * grid.img_h);
        // the output pixels round the grid (scaled about the centre)
        let (mut x0, mut y0, mut x1, mut y1) = (f64::MAX, f64::MAX, f64::MIN, f64::MIN);
        for (gx, gy) in
            [(grid.x0, grid.y0), (grid.x0 + grid.w as f64, grid.y0), (grid.x0, grid.y0 + grid.h as f64), (grid.x0 + grid.w as f64, grid.y0 + grid.h as f64)]
        {
            let p = from_px.apply(Point::new(cx + (gx - cx) * scale, cy + (gy - cy) * scale));
            (x0, y0, x1, y1) = (x0.min(p.x), y0.min(p.y), x1.max(p.x), y1.max(p.y));
        }
        if !(x0.is_finite() && y0.is_finite() && x1.is_finite() && y1.is_finite()) {
            continue;
        }
        let clamp = |v: f64, hi: usize| (v.max(0.0) as usize).min(hi);
        let bbox = [clamp(x0.floor() - 1.0, w), clamp(y0.floor() - 1.0, h), clamp(x1.ceil() + 1.0, w), clamp(y1.ceil() + 1.0, h)];
        if bbox[2] <= bbox[0] || bbox[3] <= bbox[1] {
            continue;
        }
        fixes.push(Fix {
            to_px: to_px.0.map(|v| v as f32),
            bbox,
            center: [cx as f32, cy as f32],
            inv_scale: (1.0 / scale) as f32,
            darken: (e.darken.clamp(0.0, 100.0) / 100.0) as f32,
            grid,
        });
    }
    fixes
}

/// The output encoding a render's 8-bit pixels are in.
#[derive(Clone, Copy, Debug)]
pub struct Encoding {
    pub trc: OutputTrc,
    pub luma: [f32; 3],
}

/// Every eye of `fixes` corrected on `img` (8-bit, in its output encoding): the reference's `recolor`, truncated as
/// it does.
pub fn apply_rgba8(img: &mut Rgba8, fixes: &[Fix], _enc: Encoding) {
    let w = img.width;
    for f in fixes {
        for y in f.bbox[1]..f.bbox[3].min(img.height) {
            for x in f.bbox[0]..f.bbox[2].min(w) {
                let a = f.alpha(x as f32 + 0.5, y as f32 + 0.5);
                if a <= 0.0 {
                    continue;
                }
                let p = &mut img.data[y * w + x];
                let res = recolor([p[0], p[1], p[2]].map(f32::from), a, f.darken);
                for i in 0..3 {
                    p[i] = res[i].clamp(0.0, 255.0) as u8;
                }
            }
        }
    }
}

/// Every eye of `fixes` corrected on a deep render (16-bit encoded, or linear float: encoded for the colour, then
/// back).
pub fn apply_deep(img: &mut DeepImage, fixes: &[Fix], _luma: [f32; 3]) {
    let (w, h) = (img.width, img.height);
    let trc = img.space.trc();
    for f in fixes {
        for y in f.bbox[1]..f.bbox[3].min(h) {
            for x in f.bbox[0]..f.bbox[2].min(w) {
                let a = f.alpha(x as f32 + 0.5, y as f32 + 0.5);
                if a <= 0.0 {
                    continue;
                }
                let at = 3 * (y * w + x);
                match &mut img.samples {
                    DeepSamples::U16(s) => {
                        let v = [0, 1, 2].map(|i| f32::from(s[at + i]) * (255.0 / 65535.0));
                        let res = recolor(v, a, f.darken);
                        for i in 0..3 {
                            s[at + i] = (res[i].clamp(0.0, 255.0) * (65535.0 / 255.0) + 0.5) as u16;
                        }
                    }
                    DeepSamples::F32(s) => {
                        let v = [0, 1, 2].map(|i| trc.encode(s[at + i]) * 255.0);
                        let res = recolor(v, a, f.darken);
                        for i in 0..3 {
                            s[at + i] = trc.decode(res[i].clamp(0.0, 255.0) / 255.0);
                        }
                    }
                }
            }
        }
    }
}

/// The outline of a grid's opacity at one half (marching squares): segments x0, y0, x1, y1 in photo pixels.
pub fn grid_outline(g: &Grid) -> Vec<[f32; 4]> {
    let (w, h) = (g.w as isize, g.h as isize);
    let at = |x: isize, y: isize| if x < 0 || y < 0 || x >= w || y >= h { 0.0 } else { g.alpha[(y * w + x) as usize] - 0.5 };
    let mut segs = Vec::new();
    for y in -1..h {
        for x in -1..w {
            let v = [at(x, y), at(x + 1, y), at(x + 1, y + 1), at(x, y + 1)];
            let corner = [(0.0, 0.0), (1.0, 0.0), (1.0, 1.0), (0.0, 1.0)];
            let mut pts = Vec::new();
            for k in 0..4 {
                let (a, b) = (v[k], v[(k + 1) % 4]);
                if (a > 0.0) != (b > 0.0) {
                    let t = a / (a - b);
                    let (p, q) = (corner[k], corner[(k + 1) % 4]);
                    let px = g.x0 as f32 + x as f32 + 0.5 + p.0 + (q.0 - p.0) * t;
                    let py = g.y0 as f32 + y as f32 + 0.5 + p.1 + (q.1 - p.1) * t;
                    pts.push((px, py));
                }
            }
            for s in pts.chunks(2) {
                if let [a, b] = s {
                    segs.push([a.0, a.1, b.0, b.1]);
                }
            }
        }
    }
    segs
}

#[cfg(test)]
mod tests {
    use super::*;
    use lightcraft_develop::{AlphaMask, DevelopSettings};

    fn eye(img: (u32, u32), cx: f64, cy: f64, r: f64) -> RedEye {
        let n = (2.0 * r + 4.0) as u32;
        let (x0, y0) = ((cx - r - 2.0) as u32, (cy - r - 2.0) as u32);
        let alpha: Vec<f32> = (0..n * n)
            .map(|k| {
                let d = (f64::from(x0 + k % n) + 0.5 - cx).hypot(f64::from(y0 + k / n) + 0.5 - cy);
                (r - d + 0.5).clamp(0.0, 1.0) as f32
            })
            .collect();
        RedEye {
            center: Point::new(cx / f64::from(img.0), cy / f64::from(img.1)),
            rx: r / f64::from(img.0),
            ry: r / f64::from(img.1),
            mask: AlphaMask::from_f32(img, [x0, y0, n, n], &alpha),
            ..RedEye::default()
        }
    }

    #[test]
    fn full_size_lands_on_the_mask_and_crops_follow() {
        let (w, h) = (400usize, 300usize);
        let e = eye((w as u32, h as u32), 120.0, 100.0, 8.0);
        let frame = Frame::new(w, h, &DevelopSettings::default(), true);
        let fixes = resolve(std::slice::from_ref(&e), &frame, w, h);
        assert_eq!(fixes.len(), 1);
        let m = e.mask.as_ref().unwrap();
        // at full size each output pixel is a mask pixel
        for (x, y) in [(120usize, 100usize), (126, 100), (128, 100), (113, 97)] {
            let want = m.at(x as i64 - i64::from(m.x0), y as i64 - i64::from(m.y0));
            assert!((fixes[0].alpha(x as f32 + 0.5, y as f32 + 0.5) - want).abs() < 1e-6, "{x},{y}");
        }
        let mut img = Rgba8 { width: w, height: h, data: vec![[200, 40, 40, 255]; w * h] };
        apply_rgba8(&mut img, &fixes, Encoding { trc: OutputTrc::Srgb, luma: [0.2126, 0.7152, 0.0722] });
        let ref_px = recolor([200.0, 40.0, 40.0], 1.0, 0.45).map(|v| v as u8);
        assert_eq!(&img.data[100 * w + 120][..3], &ref_px[..]);
        assert_eq!(img.data[100 * w + 140], [200, 40, 40, 255]);
        // a cropped, half-size render finds the pupil where the crop put it
        let mut s = DevelopSettings::default();
        s.crop.geometry = lightcraft_geom::CropGeometry { rect: lightcraft_geom::Rect::new(0.25, 0.0, 0.75, 1.0), angle: 0.0 };
        let frame = Frame::new(w, h, &s, true);
        let (ow, oh) = (100usize, 150usize);
        let fixes = resolve(std::slice::from_ref(&e), &frame, ow, oh);
        assert_eq!(fixes.len(), 1);
        assert!(fixes[0].alpha(10.0, 50.0) > 0.9, "{:?}", fixes[0]);
        assert!(fixes[0].alpha(30.0, 50.0) == 0.0);
    }

    #[test]
    fn size_softness_and_off() {
        let (w, h) = (400usize, 300usize);
        let frame = Frame::new(w, h, &DevelopSettings::default(), true);
        let base = eye((w as u32, h as u32), 120.0, 100.0, 8.0);
        let at = |e: &RedEye, x: f32| resolve(std::slice::from_ref(e), &frame, w, h).first().map_or(0.0, |f| f.alpha(x, 100.5));
        let edge = 128.0;
        assert!(at(&RedEye { pupil_size: 100.0, ..base.clone() }, edge) > at(&base, edge));
        assert!(at(&RedEye { pupil_size: 0.0, ..base.clone() }, edge) < at(&base, edge));
        assert!(at(&RedEye { feather: 100.0, ..base.clone() }, edge + 2.0) > 0.0);
        assert_eq!(at(&RedEye { enabled: false, ..base.clone() }, 120.5), 0.0);
        let g = grid_of(&base, w as f64, h as f64).unwrap();
        assert!(!grid_outline(&g).is_empty());
    }
}
