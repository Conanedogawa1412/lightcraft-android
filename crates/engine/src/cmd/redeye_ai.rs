//! Red eye by the reference method (`lightcraft_pipeline::redeye_ref`, the port of `redeye_reference.py`): every
//! red pupil of the photo in one go (`redeye.auto`), a tap that searches round a point or turns an eye's
//! correction off and on (`redeye.at`, `redeye.toggle`), the sliders of all eyes (`redeye.adjust`), and what was
//! found shown (`redeye.diagnose`, the diagnostic view).
//!
//! The masks are found once on the photo at full resolution, upright and uncropped, as decoded ([`full_picture`]);
//! the colour under them is replaced at the very end of every render. The built-in face landmarks (MediaPipe Face
//! Landmarker, `lightcraft_faces::mediapipe`) are only an extra check: when they place eyes, "Auto" keeps only the
//! pupils in one. Only the masks go into the settings; nothing here logs or writes a face's points, and nothing
//! about them reaches the exported file (`redeye.diagnose` hands the iris circles to the screen, in memory). The
//! faces found are kept in memory only ([`FACES`], the last picture's, never on disk), so the networks run once per
//! picture: in the background as soon as the photo opens ([`prepare_faces`]), then for each tool that looks at
//! faces.

use std::sync::{Arc, Mutex, OnceLock, PoisonError};

use lightcraft_develop::{AlphaMask, Creative, Crop, DevelopSettings, LensBlur, MAX_RED_EYES, RedEye};
use lightcraft_faces::mediapipe::{FaceBox, FaceEyes, FaceLandmarker, Rgb};
use lightcraft_geom::Point;
use lightcraft_pipeline::redeye::{grid_of, grid_outline, pupil_scale};
use lightcraft_pipeline::redeye_ref::{Candidate, Pupil, Rgb8, Tests, best_candidates, candidates, pupil_alpha, recolor, redness};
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

/// The photo as the eyes are searched on: the finished picture as the user's settings render it, upright, uncropped,
/// without the red eye correction or a creative effect, 8-bit sRGB, its long side at most [`EYE_EDGE`]. Kept for the
/// last picture only (pixels, never points).
type Picture = Arc<(Vec<u8>, usize, usize)>;
static PICTURE: Mutex<Option<(lightcraft_catalog::PhotoId, u64, Picture)>> = Mutex::new(None);

/// The settings the picture of photo `id` renders with: the photo's, with no crop, red eye or creative effect.
fn picture_settings(s: &Session, id: lightcraft_catalog::PhotoId) -> DevelopSettings {
    let d = s.develop_of(id).map(|d| (*d).clone()).unwrap_or_default();
    DevelopSettings { crop: Crop::default(), red_eye: Vec::new(), creative: Creative::default(), lens_blur: LensBlur::default(), ..d }
}

/// What the picture of photo `id` depends on.
fn picture_key(s: &Session, id: lightcraft_catalog::PhotoId) -> u64 {
    picture_settings(s, id).hash64()
}

fn cached_picture(id: lightcraft_catalog::PhotoId, key: u64) -> Option<Picture> {
    PICTURE.lock().unwrap_or_else(PoisonError::into_inner).as_ref().filter(|(pid, k, _)| *pid == id && *k == key).map(|(_, _, pic)| pic.clone())
}

/// The render of photo `id`'s picture, prepared on the session (run it with [`keep_picture`]).
fn picture_job(s: &mut Session, id: lightcraft_catalog::PhotoId) -> std::result::Result<crate::media::RenderJob, String> {
    let settings = picture_settings(s, id);
    s.preview_job(id, EYE_EDGE, EYE_EDGE, true, &settings).ok_or_else(|| "no such photo".into())
}

fn keep_picture(id: lightcraft_catalog::PhotoId, key: u64, job: crate::media::RenderJob) -> std::result::Result<Picture, String> {
    let image = job.run().rendered?.image;
    let rgb: Vec<u8> = image.data.iter().flat_map(|px| [px[0], px[1], px[2]]).collect();
    let pic = Arc::new((rgb, image.width, image.height));
    *PICTURE.lock().unwrap_or_else(PoisonError::into_inner) = Some((id, key, pic.clone()));
    Ok(pic)
}

