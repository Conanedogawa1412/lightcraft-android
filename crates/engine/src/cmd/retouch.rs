//! The phone's Retouch tools on the active photo, built on the edit model's own pieces so they stay
//! non-destructive and render the same on the CPU and the GPU:
//!
//! - **red eye** (`redeye.update`): changes a correction `redeye.add` made (its place, zone, pupil
//!   size, darkening, pet eye);
//! - **selective** (`selective.add`, `selective.update`): a control point — a mask of a soft disc
//!   around the point intersected with the colours like the point's ([`Mask::role`] `selective`);
//! - **face** (`face.retouch`): from the eyes of each face (found on the phone), a skin mask (the
//!   face's ellipse, its skin colours, less the eyes) for smoothing and light, and an eyes mask;
//! - `retouch.state`: what the tools show (the red eyes, the masks they keep, the face amounts).

use lightcraft_develop::{LocalAdjustments, MAX_COLOR_RANGE_SAMPLES, Mask, MaskComponent, MaskOp, MaskShape, RedEye};
use lightcraft_geom::Point;
use serde_json::{Value, json};

use super::masks::{find, local_from, masks_edit};
use super::{CommandSpec, bad, bool_or, cmd, f64_or, has_active, ok, point, str_param};
use crate::{Result, Session};

/// The roles of the face masks.
pub const FACE_SKIN: &str = "face.skin";
pub const FACE_EYES: &str = "face.eyes";
/// The role of a control point's mask.
pub const SELECTIVE: &str = "selective";

/// Control point radius limits (fraction of the long edge).
const POINT_RADIUS: (f64, f64) = (0.01, 0.6);

/// The face amounts (0..100) as local adjustments, and back: smoothing softens texture and clarity,
/// light lifts exposure and shadows (skin mask); eyes lift exposure and whites, a little clarity and
/// colour (eyes mask).
fn skin_values(smooth: f64, light: f64) -> Value {
    let (s, l) = (smooth.clamp(0.0, 100.0), light.clamp(0.0, 100.0));
    json!({"texture": -0.7 * s, "clarity": -0.35 * s, "exposure": 0.006 * l, "shadows": 0.2 * l})
}

fn eye_values(eyes: f64) -> Value {
    let e = eyes.clamp(0.0, 100.0);
    json!({"exposure": 0.008 * e, "whites": 0.15 * e, "clarity": 0.25 * e, "saturation": 0.1 * e})
}

fn smooth_of(a: &LocalAdjustments) -> f64 {
    (-a.texture / 0.7).clamp(0.0, 100.0)
}

fn light_of(a: &LocalAdjustments) -> f64 {
    (a.exposure / 0.006).clamp(0.0, 100.0)
}

fn eyes_of(a: &LocalAdjustments) -> f64 {
    (a.exposure / 0.008).clamp(0.0, 100.0)
}

/// One face as the phone found it: its two eyes (normalized points of the photo).
struct Face {
    left: Point,
    right: Point,
}

/// A face's measures in long-edge units (`ow × oh` the photo's size): the eyes' middle, the unit
/// vectors along and down the face, and the eyes' distance.
struct FaceFrame {
    mid: Point,
    along: (f64, f64),
    down: (f64, f64),
    d: f64,
    angle: f64,
    sx: f64,
    sy: f64,
}

impl FaceFrame {
    fn of(f: &Face, ow: f64, oh: f64) -> Option<FaceFrame> {
        let l = ow.max(oh).max(1e-9);
        let (sx, sy) = (ow / l, oh / l);
        let (dx, dy) = ((f.right.x - f.left.x) * sx, (f.right.y - f.left.y) * sy);
        let d = (dx * dx + dy * dy).sqrt();
        if !(d.is_finite() && d > 1e-4) {
            return None;
        }
        let along = (dx / d, dy / d);
        Some(FaceFrame {
            mid: Point::new(0.5 * (f.left.x + f.right.x), 0.5 * (f.left.y + f.right.y)),
            along,
            // y runs down: a quarter turn clockwise of `along`
            down: (-along.1, along.0),
            d,
            angle: dy.atan2(dx).to_degrees(),
            sx,
            sy,
        })
    }

