//! Red eye on real photos, through the app's own session: each JPEG of a folder is imported, `redeye.auto` corrects
//! it, and the photo is exported before and after (full size) with the detection's timings; then the face tool's
//! faces (`faces.find`) and the blemish search (`spot.findBlemishes`) are printed.
//!
//! `cargo run --release -p lightcraft-android --example redeye_eval -- <in folder> <out folder>`

use std::path::PathBuf;

use lightcraft_android::MobileSession;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let (input, output) = (PathBuf::from(&args[1]), PathBuf::from(&args[2]));
    std::fs::create_dir_all(&output).unwrap();
    let lib = std::env::temp_dir().join(format!("lc-redeye-{}", std::process::id()));
    let s = MobileSession::open(lib.join("library").to_string_lossy().to_string(), false).unwrap();
    let mut files: Vec<PathBuf> =
        std::fs::read_dir(&input).unwrap().filter_map(|e| e.ok().map(|e| e.path())).filter(|p| p.extension().is_some_and(|e| e == "jpg")).collect();
    files.sort();
    for file in files {
        let name = file.file_stem().unwrap().to_string_lossy().to_string();
        let copy = lib.join(format!("{name}.jpg"));
        std::fs::copy(&file, &copy).unwrap();
        let report = s.import(vec![copy.to_string_lossy().to_string()], true, true).unwrap();
        let id = report.imported[0];
        s.open_photo(id).unwrap();
        let before = s.export(id, r#"{"format": "jpeg", "quality": 92}"#.into()).unwrap();
        std::fs::write(output.join(format!("{name}_before.jpg")), &before.bytes).unwrap();
        // twice: the first loads the networks (and offers them the GPU), the second is the steady time
        let first = s.execute("redeye.auto".into(), r#"{"darken": 60}"#.into()).unwrap();
        let r = s.execute("redeye.auto".into(), r#"{"darken": 60}"#.into()).unwrap();
        let after = s.export(id, r#"{"format": "jpeg", "quality": 92}"#.into()).unwrap();
        std::fs::write(output.join(format!("{name}_after.jpg")), &after.bytes).unwrap();
        println!("{name}: {r}  (first call {first})");
        // the face tool's faces and the blemish search, on the same photo
        let faces = s.execute("faces.find".into(), "{}".into()).unwrap();
        let blemishes = s.execute("spot.findBlemishes".into(), r#"{"add": false}"#.into()).unwrap();
        println!("{name}: faces {faces}\n{name}: blemishes {blemishes}");
    }
    let _ = std::fs::remove_dir_all(&lib);
}
