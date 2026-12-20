use pockref_core::{CoreError, SceneEngine, ScenePatch};
use serde_json::{json, Value};

fn image(id: &str, x: f64) -> Value {
    json!({"id":id,"name":"reference.png","mimeType":"image/png", "intrinsicWidth":100,"intrinsicHeight":80,
        "center":{"x":x,"y":0.0,"extension":"point"},"displaySize":{"width":100.0,"height":80.0},
        "initialCenter":{"x":x,"y":0.0},"initialDisplaySize":{"width":100.0,"height":80.0},
        "source":{"path":"/immutable/a.bin","offset":18014398509481985_u64,"length":123,"hash":null},
        "scale":1.0,"rotationDegrees":0.0,"flipX":false,"flipY":false,"locked":false,
        "colorAdjust":{"brightness":0.0,"contrast":0.0,"saturation":0.0,"extension":true},"posterizeLevels":null,
        "extension":{"legacy":[1,2,3]}})
}

fn engine() -> SceneEngine {
    SceneEngine::new(json!({"images":[image("a",0.0),image("b",200.0)],"unknown":{"keep":"yes"}}))
        .unwrap()
}

fn apply(engine: &mut SceneEngine, command: Value) {
    engine.apply(command).unwrap();
}
fn translate(dx: f64) -> Value {
    json!({"type":"transform","ids":["a"],"dx":dx})
}
fn centers(engine: &SceneEngine) -> Vec<f64> {
    engine.scene()["images"]
        .as_array()
        .unwrap()
        .iter()
        .map(|image| image["center"]["x"].as_f64().unwrap())
        .collect()
}
fn order(engine: &SceneEngine) -> Vec<&str> {
    engine.scene()["images"]
        .as_array()
        .unwrap()
        .iter()
        .map(|image| image["id"].as_str().unwrap())
        .collect()
}

fn project_collection(records: &mut Value, delta: &Value) {
    let removed = delta["removedIds"].as_array().unwrap();
    let items = records.as_array_mut().unwrap();
    items.retain(|record| !removed.contains(&record["id"]));
    for upsert in delta["upsert"].as_array().unwrap() {
        if let Some(old) = items.iter_mut().find(|record| record["id"] == upsert["id"]) {
            *old = upsert.clone();
        } else {
            items.push(upsert.clone());
        }
    }
    if let Some(order) = delta.get("order").and_then(Value::as_array) {
        items.sort_by_key(|record| order.iter().position(|id| *id == record["id"]).unwrap());
    }
}

fn project_patch(scene: &mut Value, patch: &ScenePatch) {
    let mut images = json!({"upsert":patch.images,"removedIds":patch.removed_image_ids});
    if let Some(order) = &patch.image_order {
        images["order"] = json!(order);
    }
    project_collection(&mut scene["images"], &images);
    if let Some(groups) = &patch.groups {
        project_collection(&mut scene["groups"], groups);
    }
    if let Some(markup) = patch.markup.as_ref().and_then(Value::as_object) {
        for (key, delta) in markup {
            if key == "activeMarkupLayerId" {
                scene[key] = delta.clone();
            } else {
                project_collection(&mut scene[key], delta);
            }
        }
    }
    if let Some(metadata) = &patch.metadata {
        for key in metadata["removedKeys"].as_array().unwrap() {
            scene.as_object_mut().unwrap().remove(key.as_str().unwrap());
        }
        for (key, value) in metadata["upsert"].as_object().unwrap() {
            scene[key] = value.clone();
        }
    }
}

#[test]
fn selection_transform_addresses_only_explicit_images_and_preserves_markup_and_sources() {
    let mut scene = markup_scene();
    scene["images"]
        .as_array_mut()
        .unwrap()
        .push(image("b", 200.0));
    scene["groups"][0]["imageIds"] = json!(["a", "b"]);
    let mut engine = SceneEngine::new(scene).unwrap();
    let baseline = engine.scene().clone();
    let patch = engine
        .apply(json!({"type":"transformSelection","ids":["a"],
        "pivot":{"x":0,"y":0},"scale":2,"rotationDegrees":90,"dx":5,"dy":-3}))
        .unwrap();
    assert_eq!((patch.previous_revision, patch.revision), (0, 1));
    assert_eq!(patch.images.len(), 1);
    assert_eq!(engine.scene()["images"][0]["center"]["x"], 5.0);
    assert_eq!(engine.scene()["images"][0]["center"]["y"], -3.0);
    assert_eq!(engine.scene()["images"][0]["center"]["extension"], "point");
    assert_eq!(engine.scene()["images"][0]["scale"], 2.0);
    assert_eq!(engine.scene()["images"][0]["rotationDegrees"], 90.0);
    for key in ["source", "initialCenter", "initialDisplaySize", "extension"] {
        assert_eq!(engine.scene()["images"][0][key], baseline["images"][0][key]);
    }
    assert_eq!(engine.scene()["images"][1], baseline["images"][1]);
    for key in ["groups", "markupStrokes", "markupTexts"] {
        assert_eq!(engine.scene()[key], baseline[key]);
    }
    let transformed = engine.scene().clone();
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene(), &baseline);
    assert!(!engine.snapshot().can_undo);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(engine.scene(), &transformed);
}

#[test]
fn selection_transform_clamps_each_scale_and_uses_effective_scale_around_pivot() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"upsertImages","images":[
        {"id":"a","scale":4}, {"id":"b","scale":0.2}]}),
    );
    engine
        .apply(json!({"type":"transformSelection","ids":["a","b"],
        "pivot":{"x":100,"y":0},"scale":3,"rotationDegrees":90,"dx":5,"dy":7}))
        .unwrap();
    let images = engine.scene()["images"].as_array().unwrap();
    for (image, expected_y, expected_scale) in [(&images[0], -193.0, 8.0), (&images[1], 307.0, 0.6)]
    {
        assert!((image["center"]["x"].as_f64().unwrap() - 105.0).abs() < 1e-9);
        assert!((image["center"]["y"].as_f64().unwrap() - expected_y).abs() < 1e-9);
        assert!((image["scale"].as_f64().unwrap() - expected_scale).abs() < 1e-9);
    }
    apply(
        &mut engine,
        json!({"type":"transformSelection","ids":["a","b"],
        "pivot":{"x":0,"y":0},"scale":0.0001}),
    );
    assert_eq!(engine.scene()["images"][0]["scale"], 0.1);
    assert_eq!(engine.scene()["images"][1]["scale"], 0.1);
}

#[test]
fn selection_rotation_preserves_legacy_scale_and_explicit_identity_scaling_clamps() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"upsertImages","images":[
        {"id":"a","scale":0.01}, {"id":"b","scale":12}]}),
    );
    apply(
        &mut engine,
        json!({"type":"transformSelection","imageIds":["a","b"],
        "pivot":{"x":100,"y":0},"rotationDegrees":90}),
    );
    assert_eq!(engine.scene()["images"][0]["scale"], 0.01);
    assert_eq!(engine.scene()["images"][1]["scale"], 12);
    assert_eq!(engine.scene()["images"][0]["center"]["y"], -100.0);
    assert_eq!(engine.scene()["images"][1]["center"]["y"], 100.0);
    apply(
        &mut engine,
        json!({"type":"transformSelection","ids":["a","b"],
        "pivot":{"x":100,"y":0},"scale":1}),
    );
    assert_eq!(engine.scene()["images"][0]["scale"], 0.1);
    assert_eq!(engine.scene()["images"][1]["scale"], 8.0);
}

#[test]
fn interactive_selection_rotation_clamps_legacy_scales_without_scaling_center_offsets() {
    let mut scene = json!({"images":[image("a",0.0),image("b",200.0)]});
    scene["images"][0]["scale"] = json!(0.01);
    scene["images"][1]["scale"] = json!(12);
    let mut engine = SceneEngine::new(scene).unwrap();
    let before = engine.scene().clone();
    let patch = engine
        .apply(json!({"type":"transformSelection","ids":["a","b"],
        "interactive":true,"pivot":{"x":100,"y":0},"scale":1,
        "rotationDegrees":90,"dx":5,"dy":7}))
        .unwrap();
    assert_eq!(patch.images.len(), 2);
    for (index, scale, y) in [(0, 0.1, -93.0), (1, 8.0, 107.0)] {
        let image = &engine.scene()["images"][index];
        assert_eq!(image["scale"], scale);
        assert!((image["center"]["x"].as_f64().unwrap() - 105.0).abs() < 1e-9);
        assert!((image["center"]["y"].as_f64().unwrap() - y).abs() < 1e-9);
        assert_eq!(image["rotationDegrees"], 90.0);
    }
    let after = engine.scene().clone();
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene(), &before);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(engine.scene(), &after);
}