    /// The point `a` eye-distances along the face and `b` down it from the eyes' middle.
    fn at(&self, a: f64, b: f64) -> Point {
        let (ux, uy) = (self.along.0 * a + self.down.0 * b, self.along.1 * a + self.down.1 * b);
        Point::new(self.mid.x + ux * self.d / self.sx, self.mid.y + uy * self.d / self.sy)
    }
}

fn radial(center: Point, rx: f64, ry: f64, angle: f64, feather: f64) -> MaskShape {
    MaskShape::Radial { center, rx, ry, angle, feather, invert: false }
}

fn part(op: MaskOp, shape: MaskShape) -> MaskComponent {
    MaskComponent { name: None, op, invert: false, hidden: false, shape }
}

/// The colour a colour range takes at `p` on the active photo `id` (OkLab, as `mask.sampleColor`).
fn sample(s: &mut Session, id: crate::PhotoId, p: Point, hue_first: bool, c: &str) -> Result<[f64; 3]> {
    let src = s.source_now(id, crate::media::SourceLevel::Thumb).map_err(|e| bad(c, e))?;
    let info = s.source_info(id);
    let d = s.develop_of(id).unwrap_or_default();
    let req = lightcraft_pipeline::RenderRequest::fit(384, 384);
    lightcraft_pipeline::color_range_sample(&src, &info, &d, &req, p, hue_first).ok_or_else(|| bad(c, "the point is outside the photo"))
}

fn faces_param(p: &Value, c: &str) -> Result<Option<Vec<Face>>> {
    let Some(list) = p.get("faces") else {
        return Ok(None);
    };
    let list = list.as_array().ok_or_else(|| bad(c, "`faces` must be a list"))?;
    let mut out = Vec::new();
    for f in list.iter().take(16) {
        let eyes = f.get("eyes").and_then(Value::as_array).ok_or_else(|| bad(c, "a face needs `eyes`: [[x,y],[x,y]]"))?;
        let pt = |v: &Value| Some(Point::new(v.get(0)?.as_f64()?, v.get(1)?.as_f64()?));
        let (Some(a), Some(b)) = (eyes.first().and_then(pt), eyes.get(1).and_then(pt)) else {
            return Err(bad(c, "a face needs two eyes"));
        };
        if ![a.x, a.y, b.x, b.y].iter().all(|v| v.is_finite()) {
            return Err(bad(c, "an eye is not a point"));
        }
        let (left, right) = if a.x <= b.x { (a, b) } else { (b, a) };
        out.push(Face { left, right });
    }
    Ok(Some(out))
}

/// The skin and eyes masks' parts for `faces` (skin colours sampled with `sample`).
fn face_parts(faces: &[FaceFrame], skin: Vec<[f64; 3]>) -> (Vec<MaskComponent>, Vec<MaskComponent>) {
    let mut skin_parts = Vec::new();
    let mut eye_parts = Vec::new();
    for f in faces {
        skin_parts.push(part(MaskOp::Add, radial(f.at(0.0, 0.5), 1.05 * f.d, 1.45 * f.d, f.angle, 60.0)));
    }
    if !skin.is_empty() {
        skin_parts
            .push(part(MaskOp::Intersect, MaskShape::ColorRange { samples: skin, refine: 45.0, area: None, picked: Vec::new(), hue_first: true }));
    }
    for f in faces {
        for side in [-0.5, 0.5] {
            let eye = f.at(side, 0.0);
            skin_parts.push(part(MaskOp::Subtract, radial(eye, 0.36 * f.d, 0.26 * f.d, f.angle, 50.0)));
            eye_parts.push(part(MaskOp::Add, radial(eye, 0.3 * f.d, 0.22 * f.d, f.angle, 60.0)));
        }
    }
    (skin_parts, eye_parts)
}

/// The red eye corrections as `retouch.state` lists them.
fn eye_json(e: &RedEye) -> Value {
    json!({"center": [e.center.x, e.center.y], "rx": e.rx, "ry": e.ry, "pupilSize": e.pupil_size, "darken": e.darken, "pet": e.pet})
}

