//! Red eye test bench (`tools/redeye-eval`): the portraits of `portraits.csv` get red pupils painted in, at a known
//! place and size: the reference mask. Each case goes through the app's own session as a user would take it (JPEG,
//! a JPEG stored on its side with an EXIF orientation, a raw DNG, edited with saturation, curves, a crop and a
//! straightened horizon, small pupils, eyes tapped one by one), is corrected, and is exported at full size:
//! corrected ("Auto", the face landmarks as the extra check), the same edit without the correction, the reference
//! mask through the same crop, and for the cases the Python reference can read (JPEG, unedited) the reference
//! method alone (`_ref.png`, with every pixel's opacity in `_alpha.f32`) for `compare.py`. Two cases have no red
//! eye: a red round object near a face (`redobject`) and a big red ball (`bigball`): nothing may change.
//! `measure.py` then takes the residual redness inside the mask and the change outside it.
//!
//! The red is simulated: the pupils are placed on the irises the built-in landmarks find on the clean photo, and
//! clipped to the eye's opening. Those landmarks stay in memory; only the pupil masks are written.
//!
//! `cargo run --release -p lightcraft-android --example redeye_bench -- <portraits folder> <work folder> [manifest]`
//!
//! `redeye_bench -- --files <folder> <work folder>`: each picture of the folder as it is (`synth.py`'s, an EXIF
//! orientation included), imported and exported as the app does: `_before.png`, `_ref.png` and `_alpha.f32` (the
//! reference alone) and `_after.png` ("Auto", with the face check), for `compare.py --engine-dir`.

use std::io::Cursor;
use std::path::{Path, PathBuf};

use image::{DynamicImage, ImageDecoder, ImageReader, RgbImage};
use lightcraft_android::MobileSession;
use lightcraft_faces::mediapipe::{FaceLandmarker, Rgb};
use lightcraft_raw::{BlackLevel, Cfa, ColorData, DngCompression, DngWriteOptions, Mat3, Metadata, RawData, RawFormat, RawImage, Rect, write_dng};
use serde_json::{Value, json};

/// One painted pupil: centre and iris radius (pixels of the upright picture), the pupil drawn.
#[derive(Clone, Copy)]
struct Painted {
    cx: f32,
    cy: f32,
    iris_r: f32,
}

fn srgb_to_lin(v: u8) -> f32 {
    let c = v as f32 / 255.0;
    if c <= 0.04045 { c / 12.92 } else { ((c + 0.055) / 1.055).powf(2.4) }
}

fn lin_to_srgb(v: f32) -> u8 {
    let v = v.clamp(0.0, 1.0);
    let c = if v <= 0.0031308 { v * 12.92 } else { 1.055 * v.powf(1.0 / 2.4) - 0.055 };
    (c * 255.0 + 0.5) as u8
}

/// A small deterministic hash of a name (the per-case colour variation).
fn hash01(s: &str, salt: u32) -> f32 {
    let mut h: u32 = 2166136261 ^ salt;
    for b in s.bytes() {
        h = (h ^ b as u32).wrapping_mul(16777619);
    }
    (h % 10007) as f32 / 10006.0
}