#[test]
fn raw_gesture_transform_applies_single_image_pivot_pan_and_rotation() {
    let mut scene = json!({"images":[image("a",40.0)]});
    scene["images"][0]["center"]["y"] = json!(30.0);
    scene["images"][0]["initialCenter"]["y"] = json!(30.0);
    let mut engine = SceneEngine::new(scene).unwrap();
    let patch = engine
        .apply(
            json!({"type":"transformSelection","interactive":true,"ids":["a"],
            "rotationDegrees":10,"gestureInput":{
                "scaleChange":1.1,"canvasScale":2,"screenPan":{"x":10,"y":-4},
                "worldPivot":{"x":0,"y":0}
            }}),
        )
        .unwrap();
    assert_eq!(patch.revision, 1);
    let transformed = &engine.scene()["images"][0];
    let radians = 10_f64.to_radians();
    let expected_x = 44.0 * radians.cos() - 33.0 * radians.sin() + 5.0;
    let expected_y = 44.0 * radians.sin() + 33.0 * radians.cos() - 2.0;
    assert!((transformed["center"]["x"].as_f64().unwrap() - expected_x).abs() < 1e-4);
    assert!((transformed["center"]["y"].as_f64().unwrap() - expected_y).abs() < 1e-4);
    assert!((transformed["scale"].as_f64().unwrap() - 1.1).abs() < 1e-6);
    assert_eq!(transformed["rotationDegrees"], 10.0);
}

#[test]
fn raw_group_gesture_clamps_scale_compensates_near_pivot_and_falls_back_for_far_pivot() {
    let mut scene = json!({"images":[image("a",-50.0),image("b",50.0)]});
    scene["images"][0]["displaySize"] = json!({"width":80.0,"height":40.0});
    scene["images"][1]["displaySize"] = json!({"width":80.0,"height":40.0});
    scene["images"][0]["scale"] = json!(7.5);
    scene["images"][1]["scale"] = json!(7.5);
    let mut close = SceneEngine::new(scene.clone()).unwrap();
    close
        .apply(
            json!({"type":"transformSelection","interactive":true,"ids":["a","b"],
            "rotationDegrees":0,"gestureInput":{
                "scaleChange":1.2,"canvasScale":2,"screenPan":{"x":0,"y":0},
                "worldPivot":{"x":10,"y":5}
            }}),
        )
        .unwrap();
    let close_images = close.scene()["images"].as_array().unwrap();
    assert_eq!(close_images[0]["scale"], 8.0);
    assert_eq!(close_images[1]["scale"], 8.0);
    assert!((close_images[0]["center"]["x"].as_f64().unwrap() + 53.958_333).abs() < 1e-4);
    assert!((close_images[1]["center"]["x"].as_f64().unwrap() - 52.708_333).abs() < 1e-4);
    assert!((close_images[0]["center"]["y"].as_f64().unwrap() + 0.3125).abs() < 1e-5);

    let mut far = SceneEngine::new(scene).unwrap();
    far.apply(
        json!({"type":"transformSelection","interactive":true,"ids":["a","b"],
        "rotationDegrees":0,"gestureInput":{
            "scaleChange":1.2,"canvasScale":2,"screenPan":{"x":0,"y":0},
            "worldPivot":{"x":100000,"y":-100000}
        }}),
    )
    .unwrap();
    let far_images = far.scene()["images"].as_array().unwrap();
    assert!((far_images[0]["center"]["x"].as_f64().unwrap() + 53.333_333).abs() < 1e-4);
    assert!((far_images[1]["center"]["x"].as_f64().unwrap() - 53.333_333).abs() < 1e-4);
    assert_eq!(far_images[0]["center"]["y"], 0.0);
}

#[test]
fn malformed_raw_gesture_inputs_return_errors_without_panicking() {
    let invalid_samples = [
        json!({"type":"transformSelection","interactive":true,"ids":["a"],"gestureInput":{}}),
        json!({"type":"transformSelection","interactive":true,"ids":["a"],"gestureInput":{
            "scaleChange":0,"canvasScale":1,"screenPan":{"x":0,"y":0},"worldPivot":null}}),
        json!({"type":"transformSelection","interactive":true,"ids":["a"],"gestureInput":{
            "scaleChange":1,"canvasScale":0,"screenPan":{"x":0,"y":0},"worldPivot":null}}),
        json!({"type":"transformSelection","interactive":false,"ids":["a"],"gestureInput":{
            "scaleChange":1,"canvasScale":1,"screenPan":{"x":0,"y":0},"worldPivot":null}}),
        json!({"type":"transformSelection","interactive":true,"ids":["a"],"gestureInput":{
            "scaleChange":1,"canvasScale":1,"screenPan":{"x":1e100,"y":0},"worldPivot":null}}),
    ];
    for sample in invalid_samples {
        let mut engine = engine();
        let before = engine.snapshot();
        assert!(engine.apply(sample).is_err());
        assert_eq!(engine.snapshot(), before);
    }
}

#[test]
fn interactive_selection_pure_pan_preserves_legacy_scale_and_ignores_pivot_distance() {
    for scale in [None, Some(1.0)] {
        let mut scene = json!({"images":[image("a",1.0),image("b",200.0)]});
        scene["images"][0]["scale"] = json!(0.01);
        scene["images"][1]["scale"] = json!(12);
        let mut engine = SceneEngine::new(scene).unwrap();
        let before = engine.scene().clone();
        let mut command = json!({"type":"transformSelection","ids":["a","b"],
            "interactive":true,"pivot":{"x":1e308,"y":-1e308},"dx":5,"dy":7});
        if let Some(scale) = scale {
            command["scale"] = json!(scale);
        }
        let patch = engine.apply(command).unwrap();
        assert_eq!(patch.images.len(), 2);
        for (index, x) in [(0, 6.0), (1, 205.0)] {
            let image = &engine.scene()["images"][index];
            assert_eq!(image["center"]["x"], x);
            assert_eq!(image["center"]["y"], 7.0);
            assert_eq!(image["scale"], before["images"][index]["scale"]);
            assert_eq!(
                image["rotationDegrees"],
                before["images"][index]["rotationDegrees"]
            );
        }
        apply(&mut engine, json!({"type":"undo"}));
        assert_eq!(engine.scene(), &before);
    }
}

#[test]
fn selection_explicit_false_retains_toolbar_identity_scale_clamping() {
    let mut scene = json!({"images":[image("a",0.0)]});
    scene["images"][0]["scale"] = json!(0.01);
    let mut engine = SceneEngine::new(scene).unwrap();
    apply(
        &mut engine,
        json!({"type":"transformSelection","ids":["a"],
        "interactive":false,"pivot":{"x":10,"y":0},"scale":1}),
    );
    assert_eq!(engine.scene()["images"][0]["scale"], 0.1);
    assert_eq!(engine.scene()["images"][0]["center"]["x"], -90.0);
}

