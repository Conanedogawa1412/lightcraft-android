//! MediaPipe Face Landmarker (Apache-2.0, © Google LLC), built into the app: BlazeFace finds the faces, then the
//! landmark network gives 478 points per face, the irises included (see `models/mediapipe/README.md`). Both run on
//! LightCraft's own interpreter ([`crate::net`]), their convolutions on the GPU when an [`Accelerator`] agrees
//! with the CPU.
//!
//! Privacy: the points live in the values this module returns and nowhere else. Nothing here logs, caches or
//! writes them; callers keep them only while they correct the eyes.

use std::sync::Arc;

use crate::net::{Accelerator, Net, Tensor};

static DETECTOR: &[u8] = include_bytes!("../models/mediapipe/face_detector.onnx");
static LANDMARKS: &[u8] = include_bytes!("../models/mediapipe/face_landmarks.onnx");

const DETECTOR_SIDE: usize = 128;
const LANDMARK_SIDE: usize = 256;
/// Lowest face score kept (MediaPipe's default).
const MIN_SCORE: f32 = 0.5;
/// Lowest "a face is there" score of the landmark network.
const MIN_PRESENCE: f32 = 0.5;
/// The GPU must give the CPU's outputs to this (relative) tolerance before it is used.
pub const ACCELERATOR_TOLERANCE: f32 = 2e-3;

/// The eye opening's outline (16 points, in order round the eye) and the iris (centre, then 4 points on its rim),
/// by landmark index. "Right" is the subject's right eye: on the left of the picture.
const RIGHT_LIDS: [usize; 16] = [33, 246, 161, 160, 159, 158, 157, 173, 133, 155, 154, 153, 145, 144, 163, 7];
const LEFT_LIDS: [usize; 16] = [263, 466, 388, 387, 386, 385, 384, 398, 362, 382, 381, 380, 374, 373, 390, 249];
const RIGHT_IRIS: usize = 468;
const LEFT_IRIS: usize = 473;

/// An upright 8-bit RGB picture (`data` is `width * height * 3` bytes).
#[derive(Clone, Copy)]
pub struct Rgb<'a> {
    pub data: &'a [u8],
    pub width: usize,
    pub height: usize,
}

/// A face BlazeFace found, in picture pixels.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct FaceBox {
    pub cx: f32,
    pub cy: f32,
    pub w: f32,
    pub h: f32,
    /// The subject's right eye (left in the picture), then the left eye.
    pub eyes: [(f32, f32); 2],
    pub score: f32,
}

/// One eye, in picture pixels.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Eye {
    /// The iris: centre and radius.
    pub iris: (f32, f32),
    pub iris_r: f32,
    /// The eye opening (between the lids), 16 points round it.
    pub lids: [(f32, f32); 16],
}

/// The eyes of one face.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct FaceEyes {
    pub face: FaceBox,
    /// The subject's right eye (left in the picture), then the left eye.
    pub eyes: [Eye; 2],
}

/// The two networks, loaded from the app itself.
pub struct FaceLandmarker {
    detector: Net,
    landmarks: Net,
}

impl FaceLandmarker {
    pub fn new() -> Result<FaceLandmarker, String> {
        let load = |bytes: &[u8]| crate::graph::load(bytes).map_err(|e| e.to_string()).and_then(|g| Net::new(g).map_err(|e| e.to_string()));
        Ok(FaceLandmarker { detector: load(DETECTOR)?, landmarks: load(LANDMARKS)? })
    }

    /// Run both networks' convolutions on `accelerator` if it gives the CPU's outputs on a test picture (and is
    /// faster, with `require_faster`); otherwise they stay on the CPU. Returns why the device was not used.
    pub fn accelerate(&self, accelerator: Arc<dyn Accelerator>, require_faster: bool) -> Result<(), String> {
        let probe = |side: usize| Tensor::new(vec![1, 3, side, side], crate::yunet::probe_pixels(3 * side * side)).map_err(|e| e.to_string());
        self.landmarks.attach_checked(accelerator.clone(), &probe(LANDMARK_SIDE)?, ACCELERATOR_TOLERANCE, require_faster)?;
        // (the small detector may stay on the CPU: the landmarks are most of the work)
        let _ = self.detector.attach_checked(accelerator, &probe(DETECTOR_SIDE)?, ACCELERATOR_TOLERANCE, require_faster);
        Ok(())
    }

    /// Where the landmark network runs: the accelerator's device, or `None` for the CPU.
    pub fn device(&self) -> Option<String> {
        self.landmarks.accelerator().map(|a| a.device())
    }