fn inside(poly: &[(f32, f32)], x: f32, y: f32) -> bool {
    let mut c = false;
    let n = poly.len();
    for i in 0..n {
        let (xi, yi) = poly[i];
        let (xj, yj) = poly[(i + n - 1) % n];
        if (yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi {
            c = !c;
        }
    }
    c
}

/// The upright picture of a photo (its own EXIF orientation applied), its long side at most `long`.
fn load(path: &Path, long: u32) -> RgbImage {
    let mut dec = ImageReader::open(path).unwrap().with_guessed_format().unwrap().into_decoder().unwrap();
    let o = dec.orientation().unwrap_or(image::metadata::Orientation::NoTransforms);
    let mut img = DynamicImage::from_decoder(dec).unwrap();
    img.apply_orientation(o);
    let img = img.to_rgb8();
    let (w, h) = img.dimensions();
    if w.max(h) <= long {
        return img;
    }
    let k = long as f32 / w.max(h) as f32;
    image::imageops::resize(&img, ((w as f32 * k).round() as u32).max(1), ((h as f32 * k).round() as u32).max(1), image::imageops::FilterType::Lanczos3)
}

/// Red pupils (or a pet's `glow`) painted on `img` round each open eye found: returns the painted picture, the
/// reference mask (255 inside the pupil) and the pupils.
fn paint(img: &RgbImage, lm: &FaceLandmarker, name: &str, pupil: f32, glow: Option<[f32; 3]>) -> (RgbImage, Vec<u8>, Vec<Painted>) {
    let (w, h) = (img.width() as usize, img.height() as usize);
    let rgb = Rgb { data: img.as_raw(), width: w, height: h };
    let mut eyes = Vec::new();
    for f in lm.faces(&rgb).unwrap_or_default() {
        let Ok(Some(fe)) = lm.eyes(&rgb, &f) else { continue };
        for e in fe.eyes {
            let (y0, y1) = e.lids.iter().fold((f32::MAX, f32::MIN), |(a, b), p| (a.min(p.1), b.max(p.1)));
            // a closed or tiny eye has no pupil to paint
            if e.iris_r >= 2.5 && y1 - y0 >= 0.9 * e.iris_r {
                eyes.push(e);
            }
        }
    }
    let mut lin: Vec<[f32; 3]> = img.pixels().map(|p| [srgb_to_lin(p[0]), srgb_to_lin(p[1]), srgb_to_lin(p[2])]).collect();
    let mut mask = vec![0u8; w * h];
    let mut painted = Vec::new();
    // a flash's red eye as the real photos show it (the reference was validated on those): a saturated red, a
    // shade deeper or lighter from case to case, a little lighter at the centre, the flash's white reflection, the
    // red fading out over a soft edge (the reference pupil is where it is at least half there)
    let base = glow.unwrap_or([0.5 + 0.4 * hash01(name, 1), 0.012 + 0.03 * hash01(name, 2), 0.012 + 0.03 * hash01(name, 3)]);
    for e in &eyes {
        let (cx, cy) = e.iris;
        let pr = (pupil * e.iris_r).max(1.5);
        let soft = (0.15 * pr).max(0.8);
        let (gx, gy, gr) = (cx - 0.3 * pr, cy - 0.35 * pr, (0.18 * pr).max(0.8));
        let reach = pr + soft + 2.0;
        let (x0, x1) = (((cx - reach).floor().max(0.0)) as usize, ((cx + reach).ceil() as usize).min(w - 1));
        let (y0, y1) = (((cy - reach).floor().max(0.0)) as usize, ((cy + reach).ceil() as usize).min(h - 1));
        // the pupil keeps the texture of the eye under it
        let (mut sum, mut n) = (0.0f32, 0.0f32);
        for y in y0..=y1 {
            for x in x0..=x1 {
                let c = lin[y * w + x];
                sum += 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
                n += 1.0;
            }
        }
        let mean = (sum / n.max(1.0)).max(1e-4);
        for y in y0..=y1 {
            for x in x0..=x1 {
                let (px, py) = (x as f32 + 0.5, y as f32 + 0.5);
                let d = ((px - cx).powi(2) + (py - cy).powi(2)).sqrt();
                let cover = ((pr - d) / soft + 0.5).clamp(0.0, 1.0) * f32::from(u8::from(inside(&e.lids, px, py)));
                if cover <= 0.0 {
                    continue;
                }
                let c = lin[y * w + x];
                let yl = 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
                let tex = (yl / mean).clamp(0.85, 1.15);
                let radial = 1.15 - 0.35 * (d / pr).powi(2);
                let mut p = base.map(|v| v * tex * radial);
                let g = (gr - ((px - gx).powi(2) + (py - gy).powi(2)).sqrt() + 0.5).clamp(0.0, 1.0);
                p = [0, 1, 2].map(|i| p[i] + (0.95 - p[i]) * g);
                lin[y * w + x] = [0, 1, 2].map(|i| c[i] + (p[i] - c[i]) * cover);
                if cover >= 0.5 {
                    mask[y * w + x] = 255;
                }
            }
        }
        painted.push(Painted { cx, cy, iris_r: e.iris_r });
    }
    let out = RgbImage::from_fn(w as u32, h as u32, |x, y| {
        let c = lin[y as usize * w + x as usize];
        image::Rgb([lin_to_srgb(c[0]), lin_to_srgb(c[1]), lin_to_srgb(c[2])])
    });
    (out, mask, painted)
}

/// Every pixel's opacity of photo `id`'s red eye corrections at the size they were found (the upright photo), the
/// most of the eyes', float32 little-endian, row by row.
fn alpha_of(s: &MobileSession, id: u64) -> Vec<u8> {
    let got: Value = serde_json::from_str(&s.execute("develop.get".into(), json!({"id": id}).to_string()).unwrap()).unwrap();
    let settings = got.get("settings").unwrap_or(&got);
    let eyes: Vec<lightcraft_develop::RedEye> = serde_json::from_value(settings["red_eye"].clone()).unwrap_or_default();
    let Some(m) = eyes.iter().find_map(|e| e.mask.clone()) else { return Vec::new() };
    let (w, h) = (m.img_w as usize, m.img_h as usize);
    let mut alpha = vec![0f32; w * h];
    for e in &eyes {
        let Some(g) = lightcraft_pipeline::redeye::grid_of(e, w as f64, h as f64) else { continue };
        for y in 0..g.h {
            for x in 0..g.w {
                let (px, py) = (g.x0 as i64 + x as i64, g.y0 as i64 + y as i64);
                if px >= 0 && py >= 0 && (px as usize) < w && (py as usize) < h {
                    let k = py as usize * w + px as usize;
                    alpha[k] = alpha[k].max(g.alpha[y * g.w + x]);
                }
            }
        }
    }
    alpha.iter().flat_map(|v| v.to_le_bytes()).collect()
}

/// No red eye, a red round object instead: near the first face (`redobject`, a pupil-sized red button on the
/// shoulder: the reference alone takes it for a pupil, the face check must not) or a big red ball (`bigball`).
/// The reference mask is empty: nothing may change.
fn red_object(img: &RgbImage, lm: &FaceLandmarker, variant: &str) -> (RgbImage, Vec<u8>, Vec<Painted>) {
    let (w, h) = (img.width() as f32, img.height() as f32);
    let rgb = Rgb { data: img.as_raw(), width: img.width() as usize, height: img.height() as usize };
    let face = lm.faces(&rgb).ok().and_then(|f| f.into_iter().next());
    let (cx, cy, r) = match (variant, face) {
        ("redobject", Some(f)) => ((f.cx + 0.45 * f.w).min(w - 30.0), (f.cy + 0.9 * f.h).min(h - 30.0), (0.025 * f.w).max(6.0)),
        ("redobject", None) => (0.8 * w, 0.8 * h, 0.01 * w.min(h)),
        _ => (0.78 * w, 0.75 * h, 0.15 * w.min(h)),
    };
    let mut out = img.clone();
    for y in 0..img.height() {
        for x in 0..img.width() {
            let d = (x as f32 + 0.5 - cx).hypot(y as f32 + 0.5 - cy);
            let a = (r - d + 0.5).clamp(0.0, 1.0);
            if a <= 0.0 {
                continue;
            }
            // a shaded ball: lighter top left
            let shade = 1.0 - 0.35 * ((x as f32 - cx + 0.4 * r) / r).hypot((y as f32 - cy + 0.4 * r) / r).min(1.6) / 1.6;
            let ball = [0.75 * shade, 0.04 * shade, 0.05 * shade];
            let p = out.get_pixel_mut(x, y);
            for c in 0..3 {
                p[c] = lin_to_srgb(srgb_to_lin(p[c]) * (1.0 - a) + ball[c] * a);
            }
        }
    }
    (out, vec![0; (img.width() * img.height()) as usize], Vec::new())
}

/// The eyes' iris colour on the clean picture: "brown" (dark and orange), "light" or "dark".
fn iris_kind(img: &RgbImage, eyes: &[Painted]) -> &'static str {
    let (mut sum, mut n) = ([0f32; 3], 0f32);
    for e in eyes {
        let r = e.iris_r;
        for y in (e.cy - r) as i64..=(e.cy + r) as i64 {
            for x in (e.cx - r) as i64..=(e.cx + r) as i64 {
                let d = (x as f32 + 0.5 - e.cx).hypot(y as f32 + 0.5 - e.cy) / r;
                if (0.55..0.9).contains(&d) && x >= 0 && y >= 0 && (x as u32) < img.width() && (y as u32) < img.height() {
                    let p = img.get_pixel(x as u32, y as u32);
                    for c in 0..3 {
                        sum[c] += srgb_to_lin(p[c]);
                    }
                    n += 1.0;
                }
            }
        }
    }
    if n == 0.0 {
        return "-";
    }
    let [r, g, b] = sum.map(|v| v / n);
    let y = 0.2126 * r + 0.7152 * g + 0.0722 * b;
    if y > 0.12 && b >= r * 0.8 {
        "light"
    } else if r > b * 1.4 && r > g * 1.05 {
        "brown"
    } else {
        "dark"
    }
}