#[test]
fn selection_explicit_markup_ids_move_exact_unlocked_members_with_one_batch_undo() {
    let mut engine = SceneEngine::new(markup_scene()).unwrap();
    let before = engine.scene().clone();
    let mut projected = before.clone();
    let sample = json!({"type":"transformSelection","ids":["a"],"interactive":true,
        "pivot":{"x":0,"y":0},"dx":3,"dy":4,
        "markupIds":["outside","locked","note"]});
    let patch = engine
        .apply_gesture_batch(vec![sample.clone(), sample])
        .unwrap();
    assert_eq!((patch.previous_revision, patch.revision), (0, 1));
    assert_eq!(patch.images.len(), 1);
    assert_eq!(engine.scene()["images"][0]["center"]["x"], 6.0);
    assert_eq!(
        engine.scene()["markupStrokes"][0],
        before["markupStrokes"][0]
    );
    assert_eq!(engine.scene()["markupStrokes"][1]["points"][0]["x"], 51.0);
    assert_eq!(engine.scene()["markupStrokes"][1]["points"][0]["y"], 8.0);
    assert_eq!(
        engine.scene()["markupStrokes"][2],
        before["markupStrokes"][2]
    );
    assert_eq!(engine.scene()["markupTexts"][0]["position"]["x"], 6.0);
    assert_eq!(engine.scene()["markupTexts"][0]["position"]["y"], 8.0);
    assert_eq!(
        patch.markup.as_ref().unwrap()["markupStrokes"]["upsert"]
            .as_array()
            .unwrap()
            .len(),
        1
    );
    project_patch(&mut projected, &patch);
    assert_eq!(&projected, engine.scene());
    let after = engine.scene().clone();
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene(), &before);
    assert!(!engine.snapshot().can_undo);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(engine.scene(), &after);
}

#[test]
fn selection_markup_stays_fixed_when_image_edit_policy_blocks_every_target() {
    for policy in [
        json!({"globalImageLock":true}),
        json!({"requiresGroupFlattening":true}),
        json!({"editingGroupId":"another-group"}),
    ] {
        let mut engine = SceneEngine::new(markup_scene()).unwrap();
        let before = engine.snapshot();
        apply(
            &mut engine,
            json!({"type":"transformSelection","ids":["a"],
            "interactive":true,"pivot":{"x":0,"y":0},"dx":3,"dy":4,
            "markupIds":["note"],"policy":policy}),
        );
        assert_eq!(engine.snapshot(), before);
    }
}

#[test]
fn invalid_selection_markup_ids_and_interactive_values_preserve_active_gesture_atomically() {
    let mut engine = SceneEngine::new(markup_scene()).unwrap();
    apply(&mut engine, json!({"type":"beginGesture"}));
    apply(&mut engine, translate(1.0));
    let sample = json!({"type":"transformSelection","ids":["a"],"interactive":true,
        "pivot":{"x":0,"y":0},"dx":3,"markupIds":["note"]});
    for (key, value) in [
        ("markupIds", json!(["note", "missing"])),
        ("markupIds", json!(["note", "note"])),
        ("markupIds", json!(["note", 1])),
        ("markupIds", json!([""])),
        ("markupIds", Value::Null),
        ("markupIds", json!("note")),
        ("interactive", json!("true")),
        ("interactive", Value::Null),
    ] {
        let before = engine.snapshot();
        let mut invalid = sample.clone();
        invalid[key] = value;
        assert!(engine
            .apply_gesture_batch(vec![sample.clone(), invalid])
            .is_err());
        assert_eq!(engine.snapshot(), before);
    }
    apply(&mut engine, json!({"type":"cancelGesture"}));
}

#[test]
fn discrete_transform_and_crop_honor_image_group_global_and_editor_policies() {
    for command in [
        json!({"type":"transformSelection","ids":["a"],"pivot":{"x":0,"y":0},"scale":2}),
        json!({"type":"crop","imageId":"a","cropRect":{"left":0,"top":0,"right":0.5,"bottom":1}}),
    ] {
        for policy in [
            json!({"globalImageLock":true}),
            json!({"requiresGroupFlattening":true}),
            json!({"editingGroupId":"another-group"}),
        ] {
            let mut engine = engine();
            let mut command = command.clone();
            command["policy"] = policy;
            let baseline = engine.snapshot();
            engine.apply(command).unwrap();
            assert_eq!(engine.snapshot(), baseline);
        }
        let mut scene = json!({"images":[image("a",0.0)]});
        scene["images"][0]["locked"] = json!(true);
        let mut locked = SceneEngine::new(scene).unwrap();
        let baseline = locked.snapshot();
        locked.apply(command.clone()).unwrap();
        assert_eq!(locked.snapshot(), baseline);
        let mut grouped = SceneEngine::new(json!({"images":[image("a",0.0)],
            "groups":[{"id":"g","imageIds":["a"],"positionLocked":true}]}))
        .unwrap();
        let baseline = grouped.snapshot();
        grouped.apply(command).unwrap();
        assert_eq!(grouped.snapshot(), baseline);
    }
}

#[test]
fn invalid_selection_commands_and_partial_batch_edits_roll_back_atomically() {
    let mut engine = engine();
    for command in [
        json!({"type":"transformSelection","ids":["a"],"scale":2}),
        json!({"type":"transformSelection","ids":["missing"],"pivot":{"x":0,"y":0}}),
        json!({"type":"transformSelection","ids":["a","a"],"pivot":{"x":0,"y":0}}),
        json!({"type":"transformSelection","ids":["a"],"scale":0,"pivot":{"x":0,"y":0}}),
        json!({"type":"transformSelection","ids":["a"],"scale":-2,"pivot":{"x":0,"y":0}}),
        json!({"type":"transformSelection","ids":["b"],"scale":8,
            "pivot":{"x":-1e308,"y":0}}),
        json!({"type":"transformSelection","ids":["a"],"scale":2,
            "pivot":{"x":0,"y":0},"policy":{"globalImageLock":0}}),
        json!({"type":"transformSelection","ids":["a"],"scale":2,
            "pivot":{"x":0,"y":0},"policy":{"editingGroupId":5}}),
    ] {
        let before = engine.snapshot();
        assert!(engine
            .apply(json!({"type":"batch","commands":[
            {"type":"setMetadata","metadata":{"name":"partial"}},command]}))
            .is_err());
        assert_eq!(engine.snapshot(), before);
    }
}

#[test]
fn crop_uses_pixel_aspect_and_retains_pose_source_and_extensions_with_undo_redo() {
    let mut wide = image("wide", 40.0);
    wide["intrinsicWidth"] = json!(1600);
    wide["intrinsicHeight"] = json!(900);
    wide["displaySize"] = json!({"width":800,"height":450,"extension":"size"});
    wide["cropRect"] = json!({"left":0,"top":0,"right":1,"bottom":1,"extension":"crop"});
    wide["flipX"] = json!(true);
    wide["rotationDegrees"] = json!(35);
    let mut engine = SceneEngine::new(json!({"images":[wide]})).unwrap();
    let baseline = engine.scene().clone();
    let patch = engine
        .apply(json!({"type":"crop","imageId":"wide",
        "cropRect":{"left":0.21875,"top":0,"right":0.78125,"bottom":1}}))
        .unwrap();
    assert_eq!(patch.revision, 1);
    assert_eq!(engine.scene()["images"][0]["displaySize"]["width"], 450.0);
    assert_eq!(engine.scene()["images"][0]["displaySize"]["height"], 450.0);
    assert_eq!(
        engine.scene()["images"][0]["displaySize"]["extension"],
        "size"
    );
    assert_eq!(engine.scene()["images"][0]["cropRect"]["extension"], "crop");
    for key in [
        "source",
        "center",
        "scale",
        "rotationDegrees",
        "flipX",
        "initialDisplaySize",
    ] {
        assert_eq!(engine.scene()["images"][0][key], baseline["images"][0][key]);
    }
    let cropped = engine.scene().clone();
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene(), &baseline);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(engine.scene(), &cropped);
}

#[test]
fn crop_fits_tall_aspect_and_full_extent_clears_stored_crop_with_float_thresholds() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"crop","imageId":"a",
        "cropRect":{"left":0,"top":0,"right":1,"bottom":0.5}}),
    );
    assert_eq!(engine.scene()["images"][0]["displaySize"]["width"], 100.0);
    assert_eq!(engine.scene()["images"][0]["displaySize"]["height"], 40.0);
    apply(
        &mut engine,
        json!({"type":"crop","imageId":"a","cropRect":null}),
    );
    assert_eq!(engine.scene()["images"][0]["cropRect"], Value::Null);
    assert_eq!(engine.scene()["images"][0]["displaySize"]["width"], 50.0);
    assert_eq!(engine.scene()["images"][0]["displaySize"]["height"], 40.0);
    apply(
        &mut engine,
        json!({"type":"crop","imageId":"b","cropRect":{
        "left":0.001_f32 as f64,"top":0.001_f32 as f64,
        "right":0.999_f32 as f64,"bottom":0.999_f32 as f64}}),
    );
    assert_eq!(engine.scene()["images"][1]["cropRect"], Value::Null);
}

