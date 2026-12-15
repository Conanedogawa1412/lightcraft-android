//! Red eye with the built-in face landmarks (MediaPipe Face Landmarker, `lightcraft_faces::mediapipe`): every eye
//! of every face corrected in one go (`redeye.auto`), or the eye touched (`redeye.at`), falling back to the
//! roundest red spot round the touch (a face in profile, an animal) and to a pet's glow.
//!
//! The photo is looked at upright and uncropped, with its default settings. The irises' centres and radii and
//! the lids' outlines only bound where the red pupil is searched: they are dropped once each pupil's outline is
//! found. Only that outline (`RedEye::pupil`) goes into the settings; nothing here logs, caches or writes the
//! face's points, and nothing about them reaches the exported file.

use std::sync::{Arc, Mutex, OnceLock, PoisonError};

use lightcraft_develop::{DevelopSettings, MAX_RED_EYES, RED_EYE_CONTOUR, RedEye};
use lightcraft_faces::mediapipe::{FaceLandmarker, Rgb};
use lightcraft_geom::Point;
use lightcraft_pipeline::redeye::{FoundPupil, PupilRegion, find_glow, find_pupil};
use serde_json::{Value, json};
use web_time::Instant;

use super::{CommandSpec, bad, cmd, f64_or, has_active, point};
use crate::{Result, Session};

/// The longest side the photo is looked at (pixels): enough for the pupils of a group photo.
const EYE_EDGE: usize = 3072;

static LANDMARKER: OnceLock<std::result::Result<Arc<FaceLandmarker>, String>> = OnceLock::new();
/// Where the landmarks run, for the render timings ("GPU …", or "CPU (why)").
static CHIP: Mutex<Option<String>> = Mutex::new(None);

/// The built-in networks, loaded once; the GPU is offered to them in the background (it takes them if it gives
/// the CPU's results, faster).
fn landmarker() -> std::result::Result<Arc<FaceLandmarker>, String> {
    LANDMARKER
        .get_or_init(|| {
            let m = Arc::new(FaceLandmarker::new()?);
            set_chip("CPU (checking the GPU)".into());
            #[cfg(not(target_arch = "wasm32"))]
            {
                let gpu = m.clone();
                let spawned = std::thread::Builder::new().name("redeye-gpu".into()).spawn(move || {
                    let chip = match lightcraft_gpu::faces::accelerator() {
                        Err(why) => format!("CPU ({why})"),
                        Ok(acc) => match gpu.accelerate(acc, true) {
                            Ok(()) => format!("GPU {}", gpu.device().unwrap_or_default()),
                            Err(why) => format!("CPU ({why})"),
                        },
                    };
                    set_chip(chip);
                });
                if spawned.is_err() {
                    set_chip("CPU (no thread for the GPU check)".into());
                }
            }
            #[cfg(target_arch = "wasm32")]
            set_chip("CPU".into());
            Ok(m)
        })
        .clone()
}

fn set_chip(chip: String) {
    *CHIP.lock().unwrap_or_else(PoisonError::into_inner) = Some(chip);
}

/// Which chip runs the face landmarks, for the render timings (`None`: not loaded yet).
pub fn ai_chip() -> Option<String> {
    CHIP.lock().unwrap_or_else(PoisonError::into_inner).clone()
}

/// The photo as the eyes are searched on: upright (as the user turned it), uncropped, default settings, 8-bit
/// RGB, its long side at most [`EYE_EDGE`]. Kept for the last photo only (pixels, never points).
type Picture = Arc<(Vec<u8>, usize, usize)>;
static PICTURE: Mutex<Option<(lightcraft_catalog::PhotoId, String, Picture)>> = Mutex::new(None);

fn picture(s: &mut Session, id: lightcraft_catalog::PhotoId) -> std::result::Result<Picture, String> {
    let orientation = s.develop_of(id).map(|d| d.orientation).unwrap_or_default();
    let key = format!("{orientation:?}");
    if let Some((pid, k, pic)) = PICTURE.lock().unwrap_or_else(PoisonError::into_inner).as_ref()
        && *pid == id
        && *k == key
    {
        return Ok(pic.clone());
    }
    let settings = DevelopSettings { orientation, ..DevelopSettings::default() };
    let job = s.preview_job(id, EYE_EDGE, EYE_EDGE, false, &settings).ok_or("no such photo")?;
    let image = job.run().rendered?.image;
    let rgb: Vec<u8> = image.data.iter().flat_map(|px| [px[0], px[1], px[2]]).collect();
    let pic = Arc::new((rgb, image.width, image.height));
    *PICTURE.lock().unwrap_or_else(PoisonError::into_inner) = Some((id, key, pic.clone()));
    Ok(pic)
}