fn picture(s: &mut Session, id: lightcraft_catalog::PhotoId) -> std::result::Result<Picture, String> {
    let key = picture_key(s, id);
    if let Some(pic) = cached_picture(id, key) {
        return Ok(pic);
    }
    let job = picture_job(s, id)?;
    keep_picture(id, key, job)
}

/// The faces found on a picture, each with its eyes (`None`: the landmarks didn't place them).
type Detected = Arc<Vec<(FaceBox, Option<FaceEyes>)>>;
/// The faces of the last picture: in memory only (never written, logged or exported), so the networks run once per
/// picture.
static FACES: Mutex<Option<(lightcraft_catalog::PhotoId, u64, Detected)>> = Mutex::new(None);

fn cached_faces(id: lightcraft_catalog::PhotoId, key: u64) -> Option<Detected> {
    FACES.lock().unwrap_or_else(PoisonError::into_inner).as_ref().filter(|(pid, k, _)| *pid == id && *k == key).map(|(_, _, f)| f.clone())
}

/// The faces and eyes of photo `id`'s picture `img` (key `key`): found once, then from memory.
fn detected(m: &FaceLandmarker, id: lightcraft_catalog::PhotoId, key: u64, img: &Rgb) -> std::result::Result<Detected, String> {
    if let Some(f) = cached_faces(id, key) {
        return Ok(f);
    }
    let mut found = Vec::new();
    for f in m.faces(img)? {
        let eyes = m.eyes(img, &f)?;
        found.push((f, eyes));
    }
    let found = Arc::new(found);
    *FACES.lock().unwrap_or_else(PoisonError::into_inner) = Some((id, key, found.clone()));
    Ok(found)
}

/// The faces of the active photo found ahead, in the background, as soon as it opens: the picture's render is
/// prepared on the session (quick), the rest is the work returned, to run without it. `None`: nothing to do (found
/// already, or no photo).
pub fn prepare_faces(s: &mut Session) -> Option<impl FnOnce() + Send + use<>> {
    let id = s.active()?;
    let key = picture_key(s, id);
    if cached_faces(id, key).is_some() {
        return None;
    }
    let pic = cached_picture(id, key);
    let job = if pic.is_none() { Some(picture_job(s, id).ok()?) } else { None };
    Some(move || {
        let pic = match (pic, job) {
            (Some(p), _) => p,
            (None, Some(job)) => match keep_picture(id, key, job) {
                Ok(p) => p,
                Err(_) => return,
            },
            (None, None) => return,
        };
        let Ok(m) = landmarker() else { return };
        let img = Rgb { data: &pic.0, width: pic.1, height: pic.2 };
        let _ = detected(&m, id, key, &img);
    })
}

/// The photo the red eyes are searched on: at full resolution, upright and uncropped, as decoded (the default
/// settings: no colour or tone setting, no crop), 8-bit sRGB. The masks are found once on it; the colour under them
/// is replaced at the end of every render, whatever the settings. Kept for the last photo only (pixels).
type Full = Arc<(Vec<u8>, usize, usize)>;
static FULL: Mutex<Option<(lightcraft_catalog::PhotoId, Full)>> = Mutex::new(None);

fn full_picture(s: &mut Session, id: lightcraft_catalog::PhotoId) -> std::result::Result<Full, String> {
    if let Some((pid, pic)) = FULL.lock().unwrap_or_else(PoisonError::into_inner).as_ref()
        && *pid == id
    {
        return Ok(pic.clone());
    }
    // as decoded: the default settings, with the photo's own orientation (EXIF) and camera profile
    let own = s.develop_of(id).map(|d| (*d).clone()).unwrap_or_default();
    let settings = DevelopSettings { orientation: own.orientation, profile: own.profile.clone(), ..DevelopSettings::default() };
    let p = s.catalog.photo(id).ok_or("no such photo")?;
    let (pw, ph) = (p.width as usize, p.height as usize);
    let (w, h) = if settings.orientation.swaps_axes() { (ph, pw) } else { (pw, ph) };
    let job = s.preview_job(id, w.max(1), h.max(1), true, &settings).ok_or("no such photo")?;
    let image = job.run().rendered?.image;
    let rgb: Vec<u8> = image.data.iter().flat_map(|px| [px[0], px[1], px[2]]).collect();
    let pic = Arc::new((rgb, image.width, image.height));
    *FULL.lock().unwrap_or_else(PoisonError::into_inner) = Some((id, pic.clone()));
    Ok(pic)
}