#[test]
fn invalid_crops_reject_subpixel_minimum_size_and_out_of_range_rects_atomically() {
    let mut scene = json!({"images":[image("a",0.0)]});
    scene["images"][0]["intrinsicWidth"] = json!(4);
    let mut engine = SceneEngine::new(scene).unwrap();
    for rect in [
        json!({"left":0,"top":0,"right":0.2,"bottom":1}),
        json!({"left":0,"top":0,"right":1,"bottom":0.05_f32 as f64}),
        json!({"left":0,"top":0,"right":1,"bottom":0}),
        json!({"left":-0.1,"top":0,"right":1,"bottom":1}),
        json!({"left":0,"top":0,"right":1.01,"bottom":1}),
        json!({"left":0,"right":1,"bottom":1}),
    ] {
        let baseline = engine.snapshot();
        assert!(engine
            .apply(json!({"type":"batch","commands":[
            {"type":"upsertImages","images":[{"id":"a","name":"partial"}]},
            {"type":"crop","imageId":"a","cropRect":rect}]}))
            .is_err());
        assert_eq!(engine.snapshot(), baseline);
    }
}

#[test]
fn gesture_batches_accept_scene_diffs_and_join_explicit_history() {
    let mut engine = engine();
    let baseline = engine.scene().clone();
    apply(&mut engine, json!({"type":"beginGesture"}));
    let mut updated = image("a", 20.0);
    let first = engine
        .apply_gesture_batch(vec![json!({"type":"batch","commands":[
            {"type":"upsertImages","images":[updated]},
            {"type":"setMetadata","metadata":{"name":"Gesture"}}
        ]})])
        .unwrap();
    assert_eq!(first.revision, 1);
    assert!(!first.can_undo);
    updated = image("a", 40.0);
    let second = engine
        .apply_gesture_batch(vec![json!({"type":"upsertImages","images":[updated]})])
        .unwrap();
    assert_eq!(second.revision, 2);
    apply(&mut engine, json!({"type":"endGesture"}));
    let final_scene = engine.scene().clone();
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene(), &baseline);
    assert!(!engine.snapshot().can_undo);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(engine.scene(), &final_scene);
}

#[test]
fn gesture_diff_batch_failure_and_nested_history_commands_are_atomic() {
    let mut engine = engine();
    apply(&mut engine, json!({"type":"beginGesture"}));
    engine.apply_gesture_batch(vec![translate(10.0)]).unwrap();
    let baseline = engine.snapshot();
    for kind in [
        "beginGesture",
        "endGesture",
        "cancelGesture",
        "undo",
        "redo",
        "resetHistory",
        "replaceScene",
    ] {
        let error = engine.apply_gesture_batch(vec![json!({"type":"batch","commands":[
            {"type":"upsertImages","images":[image("a", 99.0)]}, {"type":kind,"scene":{}}
        ]})]);
        assert!(error.is_err(), "accepted {kind}");
        assert_eq!(engine.snapshot().revision, baseline.revision);
        assert_eq!(engine.scene(), &baseline.scene);
    }
    assert!(engine
        .apply_gesture_batch(vec![
            json!({"type":"upsertImages","images":[image("a",99.0)]}),
            json!({"type":"upsertImages","images":[{"id":"b","scale":-1}]})
        ])
        .is_err());
    assert_eq!(engine.snapshot().revision, baseline.revision);
    assert_eq!(engine.scene(), &baseline.scene);
    apply(&mut engine, json!({"type":"endGesture"}));
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(centers(&engine), [0.0, 200.0]);
}

#[test]
fn blank_scene_normalization_and_camel_case_serialization() {
    let engine = SceneEngine::new(json!({})).unwrap();
    assert_eq!(engine.scene()["images"], json!([]));
    assert_eq!(engine.scene()["defaultAlignment"], 4);
    assert_eq!(engine.scene()["backgroundColor"], u32::MAX);
    let serialized = serde_json::to_value(engine.snapshot()).unwrap();
    assert_eq!(serialized["canUndo"], false);
    assert!(serialized.get("can_undo").is_none());
}

#[test]
fn small_transform_patch_preserves_unknown_fields_and_u64_offsets() {
    let mut engine = engine();
    let patch = engine.apply(translate(20.0)).unwrap();
    assert_eq!((patch.previous_revision, patch.revision), (0, 1));
    assert_eq!(patch.images.len(), 1);
    assert!(patch.groups.is_none() && patch.markup.is_none() && patch.metadata.is_none());
    assert_eq!(
        patch.images[0]["source"]["offset"].as_u64(),
        Some(18014398509481985)
    );
    assert_eq!(patch.images[0]["center"]["extension"], "point");
    assert_eq!(engine.scene()["unknown"]["keep"], "yes");
    assert!(patch.can_undo);
}

#[test]
fn patches_emit_collection_deltas_and_only_changed_metadata_keys() {
    let mut first = json!({"id":"first","imageIds":["a"],"name":"First","extension":{"keep":true}});
    let second = json!({"id":"second","imageIds":["b"],"name":"Second"});
    let mut scene = json!({
        "images":[image("a",0.0),image("b",200.0)],
        "groups":[first.clone(),second.clone()],
        "markupStrokes":[
            {"id":"s1","points":[{"x":0,"y":0},{"x":1,"y":1}],"extension":"retained"},
            {"id":"s2","points":[{"x":2,"y":2},{"x":3,"y":3}]}
        ],
        "markupTexts":[{"id":"t1","text":"One","position":{"x":0,"y":0}},
            {"id":"t2","text":"Two","position":{"x":1,"y":1}}],
        "markupLayers":[{"id":"l1","name":"One"},{"id":"l2","name":"Two"}],
        "activeMarkupLayerId":"l1"
    });
    let mut engine = SceneEngine::new(scene.clone()).unwrap();
    first["name"] = json!("Changed");
    let patch = engine
        .apply(json!({"type":"batch","commands":[
            {"type":"setGroups","groups":[second.clone(),first.clone()]},
            {"type":"setMarkup","markupStrokes":[scene["markupStrokes"][1].clone(),
                {"id":"s1","points":[{"x":0,"y":0},{"x":5,"y":5}],"extension":"retained"}],
                "markupTexts":[scene["markupTexts"][1].clone()],
                "markupLayers":[scene["markupLayers"][1].clone(),scene["markupLayers"][0].clone()],
                "activeMarkupLayerId":"l2"},
            {"type":"setMetadata","metadata":{"name":"Changed","unknownNew":{"v":1}}}
        ]}))
        .unwrap();
    let groups = patch.groups.unwrap();
    assert_eq!(groups["upsert"].as_array().unwrap().len(), 1);
    assert_eq!(groups["upsert"][0]["id"], "first");
    assert_eq!(groups["removedIds"], json!([]));
    assert_eq!(groups["order"], json!(["second", "first"]));
    let markup = patch.markup.unwrap();
    assert_eq!(
        markup["markupStrokes"]["upsert"].as_array().unwrap().len(),
        1
    );
    assert_eq!(markup["markupStrokes"]["upsert"][0]["id"], "s1");
    assert_eq!(
        markup["markupStrokes"]["upsert"][0]["extension"],
        "retained"
    );
    assert_eq!(markup["markupTexts"]["removedIds"], json!(["t1"]));
    assert_eq!(markup["markupTexts"]["upsert"], json!([]));
    assert_eq!(markup["markupLayers"]["upsert"], json!([]));
    assert_eq!(markup["markupLayers"]["order"], json!(["l2", "l1"]));
    assert_eq!(markup["activeMarkupLayerId"], "l2");
    let metadata = patch.metadata.unwrap();
    assert_eq!(metadata["upsert"].as_object().unwrap().len(), 2);
    assert_eq!(metadata["upsert"]["name"], "Changed");
    assert_eq!(metadata["upsert"]["unknownNew"]["v"], 1);
    assert_eq!(metadata["removedKeys"], json!([]));

    let before = engine.scene().clone();
    let undo = engine.apply(json!({"type":"undo"})).unwrap();
    assert_eq!(
        engine.scene()["groups"],
        json!([scene["groups"][0], scene["groups"][1]])
    );
    assert_eq!(
        undo.groups.as_ref().unwrap()["order"],
        json!(["first", "second"])
    );
    assert_eq!(
        undo.markup.as_ref().unwrap()["markupTexts"]["upsert"][0]["id"],
        "t1"
    );
    let redo = engine.apply(json!({"type":"redo"})).unwrap();
    assert_eq!(engine.scene(), &before);
    assert_eq!(
        redo.markup.as_ref().unwrap()["markupTexts"]["removedIds"],
        json!(["t1"])
    );

    scene["groups"] = json!([second]);
    scene["markupStrokes"] = json!([scene["markupStrokes"][0]]);
    scene["markupTexts"] = json!([]);
    scene["markupLayers"] = json!([scene["markupLayers"][1]]);
    scene["activeMarkupLayerId"] = json!("l2");
    scene["name"] = json!("Scene");
    scene.as_object_mut().unwrap().remove("unknownNew");
    let synchronized = engine.synchronize(scene).unwrap();
    assert_eq!(
        synchronized.groups.as_ref().unwrap()["removedIds"],
        json!(["first"])
    );
    assert_eq!(
        synchronized.markup.as_ref().unwrap()["markupStrokes"]["removedIds"],
        json!(["s2"])
    );
    assert_eq!(
        synchronized.markup.as_ref().unwrap()["markupTexts"]["removedIds"],
        json!(["t2"])
    );
    assert_eq!(
        synchronized.markup.as_ref().unwrap()["markupLayers"]["removedIds"],
        json!(["l1"])
    );
    assert_eq!(
        synchronized.metadata.as_ref().unwrap()["removedKeys"],
        json!(["unknownNew"])
    );
    assert_eq!(
        synchronized.metadata.as_ref().unwrap()["upsert"]["name"],
        "Scene"
    );
    assert!(!synchronized.can_undo);
}

