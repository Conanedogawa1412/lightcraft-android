//! Red eye with the built-in face landmarks (MediaPipe Face Landmarker, `lightcraft_faces::mediapipe`): every eye
//! of every face corrected in one go (`redeye.auto`), or the eye touched (`redeye.at`), falling back to the
//! roundest red spot round the touch (a face in profile, an animal) and to a pet's glow.
//!
//! The photo is looked at upright and uncropped, with its default settings. The irises' centres and radii and
//! the lids' outlines only bound where the red pupil is searched: they are dropped once each pupil's outline is
//! found. Only that outline (`RedEye::pupil`) goes into the settings; nothing here logs or writes the face's
//! points, and nothing about them reaches the exported file. The faces found on the open photo are kept in memory
//! only ([`FACES`], the last photo's, never on disk), so the networks run once per photo: in the background as
//! soon as it opens ([`prepare_faces`]), then for each tool that looks at faces.

use std::sync::{Arc, Mutex, OnceLock, PoisonError};

use lightcraft_develop::{DevelopSettings, MAX_RED_EYES, RED_EYE_CONTOUR, RedEye};
use lightcraft_faces::mediapipe::{FaceBox, FaceEyes, FaceLandmarker, Rgb};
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

/// What the picture of photo `id` depends on (its orientation).
fn picture_key(s: &Session, id: lightcraft_catalog::PhotoId) -> String {
    format!("{:?}", s.develop_of(id).map(|d| d.orientation).unwrap_or_default())
}

fn cached_picture(id: lightcraft_catalog::PhotoId, key: &str) -> Option<Picture> {
    PICTURE.lock().unwrap_or_else(PoisonError::into_inner).as_ref().filter(|(pid, k, _)| *pid == id && k == key).map(|(_, _, pic)| pic.clone())
}

/// The render of photo `id`'s picture, prepared on the session (run it with [`keep_picture`]).
fn picture_job(s: &mut Session, id: lightcraft_catalog::PhotoId) -> std::result::Result<crate::media::RenderJob, String> {
    let orientation = s.develop_of(id).map(|d| d.orientation).unwrap_or_default();
    let settings = DevelopSettings { orientation, ..DevelopSettings::default() };
    s.preview_job(id, EYE_EDGE, EYE_EDGE, false, &settings).ok_or_else(|| "no such photo".into())
}

fn keep_picture(id: lightcraft_catalog::PhotoId, key: String, job: crate::media::RenderJob) -> std::result::Result<Picture, String> {
    let image = job.run().rendered?.image;
    let rgb: Vec<u8> = image.data.iter().flat_map(|px| [px[0], px[1], px[2]]).collect();
    let pic = Arc::new((rgb, image.width, image.height));
    *PICTURE.lock().unwrap_or_else(PoisonError::into_inner) = Some((id, key, pic.clone()));
    Ok(pic)
}

fn picture(s: &mut Session, id: lightcraft_catalog::PhotoId) -> std::result::Result<Picture, String> {
    let key = picture_key(s, id);
    if let Some(pic) = cached_picture(id, &key) {
        return Ok(pic);
    }
    let job = picture_job(s, id)?;
    keep_picture(id, key, job)
}

/// The faces found on a picture, each with its eyes (`None`: the landmarks didn't place them).
type Detected = Arc<Vec<(FaceBox, Option<FaceEyes>)>>;
/// The faces of the last photo's picture: in memory only (never written, logged or exported), so the networks run
/// once per photo.
static FACES: Mutex<Option<(lightcraft_catalog::PhotoId, String, Detected)>> = Mutex::new(None);

fn cached_faces(id: lightcraft_catalog::PhotoId, key: &str) -> Option<Detected> {
    FACES.lock().unwrap_or_else(PoisonError::into_inner).as_ref().filter(|(pid, k, _)| *pid == id && k == key).map(|(_, _, f)| f.clone())
}

/// The faces and eyes of photo `id`'s picture `img` (key `key`): found once, then from memory.
fn detected(m: &FaceLandmarker, id: lightcraft_catalog::PhotoId, key: &str, img: &Rgb) -> std::result::Result<Detected, String> {
    if let Some(f) = cached_faces(id, key) {
        return Ok(f);
    }
    let mut found = Vec::new();
    for f in m.faces(img)? {
        let eyes = m.eyes(img, &f)?;
        found.push((f, eyes));
    }
    let found = Arc::new(found);
    *FACES.lock().unwrap_or_else(PoisonError::into_inner) = Some((id, key.to_owned(), found.clone()));
    Ok(found)
}