fn ms(t: Instant) -> f64 {
    t.elapsed().as_secs_f64() * 1000.0
}

/// The eyes the face landmarks place on photo `id` (iris centre and radius on the full picture `w × h`, pixels):
/// the extra check of "Auto" (empty: no face, the reference alone). In memory only.
fn face_eyes(s: &mut Session, id: lightcraft_catalog::PhotoId, w: usize, h: usize) -> (usize, Vec<(f32, f32, f32)>) {
    let Ok(m) = landmarker() else { return (0, Vec::new()) };
    let key = picture_key(s, id);
    let Ok(pic) = picture(s, id) else { return (0, Vec::new()) };
    let img = Rgb { data: &pic.0, width: pic.1, height: pic.2 };
    let Ok(faces) = detected(&m, id, key, &img) else { return (0, Vec::new()) };
    let (sx, sy) = (w as f32 / pic.1.max(1) as f32, h as f32 / pic.2.max(1) as f32);
    let eyes =
        faces.iter().filter_map(|(_, fe)| fe.as_ref()).flat_map(|fe| fe.eyes.iter()).map(|e| (e.iris.0 * sx, e.iris.1 * sy, e.iris_r * sx.max(sy))).collect();
    (faces.len(), eyes)
}

/// Whether candidate `c` is in one of `eyes`: its centre within 1.5 iris radii of an iris centre, and no bigger
/// than that iris (a red cheek or a whole reddish face is not in the eye it covers).
fn in_an_eye(c: &Candidate, eyes: &[(f32, f32, f32)]) -> bool {
    eyes.iter().any(|&(x, y, r)| {
        let r = f64::from(r).max(1.0);
        (c.cx - f64::from(x)).hypot(c.cy - f64::from(y)) <= 1.5 * r && c.r <= 1.25 * r
    })
}

/// The correction of pupil `p` found on a `w × h` picture, the sliders `like` has.
fn correction(p: &Pupil, w: usize, h: usize, like: &RedEye) -> Option<RedEye> {
    let mask = AlphaMask::from_f32((w as u32, h as u32), [p.x0 as u32, p.y0 as u32, p.w as u32, p.h as u32], &p.alpha)?;
    Some(RedEye {
        center: Point::new(p.cand.cx / w as f64, p.cand.cy / h as f64),
        rx: p.cand.r / w as f64,
        ry: p.cand.r / h as f64,
        darken: like.darken,
        pupil_size: like.pupil_size,
        feather: like.feather,
        mask: Some(mask),
        ..RedEye::default()
    })
}

/// The sliders new corrections take: the photo's first correction's, else the defaults (`darken` given wins).
fn sliders(dd: &DevelopSettings, p: &Value) -> RedEye {
    let first = dd.red_eye.first().cloned().unwrap_or_default();
    RedEye { darken: f64_or(p, "darken", first.darken).clamp(0.0, 100.0), ..first }
}

/// Whether correction `e` covers pixel (x, y) of the `w × h` picture (within its estimated iris circle).
fn covers(e: &RedEye, x: f64, y: f64, w: usize, h: usize) -> bool {
    let r = (e.rx * w as f64).max(e.ry * h as f64);
    (e.center.x * w as f64 - x).hypot(e.center.y * h as f64 - y) <= (1.35 * r).max(3.0)
}

