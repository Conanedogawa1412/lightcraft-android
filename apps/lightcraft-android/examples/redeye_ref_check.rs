//! Runs the Rust port of the red-eye reference on 8-bit pictures, for the comparison with the Python reference
//! (`tools/redeye-eval/compare.py`): `redeye_ref_check <in.png> <out.png> <alpha.f32>`, the corrected picture and the
//! opacity of every pixel (the most of the pupils', float32, row by row). `redeye_ref_check --lab <a.u8>` writes
//! OpenCV's a* of every 8-bit colour as the port computes it (R major, then G, then B).
use std::io::Write;

use lightcraft_pipeline::redeye_ref::{Rgb8, correct, lab_a8};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    if a[1] == "--lab" {
        let mut out = Vec::with_capacity(1 << 24);
        for r in 0..=255u8 {
            for g in 0..=255u8 {
                for b in 0..=255u8 {
                    out.push(lab_a8([r, g, b]));
                }
            }
        }
        std::fs::write(&a[2], out).expect("write");
        return;
    }
    let img = image::open(&a[1]).expect("picture").to_rgb8();
    let (w, h) = (img.width() as usize, img.height() as usize);
    let (out, pupils) = correct(Rgb8 { data: img.as_raw(), w, h }, 0.45, |_| true);
    image::RgbImage::from_raw(w as u32, h as u32, out).expect("size").save(&a[2]).expect("save");
    let mut alpha = vec![0f32; w * h];
    for p in &pupils {
        for y in 0..p.h {
            for x in 0..p.w {
                let k = (p.y0 + y) * w + p.x0 + x;
                alpha[k] = alpha[k].max(p.alpha[y * p.w + x]);
            }
        }
        println!("{} {} {:.1} {}", p.cand.cx.round(), p.cand.cy.round(), p.cand.r, p.cand.score);
    }
    let mut f = std::fs::File::create(&a[3]).expect("alpha");
    f.write_all(&alpha.iter().flat_map(|v| v.to_le_bytes()).collect::<Vec<u8>>()).expect("write");
}