    /// The faces in `img`: the whole picture, then (on a large one) overlapping squares of half its long edge, so
    /// small faces are found too.
    pub fn faces(&self, img: &Rgb) -> Result<Vec<FaceBox>, String> {
        check(img)?;
        let (w, h) = (img.width as f32, img.height as f32);
        let long = w.max(h);
        let mut squares = vec![(w / 2.0, h / 2.0, long)];
        if long >= 480.0 {
            let side = long / 2.0;
            for fy in [0.25f32, 0.5, 0.75] {
                for fx in [0.25f32, 0.5, 0.75] {
                    squares.push((fx * w, fy * h, side));
                }
            }
        }
        let mut found = Vec::new();
        for (cx, cy, side) in squares {
            found.extend(self.faces_in(img, cx, cy, side)?);
        }
        Ok(suppress(found))
    }

    /// The faces near `(x, y)` (picture pixels): squares of a quarter and an eighth of the long edge round it,
    /// then the whole picture; the faces whose box (grown by half) holds the point.
    pub fn faces_at(&self, img: &Rgb, x: f32, y: f32) -> Result<Vec<FaceBox>, String> {
        check(img)?;
        let long = img.width.max(img.height) as f32;
        let mut found = Vec::new();
        for side in [long / 8.0, long / 4.0, long / 2.0] {
            found.extend(self.faces_in(img, x, y, side)?);
        }
        found.extend(self.faces(img)?);
        let holds = |f: &FaceBox| (x - f.cx).abs() <= 0.75 * f.w && (y - f.cy).abs() <= 0.75 * f.h;
        Ok(suppress(found).into_iter().filter(holds).collect())
    }