/// `redeye.auto`: every red pupil found by the reference method on the photo at full resolution (the six best),
/// kept only when it is in an eye the face landmarks place, if they place any. Replaces the earlier "Auto"
/// corrections; those found by a tap stay.
fn auto(s: &mut Session, p: &Value) -> Result<Value> {
    const C: &str = "redeye.auto";
    let id = s.active().ok_or_else(|| bad(C, "no active photo"))?;
    let t0 = Instant::now();
    let pic = full_picture(s, id).map_err(|e| bad(C, e))?;
    let (w, h) = (pic.1, pic.2);
    let img = Rgb8 { data: &pic.0, w, h };
    let picture_ms = ms(t0);
    let t1 = Instant::now();
    // (`faceCheck: false`: the reference alone, as the non-regression test compares it with the Python script)
    let check = p.get("faceCheck").and_then(Value::as_bool).unwrap_or(true);
    let (faces, eyes) = if check { face_eyes(s, id, w, h) } else { (0, Vec::new()) };
    let faces_ms = ms(t1);
    let t2 = Instant::now();
    let all = best_candidates(img, |_| true).len();
    let cands = best_candidates(img, |c| eyes.is_empty() || in_an_eye(c, &eyes));
    let mut dd = (*s.develop_of(id).unwrap_or_default()).clone();
    let like = sliders(&dd, p);
    dd.red_eye.retain(|e| e.manual);
    let mut corrected = 0;
    for c in &cands {
        if dd.red_eye.len() >= MAX_RED_EYES || dd.red_eye.iter().any(|e| covers(e, c.cx, c.cy, w, h)) {
            continue;
        }
        if let Some(e) = pupil_alpha(img, c).and_then(|pu| correction(&pu, w, h, &like)) {
            dd.red_eye.push(e);
            corrected += 1;
        }
    }
    let pupils_ms = ms(t2);
    s.set_develop(id, dd, "Red Eye")?;
    Ok(json!({
        "faces": faces,
        "eyes": eyes.len(),
        "candidates": all,
        "corrected": corrected,
        "checkedByFaces": !eyes.is_empty(),
        "picture": [w, h],
        "ms": {"picture": picture_ms, "faces": faces_ms, "pupils": pupils_ms, "total": ms(t0)},
        "chip": ai_chip(),
    }))
}

/// `redeye.at`: a tap. On a corrected eye, its correction off (or back on); elsewhere, the same search for a red
/// pupil in a radius round the point (the reference's tests, then looser ones), corrected if found.
fn at(s: &mut Session, p: &Value) -> Result<Value> {
    const C: &str = "redeye.at";
    let id = s.active().ok_or_else(|| bad(C, "no active photo"))?;
    let pt = point(p, "point").ok_or_else(|| bad(C, "missing point"))?;
    let t0 = Instant::now();
    let pic = full_picture(s, id).map_err(|e| bad(C, e))?;
    let (w, h) = (pic.1, pic.2);
    let (x, y) = (pt.x * w as f64, pt.y * h as f64);
    let mut dd = (*s.develop_of(id).unwrap_or_default()).clone();
    if let Some(i) = dd.red_eye.iter().position(|e| covers(e, x, y, w, h)) {
        let on = !dd.red_eye[i].enabled;
        dd.red_eye[i].enabled = on;
        s.set_develop(id, dd, if on { "Red Eye On" } else { "Red Eye Off" })?;
        return Ok(json!({"action": "toggled", "index": i, "enabled": on, "ms": ms(t0)}));
    }
    let img = Rgb8 { data: &pic.0, w, h };
    let rho = (0.03 * w.min(h) as f64).max(12.0);
    let area = [(x - 2.0 * rho).max(0.0) as usize, (y - 2.0 * rho).max(0.0) as usize, ((x + 2.0 * rho) as usize).min(w), ((y + 2.0 * rho) as usize).min(h)];
    let near = |tests: Tests| candidates(img, area, tests).into_iter().filter(|c| (c.cx - x).hypot(c.cy - y) <= rho).max_by(|a, b| a.score.total_cmp(&b.score));
    let search_r = rho / w.max(h) as f64;
    let found = near(Tests::REFERENCE).map(|c| (c, "reference")).or_else(|| near(Tests::LOOSE).map(|c| (c, "loose")));
    let Some((c, tests)) = found else {
        return Ok(json!({"action": "none", "searchRadius": search_r, "ms": ms(t0)}));
    };
    let like = sliders(&dd, p);
    let Some(e) = pupil_alpha(img, &c).and_then(|pu| correction(&pu, w, h, &like)) else {
        return Ok(json!({"action": "none", "searchRadius": search_r, "ms": ms(t0)}));
    };
    if dd.red_eye.len() >= MAX_RED_EYES {
        return Err(bad(C, format!("at most {MAX_RED_EYES} red eye corrections")));
    }
    dd.red_eye.push(RedEye { manual: true, search: search_r, ..e });
    let index = dd.red_eye.len() - 1;
    s.set_develop(id, dd, "Red Eye")?;
    Ok(json!({"action": "added", "index": index, "tests": tests, "searchRadius": search_r, "ms": ms(t0)}))
}