#[test]
fn collection_patch_order_is_sent_only_when_changed_and_empty_deltas_are_omitted() {
    let mut engine = SceneEngine::new(json!({"groups":[
        {"id":"a","imageIds":[]},{"id":"b","imageIds":[]}]}))
    .unwrap();
    let patch = engine
        .apply(json!({"type":"setGroups","groups":[
        {"id":"a","imageIds":[],"name":"A"},{"id":"b","imageIds":[]}]}))
        .unwrap();
    assert!(patch.groups.as_ref().unwrap().get("order").is_none());
    assert_eq!(
        patch.groups.as_ref().unwrap()["upsert"]
            .as_array()
            .unwrap()
            .len(),
        1
    );
    assert!(patch.markup.is_none() && patch.metadata.is_none());
    let unchanged = engine.apply(json!({"type":"batch","commands":[]})).unwrap();
    assert!(
        unchanged.groups.is_none() && unchanged.markup.is_none() && unchanged.metadata.is_none()
    );
}

#[test]
fn collection_and_metadata_patches_project_exactly_through_history_gestures_and_synchronize() {
    let mut engine = SceneEngine::new(json!({"images":[image("a",0.0)],
        "groups":[{"id":"g1","imageIds":["a"],"future":{"kept":true}},
            {"id":"g2","imageIds":["a"]}],
        "markupStrokes":[{"id":"s1","points":[{"x":0,"y":0}],"layerId":"l1"},
            {"id":"s2","points":[{"x":1,"y":1}],"layerId":"l2"}],
        "markupTexts":[{"id":"t1","text":"One","position":{"x":0,"y":0},"layerId":"l1"},
            {"id":"t2","text":"Two","position":{"x":2,"y":2},"layerId":"l2"}],
        "markupLayers":[{"id":"l1","future":true},{"id":"l2"},{"id":"l3"}],
        "activeMarkupLayerId":"l1","future":{"original":true}}))
    .unwrap();
    let mut projected = engine.scene().clone();
    let baseline = projected.clone();
    for command in [
        json!({"type":"batch","commands":[
            {"type":"setGroups","groups":[{"id":"g2","imageIds":["a"]},
                {"id":"g1","imageIds":["a"],"name":"Changed"}]},
            {"type":"setMarkup","markupStrokes":[{"id":"s1","points":[{"x":10,"y":0}],"layerId":"l1"}],
                "markupTexts":[{"id":"t1","text":"Changed","position":{"x":0,"y":0},"layerId":"l1"}],
                "markupLayers":[{"id":"l3"},{"id":"l1","future":true}],"activeMarkupLayerId":"l3"},
            {"type":"setMetadata","metadata":{"future":{"added":true},"newField":null,"name":"Updated"}}
        ]}),
        json!({"type":"undo"}),
        json!({"type":"redo"}),
        json!({"type":"beginGesture"}),
        json!({"type":"setGroups","groups":[{"id":"g1","imageIds":["a"],"name":"Gesture"}]}),
        json!({"type":"setMetadata","metadata":{"gestureField":{"new":true}}}),
        json!({"type":"cancelGesture"}),
        json!({"type":"undo"}),
    ] {
        let patch = engine.apply(command).unwrap();
        project_patch(&mut projected, &patch);
        assert_eq!(&projected, engine.scene());
    }
    assert_eq!(projected, baseline);
    let mut next = engine.scene().clone();
    next["groups"] = json!([]);
    next["markupStrokes"] = json!([]);
    next["markupTexts"] = json!([]);
    next["markupLayers"] = json!([{"id":"l2"}]);
    next["activeMarkupLayerId"] = json!("l2");
    next.as_object_mut().unwrap().remove("future");
    let patch = engine.synchronize(next).unwrap();
    project_patch(&mut projected, &patch);
    assert_eq!(&projected, engine.scene());
    assert!(!patch.can_undo && !patch.can_redo);
}

#[test]
fn single_record_edits_omit_unchanged_collection_payloads() {
    let large = "untouched-payload".repeat(256);
    let mut groups = Vec::new();
    let mut strokes = Vec::new();
    let mut texts = Vec::new();
    let mut layers = Vec::new();
    for index in 0..64 {
        groups.push(json!({"id":format!("g{index}"),"imageIds":[],"large":large}));
        strokes.push(json!({"id":format!("s{index}"),"points":[{"x":0,"y":0}],"large":large}));
        texts.push(
            json!({"id":format!("t{index}"),"text":"Text","position":{"x":0,"y":0},"large":large}),
        );
        layers.push(json!({"id":format!("l{index}"),"large":large}));
    }
    let mut engine = SceneEngine::new(json!({"groups":groups,"markupStrokes":strokes,
        "markupTexts":texts,"markupLayers":layers,"activeMarkupLayerId":"l0"}))
    .unwrap();
    for key in ["groups", "markupStrokes", "markupTexts", "markupLayers"] {
        let mut records = engine.scene()[key].clone();
        records[0]["changed"] = json!(true);
        let command = if key == "groups" {
            json!({"type":"setGroups","groups":records})
        } else {
            let mut command = json!({"type":"setMarkup"});
            command[key] = records;
            command
        };
        let patch = engine.apply(command).unwrap();
        let collection = if key == "groups" {
            patch.groups.as_ref().unwrap()
        } else {
            assert!(patch.groups.is_none());
            &patch.markup.as_ref().unwrap()[key]
        };
        assert_eq!(collection["upsert"].as_array().unwrap().len(), 1);
        assert!(collection.get("order").is_none());
        assert!(serde_json::to_vec(&patch).unwrap().len() < large.len() + 1024);
    }
}

#[test]
fn invalid_upsert_and_invalid_scene_are_atomic() {
    let mut engine = engine();
    let before = engine.snapshot();
    let result = engine.apply(json!({"type":"upsertImages","images":[{"id":"a","name":"changed"},{"id":"bad","scale":-1}]}));
    assert!(result.is_err());
    assert_eq!(engine.snapshot(), before);
    assert!(engine
        .synchronize(json!({"images":[image("x",0.0),image("x",1.0)]}))
        .is_err());
    assert_eq!(engine.snapshot(), before);
}