/// A correction for `p` (picture pixels) in a `w × h` picture: centred on the pupil, its outline as fractions of the
/// long edge, the ring the tool shows round the iris (`ring`, pixels).
fn eye_of(p: &FoundPupil, ring: f32, w: usize, h: usize, darken: f64) -> RedEye {
    let long = w.max(h) as f32;
    let radii: [f32; RED_EYE_CONTOUR] = p.radii.map(|r| r / long);
    let r = f64::from(ring.max(p.radii.iter().copied().fold(0.0, f32::max)) / long);
    RedEye {
        center: Point::new(f64::from(p.cx) / w as f64, f64::from(p.cy) / h as f64),
        rx: r.clamp(1e-4, 0.5),
        ry: r.clamp(1e-4, 0.5),
        darken,
        pupil: Some(radii),
        ..RedEye::default()
    }
}

/// `eyes` added to photo `id`, replacing the corrections already on those eyes (within the new pupil's ring).
fn add_eyes(s: &mut Session, id: lightcraft_catalog::PhotoId, eyes: &[RedEye], (w, h): (usize, usize), label: &str) -> Result<Vec<usize>> {
    let mut dd = (*s.develop_of(id).unwrap_or_default()).clone();
    let (w, h) = (w.max(1) as f64, h.max(1) as f64);
    let long = w.max(h);
    let near = |a: &RedEye, b: &RedEye| {
        let (dx, dy) = ((a.center.x - b.center.x) * w / long, (a.center.y - b.center.y) * h / long);
        (dx * dx + dy * dy).sqrt() < a.rx.max(b.rx).max(0.004) * 1.5
    };
    dd.red_eye.retain(|old| !eyes.iter().any(|e| near(e, old)));
    let mut added = Vec::new();
    for e in eyes {
        if dd.red_eye.len() >= MAX_RED_EYES {
            break;
        }
        dd.red_eye.push(*e);
        added.push(dd.red_eye.len() - 1);
    }
    s.set_develop(id, dd, label)?;
    Ok(added)
}

fn ms(t: Instant) -> f64 {
    t.elapsed().as_secs_f64() * 1000.0
}

/// `redeye.auto`: every eye of every face found.
fn auto(s: &mut Session, p: &Value) -> Result<Value> {
    const C: &str = "redeye.auto";
    let id = s.active().ok_or_else(|| bad(C, "no active photo"))?;
    let darken = f64_or(p, "darken", 60.0).clamp(0.0, 100.0);
    let m = landmarker().map_err(|e| bad(C, e))?;
    let t0 = Instant::now();
    let pic = picture(s, id).map_err(|e| bad(C, e))?;
    let (rgb, w, h) = (&pic.0, pic.1, pic.2);
    let img = Rgb { data: rgb, width: w, height: h };
    let render_ms = ms(t0);
    let t1 = Instant::now();
    let faces = m.faces(&img).map_err(|e| bad(C, e))?;
    let detect_ms = ms(t1);
    let t2 = Instant::now();
    let mut found = Vec::new();
    let mut eyes_seen = 0;
    for f in &faces {
        let Some(fe) = m.eyes(&img, f).map_err(|e| bad(C, e))? else { continue };
        for eye in &fe.eyes {
            eyes_seen += 1;
            let region = PupilRegion::Iris { cx: eye.iris.0, cy: eye.iris.1, r: eye.iris_r, lids: &eye.lids };
            if let Some(pupil) = find_pupil(rgb, w, h, region) {
                found.push(eye_of(&pupil, eye.iris_r, w, h, darken));
            }
        }
    }
    let landmarks_ms = ms(t2);
    let added = if found.is_empty() { Vec::new() } else { add_eyes(s, id, &found, (w, h), "Red Eye")? };
    Ok(json!({
        "faces": faces.len(),
        "eyes": eyes_seen,
        "corrected": added.len(),
        "ms": {"picture": render_ms, "faces": detect_ms, "landmarks": landmarks_ms, "total": ms(t0)},
        "chip": ai_chip(),
    }))
}

