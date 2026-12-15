//! How long the editor's renders take, stage by stage, through the same API the Android app calls.
//!
//!     cargo run --release -p lightcraft-android --example bench_render -- <dir with bench.jpg and bench.ppm>
//!
//! `bench.ppm` (16-bit linear camera RGB, black 64, white 4095) is mosaicked to an RGGB Bayer DNG
//! (lossless JPEG, as phones write them) next to it, then both files are imported into a fresh
//! library and timed: opening, the first (cold) and a warm full view, slider drags at draft size
//! (exposure: per-pixel; clarity: a spatial plane; white balance) and the full render on release.
//! `LIGHTCRAFT_PROFILE=1` makes the pipeline print each stage's time; `LIGHTCRAFT_GPU=0` forces
//! the CPU.
#![allow(clippy::print_stdout, clippy::unwrap_used, clippy::expect_used, clippy::panic, clippy::cast_precision_loss)]

use std::path::{Path, PathBuf};
use std::time::Instant;

use lightcraft_android::MobileSession;
use lightcraft_raw::{BlackLevel, Cfa, ColorData, DngCompression, DngWriteOptions, Mat3, Metadata, RawData, RawFormat, RawImage, Rect, write_dng};

/// The editor's photo area on a Pixel 9 Pro upright (px), as `AppViewModel.requestView` asks.
const VIEW: (u32, u32) = (1280, 1900);
/// The app's draft budget (`DRAFT_PIXELS`), and the share of the view drafts used before it (0.6).
const DRAFT_PIXELS: f64 = 350_000.0;
const OLD_DRAFT: f64 = 0.6;
const MOVES: usize = 15;

fn main() {
    let dir = PathBuf::from(std::env::args().nth(1).expect("usage: bench_render <dir>"));
    let dng = dir.join("bench.dng");
    if !dng.is_file() {
        write_bench_dng(&dir.join("bench.ppm"), &dng);
    }
    let lib = dir.join("library");
    let _ = std::fs::remove_dir_all(&lib);
    let s = MobileSession::open(lib.display().to_string(), false).expect("library");
    let report = s.import(vec![dir.join("bench.jpg").display().to_string(), dng.display().to_string()], false, true).expect("import");
    assert!(report.failed.is_empty(), "{:?}", report.failed);
    for id in report.imported {
        let p = s.photo(id).unwrap();
        println!("\n== {} ({}, {}×{}) ==", p.file_name, p.format, p.width, p.height);
        bench_photo(&s, id);
    }
}

fn ms(t: Instant) -> f64 {
    t.elapsed().as_secs_f64() * 1e3
}

fn median(mut v: Vec<f64>) -> f64 {
    v.sort_by(f64::total_cmp);
    v[v.len() / 2]
}