/// `redeye.toggle`: an eye's correction turned off (kept) or back on.
fn toggle(s: &mut Session, p: &Value) -> Result<Value> {
    const C: &str = "redeye.toggle";
    let id = s.active().ok_or_else(|| bad(C, "no active photo"))?;
    let mut dd = (*s.develop_of(id).unwrap_or_default()).clone();
    let i = p.get("index").and_then(Value::as_u64).ok_or_else(|| bad(C, "missing index"))? as usize;
    let e = dd.red_eye.get_mut(i).ok_or_else(|| bad(C, "no such eye"))?;
    e.enabled = p.get("on").and_then(Value::as_bool).unwrap_or(!e.enabled);
    let on = e.enabled;
    s.set_develop(id, dd, if on { "Red Eye On" } else { "Red Eye Off" })?;
    Ok(json!({"index": i, "enabled": on}))
}

/// `redeye.adjust`: the sliders of every correction of the photo (darken, pupil size, edge softness: 0..100).
fn adjust(s: &mut Session, p: &Value) -> Result<Value> {
    const C: &str = "redeye.adjust";
    let id = s.active().ok_or_else(|| bad(C, "no active photo"))?;
    let mut dd = (*s.develop_of(id).unwrap_or_default()).clone();
    let get = |k: &str| p.get(k).and_then(Value::as_f64).map(|v| v.clamp(0.0, 100.0));
    for e in dd.red_eye.iter_mut() {
        if let Some(v) = get("darken") {
            e.darken = v;
        }
        if let Some(v) = get("pupilSize") {
            e.pupil_size = v;
        }
        if let Some(v) = get("feather") {
            e.feather = v;
        }
    }
    let n = dd.red_eye.len();
    if n > 0 {
        s.set_develop(id, dd, "Red Eye")?;
    }
    Ok(json!({"changed": n}))
}

/// The reference's mean redness under `grid` on `img`, before and after the colour is replaced (`darken` 0..1).
fn redness_under(img: Rgb8, grid: &lightcraft_pipeline::redeye::Grid, darken: f32) -> (f64, f64) {
    let (mut wsum, mut before, mut after) = (0f64, 0f64, 0f64);
    for gy in 0..grid.h {
        for gx in 0..grid.w {
            let (x, y) = (grid.x0 as i64 + gx as i64, grid.y0 as i64 + gy as i64);
            let a = grid.alpha[gy * grid.w + gx];
            if a <= 0.0 || x < 0 || y < 0 || x >= img.w as i64 || y >= img.h as i64 {
                continue;
            }
            let i = (y as usize * img.w + x as usize) * 3;
            let px = [img.data[i], img.data[i + 1], img.data[i + 2]];
            let fixed = recolor(px.map(f32::from), a, darken).map(|v| v.clamp(0.0, 255.0) as u8);
            wsum += f64::from(a);
            before += f64::from(a * redness(px));
            after += f64::from(a * redness(fixed));
        }
    }
    if wsum <= 0.0 { (0.0, 0.0) } else { (before / wsum, after / wsum) }
}