fn jpeg(img: &DynamicImage, quality: u8) -> Vec<u8> {
    let mut out = Cursor::new(Vec::new());
    image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, quality).encode_image(img).unwrap();
    out.into_inner()
}

/// `jpeg` with an EXIF block holding only `orientation` (after the SOI marker).
fn with_orientation(jpeg: Vec<u8>, orientation: u16) -> Vec<u8> {
    let mut tiff = b"MM\0*\0\0\0\x08".to_vec();
    tiff.extend_from_slice(&1u16.to_be_bytes());
    tiff.extend_from_slice(&0x0112u16.to_be_bytes());
    tiff.extend_from_slice(&3u16.to_be_bytes());
    tiff.extend_from_slice(&1u32.to_be_bytes());
    tiff.extend_from_slice(&orientation.to_be_bytes());
    tiff.extend_from_slice(&[0, 0]);
    tiff.extend_from_slice(&0u32.to_be_bytes());
    let mut app1 = b"Exif\0\0".to_vec();
    app1.extend_from_slice(&tiff);
    let mut out = jpeg[..2].to_vec();
    out.extend_from_slice(&[0xFF, 0xE1]);
    out.extend_from_slice(&((app1.len() + 2) as u16).to_be_bytes());
    out.extend_from_slice(&app1);
    out.extend_from_slice(&jpeg[2..]);
    out
}