/// The faces of the active photo found ahead, in the background, as soon as it opens: the picture's render is
/// prepared on the session (quick), the rest is the work returned, to run without it. `None`: nothing to do (found
/// already, or no photo).
pub fn prepare_faces(s: &mut Session) -> Option<impl FnOnce() + Send + use<>> {
    let id = s.active()?;
    let key = picture_key(s, id);
    if cached_faces(id, &key).is_some() {
        return None;
    }
    let pic = cached_picture(id, &key);
    let job = if pic.is_none() { Some(picture_job(s, id).ok()?) } else { None };
    Some(move || {
        let pic = match (pic, job) {
            (Some(p), _) => p,
            (None, Some(job)) => match keep_picture(id, key.clone(), job) {
                Ok(p) => p,
                Err(_) => return,
            },
            (None, None) => return,
        };
        let Ok(m) = landmarker() else { return };
        let img = Rgb { data: &pic.0, width: pic.1, height: pic.2 };
        let _ = detected(&m, id, &key, &img);
    })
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
    let key = picture_key(s, id);
    let pic = picture(s, id).map_err(|e| bad(C, e))?;
    let (rgb, w, h) = (&pic.0, pic.1, pic.2);
    let img = Rgb { data: rgb, width: w, height: h };
    let render_ms = ms(t0);
    let t1 = Instant::now();
    // (found ahead as the photo opened, most often)
    let faces = detected(&m, id, &key, &img).map_err(|e| bad(C, e))?;
    let detect_ms = ms(t1);
    let t2 = Instant::now();
    let mut found = Vec::new();
    let mut eyes_seen = 0;
    for (_, fe) in faces.iter() {
        let Some(fe) = fe else { continue };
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

/// The faces of an 8-bit RGB picture by the built-in networks, as the blemish search takes them: box and the five
/// points a YuNet detector gives (fractions of the picture). Nothing is kept once the caller is done.
pub(crate) fn blemish_faces(rgb: &[u8], w: usize, h: usize) -> std::result::Result<Vec<lightcraft_pipeline::blemish::FaceBox>, String> {
    let m = landmarker()?;
    let img = Rgb { data: rgb, width: w, height: h };
    let (fw, fh) = (w.max(1) as f64, h.max(1) as f64);
    let mut out = Vec::new();
    for f in m.faces(&img)? {
        let Some(p) = m.mesh(&img, &f)? else { continue };
        let (mut x0, mut y0, mut x1, mut y1) = (f32::MAX, f32::MAX, f32::MIN, f32::MIN);
        for &(x, y) in &p {
            (x0, y0, x1, y1) = (x0.min(x), y0.min(y), x1.max(x), y1.max(y));
        }
        let at = |i: usize| (f64::from(p[i].0) / fw, f64::from(p[i].1) / fh);
        out.push(lightcraft_pipeline::blemish::FaceBox {
            x0: f64::from(x0) / fw,
            y0: f64::from(y0) / fh,
            x1: f64::from(x1) / fw,
            y1: f64::from(y1) / fh,
            landmarks: [at(468), at(473), at(1), at(61), at(291)],
        });
    }
    Ok(out)
}

/// `faces.find`: the faces of the active photo (upright, uncropped): each one's box and eyes' centres, for the
/// face tool to place its masks. Returned to the caller only.
fn find_faces(s: &mut Session, _: &Value) -> Result<Value> {
    const C: &str = "faces.find";
    let id = s.active().ok_or_else(|| bad(C, "no active photo"))?;
    let m = landmarker().map_err(|e| bad(C, e))?;
    let t0 = Instant::now();
    let key = picture_key(s, id);
    let pic = picture(s, id).map_err(|e| bad(C, e))?;
    let (rgb, w, h) = (&pic.0, pic.1, pic.2);
    let img = Rgb { data: rgb, width: w, height: h };
    let (fw, fh) = (w.max(1) as f64, h.max(1) as f64);
    let mut faces = Vec::new();
    for (f, fe) in detected(&m, id, &key, &img).map_err(|e| bad(C, e))?.iter() {
        let eyes = match fe {
            Some(fe) => [fe.eyes[0].iris, fe.eyes[1].iris],
            None => f.eyes,
        };
        let n = |(x, y): (f32, f32)| json!([f64::from(x) / fw, f64::from(y) / fh]);
        faces.push(json!({
            "box": [f64::from(f.cx - f.w / 2.0) / fw, f64::from(f.cy - f.h / 2.0) / fh, f64::from(f.cx + f.w / 2.0) / fw, f64::from(f.cy + f.h / 2.0) / fh],
            "eyes": [n(eyes[0]), n(eyes[1])],
        }));
    }
    Ok(json!({"faces": faces, "ms": ms(t0), "chip": ai_chip()}))
}

pub fn specs() -> Vec<CommandSpec> {
    vec![
        cmd!(
            query "faces.find",
            "Find Faces",
            [],
            None,
            "{} — the faces of the active photo by the built-in face landmarks, upright and uncropped (0..1): {faces: [{box: [x0, y0, x1, y1], eyes: [[x, y] (the subject's right eye), [x, y]]}], ms, chip}; found once per photo, kept in memory only",
            has_active,
            find_faces
        ),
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
