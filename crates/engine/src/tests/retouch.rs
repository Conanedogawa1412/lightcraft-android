//! The phone's Retouch tools: red eye changes, control points, face retouching, their state.

use serde_json::json;

use crate::Session;

fn active_dev(s: &Session) -> lightcraft_develop::DevelopSettings {
    (*s.develop_of(s.active().unwrap()).unwrap()).clone()
}

#[test]
fn red_eye_update_changes_one_eye() {
    let mut s = Session::with_demo();
    s.execute("redeye.add", &json!({"center": [0.3, 0.4], "rx": 0.03, "ry": 0.02})).unwrap();
    s.execute("redeye.update", &json!({"index": 0, "size": 0.06, "darken": 90, "pet": true, "center": [0.31, 0.41]})).unwrap();
    let e = active_dev(&s).red_eye[0];
    assert!((e.rx - 0.06).abs() < 1e-9 && (e.ry - 0.04).abs() < 1e-9, "the zone keeps its shape: {e:?}");
    assert_eq!((e.darken, e.pet), (90.0, true));
    assert_eq!(e.center, lightcraft_geom::Point::new(0.31, 0.41));
    assert!(s.execute("redeye.update", &json!({"index": 3})).is_err());
    let st = s.execute("retouch.state", &json!({})).unwrap();
    assert_eq!(st["redEyes"].as_array().unwrap().len(), 1);
    assert_eq!(st["redEyes"][0]["pet"], true);
}

#[test]
fn control_points_are_masks_of_their_own() {
    let mut s = Session::with_demo();
    let r = s.execute("selective.add", &json!({"x": 0.5, "y": 0.35, "radius": 0.1, "values": {"exposure": 0.5}})).unwrap();
    let id = r["id"].as_u64().unwrap() as u32;
    let d = active_dev(&s);
    let m = d.masks.iter().find(|m| m.id == id).unwrap();
    assert_eq!(m.role.as_deref(), Some("selective"));
    assert_eq!(m.components.len(), 2);
    assert_eq!(m.adjust.exposure, 0.5);
    s.execute("selective.update", &json!({"id": id, "x": 0.4, "y": 0.6, "radius": 0.2})).unwrap();
    let d = active_dev(&s);
    let m = d.masks.iter().find(|m| m.id == id).unwrap();
    let lightcraft_develop::MaskShape::Radial { center, rx, .. } = &m.components[0].shape else { panic!("a radial first") };
    assert_eq!((*center, *rx), (lightcraft_geom::Point::new(0.4, 0.6), 0.2));
    // a mask made in Masking isn't a control point
    s.execute("mask.add", &json!({"kind": "radial"})).unwrap();
    let other = active_dev(&s).masks.last().unwrap().id;
    assert!(s.execute("selective.update", &json!({"id": other, "radius": 0.2})).is_err());
    let st = s.execute("retouch.state", &json!({})).unwrap();
    assert_eq!(st["masks"].as_array().unwrap().len(), 1, "{st}");
    assert_eq!(st["masks"][0]["radius"], 0.2);
    // the render runs
    let photo = s.active().unwrap();
    assert!(s.render_now(photo, 200, 200).is_ok());
    // survives the settings JSON
    let d = active_dev(&s);
    assert_eq!(lightcraft_develop::DevelopSettings::from_json(&d.to_json()).unwrap(), d);
}

#[test]
fn face_retouch_keeps_a_skin_and_an_eyes_mask() {
    let mut s = Session::with_demo();
    assert!(s.execute("face.retouch", &json!({"smooth": 50})).is_err(), "no face yet");
    let faces = json!([{"eyes": [[0.55, 0.4], [0.45, 0.4]]}]);
    s.execute("face.retouch", &json!({"faces": faces})).unwrap();
    let st = s.execute("retouch.state", &json!({})).unwrap();
    let face = &st["face"];
    assert!((face["smooth"].as_f64().unwrap() - 35.0).abs() < 1e-6, "{st}");
    assert!((face["eyes"].as_f64().unwrap() - 25.0).abs() < 1e-6, "{st}");
    s.execute("face.retouch", &json!({"smooth": 80, "eyes": 10})).unwrap();
    let st = s.execute("retouch.state", &json!({})).unwrap();
    assert!((st["face"]["smooth"].as_f64().unwrap() - 80.0).abs() < 1e-6);
    assert!((st["face"]["light"].as_f64().unwrap() - 15.0).abs() < 1e-6, "light stays");
    assert!((st["face"]["eyes"].as_f64().unwrap() - 10.0).abs() < 1e-6);
    let d = active_dev(&s);
    assert_eq!(d.masks.iter().filter(|m| m.role.is_some()).count(), 2);
    let photo = s.active().unwrap();
    assert!(s.render_now(photo, 200, 200).is_ok());
    // finding the faces again keeps the amounts; finding none takes the masks away
    s.execute("face.retouch", &json!({"faces": faces})).unwrap();
    let st = s.execute("retouch.state", &json!({})).unwrap();
    assert!((st["face"]["smooth"].as_f64().unwrap() - 80.0).abs() < 1e-6);
    s.execute("face.retouch", &json!({"faces": []})).unwrap();
    assert_eq!(active_dev(&s).masks.iter().filter(|m| m.role.is_some()).count(), 0);
}

#[test]
fn a_brush_role_finds_its_mask() {
    let mut s = Session::with_demo();
    let stroke = |s: &mut Session, x: f64| {
        s.execute(
            "mask.brushStroke",
            &json!({"role": "brush.exposure", "name": "Exposure", "values": {"exposure": 0.7}, "points": [[x, 0.5], [x + 0.1, 0.5]]}),
        )
        .unwrap();
    };
    stroke(&mut s, 0.2);
    stroke(&mut s, 0.5);
    let d = active_dev(&s);
    let ms: Vec<_> = d.masks.iter().filter(|m| m.role.as_deref() == Some("brush.exposure")).collect();
    assert_eq!(ms.len(), 1);
    assert_eq!(ms[0].adjust.exposure, 0.7);
    assert_eq!(ms[0].name, "Exposure");
    let lightcraft_develop::MaskShape::Brush { strokes } = &ms[0].components[0].shape else { panic!() };
    assert_eq!(strokes.len(), 2);
}