/// The upright picture stored as a camera would for EXIF `orientation` (3, 6 or 8).
fn stored_for(img: &DynamicImage, orientation: u16) -> DynamicImage {
    match orientation {
        3 => img.rotate180(),
        6 => img.rotate270(),
        8 => img.rotate90(),
        _ => img.clone(),
    }
}

/// `img` as an RGGB Bayer DNG (12 bits, black 64; camera RGB = linear sRGB × (0.5, 1, 0.65)).
fn dng(img: &RgbImage) -> Vec<u8> {
    let (w, h) = (img.width() as usize, img.height() as usize);
    let gains = [0.5, 1.0, 0.65];
    let sample = |x: usize, y: usize, c: usize| {
        let v = srgb_to_lin(img.get_pixel(x as u32, y as u32)[c]) * gains[c] as f32;
        (64.0 + v * 0.9 * (4095.0 - 64.0)).round().clamp(0.0, 4095.0) as u16
    };
    let mosaic: Vec<u16> = (0..h)
        .flat_map(|y| (0..w).map(move |x| (x, y)))
        .map(|(x, y)| match (y % 2, x % 2) {
            (0, 0) => sample(x, y, 0),
            (1, 1) => sample(x, y, 2),
            _ => sample(x, y, 1),
        })
        .collect();
    let srgb = [[3.2406, -1.5372, -0.4986], [-0.9689, 1.8758, 0.0415], [0.0557, -0.2040, 1.0570]];
    let m = Mat3(std::array::from_fn(|r| std::array::from_fn(|c| srgb[r][c] * gains[r])));
    let color = ColorData { illuminant: [21, 0], color_matrix: [Some(m), None], as_shot_neutral: Some(gains), ..Default::default() };
    let metadata = Metadata { make: Some("LightCraft".into()), model: Some("Red eye bench".into()), ..Default::default() };
    let raw = RawImage {
        format: RawFormat::Dng,
        width: w,
        height: h,
        cpp: 1,
        data: RawData::U16(mosaic),
        cfa: Cfa::bayer("RGGB"),
        bits: 12,
        black: BlackLevel::uniform(64.0),
        white: vec![4095.0],
        active_area: Rect::new(0, 0, w, h),
        crop: Rect::default(),
        orientation: lightcraft_raw::Orientation::Normal,
        color,
        wb_multipliers: None,
        linearized: false,
        pixel_aspect: 1.0,
        opcodes: Default::default(),
        metadata,
        lens_metadata: Default::default(),
    };
    write_dng(&raw, &DngWriteOptions { compression: DngCompression::Lj92 { tile: 256 }, ..Default::default() }).expect("write DNG")
}