pub fn specs() -> Vec<CommandSpec> {
    vec![
        cmd!(
            "redeye.update",
            "Change Red Eye Correction",
            [],
            None,
            "{index, center?: [x,y], rx?, ry?, size?: both radii (fractions of the long edge), pupilSize?: 0..100, darken?: 0..100, pet?: bool}",
            has_active,
            |s, p| {
                let c = "redeye.update";
                let i = super::index_req(p, "index", c)?;
                let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
                let mut dd = (*s.develop_of(id).unwrap_or_default()).clone();
                let eye = dd.red_eye.get_mut(i).ok_or_else(|| bad(c, "no such eye"))?;
                if let Some(at) = point(p, "center").filter(|q| q.x.is_finite() && q.y.is_finite()) {
                    eye.center = Point::new(at.x.clamp(0.0, 1.0), at.y.clamp(0.0, 1.0));
                }
                if let Some(size) = p.get("size").and_then(Value::as_f64).filter(|v| v.is_finite()) {
                    // the zone keeps its shape
                    let k = eye.ry / eye.rx.max(1e-9);
                    eye.rx = size.clamp(1e-4, 0.5);
                    eye.ry = (size * k).clamp(1e-4, 0.5);
                }
                eye.rx = f64_or(p, "rx", eye.rx).clamp(1e-4, 0.5);
                eye.ry = f64_or(p, "ry", eye.ry).clamp(1e-4, 0.5);
                eye.pupil_size = f64_or(p, "pupilSize", eye.pupil_size).clamp(0.0, 100.0);
                eye.darken = f64_or(p, "darken", eye.darken).clamp(0.0, 100.0);
                eye.pet = bool_or(p, "pet", eye.pet);
                if !eye.pet {
                    eye.catchlight = None;
                }
                let label = if eye.pet { "Pet Eye" } else { "Red Eye" };
                s.set_develop(id, dd, label)?;
                ok()
            }
        ),
        cmd!(
            "selective.add",
            "Add Control Point",
            [],
            None,
            "{x, y: normalized point, radius?: fraction of the long edge (0.12), name?, values?: mask.adjust's} — a mask of a soft disc round the point, intersected with the colours like the point's → {id}",
            has_active,
            |s, p| {
                let c = "selective.add";
                let at = Point::new(super::f64_req(p, "x", c)?, super::f64_req(p, "y", c)?);
                if !(at.x.is_finite() && at.y.is_finite()) {
                    return Err(bad(c, "the point is not a number"));
                }
                let r = f64_or(p, "radius", 0.12).clamp(POINT_RADIUS.0, POINT_RADIUS.1);
                let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
                let lab = sample(s, id, at, false, c)?;
                let adjust = match p.get("values") {
                    Some(v) => local_from(v, c)?,
                    None => LocalAdjustments::default(),
                };
                let next = s.develop_of(id).map(|d| d.next_mask_id()).unwrap_or(1);
                let name = str_param(p, "name").map(str::to_string).unwrap_or_else(|| format!("Point {next}"));
                masks_edit(s, c, "Add Control Point", |masks, active| {
                    masks.push(Mask {
                        id: next,
                        name,
                        components: vec![
                            part(MaskOp::Add, radial(at, r, r, 0.0, 100.0)),
                            part(
                                MaskOp::Intersect,
                                MaskShape::ColorRange { samples: vec![lab], refine: 50.0, area: None, picked: vec![at], hue_first: false },
                            ),
                        ],
                        adjust,
                        role: Some(SELECTIVE.into()),
                        ..Default::default()
                    });
                    *active = Some(next);
                    Ok(())
                })?;
                Ok(json!({"id": next}))
            }
        ),
        cmd!(
            "selective.update",
            "Change Control Point",
            [],
            None,
            "{id, x?, y?: its new place (its colours sampled again there), radius?}",
            has_active,
            |s, p| {
                let c = "selective.update";
                let mid = super::masks::mask_id(p, None, c)?;
                let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
                let moved = match (p.get("x").and_then(Value::as_f64), p.get("y").and_then(Value::as_f64)) {
                    (Some(x), Some(y)) if x.is_finite() && y.is_finite() => Some(Point::new(x, y)),
                    _ => None,
                };
                let lab = match moved {
                    Some(at) => Some(sample(s, id, at, false, c)?),
                    None => None,
                };
                let radius = p.get("radius").and_then(Value::as_f64).filter(|v| v.is_finite()).map(|v| v.clamp(POINT_RADIUS.0, POINT_RADIUS.1));
                masks_edit(s, c, "Edit Control Point", |masks, active| {
                    let i = find(masks, mid, c)?;
                    if masks[i].role.as_deref() != Some(SELECTIVE) {
                        return Err(bad(c, format!("mask {mid} is not a control point")));
                    }
                    for comp in &mut masks[i].components {
                        match &mut comp.shape {
                            MaskShape::Radial { center, rx, ry, .. } => {
                                if let Some(at) = moved {
                                    *center = at;
                                }
                                if let Some(r) = radius {
                                    (*rx, *ry) = (r, r);
                                }
                            }
                            MaskShape::ColorRange { samples, picked, area, .. } => {
                                if let (Some(at), Some(lab)) = (moved, lab) {
                                    *samples = vec![lab];
                                    *picked = vec![at];
                                    *area = None;
                                }
                            }
                            _ => {}
                        }
                    }
                    *active = Some(mid);
                    Ok(())
                })
            }
        ),
        cmd!(
            "face.retouch",
            "Retouch Faces",
            [],
            None,
            "{faces?: [{eyes: [[x,y],[x,y]] normalized}] (the faces' masks made again for them), smooth?, light?, eyes?: 0..100, skinName?, eyesName?} — keeps a skin mask (role face.skin: the faces' ellipses, their skin colours, less the eyes) and an eyes mask (face.eyes)",
            has_active,
            |s, p| {
                let c = "face.retouch";
                let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
                let faces = faces_param(p, c)?;
                let (ow, oh) = {
                    let photo = s.catalog.photo(id).ok_or_else(|| bad(c, "no active photo"))?;
                    let d = s.develop_of(id).unwrap_or_default();
                    let (w, h) = (photo.width.max(1) as f64, photo.height.max(1) as f64);
                    if d.orientation.swaps_axes() { (h, w) } else { (w, h) }
                };
                let frames: Option<Vec<FaceFrame>> = faces.as_ref().map(|f| f.iter().filter_map(|f| FaceFrame::of(f, ow, oh)).collect());
                // the skin's colours: each cheek and the nose
                let mut skin = Vec::new();
                if let Some(frames) = &frames {
                    for f in frames {
                        for (a, b) in [(-0.55, 0.65), (0.55, 0.65), (0.0, 0.55)] {
                            if skin.len() < MAX_COLOR_RANGE_SAMPLES
                                && let Ok(lab) = sample(s, id, f.at(a, b), true, c)
                            {
                                skin.push(lab);
                            }
                        }
                    }
                }
                let amounts = |k: &str| p.get(k).and_then(Value::as_f64).filter(|v| v.is_finite());
                let (smooth, light, eyes) = (amounts("smooth"), amounts("light"), amounts("eyes"));
                let skin_name = str_param(p, "skinName").unwrap_or("Skin").to_string();
                let eyes_name = str_param(p, "eyesName").unwrap_or("Eyes").to_string();
                let parts = frames.as_ref().map(|f| face_parts(f, skin));
                let d = s.develop_of(id).unwrap_or_default();
                let mut next = d.next_mask_id();
                let out = masks_edit(s, c, "Retouch Faces", |masks, active| {
                    let have = |masks: &[Mask], role: &str| masks.iter().position(|m| m.role.as_deref() == Some(role));
                    if let Some((skin_parts, eye_parts)) = parts {
                        for (role, name, comps) in [(FACE_SKIN, &skin_name, skin_parts), (FACE_EYES, &eyes_name, eye_parts)] {
                            match (have(masks, role), comps.is_empty()) {
                                (Some(i), true) => {
                                    masks.remove(i);
                                }
                                (Some(i), false) => masks[i].components = comps,
                                (None, true) => {}
                                (None, false) => {
                                    // a new face's masks start from a gentle retouch
                                    let values = if role == FACE_SKIN { skin_values(35.0, 15.0) } else { eye_values(25.0) };
                                    masks.push(Mask {
                                        id: next,
                                        name: name.clone(),
                                        components: comps,
                                        adjust: local_from(&values, c)?,
                                        role: Some(role.into()),
                                        ..Default::default()
                                    });
                                    next += 1;
                                }
                            }
                        }
                    }
                    if smooth.is_some() || light.is_some() {
                        let i = have(masks, FACE_SKIN).ok_or_else(|| bad(c, "no face yet (give `faces`)"))?;
                        let a = masks[i].adjust;
                        let v = skin_values(smooth.unwrap_or_else(|| smooth_of(&a)), light.unwrap_or_else(|| light_of(&a)));
                        let mut cur = serde_json::to_value(a).unwrap_or_default();
                        lightcraft_develop::presets::deep_merge(&mut cur, &v);
                        masks[i].adjust = super::masks::clamp_local(serde_json::from_value(cur).map_err(|e| bad(c, e.to_string()))?);
                    }
                    if let Some(e) = eyes {
                        let i = have(masks, FACE_EYES).ok_or_else(|| bad(c, "no face yet (give `faces`)"))?;
                        let mut cur = serde_json::to_value(masks[i].adjust).unwrap_or_default();
                        lightcraft_develop::presets::deep_merge(&mut cur, &eye_values(e));
                        masks[i].adjust = super::masks::clamp_local(serde_json::from_value(cur).map_err(|e| bad(c, e.to_string()))?);
                    }
                    // the tools keep their own masks: Masking's edited mask stays as it was
                    let _ = active;
                    Ok(())
                })?;
                Ok(out)
            }
        ),
        cmd!(query "retouch.state", "Retouch State", [], None, "{} → {redEyes: [{center, rx, ry, pupilSize, darken, pet}], masks: [{id, role, name, center?, radius?, adjust}], face: {smooth, light, eyes} | null}", has_active, |s, _p| {
            let c = "retouch.state";
            let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
            let d = s.develop_of(id).unwrap_or_default();
            let masks: Vec<Value> = d
                .masks
                .iter()
                .filter_map(|m| {
                    let role = m.role.as_deref()?;
                    let mut o = json!({"id": m.id, "role": role, "name": m.name, "adjust": serde_json::to_value(m.adjust).unwrap_or_default()});
                    if let Some(MaskShape::Radial { center, rx, .. }) = m.components.first().map(|x| &x.shape) {
                        o["center"] = json!([center.x, center.y]);
                        o["radius"] = json!(rx);
                    }
                    Some(o)
                })
                .collect();
            let skin = d.masks.iter().find(|m| m.role.as_deref() == Some(FACE_SKIN));
            let eyes = d.masks.iter().find(|m| m.role.as_deref() == Some(FACE_EYES));
            let face = skin.map(|m| {
                json!({"smooth": smooth_of(&m.adjust), "light": light_of(&m.adjust), "eyes": eyes.map(|e| eyes_of(&e.adjust)).unwrap_or(0.0)})
            });
            Ok(json!({"redEyes": d.red_eye.iter().map(eye_json).collect::<Vec<_>>(), "masks": masks, "face": face}))
        }),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn face_amounts_round_trip() {
        let a = local_from(&skin_values(40.0, 25.0), "t").unwrap();
        assert!((smooth_of(&a) - 40.0).abs() < 1e-9);
        assert!((light_of(&a) - 25.0).abs() < 1e-9);
        let e = local_from(&eye_values(60.0), "t").unwrap();
        assert!((eyes_of(&e) - 60.0).abs() < 1e-9);
    }

    #[test]
    fn face_frame_runs_down_the_face() {
        // level eyes on a landscape photo: the face's middle is below them
        let f = FaceFrame::of(&Face { left: Point::new(0.4, 0.4), right: Point::new(0.5, 0.4) }, 3000.0, 2000.0).unwrap();
        let chin = f.at(0.0, 1.0);
        assert!((chin.x - 0.45).abs() < 1e-9);
        assert!(chin.y > 0.4);
        assert!(f.angle.abs() < 1e-9);
        // the eye distance in long-edge units
        assert!((f.d - 0.1).abs() < 1e-9);
    }
}
