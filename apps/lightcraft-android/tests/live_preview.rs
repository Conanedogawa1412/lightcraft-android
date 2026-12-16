//! The live preview as the phone draws it: the view drawn by the GPU into its "window" (here a texture, read back),
//! while a slider moves. Each picture the window shows must follow the slider, drafts during the drag and the full
//! render on release, without opening the photo again.
//!
//! Needs a Vulkan device: on a machine without a GPU, Mesa's lavapipe with
//! `LIGHTCRAFT_GPU_ALLOW_SOFTWARE=1`; and `LIGHTCRAFT_VIEW_HEADLESS=1` (the view's device off Android). Skipped
//! (passes) without them or without a device:
//!
//!     LIGHTCRAFT_VIEW_HEADLESS=1 LIGHTCRAFT_GPU_ALLOW_SOFTWARE=1 cargo test --release -p lightcraft-android --test live_preview
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::print_stdout, clippy::cast_precision_loss)]

use lightcraft_android::MobileSession;

const W: u32 = 320;
const H: u32 = 480;

/// The mean brightness of the photo's part of the picture (the background left out).
fn mean(img: &lightcraft_raster::Rgba8) -> f64 {
    let px: Vec<f64> = img.data.iter().map(|p| f64::from(p[0]) + f64::from(p[1]) + f64::from(p[2])).collect();
    px.iter().sum::<f64>() / px.len().max(1) as f64 / 3.0
}

fn session() -> Option<(std::sync::Arc<MobileSession>, u64)> {
    if std::env::var("LIGHTCRAFT_VIEW_HEADLESS").as_deref() != Ok("1") {
        println!("skipped: run with LIGHTCRAFT_VIEW_HEADLESS=1 (and LIGHTCRAFT_GPU_ALLOW_SOFTWARE=1 without a GPU)");
        return None;
    }
    let s = MobileSession::demo();
    let id = s.photos().first().expect("demo photos").id;
    s.open_photo(id).unwrap();
    match s.attach_view_offscreen(W, H) {
        Ok(gpu) => println!("view drawn by {gpu}"),
        Err(e) => {
            println!("skipped: no GPU for the view ({e:?})");
            return None;
        }
    }
    Some((s, id))
}

#[test]
fn every_picture_shown_follows_the_slider() {
    let Some((s, id)) = session() else { return };
    let first = s.present_view(id, W, H, false, false, None).unwrap().expect("a surface is attached");
    assert!(first.presented, "the first picture reached the window: {:?}", first.failure);
    let mut last = s.read_view_presented().expect("offscreen view");
    let mut last_mean = mean(&last);
    println!("open: {:.1} (direct {})", last_mean, first.direct);
    // a drag: drafts at each move, as the editor asks for them
    s.begin_adjustment("Exposure".into()).unwrap();
    for v in [0.4, 0.8, 1.2, 1.6] {
        s.set_control("light.exposure".into(), v).unwrap();
        let pv = s.present_view(id, W / 2, H / 2, true, false, None).unwrap().unwrap();
        assert!(pv.presented, "draft at {v} reached the window: {:?}", pv.failure);
        let shown = s.read_view_presented().unwrap();
        let m = mean(&shown);
        println!("draft exposure {v}: {m:.1} (direct {}, {}×{}, engine {:.2} ms, draw {:.2} ms)", pv.direct, pv.width, pv.height, pv.engine_ms, pv.present_ms);
        assert_ne!(shown.data, last.data, "the picture on screen changed at exposure {v}");
        assert!(m > last_mean, "brighter at exposure {v}: {m:.1} after {last_mean:.1}");
        (last, last_mean) = (shown, m);
    }
    s.end_adjustment().unwrap();
    // the release: the full-quality render, same exposure, so about as bright as the last draft
    let pv = s.present_view(id, W, H, false, false, None).unwrap().unwrap();
    assert!(pv.presented);
    let full = s.read_view_presented().unwrap();
    let m = mean(&full);
    println!("full on release: {m:.1} (direct {})", pv.direct);
    assert!((m - last_mean).abs() < 12.0, "the full render shows the last draft's exposure: {m:.1} vs {last_mean:.1}");
    // and back down: a step the other way shows at once too
    s.begin_adjustment("Exposure".into()).unwrap();
    s.set_control("light.exposure".into(), -1.0).unwrap();
    s.present_view(id, W / 2, H / 2, true, false, None).unwrap().unwrap();
    let darker = mean(&s.read_view_presented().unwrap());
    s.end_adjustment().unwrap();
    assert!(darker < m - 10.0, "darker at once: {darker:.1} after {m:.1}");
    assert!(first.frames_presented < pv.frames_presented, "frames are counted");
}

#[test]
fn the_long_press_and_the_comparison_never_leave_a_frozen_picture() {
    let Some((s, id)) = session() else { return };
    s.present_view(id, W, H, false, false, None).unwrap().unwrap();
    let after = s.read_view_presented().unwrap();
    // the long press: the original, then the edit again
    s.execute("develop.set".into(), r#"{"values": {"light.exposure": 1.5}}"#.into()).unwrap();
    s.present_view(id, W, H, false, true, None).unwrap().unwrap();
    let original = s.read_view_presented().unwrap();
    s.present_view(id, W, H, false, false, None).unwrap().unwrap();
    let edited = s.read_view_presented().unwrap();
    assert_ne!(original.data, edited.data, "the long press shows the original, the release the edit");
    assert!(mean(&edited) > mean(&after) + 5.0, "the edit made since shows: {:.1} vs {:.1}", mean(&edited), mean(&after));
    // the comparison, then a slider: the "after" side still follows
    assert!(s.present_compare_before(id, W, H).unwrap());
    s.execute("develop.set".into(), r#"{"values": {"light.exposure": -1.0}}"#.into()).unwrap();
    s.present_view(id, W, H, true, false, None).unwrap().unwrap();
    let darker = s.read_view_presented().unwrap();
    s.clear_compare();
    assert!(mean(&darker) < mean(&edited) - 5.0, "after a comparison, the picture still follows the edits");
}