/// `redeye.at`: the eye at a point touched (normalized, upright and uncropped).
fn at(s: &mut Session, p: &Value) -> Result<Value> {
    const C: &str = "redeye.at";
    let id = s.active().ok_or_else(|| bad(C, "no active photo"))?;
    let at = point(p, "point").ok_or_else(|| bad(C, "missing point"))?;
    let darken = f64_or(p, "darken", 60.0).clamp(0.0, 100.0);
    let m = landmarker().map_err(|e| bad(C, e))?;
    let t0 = Instant::now();
    let pic = picture(s, id).map_err(|e| bad(C, e))?;
    let (rgb, w, h) = (&pic.0, pic.1, pic.2);
    let img = Rgb { data: rgb, width: w, height: h };
    let (x, y) = ((at.x * w as f64) as f32, (at.y * h as f64) as f32);
    let long = w.max(h) as f32;
    // a face there: its eye nearest the touch
    let mut kind = "none";
    let mut eye = None;
    for f in m.faces_at(&img, x, y).map_err(|e| bad(C, e))? {
        let Some(fe) = m.eyes(&img, &f).map_err(|e| bad(C, e))? else { continue };
        let dist = |e: &lightcraft_faces::mediapipe::Eye| ((e.iris.0 - x).powi(2) + (e.iris.1 - y).powi(2)).sqrt();
        let Some(near) = fe.eyes.iter().min_by(|a, b| dist(a).total_cmp(&dist(b))) else { continue };
        if dist(near) > (4.0 * near.iris_r).max(0.02 * long) {
            continue;
        }
        let region = PupilRegion::Iris { cx: near.iris.0, cy: near.iris.1, r: near.iris_r, lids: &near.lids };
        eye = find_pupil(rgb, w, h, region).map(|pp| eye_of(&pp, near.iris_r, w, h, darken));
        kind = if eye.is_some() { "face" } else { "noRed" };
        break;
    }
    // no face (a profile, an animal): the roundest red spot round the touch, then a pet's glow
    if eye.is_none() {
        let reach = 0.03 * long;
        if let Some(pp) = find_pupil(rgb, w, h, PupilRegion::Around { cx: x, cy: y, r: reach }) {
            eye = Some(eye_of(&pp, pp.radii.iter().copied().fold(0.0, f32::max) * 1.3, w, h, darken));
            kind = "spot";
        } else if let Some((gx, gy, gr)) = find_glow(rgb, w, h, x, y, reach) {
            let r = f64::from(gr * 1.3 / long);
            eye = Some(RedEye {
                center: Point::new(f64::from(gx) / w as f64, f64::from(gy) / h as f64),
                rx: r.clamp(1e-4, 0.5),
                ry: r.clamp(1e-4, 0.5),
                darken,
                pet: true,
                ..RedEye::default()
            });
            kind = "pet";
        }
    }
    let index = match eye {
        Some(e) => add_eyes(s, id, &[e], (w, h), if e.pet { "Pet Eye" } else { "Red Eye" })?.first().copied(),
        None => None,
    };
    Ok(json!({"kind": kind, "index": index, "ms": ms(t0), "chip": ai_chip()}))
}

pub fn specs() -> Vec<CommandSpec> {
    vec![
        cmd!(
            "redeye.auto",
            "Fix All Red Eyes",
            [],
            None,
            "{darken?: 0..100} — finds every face and eye (built-in face landmarks) and corrects the red pupils; returns {faces, eyes, corrected, ms, chip}",
            has_active,
            auto
        ),
        cmd!(
            "redeye.at",
            "Fix Red Eye Here",
            [],
            None,
            "{point: [x,y] normalized (upright, uncropped), darken?: 0..100} — the eye touched (or the roundest red spot, or a pet's glow, there); returns {kind: face|spot|pet|noRed|none, index, ms, chip}",
            has_active,
            at
        ),
    ]
}