fn bench_photo(s: &MobileSession, id: u64) {
    let t = Instant::now();
    s.open_photo(id).unwrap();
    println!("open_photo                      {:8.1} ms", ms(t));
    let t = Instant::now();
    let q = s.render_quick_view(id, VIEW.0);
    println!("quick view (shown at once)      {:8.1} ms  {:?}", ms(t), q.map(|i| (i.width, i.height)));
    let t = Instant::now();
    let full = s.render_view(id, VIEW.0, VIEW.1, false, false, None).unwrap();
    println!("first full view (cold)          {:8.1} ms  {}×{}", ms(t), full.width, full.height);
    let t = Instant::now();
    s.render_view(id, VIEW.0, VIEW.1, false, false, None).unwrap();
    println!("full view again (cached)        {:8.1} ms", ms(t));
    // what reaches the screen: the RGBA bytes cross UniFFI (one copy) and go into a Bitmap (another)
    let t = Instant::now();
    for _ in 0..10 {
        let a = full.rgba.clone();
        let b = a.clone();
        std::hint::black_box((a, b));
    }
    println!("2 copies of the full view       {:8.1} ms  ({:.1} MB each)", ms(t) / 10.0, full.rgba.len() as f64 / 1e6);

    let new_scale = (DRAFT_PIXELS / (f64::from(VIEW.0) * f64::from(VIEW.1))).sqrt().clamp(0.25, 0.5);
    let size = |k: f64| ((f64::from(VIEW.0) * k).round() as u32, (f64::from(VIEW.1) * k).round() as u32);
    let temp = if s.develop_controls().iter().any(|c| c.id == "wb.temp") { "wb.temp" } else { "wb.tempRel" };
    for (control, from, step) in [("light.exposure", 0.0, 0.05), ("effects.clarity", 0.0, 3.0), (temp, if temp == "wb.temp" { 5000.0 } else { 0.0 }, 40.0)] {
        for (name, k) in [("draft 0.6 (before)", OLD_DRAFT), ("draft budget (now)", new_scale)] {
            let (w, h) = size(k);
            s.begin_adjustment("bench".into()).unwrap();
            let mut times = Vec::new();
            let mut px = 0;
            for i in 0..MOVES {
                s.set_control(control.into(), from + step * (i as f64 + 1.0)).unwrap();
                let t = Instant::now();
                let r = s.render_view(id, w, h, true, false, None).unwrap();
                times.push(ms(t));
                px = r.width * r.height;
            }
            s.end_adjustment().unwrap();
            let m = median(times);
            println!("{control:16} {name:20} {m:8.1} ms/move ({:.2} MP, {:.0} fps)", f64::from(px) / 1e6, 1000.0 / m);
        }
        let t = Instant::now();
        s.render_view(id, VIEW.0, VIEW.1, false, false, None).unwrap();
        println!("{control:16} full on release       {:8.1} ms", ms(t));
        s.reset_control(control.into()).unwrap();
    }

    // the creative stage (phases 4 and 5): a full view with each effect on, a draft while it moves
    let (dw, dh) = size(new_scale);
    for (control, value) in [
        ("fx.glow", 60.0),
        ("fx.tonalMid", 60.0),
        ("fx.drama", 60.0),
        ("fx.hdr", 60.0),
        ("fx.vintage", 60.0),
        ("fx.leaks", 60.0),
        ("fx.grunge", 60.0),
        ("fx.frame", 2.0),
        ("fx.canvas", 20.0),
        ("lensBlur.amount", 60.0),
    ] {
        s.set_control(control.into(), value).unwrap();
        let t = Instant::now();
        s.render_view(id, VIEW.0, VIEW.1, false, false, None).unwrap();
        let full = ms(t);
        let t = Instant::now();
        s.render_view(id, dw, dh, true, false, None).unwrap();
        println!("{control:16} full view {full:8.1} ms, draft {:6.1} ms", ms(t));
        s.reset_control(control.into()).unwrap();
    }
    // the photo before, for the side by side comparison
    let t = Instant::now();
    s.render_view(id, VIEW.0, VIEW.1, false, true, None).unwrap();
    println!("before (side by side)           {:8.1} ms", ms(t));
    // an export at full size, JPEG 90
    let t = Instant::now();
    let out = s.export(id, String::new()).unwrap();
    println!("export JPEG full size           {:8.1} ms  {}×{} {:.1} MB", ms(t), out.width, out.height, out.bytes.len() as f64 / 1e6);
}

/// `ppm` (P6, 16-bit, linear camera RGB) as an RGGB Bayer DNG at `out`.
fn write_bench_dng(ppm: &Path, out: &Path) {
    let bytes = std::fs::read(ppm).expect("bench.ppm");
    let mut fields = Vec::new();
    let mut at = 0;
    while fields.len() < 4 {
        while bytes[at].is_ascii_whitespace() {
            at += 1;
        }
        let start = at;
        while !bytes[at].is_ascii_whitespace() {
            at += 1;
        }
        fields.push(String::from_utf8_lossy(&bytes[start..at]).into_owned());
    }
    at += 1;
    let (w, h): (usize, usize) = (fields[1].parse().unwrap(), fields[2].parse().unwrap());
    let rgb = &bytes[at..];
    let sample = |x: usize, y: usize, c: usize| {
        let i = ((y * w + x) * 3 + c) * 2;
        u16::from_be_bytes([rgb[i], rgb[i + 1]])
    };
    let mosaic: Vec<u16> = (0..h)
        .flat_map(|y| (0..w).map(move |x| (x, y)))
        .map(|(x, y)| match (y % 2, x % 2) {
            (0, 0) => sample(x, y, 0),
            (1, 1) => sample(x, y, 2),
            _ => sample(x, y, 1),
        })
        .collect();
    // XYZ (D65) → camera: linear sRGB scaled by the camera's response (0.5, 1, 0.65)
    let srgb = [[3.2406, -1.5372, -0.4986], [-0.9689, 1.8758, 0.0415], [0.0557, -0.2040, 1.0570]];
    let gains = [0.5, 1.0, 0.65];
    let m = Mat3(std::array::from_fn(|r| std::array::from_fn(|c| srgb[r][c] * gains[r])));
    let color = ColorData { illuminant: [21, 0], color_matrix: [Some(m), None], as_shot_neutral: Some(gains), ..Default::default() };
    let metadata = Metadata { make: Some("LightCraft".into()), model: Some("Bench".into()), ..Default::default() };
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
    let dng = write_dng(&raw, &DngWriteOptions { compression: DngCompression::Lj92 { tile: 256 }, ..Default::default() }).expect("write DNG");
    std::fs::write(out, dng).unwrap();
}