#[test]
fn thousand_image_membership_and_order_changes_emit_only_changed_records() {
    let images: Vec<_> = (0..1000)
        .map(|index| image(&format!("image-{index}"), index as f64))
        .collect();
    let mut engine = SceneEngine::new(json!({"images":images})).unwrap();
    let mut projected = engine.scene().clone();
    let removed = engine
        .apply(json!({"type":"removeImages","ids":["image-500"]}))
        .unwrap();
    assert!(removed.images.is_empty());
    assert_eq!(removed.removed_image_ids, vec!["image-500"]);
    assert_eq!(removed.image_order.as_ref().unwrap().len(), 999);
    project_patch(&mut projected, &removed);
    assert_eq!(&projected, engine.scene());
    let restored = engine.apply(json!({"type":"undo"})).unwrap();
    assert_eq!(restored.images.len(), 1);
    assert_eq!(restored.images[0]["id"], "image-500");
    project_patch(&mut projected, &restored);
    assert_eq!(&projected, engine.scene());
    let ids: Vec<_> = (0..1000)
        .rev()
        .map(|index| format!("image-{index}"))
        .collect();
    let reordered = engine
        .apply(json!({"type":"reorderImages","imageIds":ids}))
        .unwrap();
    assert!(reordered.images.is_empty() && reordered.removed_image_ids.is_empty());
    assert_eq!(reordered.image_order.as_ref().unwrap(), &ids);
    assert!(serde_json::to_vec(&reordered).unwrap().len() < 20_000);
    project_patch(&mut projected, &reordered);
    assert_eq!(&projected, engine.scene());
    let added = engine
        .apply(json!({"type":"upsertImages","images":[image("added", 1001.0)]}))
        .unwrap();
    assert_eq!(added.images.len(), 1);
    assert_eq!(added.images[0]["id"], "added");
    assert_eq!(added.image_order.as_ref().unwrap().len(), 1001);
    project_patch(&mut projected, &added);
    assert_eq!(&projected, engine.scene());
}

#[test]
fn scalar_and_metadata_patches_are_sparse_and_distinguish_null_from_removed_keys() {
    let mut engine = SceneEngine::new(json!({"markupLayers":[{"id":"one"},{"id":"two"}],
        "activeMarkupLayerId":"one", "extension":{"old":true}}))
    .unwrap();
    let scalar = engine
        .apply(json!({"type":"setMarkup","activeMarkupLayerId":"two"}))
        .unwrap();
    assert_eq!(scalar.markup, Some(json!({"activeMarkupLayerId":"two"})));
    assert!(
        scalar.images.is_empty()
            && scalar.image_order.is_none()
            && scalar.groups.is_none()
            && scalar.metadata.is_none()
    );
    let changed = engine
        .apply(json!({"type":"setMetadata","metadata":{
            "name":"Edited","extension":{"new":true},"nullableExtension":null,"defaultAlignment":4
        }}))
        .unwrap();
    assert_eq!(
        changed.metadata,
        Some(json!({"upsert":{
        "name":"Edited","extension":{"old":true,"new":true},"nullableExtension":null
    },"removedKeys":[]}))
    );
    let undo = engine.apply(json!({"type":"undo"})).unwrap();
    assert_eq!(
        undo.metadata,
        Some(json!({"upsert":{"name":"Scene","extension":{"old":true}},
        "removedKeys":["nullableExtension"]}))
    );
    let unchanged = engine
        .apply(json!({"type":"setMarkup","activeMarkupLayerId":"two"}))
        .unwrap();
    assert!(
        unchanged.images.is_empty()
            && unchanged.image_order.is_none()
            && unchanged.groups.is_none()
            && unchanged.markup.is_none()
            && unchanged.metadata.is_none()
    );
    assert_eq!(unchanged.previous_revision, unchanged.revision);
}

#[test]
fn batch_has_one_revision_and_one_undo_entry() {
    let mut engine = engine();
    let before = engine.snapshot().scene;
    let patch = engine.apply(json!({"type":"batch","commands":[translate(5.0),translate(7.0),{"type":"setMetadata","metadata":{"name":"Changed"}}]})).unwrap();
    assert_eq!(patch.revision, 1);
    assert_eq!(centers(&engine), vec![12.0, 200.0]);
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene(), &before);
    assert!(!engine.snapshot().can_undo && engine.snapshot().can_redo);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(centers(&engine)[0], 12.0);
    assert_eq!(engine.scene()["name"], "Changed");
}

#[test]
fn failed_nested_batch_restores_images_metadata_order_and_redo() {
    let mut engine = engine();
    apply(&mut engine, translate(2.0));
    apply(&mut engine, json!({"type":"undo"}));
    let before = engine.snapshot();
    let result = engine.apply(json!({"type":"batch","commands":[
        {"type":"removeImages","imageIds":["a"]},
        {"type":"upsertImages","images":[image("c",500.0)]},
        {"type":"setMetadata","metadata":{"name":"bad"}},
        {"type":"batch","commands":[{"type":"transform","ids":["missing"],"dx":1}]}
    ]}));
    assert!(result.is_err());
    assert_eq!(engine.snapshot(), before);
}

#[test]
fn final_batch_validation_allows_groups_before_images_and_rejects_orphans() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"batch","commands":[
            {"type":"setGroups","groups":[{"id":"g","imageIds":["c"]}]},
            {"type":"upsertImages","images":[image("c",500.0)]}
        ]}),
    );
    let before = engine.snapshot();
    assert!(engine
        .apply(json!({"type":"setGroups","groups":[{"id":"g","imageIds":["missing"]}]}))
        .is_err());
    assert_eq!(engine.snapshot(), before);
    apply(
        &mut engine,
        json!({"type":"batch","commands":[{"type":"removeImages","imageIds":["c"]},{"type":"setGroups","groups":[]}]}),
    );
    assert_eq!(engine.scene()["groups"], json!([]));
}

#[test]
fn image_source_replacement_preserves_id_and_is_undoable() {
    let mut engine = engine();
    let source_a = engine.scene()["images"][0]["source"].clone();
    let source_b = json!({"path":"/immutable/b.bin","offset":5,"length":999,"hash":"content-b"});
    apply(
        &mut engine,
        json!({"type":"upsertImages","images":[{"id":"a","source":source_b}]}),
    );
    assert_eq!(engine.scene()["images"][0]["id"], "a");
    assert_eq!(engine.scene()["images"][0]["source"], source_b);
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene()["images"][0]["source"], source_a);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(engine.scene()["images"][0]["source"], source_b);
}

#[test]
fn inline_bytes_and_invalid_source_ranges_are_rejected() {
    for field in ["imageBytes", "rawBytes", "bytes", "base64"] {
        let mut value = image("a", 0.0);
        value[field] = json!([1, 2]);
        assert!(SceneEngine::new(json!({"images":[value]})).is_err());
    }
    let mut value = image("a", 0.0);
    value["source"]["offset"] = json!(u64::MAX);
    assert!(SceneEngine::new(json!({"images":[value]})).is_err());
}

#[test]
fn explicit_gesture_is_one_undo_and_cancel_restores_redo() {
    let mut engine = engine();
    apply(&mut engine, json!({"type":"beginGesture"}));
    for _ in 0..10 {
        apply(&mut engine, translate(1.0));
    }
    apply(&mut engine, json!({"type":"endGesture"}));
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(centers(&engine)[0], 0.0);
    assert!(!engine.snapshot().can_undo);
    apply(&mut engine, json!({"type":"beginGesture"}));
    apply(&mut engine, translate(2.0));
    let patch = engine.apply(json!({"type":"cancelGesture"})).unwrap();
    assert_eq!(centers(&engine)[0], 0.0);
    assert!(patch.can_redo);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(centers(&engine)[0], 10.0);
}

#[test]
fn gesture_batch_is_atomic_and_implicitly_one_undo() {
    let mut engine = engine();
    let patch = engine
        .apply_gesture_batch(vec![json!({"ids":["a"],"dx":2}), translate(3.0)])
        .unwrap();
    assert_eq!(patch.revision, 1);
    assert_eq!(centers(&engine)[0], 5.0);
    let before = engine.snapshot();
    assert!(engine
        .apply_gesture_batch(vec![translate(1.0), json!({"ids":["a"],"scale":-2})])
        .is_err());
    assert_eq!(engine.snapshot(), before);
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(centers(&engine)[0], 0.0);
}