/// The edit of the "edit" cases: the colour and tone sliders that undid a correction made early in the pipeline,
/// and a crop with a straightened horizon (the coordinates the correction must follow).
fn edit_settings() -> Value {
    json!({
        "color": {"saturation": 45, "vibrance": 35},
        "light": {"exposure": 0.25, "contrast": 30, "shadows": 20},
        "curve": {"lights": 15, "darks": -12},
        "wb": {"mode": "custom", "temp": 7200, "tint": 8},
        "crop": {"geometry": {"rect": {"x0": 0.06, "y0": 0.05, "x1": 0.94, "y1": 0.95}, "angle": 4.0}}
    })
}

fn crop_only() -> Value {
    json!({"crop": edit_settings()["crop"].clone()})
}

/// Photo `path` imported (a copy: the library takes the file in, the case stays for `compare.py`).
fn import(s: &MobileSession, path: &Path) -> u64 {
    let dir = std::env::temp_dir().join(format!("lc-redeye-import-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let copy = dir.join(path.file_name().unwrap());
    std::fs::copy(path, &copy).unwrap();
    let r = s.import(vec![copy.to_string_lossy().to_string()], true, true).unwrap();
    r.imported[0]
}

fn png(s: &MobileSession, id: u64) -> Vec<u8> {
    s.export(id, r#"{"format": "png", "bitDepth": 8, "metadata": "none"}"#.into()).unwrap().bytes
}

/// `--files`: every picture of `dir` (not the `_mask` ones) through the app.
fn files(dir: &Path, work: &Path) {
    let out_dir = work.join("out");
    std::fs::create_dir_all(&out_dir).unwrap();
    let lib = std::env::temp_dir().join(format!("lc-redeye-files-{}", std::process::id()));
    let s = MobileSession::open(lib.join("library").to_string_lossy().to_string(), false).unwrap();
    let mut names: Vec<PathBuf> = std::fs::read_dir(dir).unwrap().map(|e| e.unwrap().path()).collect();
    names.sort();
    for path in names {
        let stem = path.file_stem().unwrap().to_string_lossy().to_string();
        let ext = path.extension().map(|e| e.to_string_lossy().to_lowercase()).unwrap_or_default();
        if stem.ends_with("_mask") || !matches!(ext.as_str(), "png" | "jpg" | "jpeg") {
            continue;
        }
        let id = import(&s, &path);
        s.open_photo(id).unwrap();
        std::fs::write(out_dir.join(format!("{stem}_before.png")), png(&s, id)).unwrap();
        let reference = s.execute("redeye.auto".into(), r#"{"faceCheck": false}"#.into()).unwrap();
        std::fs::write(out_dir.join(format!("{stem}_ref.png")), png(&s, id)).unwrap();
        std::fs::write(out_dir.join(format!("{stem}_alpha.f32")), alpha_of(&s, id)).unwrap();
        let auto = s.execute("redeye.auto".into(), "{}".into()).unwrap();
        std::fs::write(out_dir.join(format!("{stem}_after.png")), png(&s, id)).unwrap();
        println!("{stem}: reference {reference}\n  auto {auto}");
    }
    let _ = std::fs::remove_dir_all(&lib);
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args[1] == "--files" {
        return files(Path::new(&args[2]), Path::new(&args[3]));
    }
    let (src, work) = (PathBuf::from(&args[1]), PathBuf::from(&args[2]));
    let manifest = args.get(3).map(PathBuf::from).unwrap_or_else(|| Path::new(env!("CARGO_MANIFEST_DIR")).join("../../tools/redeye-eval/portraits.csv"));
    let (cases_dir, out_dir) = (work.join("cases"), work.join("out"));
    std::fs::create_dir_all(&cases_dir).unwrap();
    std::fs::create_dir_all(&out_dir).unwrap();
    let lib = std::env::temp_dir().join(format!("lc-redeye-bench-{}", std::process::id()));
    let s = MobileSession::open(lib.join("library").to_string_lossy().to_string(), false).unwrap();
    let lm = FaceLandmarker::new().unwrap();
    let text = std::fs::read_to_string(&manifest).unwrap();
    let mut lines = text.lines();
    let head: Vec<&str> = lines.next().unwrap().split(',').collect();
    let col = |row: &[String], k: &str| row[head.iter().position(|h| *h == k).unwrap()].clone();
    let mut results = Vec::new();
    for line in lines.filter(|l| !l.trim().is_empty()) {
        // (the titles may hold commas: only the leading columns are read)
        let row: Vec<String> = line.split(',').map(str::to_string).collect();
        let (name, variant, pupil, people) = (col(&row, "name"), col(&row, "variant"), col(&row, "pupil").parse::<f32>().unwrap(), col(&row, "people"));
        let file = src.join(format!("{name}.jpg"));
        if !file.is_file() {
            println!("{name}: missing (not downloaded)");
            continue;
        }
        let long = if variant == "small" { 1000 } else { 2400 };
        let clean = load(&file, long);
        let object = matches!(variant.as_str(), "redobject" | "bigball");
        let (red, mask, eyes) = if object { red_object(&clean, &lm, &variant) } else { paint(&clean, &lm, &name, pupil, None) };
        if eyes.is_empty() && !object {
            println!("{name}: no open eye found to paint, left out");
            results.push(json!({"name": name, "variant": variant, "people": people, "skipped": "no open eye"}));
            continue;
        }
        let iris = iris_kind(&clean, &eyes);
        let (w, h) = (red.width(), red.height());
        let red_img = DynamicImage::ImageRgb8(red.clone());
        let mask_img = DynamicImage::ImageLuma8(image::GrayImage::from_raw(w, h, mask.clone()).unwrap());
        let (case_path, mask_path) = match variant.as_str() {
            "exif3" | "exif6" | "exif8" => {
                let o: u16 = variant[4..].parse().unwrap();
                let c = cases_dir.join(format!("{name}.jpg"));
                std::fs::write(&c, with_orientation(jpeg(&stored_for(&red_img, o), 95), o)).unwrap();
                let m = cases_dir.join(format!("{name}_mask.jpg"));
                std::fs::write(&m, with_orientation(jpeg(&DynamicImage::ImageRgb8(stored_for(&mask_img, o).to_rgb8()), 100), o)).unwrap();
                (c, m)
            }
            "dng" => {
                let c = cases_dir.join(format!("{name}.dng"));
                std::fs::write(&c, dng(&red)).unwrap();
                let m = cases_dir.join(format!("{name}_mask.png"));
                mask_img.to_rgb8().save(&m).unwrap();
                (c, m)
            }
            _ => {
                let c = cases_dir.join(format!("{name}.jpg"));
                std::fs::write(&c, jpeg(&red_img, 95)).unwrap();
                let m = cases_dir.join(format!("{name}_mask.png"));
                mask_img.to_rgb8().save(&m).unwrap();
                (c, m)
            }
        };
        let id = import(&s, &case_path);
        let mask_id = import(&s, &mask_path);
        s.open_photo(id).unwrap();
        let edit = variant == "edit";
        if edit {
            s.execute("develop.merge".into(), json!({"settings": edit_settings(), "label": "Edit"}).to_string()).unwrap();
        }
        // the reference method alone, for the comparison with the Python script (the files it can read, unedited)
        let compare = !edit && variant != "dng";
        if compare {
            s.execute("redeye.auto".into(), r#"{"faceCheck": false}"#.into()).unwrap();
            std::fs::write(out_dir.join(format!("{name}_ref.png")), png(&s, id)).unwrap();
            std::fs::write(out_dir.join(format!("{name}_alpha.f32")), alpha_of(&s, id)).unwrap();
            if std::env::var_os("REDEYE_BENCH_DIAG").is_some() {
                println!("{name} diagnose: {}", s.execute("redeye.diagnose".into(), "{}".into()).unwrap());
            }
            s.execute("develop.merge".into(), json!({"settings": {"red_eye": []}, "label": "Red Eye"}).to_string()).unwrap();
        }
        let t = std::time::Instant::now();
        let result = if variant == "tap" {
            // each eye tapped, as the tool's manual mode does
            let mut out = Vec::new();
            for e in &eyes {
                let point = json!([f64::from(e.cx) / f64::from(w), f64::from(e.cy) / f64::from(h)]);
                let res = s.execute("redeye.at".into(), json!({"point": point}).to_string()).unwrap();
                out.push(serde_json::from_str::<Value>(&res).unwrap_or(Value::Null));
            }
            json!(out)
        } else {
            serde_json::from_str::<Value>(&s.execute("redeye.auto".into(), "{}".into()).unwrap()).unwrap_or(Value::Null)
        };
        let ms = t.elapsed().as_secs_f64() * 1e3;
        std::fs::write(out_dir.join(format!("{name}_after.png")), png(&s, id)).unwrap();
        s.execute("develop.merge".into(), json!({"settings": {"red_eye": []}, "label": "Red Eye"}).to_string()).unwrap();
        std::fs::write(out_dir.join(format!("{name}_before.png")), png(&s, id)).unwrap();
        s.open_photo(mask_id).unwrap();
        if edit {
            s.execute("develop.merge".into(), json!({"settings": crop_only(), "label": "Crop"}).to_string()).unwrap();
        }
        std::fs::write(out_dir.join(format!("{name}_mask.png")), png(&s, mask_id)).unwrap();
        println!("{name} [{variant}]: {} eyes painted, {ms:.0} ms, {result}", eyes.len());
        results.push(json!({"name": name, "file": case_path.file_name().map(|f| f.to_string_lossy().to_string()), "variant": variant, "people": people, "eyes": eyes.len(), "pupil": pupil, "iris": iris, "compare": compare, "ms": ms, "result": result}));
    }
    std::fs::write(work.join("cases.json"), serde_json::to_string_pretty(&results).unwrap()).unwrap();
    let _ = std::fs::remove_dir_all(&lib);
}