    /// The square `side` centred on `(cx, cy)` through the detector.
    fn faces_in(&self, img: &Rgb, cx: f32, cy: f32, side: f32) -> Result<Vec<FaceBox>, String> {
        let input = warp(img, cx, cy, side, 0.0, DETECTOR_SIDE, |v| v / 127.5 - 1.0);
        let out = self.detector.run(Tensor::new(vec![1, 3, DETECTOR_SIDE, DETECTOR_SIDE], input).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
        let [c8, c16, r8, r16] = match out.as_slice() {
            [a, b, c, d] => [&a.1, &b.1, &c.1, &d.1],
            _ => return Err("the face detector gave unexpected outputs".into()),
        };
        let mut faces = Vec::new();
        for (cls, reg, grid, per) in [(c8, r8, 16usize, 2usize), (c16, r16, 8, 6)] {
            let cells = grid * grid;
            if cls.data.len() != per * cells || reg.data.len() != per * 16 * cells {
                return Err("the face detector's outputs have unexpected sizes".into());
            }
            for gy in 0..grid {
                for gx in 0..grid {
                    for a in 0..per {
                        let cell = gy * grid + gx;
                        let logit = cls.data[a * cells + cell].clamp(-100.0, 100.0);
                        let score = 1.0 / (1.0 + (-logit).exp());
                        if score < MIN_SCORE {
                            continue;
                        }
                        // NCHW: channel a·16 + k holds value k of anchor a
                        let r = |k: usize| reg.data[(a * 16 + k) * cells + cell] / DETECTOR_SIDE as f32;
                        let (ax, ay) = ((gx as f32 + 0.5) / grid as f32, (gy as f32 + 0.5) / grid as f32);
                        let to = |u: f32, v: f32| (cx + (u - 0.5) * side, cy + (v - 0.5) * side);
                        let (fx, fy) = to(r(0) + ax, r(1) + ay);
                        faces.push(FaceBox {
                            cx: fx,
                            cy: fy,
                            w: r(2) * side,
                            h: r(3) * side,
                            eyes: [to(r(4) + ax, r(5) + ay), to(r(6) + ax, r(7) + ay)],
                            score,
                        });
                    }
                }
            }
        }
        Ok(faces)
    }

    /// The eyes of `face`: the landmark network on the face turned upright (its eyes level), then once more on the
    /// region its own points give, as MediaPipe tracks a face. `None`: no face there after all.
    pub fn eyes(&self, img: &Rgb, face: &FaceBox) -> Result<Option<FaceEyes>, String> {
        let Some(p) = self.mesh(img, face)? else { return Ok(None) };
        let eye = |iris: usize, lids: &[usize; 16]| {
            let c = p[iris];
            let r = (1..5).map(|k| ((p[iris + k].0 - c.0).powi(2) + (p[iris + k].1 - c.1).powi(2)).sqrt()).sum::<f32>() / 4.0;
            Eye { iris: c, iris_r: r, lids: lids.map(|i| p[i]) }
        };
        Ok(Some(FaceEyes { face: *face, eyes: [eye(RIGHT_IRIS, &RIGHT_LIDS), eye(LEFT_IRIS, &LEFT_LIDS)] }))
    }

    /// The face's 478 points (picture pixels, MediaPipe's numbering: 1 the nose tip, 61 and 291 the mouth's
    /// corners, 468 and 473 the irises' centres), found as [`FaceLandmarker::eyes`] finds them. `None`: no face
    /// there after all.
    pub fn mesh(&self, img: &Rgb, face: &FaceBox) -> Result<Option<Vec<(f32, f32)>>, String> {
        check(img)?;
        let [(rx, ry), (lx, ly)] = face.eyes;
        let mut roi = (face.cx, face.cy, face.w.max(face.h) * 1.5, (ly - ry).atan2(lx - rx));
        let mut points = None;
        for _ in 0..2 {
            let Some(p) = self.points(img, roi)? else { break };
            // the next region: the points' extent, turned with the eyes
            let (er, el) = (p[33], p[263]);
            let rot = (el.1 - er.1).atan2(el.0 - er.0);
            let (c, s) = (rot.cos(), rot.sin());
            let (mut x0, mut y0, mut x1, mut y1) = (f32::MAX, f32::MAX, f32::MIN, f32::MIN);
            for &(x, y) in &p {
                let (u, v) = (c * x + s * y, -s * x + c * y);
                (x0, y0, x1, y1) = (x0.min(u), y0.min(v), x1.max(u), y1.max(v));
            }
            let (mu, mv) = ((x0 + x1) / 2.0, (y0 + y1) / 2.0);
            roi = (c * mu - s * mv, s * mu + c * mv, (x1 - x0).max(y1 - y0) * 1.5, rot);
            points = Some(p);
        }
        Ok(points)
    }

    /// The 478 points (picture pixels) in the square `(cx, cy, side)` turned by `rot`, or `None` when the
    /// network sees no face there.
    fn points(&self, img: &Rgb, (cx, cy, side, rot): (f32, f32, f32, f32)) -> Result<Option<Vec<(f32, f32)>>, String> {
        if !(side.is_finite() && side >= 4.0 && cx.is_finite() && cy.is_finite() && rot.is_finite()) {
            return Ok(None);
        }
        let input = warp(img, cx, cy, side, rot, LANDMARK_SIDE, |v| v / 255.0);
        let out = self.landmarks.run(Tensor::new(vec![1, 3, LANDMARK_SIDE, LANDMARK_SIDE], input).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
        let (Some(pts), Some(presence)) = (out.first(), out.get(1)) else { return Err("the landmark network gave unexpected outputs".into()) };
        let logit = presence.1.data.first().copied().unwrap_or(-100.0).clamp(-100.0, 100.0);
        if 1.0 / (1.0 + (-logit).exp()) < MIN_PRESENCE || pts.1.data.len() != 478 * 3 {
            return Ok(None);
        }
        let (c, s) = (rot.cos(), rot.sin());
        let k = side / LANDMARK_SIDE as f32;
        Ok(Some(
            pts.1
                .data
                .as_chunks::<3>()
                .0
                .iter()
                .map(|v| {
                    let (dx, dy) = ((v[0] - LANDMARK_SIDE as f32 / 2.0) * k, (v[1] - LANDMARK_SIDE as f32 / 2.0) * k);
                    (cx + c * dx - s * dy, cy + s * dx + c * dy)
                })
                .collect(),
        ))
    }
}

fn check(img: &Rgb) -> Result<(), String> {
    if img.width == 0 || img.height == 0 || img.width.checked_mul(img.height).and_then(|n| n.checked_mul(3)) != Some(img.data.len()) {
        return Err("the pixel data does not match the picture's size".into());
    }
    Ok(())
}

/// Highest scores first; a box mostly over a better one is the same face.
fn suppress(mut faces: Vec<FaceBox>) -> Vec<FaceBox> {
    faces.sort_by(|a, b| b.score.total_cmp(&a.score));
    let mut kept: Vec<FaceBox> = Vec::new();
    for f in faces {
        if !kept.iter().any(|k| iou(k, &f) > 0.3) {
            kept.push(f);
        }
    }
    kept
}

fn iou(a: &FaceBox, b: &FaceBox) -> f32 {
    let (ax0, ay0, ax1, ay1) = (a.cx - a.w / 2.0, a.cy - a.h / 2.0, a.cx + a.w / 2.0, a.cy + a.h / 2.0);
    let (bx0, by0, bx1, by1) = (b.cx - b.w / 2.0, b.cy - b.h / 2.0, b.cx + b.w / 2.0, b.cy + b.h / 2.0);
    let iw = (ax1.min(bx1) - ax0.max(bx0)).max(0.0);
    let ih = (ay1.min(by1) - ay0.max(by0)).max(0.0);
    let inter = iw * ih;
    let union = a.w * a.h + b.w * b.h - inter;
    if union > 0.0 { inter / union } else { 0.0 }
}

/// The square `side` centred on `(cx, cy)`, turned by `rot` (radians), resampled to `out × out` (bilinear,
/// black outside the picture), as a planar RGB tensor with `norm` applied to each 0–255 value.
fn warp(img: &Rgb, cx: f32, cy: f32, side: f32, rot: f32, out: usize, norm: impl Fn(f32) -> f32) -> Vec<f32> {
    let (w, h) = (img.width as isize, img.height as isize);
    let px = |x: isize, y: isize, ch: usize| -> f32 {
        if x < 0 || y < 0 || x >= w || y >= h { 0.0 } else { f32::from(img.data[(y as usize * img.width + x as usize) * 3 + ch]) }
    };
    let (c, s) = (rot.cos(), rot.sin());
    let plane = out * out;
    let mut t = vec![0.0f32; 3 * plane];
    for v in 0..out {
        for u in 0..out {
            let dx = ((u as f32 + 0.5) / out as f32 - 0.5) * side;
            let dy = ((v as f32 + 0.5) / out as f32 - 0.5) * side;
            let x = cx + c * dx - s * dy - 0.5;
            let y = cy + s * dx + c * dy - 0.5;
            let (x0, y0) = (x.floor(), y.floor());
            let (fx, fy) = (x - x0, y - y0);
            let (x0, y0) = (x0 as isize, y0 as isize);
            for ch in 0..3 {
                let a = px(x0, y0, ch) * (1.0 - fx) + px(x0 + 1, y0, ch) * fx;
                let b = px(x0, y0 + 1, ch) * (1.0 - fx) + px(x0 + 1, y0 + 1, ch) * fx;
                t[ch * plane + v * out + u] = norm(a * (1.0 - fy) + b * fy);
            }
        }
    }
    t
}

#[cfg(test)]
mod tests {
    use super::*;

    fn picture(side: usize) -> Vec<f32> {
        let mut t = vec![0.0; 3 * side * side];
        for k in 0..3 {
            for y in 0..side {
                for x in 0..side {
                    t[k * side * side + y * side + x] = 0.5 + 0.5 * (x as f32 * 0.05 * (k + 1) as f32 + y as f32 * 0.031 * (k + 2) as f32).sin();
                }
            }
        }
        t
    }

    fn fixture() -> serde_json::Value {
        serde_json::from_str(include_str!("../models/mediapipe/fixture.json")).unwrap_or_default()
    }

    /// The built-in networks give onnxruntime's outputs (recorded in `fixture.json`) on a fixed picture.
    #[test]
    fn the_built_in_networks_match_onnxruntime() {
        let m = FaceLandmarker::new().unwrap_or_else(|e| panic!("{e}"));
        let f = fixture();
        for (name, net, side) in [("landmarks", &m.landmarks, LANDMARK_SIDE), ("detector", &m.detector, DETECTOR_SIDE)] {
            let out = net.run(Tensor::new(vec![1, 3, side, side], picture(side)).unwrap_or_else(|e| panic!("{e}"))).unwrap_or_else(|e| panic!("{e}"));
            let want = f[name].as_array().cloned().unwrap_or_default();
            assert_eq!(out.len(), want.len(), "{name}");
            for ((_, got), want) in out.iter().zip(&want) {
                let want: Vec<f32> = want.as_array().into_iter().flatten().filter_map(|v| v.as_f64()).map(|v| v as f32).collect();
                let scale = want.iter().fold(1.0f32, |m, v| m.max(v.abs()));
                for (g, w) in got.data.iter().zip(&want) {
                    assert!((g - w).abs() <= 2e-3 * scale, "{name}: {g} against {w}");
                }
            }
        }
    }

    #[test]
    fn a_blank_picture_has_no_face() {
        let m = FaceLandmarker::new().unwrap_or_else(|e| panic!("{e}"));
        let data = vec![128u8; 300 * 200 * 3];
        let img = Rgb { data: &data, width: 300, height: 200 };
        assert!(m.faces(&img).unwrap_or_else(|e| panic!("{e}")).is_empty());
        assert!(m.faces(&Rgb { data: &data[1..], width: 300, height: 200 }).is_err());
    }
}