#[test]
fn noops_do_not_increment_revision_or_invalidate_redo() {
    let mut engine = engine();
    apply(&mut engine, translate(1.0));
    apply(&mut engine, json!({"type":"undo"}));
    let before = engine.snapshot();
    apply(&mut engine, translate(0.0));
    apply(&mut engine, json!({"type":"batch","commands":[]}));
    assert_eq!(engine.snapshot(), before);
}

#[test]
fn authoritative_upsert_can_update_and_unlock_locked_images() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"upsertImages","images":[{"id":"a","locked":true}]}),
    );
    let revision = engine.snapshot().revision;
    apply(&mut engine, translate(20.0));
    assert_eq!(engine.snapshot().revision, revision);
    apply(
        &mut engine,
        json!({"type":"upsertImages","images":[{"id":"a","center":{"x":5},"locked":false}]}),
    );
    assert_eq!(centers(&engine)[0], 5.0);
    assert_eq!(engine.scene()["images"][0]["center"]["extension"], "point");
}

#[test]
fn global_group_and_flattening_policies_block_transforms() {
    for policy in [
        json!({"globalImageLock":true}),
        json!({"requiresGroupFlattening":true}),
    ] {
        let mut engine = engine();
        let mut command = translate(5.0);
        command["policy"] = policy;
        apply(&mut engine, command);
        assert_eq!(centers(&engine)[0], 0.0);
    }
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"setGroups","groups":[{"id":"g","imageIds":["a","b"],"positionLocked":true}]}),
    );
    apply(&mut engine, translate(5.0));
    assert_eq!(centers(&engine), vec![0.0, 200.0]);
}

#[test]
fn group_moves_as_unit_and_locked_member_blocks_whole_unit() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"setGroups","groups":[{"id":"g","imageIds":["a","b"],"movesAsUnit":true}]}),
    );
    apply(&mut engine, translate(10.0));
    assert_eq!(centers(&engine), vec![10.0, 210.0]);
    apply(
        &mut engine,
        json!({"type":"upsertImages","images":[{"id":"b","locked":true}]}),
    );
    apply(&mut engine, translate(10.0));
    assert_eq!(centers(&engine), vec![10.0, 210.0]);
}

#[test]
fn editing_group_restricts_members_and_disables_group_expansion() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"setGroups","groups":[{"id":"g","imageIds":["a","b"]}]}),
    );
    let mut command = translate(5.0);
    command["policy"] = json!({"editingGroupId":"g"});
    apply(&mut engine, command);
    assert_eq!(centers(&engine), vec![5.0, 200.0]);
}

#[test]
fn transform_pivot_scale_rotation_and_overflow_validation() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"transform","ids":["b"],"scale":2,"rotationDegrees":90,"pivot":{"x":0,"y":0},"dx":5}),
    );
    let center = &engine.scene()["images"][1]["center"];
    assert!((center["x"].as_f64().unwrap() - 5.0).abs() < 1e-9);
    assert!((center["y"].as_f64().unwrap() - 400.0).abs() < 1e-9);
    let before = engine.snapshot();
    assert!(engine
        .apply(json!({"type":"transform","ids":["b"],"scale":1e308}))
        .is_err());
    assert_eq!(engine.snapshot(), before);
}

fn markup_scene() -> Value {
    let mut value = image("a", 0.0);
    value["displaySize"] = json!({"width":40.0,"height":40.0});
    json!({"images":[value],"groups":[{"id":"g","imageIds":["a"]}],
        "markupStrokes":[{"id":"inside","points":[{"x":-5,"y":0},{"x":5,"y":0}],"color":4294901760_u32},
            {"id":"outside","points":[{"x":45,"y":0},{"x":55,"y":0}]},
            {"id":"locked","locked":true,"points":[{"x":-5,"y":0},{"x":5,"y":0}]}],
        "markupTexts":[{"id":"note","text":"note","position":{"x":0,"y":0},"boxSize":{"width":20,"height":20}}]})
}

#[test]
fn group_markup_membership_is_frozen_across_gesture_and_undo() {
    let mut engine = SceneEngine::new(markup_scene()).unwrap();
    let before = engine.scene().clone();
    apply(&mut engine, json!({"type":"beginGesture"}));
    apply(&mut engine, translate(30.0));
    apply(&mut engine, translate(30.0));
    apply(&mut engine, json!({"type":"endGesture"}));
    assert_eq!(engine.scene()["markupStrokes"][0]["points"][0]["x"], 55.0);
    assert_eq!(engine.scene()["markupStrokes"][1]["points"][0]["x"], 45);
    assert_eq!(engine.scene()["markupStrokes"][2]["points"][0]["x"], -5);
    assert_eq!(engine.scene()["markupTexts"][0]["position"]["x"], 60.0);
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene(), &before);
}

#[test]
fn group_unboxed_text_uses_supplied_host_measurement() {
    let mut scene = markup_scene();
    scene["markupTexts"][0]
        .as_object_mut()
        .unwrap()
        .remove("boxSize");
    let mut engine = SceneEngine::new(scene).unwrap();
    let mut command = translate(3.0);
    command["markupTextSizes"] = json!({"note":{"width":20,"height":10}});
    apply(&mut engine, command);
    assert_eq!(engine.scene()["markupTexts"][0]["position"]["x"], 3.0);
}

#[test]
fn reorder_remove_and_undo_restore_exact_order() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"reorderImages","imageIds":["b","a"]}),
    );
    assert_eq!(order(&engine), vec!["b", "a"]);
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(order(&engine), vec!["a", "b"]);
    apply(&mut engine, json!({"type":"redo"}));
    assert_eq!(order(&engine), vec!["b", "a"]);
    apply(
        &mut engine,
        json!({"type":"batch","commands":[{"type":"removeImages","ids":["b"]},{"type":"removeImages","ids":["a"]}]}),
    );
    assert!(order(&engine).is_empty());
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(order(&engine), vec!["b", "a"]);
}

#[test]
fn nested_markup_alias_and_metadata_overlay_preserve_unknown_values() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"setMarkup","markup":{"markupStrokes":[{"id":"line","points":[{"x":0,"y":0},{"x":1,"y":1}],"legacy":{"a":true}}]}}),
    );
    assert_eq!(engine.scene()["markupStrokes"][0]["legacy"]["a"], true);
    apply(
        &mut engine,
        json!({"type":"setMetadata","metadata":{"unknown":{"next":2},"backgroundColorValue":"18446744073709551615"}}),
    );
    assert_eq!(engine.scene()["unknown"], json!({"keep":"yes","next":2}));
    let before = engine.snapshot();
    assert!(engine
        .apply(json!({"type":"setMetadata","metadata":{"backgroundColor":-1}}))
        .is_err());
    assert_eq!(engine.snapshot(), before);
}

#[test]
fn history_limits_baseline_replacement_and_reset_are_effective() {
    let mut engine =
        SceneEngine::with_history_limits(json!({"images":[image("a",0.0)]}), 2, 1_000_000).unwrap();
    for _ in 0..3 {
        apply(&mut engine, translate(1.0));
    }
    for _ in 0..3 {
        apply(&mut engine, json!({"type":"undo"}));
    }
    assert_eq!(centers(&engine)[0], 1.0);
    apply(&mut engine, json!({"type":"resetHistory"}));
    assert!(!engine.snapshot().can_redo);
    apply(&mut engine, translate(2.0));
    engine.synchronize(json!({})).unwrap();
    assert!(!engine.snapshot().can_undo && !engine.snapshot().can_redo);
    let mut engine =
        SceneEngine::with_history_limits(json!({"images":[image("a",0.0)]}), 128, 1).unwrap();
    apply(&mut engine, translate(1.0));
    assert!(!engine.snapshot().can_undo);
}