/// `redeye.diagnose`: what the red eye search sees on the active photo, for the diagnostic view (in memory, to the
/// screen only; never written or logged), on the upright uncropped photo (0..1): each correction's search circle
/// (the reference's estimated iris, 1.35 pupil radii; for a tap, also the radius searched), its mask's outline
/// (opacity 0.5, as it renders with the pupil size and softness), its mean redness before and after; and the
/// eyes the face landmarks place (centre and radius only).
fn diagnose(s: &mut Session, _: &Value) -> Result<Value> {
    const C: &str = "redeye.diagnose";
    let id = s.active().ok_or_else(|| bad(C, "no active photo"))?;
    let pic = full_picture(s, id).map_err(|e| bad(C, e))?;
    let (w, h) = (pic.1, pic.2);
    let img = Rgb8 { data: &pic.0, w, h };
    let (fw, fh) = (w.max(1) as f64, h.max(1) as f64);
    let long = fw.max(fh);
    let (_, eyes) = face_eyes(s, id, w, h);
    let dd = s.develop_of(id).map(|d| (*d).clone()).unwrap_or_default();
    let mut corrections = Vec::new();
    for e in &dd.red_eye {
        let r = (e.rx * fw).max(e.ry * fh);
        let (outline, before, after) = match grid_of(e, fw, fh) {
            Some(g) => {
                let scale = pupil_scale(e) as f32;
                let (cx, cy) = ((e.center.x * g.img_w) as f32, (e.center.y * g.img_h) as f32);
                let n = |x: f32, y: f32| json!([f64::from(cx + (x - cx) * scale) / g.img_w, f64::from(cy + (y - cy) * scale) / g.img_h]);
                let segs: Vec<Value> = grid_outline(&g).iter().map(|sg| json!([n(sg[0], sg[1]), n(sg[2], sg[3])])).collect();
                let (b, a) = redness_under(img, &g, (e.darken / 100.0) as f32);
                (segs, b, a)
            }
            None => (Vec::new(), 0.0, 0.0),
        };
        corrections.push(json!({
            "center": [e.center.x, e.center.y],
            "circleR": 1.35 * r / long,
            "searchR": e.search,
            "enabled": e.enabled,
            "manual": e.manual,
            "hasMask": e.mask.is_some(),
            "outline": outline,
            "rednessBefore": before,
            "rednessAfter": if e.enabled { after } else { before },
        }));
    }
    let eyes: Vec<Value> = eyes.iter().map(|&(x, y, r)| json!({"center": [f64::from(x) / fw, f64::from(y) / fh], "r": f64::from(r) / long})).collect();
    Ok(json!({"picture": [w, h], "faceEyes": eyes, "corrections": corrections, "chip": ai_chip()}))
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
    for (f, fe) in detected(&m, id, key, &img).map_err(|e| bad(C, e))?.iter() {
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
            "{} — the faces of the active photo by the built-in face landmarks, upright and uncropped (0..1): {faces: [{box: [x0, y0, x1, y1], eyes: [[x, y] (the subject's right eye), [x, y]]}], ms, chip}; found once per picture, kept in memory only",
            has_active,
            find_faces
        ),
        cmd!(
            "redeye.auto",
            "Fix All Red Eyes",
            [],
            None,
            "{darken?: 0..100, faceCheck?: bool (default true; false: the reference alone)} — every red pupil found by the reference method on the photo at full resolution (the six best), kept only in eyes the built-in face landmarks place when they place any; replaces earlier Auto corrections (tapped ones stay); returns {faces, eyes, candidates, corrected, checkedByFaces, picture, ms, chip}",
            has_active,
            auto
        ),
        cmd!(
            "redeye.at",
            "Fix Red Eye Here",
            [],
            None,
            "{point: [x,y] normalized (upright, uncropped), darken?: 0..100} — on a corrected eye: its correction off/on; elsewhere: a red pupil searched in a radius round the point; returns {action: toggled|added|none, index?, enabled?, tests?, searchRadius?, ms}",
            has_active,
            at
        ),
        cmd!(
            "redeye.toggle",
            "Red Eye On/Off",
            [],
            None,
            "{index, on?: bool} — an eye's correction turned off (kept) or on; returns {index, enabled}",
            has_active,
            toggle
        ),
        cmd!(
            "redeye.adjust",
            "Red Eye Sliders",
            [],
            None,
            "{darken?, pupilSize?, feather?: 0..100} — the sliders of every red eye correction of the photo (darken 45 = 0.45, pupil size ±15 % at 0/100, edge softness 50 = as found); returns {changed}",
            has_active,
            adjust
        ),
        cmd!(
            query "redeye.diagnose",
            "Red Eye Diagnostic",
            [],
            None,
            "{} — what the red eye search sees (in memory, for the screen only): {picture: [w, h], faceEyes: [{center, r}], corrections: [{center, circleR, searchR, enabled, manual, hasMask, outline: [[[x,y],[x,y]]...], rednessBefore, rednessAfter}], chip}",
            has_active,
            diagnose
        ),
    ]
}