#[test]
fn history_byte_budget_survives_redo_branching_and_baseline_resets() {
    let baseline = engine().scene().clone();
    let before = &baseline["images"][0];
    let mut after = before.clone();
    after["flipX"] = json!(true);
    let entry_bytes = "a".len() + before.to_string().len() + after.to_string().len();
    let flip = json!({"type":"flip","ids":["a"],"horizontal":true});
    let mut engine = SceneEngine::with_history_limits(baseline.clone(), 128, entry_bytes).unwrap();
    for _ in 0..3 {
        apply(&mut engine, flip.clone());
        assert!(engine.snapshot().can_undo);
        apply(&mut engine, json!({"type":"undo"}));
        assert_eq!(engine.scene(), &baseline);
        apply(&mut engine, json!({"type":"redo"}));
        apply(&mut engine, json!({"type":"undo"}));
    }
    // Exactly one entry fits. Eviction, undo and redo must all share its cached cost.
    apply(&mut engine, flip.clone());
    apply(&mut engine, flip.clone());
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(engine.scene()["images"][0]["flipX"], true);
    assert!(!engine.snapshot().can_undo);
    apply(&mut engine, json!({"type":"redo"}));
    for command in ["resetHistory", "replaceScene", "synchronize"] {
        if command == "synchronize" {
            engine.synchronize(baseline.clone()).unwrap();
        } else {
            apply(&mut engine, json!({"type":command,"scene":baseline}));
        }
        assert!(!engine.snapshot().can_undo);
        assert!(!engine.snapshot().can_redo);
        let before = engine.scene().clone();
        apply(&mut engine, flip.clone());
        assert!(engine.snapshot().can_undo);
        apply(&mut engine, json!({"type":"undo"}));
        assert_eq!(engine.scene(), &before);
        apply(&mut engine, flip.clone());
    }
}

#[test]
fn direct_flip_and_color_adjust_round_trip_with_undo() {
    let mut engine = engine();
    apply(
        &mut engine,
        json!({"type":"flip","ids":["a"],"horizontal":true}),
    );
    assert_eq!(engine.scene()["images"][0]["flipX"], true);
    apply(
        &mut engine,
        json!({"type":"setColorAdjust","ids":["a"],"saturation":-1}),
    );
    assert_eq!(engine.scene()["images"][0]["colorAdjust"]["saturation"], -1);
    assert_eq!(
        engine.scene()["images"][0]["colorAdjust"]["extension"],
        true
    );
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(
        engine.scene()["images"][0]["colorAdjust"]["saturation"],
        0.0
    );
}

#[test]
fn close_is_idempotent_and_rejects_mutations() {
    let mut engine = engine();
    engine.close();
    engine.close();
    assert!(matches!(
        engine.apply(translate(1.0)),
        Err(CoreError::Closed)
    ));
    assert!(matches!(
        engine.synchronize(json!({})),
        Err(CoreError::Closed)
    ));
    assert!(matches!(
        engine.apply_gesture_batch(vec![]),
        Err(CoreError::Closed)
    ));
}

#[test]
fn malformed_group_batches_fail_before_later_commands_can_observe_invalid_records() {
    for groups in [
        json!([{}]),
        json!([{"id":"g","imageIds":null}]),
        json!([{"id":"g","imageIds":[5]}]),
        json!([{"id":"g","imageIds":["a"],"positionLocked":"true"}]),
    ] {
        let mut engine = engine();
        let before = engine.snapshot();
        assert!(engine.apply(json!({"type":"batch","commands":[translate(2.0),{"type":"setGroups","groups":groups},translate(1.0)]})).is_err());
        assert_eq!(engine.snapshot(), before);
    }
}

#[test]
fn section_replacements_preserve_extensions_on_retained_ids() {
    let mut scene = markup_scene();
    scene["groups"][0]["future"] = json!({"native":"group"});
    scene["markupStrokes"][0]["future"] = json!({"native":"stroke"});
    scene["markupTexts"][0]["future"] = json!({"native":"text"});
    let mut engine = SceneEngine::new(scene).unwrap();
    apply(
        &mut engine,
        json!({"type":"setGroups","groups":[{"id":"g","imageIds":["a"],"name":"changed"}]}),
    );
    apply(
        &mut engine,
        json!({"type":"setMarkup","markup":{
            "markupStrokes":[{"id":"inside","points":[{"x":0,"y":0}]}],
            "markupTexts":[{"id":"note","text":"edited"}]
        }}),
    );
    assert_eq!(engine.scene()["groups"][0]["future"]["native"], "group");
    assert_eq!(
        engine.scene()["markupStrokes"][0]["future"]["native"],
        "stroke"
    );
    assert_eq!(engine.scene()["markupTexts"][0]["future"]["native"], "text");
    assert_eq!(engine.scene()["markupStrokes"].as_array().unwrap().len(), 1);
}

#[test]
fn cancel_gesture_with_source_replacement_and_reorder_restores_complete_baseline() {
    let mut engine = engine();
    let before = engine.scene().clone();
    apply(&mut engine, json!({"type":"beginGesture"}));
    apply(
        &mut engine,
        json!({"type":"batch","commands":[
            {"type":"upsertImages","images":[{"id":"a","source":{"path":"/immutable/c.bin","offset":0,"length":33,"hash":"c"}}]},
            {"type":"reorderImages","imageIds":["b","a"]},
            {"type":"setMetadata","metadata":{"name":"temporary"}}
        ]}),
    );
    let patch = engine.apply(json!({"type":"cancelGesture"})).unwrap();
    assert_eq!(engine.scene(), &before);
    assert_eq!(
        patch
            .images
            .iter()
            .map(|image| image["id"].as_str().unwrap())
            .collect::<Vec<_>>(),
        vec!["a"]
    );
    assert_eq!(
        patch.image_order,
        Some(vec!["a".to_owned(), "b".to_owned()])
    );
    assert!(!patch.can_undo);
}

#[test]
fn failing_command_inside_active_gesture_preserves_previous_samples() {
    let mut engine = engine();
    apply(&mut engine, json!({"type":"beginGesture"}));
    apply(&mut engine, translate(2.0));
    let before = engine.snapshot();
    assert!(engine.apply(json!({"type":"batch","commands":[translate(8.0),{"type":"setGroups","groups":[{"id":"g","imageIds":["missing"]}]}]})).is_err());
    assert_eq!(engine.snapshot(), before);
    apply(&mut engine, json!({"type":"endGesture"}));
    apply(&mut engine, json!({"type":"undo"}));
    assert_eq!(centers(&engine)[0], 0.0);
}

#[test]
fn invalid_lifecycle_commands_inside_batch_are_atomic() {
    for command in [
        "undo",
        "redo",
        "beginGesture",
        "endGesture",
        "cancelGesture",
        "replaceScene",
        "resetHistory",
    ] {
        let mut engine = engine();
        let before = engine.snapshot();
        assert!(engine
            .apply(json!({"type":"batch","commands":[translate(2.0),{"type":command,"scene":{}}]}))
            .is_err());
        assert_eq!(engine.snapshot(), before);
    }
}

#[test]
#[ignore = "manual host timing; run with --ignored --nocapture --test-threads=1"]
fn benchmark_single_image_flip_and_undo_in_200_image_scene() {
    use std::hint::black_box;
    use std::time::Instant;

    let images: Vec<_> = (0..200)
        .map(|index| image(&format!("image-{index}"), index as f64 * 100.0))
        .collect();
    for edits in [1, 40] {
        let mut engine = SceneEngine::new(json!({"images":images})).unwrap();
        let flip = json!({"type":"flip","ids":["image-100"],"horizontal":true});
        let undo = json!({"type":"undo"});
        let mut samples = Vec::new();
        for iteration in 0..63 {
            let started = Instant::now();
            for _ in 0..edits {
                black_box(engine.apply(flip.clone()).unwrap());
            }
            for _ in 0..edits {
                black_box(engine.apply(undo.clone()).unwrap());
            }
            if iteration >= 3 {
                samples.push(started.elapsed().as_micros());
            }
        }
        samples.sort_unstable();
        eprintln!(
            "200 images, {edits} flips + {edits} undos, 60 samples: p50={}us p95={}us",
            samples[samples.len() / 2],
            samples[samples.len() * 95 / 100]
        );
    }
}
