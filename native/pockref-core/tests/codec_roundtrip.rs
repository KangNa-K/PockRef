use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use pockref_core::codec::{read_scene, read_scene_in, write_scene};
use rusqlite::{params, Connection};
use serde_json::{json, Value};
use tempfile::TempDir;

fn fixtures() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../../app/src/androidTest/assets/pur-compat")
}

fn image(index: usize) -> Value {
    let path = fixtures()
        .join(format!("image-{}.png", index % 3 + 1))
        .canonicalize()
        .unwrap();
    json!({"id":format!("source-{index}"),"name":format!("图片 {index}.png"),"mimeType":"image/png",
        "source":{"path":path,"offset":0,"length":fs::metadata(&path).unwrap().len(),"hash":null},
        "intrinsicWidth":240,"intrinsicHeight":160,"center":{"x":index as f64*230.0-345.5,"y":-80.25},
        "displaySize":{"width":150.0,"height":150.0},"colorAdjust":{"brightness":0.125,"contrast":-0.25,"saturation":0.5},
        "rotationDegrees":index as f64*23.0,"scale":0.8,"flipX":index&1!=0,"flipY":index&2!=0,"zIndex":index,
        "initialCenter":{"x":11.5,"y":22.25},"initialDisplaySize":{"width":240,"height":160},
        "locked":index==2,"cropRect":{"left":0.125,"top":0.0625,"right":0.625,"bottom":0.8125},
        "showsOriginalResolution":true,"posterizeLevels":4,"futureImage":{"answer":42}})
}

fn scene() -> Value {
    let images: Vec<_> = (0..4).map(image).collect();
    json!({"version":1,"name":"Rust 互通","backgroundColor":0xff123456u32,
        "backgroundColorValue":((0xff123456u64)<<32).to_string(),"backgroundColorIsPersisted":true,
        "images":images,"groups":[{"id":"group-a","name":"组 A","imageIds":["source-0","source-1"],
            "backgroundColor":0x804488ccu32,"backgroundOpacity":0.5,"movesAsUnit":false,"positionLocked":true,"futureGroup":123}],
        "markupStrokes":[],"markupTexts":[],"markupLayers":[{"id":"layer-a","name":"前景","visible":true,"locked":false,"opacity":1,"zOrder":0,"futureLayer":true}],
        "activeMarkupLayerId":"layer-a","markupSourceMetadata":null,"markupCompatibilityWarning":null,
        "requiresGroupFlattening":false,"watermark":null,"defaultSpacing":{"width":12.5,"height":-0.0},"defaultAlignment":8,
        "futureScene":{"nested":[1,2,3]}})
}

fn cleanup(scene: &Value) {
    if let Some(files) = scene["sourceFiles"].as_array() {
        for path in files {
            fs::remove_file(path.as_str().unwrap()).unwrap();
        }
    }
}
fn raw(source: &Value) -> Vec<u8> {
    let mut file = File::open(source["path"].as_str().unwrap()).unwrap();
    file.seek(SeekFrom::Start(source["offset"].as_u64().unwrap()))
        .unwrap();
    let mut bytes = Vec::new();
    file.take(source["length"].as_u64().unwrap())
        .read_to_end(&mut bytes)
        .unwrap();
    assert_eq!(bytes.len() as u64, source["length"]);
    bytes
}
fn without_sources(mut value: Value) -> Value {
    value.as_object_mut().unwrap().remove("sourceFiles");
    value
        .as_object_mut()
        .unwrap()
        .remove("markupSourceMetadata");
    for image in value["images"].as_array_mut().unwrap() {
        image.as_object_mut().unwrap().remove("source");
    }
    if let Some(watermark) = value["watermark"].as_object_mut() {
        watermark.remove("source");
    }
    value
}
fn close_enough(a: f64, b: f64) {
    assert!((a - b).abs() < 0.001, "{a} differs from {b}");
}
fn assert_json_eq(a: &Value, b: &Value) {
    match (a, b) {
        (Value::Number(a), Value::Number(b)) => {
            close_enough(a.as_f64().unwrap(), b.as_f64().unwrap())
        }
        (Value::Array(a), Value::Array(b)) => {
            assert_eq!(a.len(), b.len());
            for (a, b) in a.iter().zip(b) {
                assert_json_eq(a, b);
            }
        }
        (Value::Object(a), Value::Object(b)) => {
            assert_eq!(a.keys().collect::<Vec<_>>(), b.keys().collect::<Vec<_>>());
            for (key, a) in a {
                assert_json_eq(a, &b[key]);
            }
        }
        _ => assert_eq!(a, b),
    }
}
fn canvas_point(image: &Value, u: f64, v: f64) -> (f64, f64) {
    let n = |key: &str| image[key].as_f64().unwrap();
    let x = (u - 0.5)
        * image["displaySize"]["width"].as_f64().unwrap()
        * n("scale")
        * if image["flipX"] == true { -1.0 } else { 1.0 };
    let y = (v - 0.5)
        * image["displaySize"]["height"].as_f64().unwrap()
        * n("scale")
        * if image["flipY"] == true { -1.0 } else { 1.0 };
    let (sin, cos) = n("rotationDegrees").to_radians().sin_cos();
    (
        image["center"]["x"].as_f64().unwrap() + x * cos - y * sin,
        image["center"]["y"].as_f64().unwrap() + x * sin + y * cos,
    )
}

#[test]
fn custom_v7_triple_roundtrip_preserves_scene_properties_and_raw_sources() {
    triple_roundtrip("custom", scene(), true);
}
#[test]
fn v2_triple_roundtrip_preserves_crops_mirrors_groups_and_raw_sources() {
    triple_roundtrip("pureRefV2", scene(), true);
}
#[test]
fn legacy_triple_roundtrip_preserves_mirrors_groups_and_raw_sources() {
    let mut scene = scene();
    for image in scene["images"].as_array_mut().unwrap() {
        image["cropRect"] = Value::Null;
    }
    triple_roundtrip("legacy", scene, true);
}
fn triple_roundtrip(format: &str, original: Value, exact: bool) {
    let directory = TempDir::new().unwrap();
    let mut current = original.clone();
    for cycle in 0..3 {
        let path = directory.path().join(format!("cycle-{cycle}.pur"));
        write_scene(&path, &current, format).unwrap();
        let next = read_scene_in(&path, directory.path()).unwrap();
        for (expected, actual) in original["images"]
            .as_array()
            .unwrap()
            .iter()
            .zip(next["images"].as_array().unwrap())
        {
            assert_eq!(raw(&expected["source"]), raw(&actual["source"]));
            assert_eq!(expected["cropRect"], actual["cropRect"]);
            for (u, v) in [(0.0, 0.0), (1.0, 0.0), (1.0, 1.0), (0.3, 0.7)] {
                let p = canvas_point(expected, u, v);
                let q = canvas_point(actual, u, v);
                close_enough(p.0, q.0);
                close_enough(p.1, q.1);
            }
        }
        if exact {
            assert_json_eq(
                &without_sources(original.clone()),
                &without_sources(next.clone()),
            );
        }
        cleanup(&current);
        current = next;
    }
    cleanup(&current);
}

#[test]
fn reads_independent_desktop_and_previous_android_fixtures() {
    let directory = TempDir::new().unwrap();
    for fixture in ["desktop-native.pur", "previous-android.pur"] {
        let scene = read_scene_in(&fixtures().join(fixture), directory.path()).unwrap();
        assert_eq!(scene["images"].as_array().unwrap().len(), 3);
        assert_eq!(scene["backgroundColorIsPersisted"], false);
        for (index, (x, y)) in [(0.0, 1.0), (0.0, 171.0), (250.0, 1.0)].iter().enumerate() {
            let image = &scene["images"][index];
            close_enough(image["center"]["x"].as_f64().unwrap(), *x);
            close_enough(image["center"]["y"].as_f64().unwrap(), *y);
            assert_eq!(image["intrinsicWidth"], 240);
            assert_eq!(image["intrinsicHeight"], 160);
            assert_eq!(
                raw(&image["source"]),
                fs::read(fixtures().join(format!("image-{}.png", index + 1))).unwrap()
            );
        }
        let repaired = directory.path().join("repaired.pur");
        write_scene(&repaired, &scene, "pureRefV2").unwrap();
        let next = read_scene_in(&repaired, directory.path()).unwrap();
        let mut expected = scene.clone();
        expected["backgroundColorIsPersisted"] = json!(true);
        assert_json_eq(&without_sources(expected), &without_sources(next.clone()));
        cleanup(&scene);
        cleanup(&next);
    }
}

#[test]
fn desktop_off_center_crop_stays_stable_for_three_save_cycles() {
    let directory = TempDir::new().unwrap();
    let mut path = fixtures().join("desktop-cropped.pur");
    for cycle in 0..3 {
        let scene = read_scene_in(&path, directory.path()).unwrap();
        let image = &scene["images"][0];
        assert_eq!(
            image["cropRect"],
            json!({"left":0.125,"top":0.0625,"right":0.625,"bottom":0.8125})
        );
        assert_eq!(image["displaySize"], json!({"width":120.0,"height":120.0}));
        assert_eq!(image["center"], json!({"x":-30.0,"y":-9.0}));
        path = directory.path().join(format!("native-crop-{cycle}.pur"));
        write_scene(&path, &scene, "pureRefV2").unwrap();
        cleanup(&scene);
    }
}

fn with_database<T>(path: &Path, action: impl FnOnce(&Connection) -> T) -> T {
    let bytes = fs::read(path).unwrap();
    let offset = u64::from_be_bytes(bytes[14..22].try_into().unwrap()) as usize;
    let prefix = bytes.len() - offset;
    let directory = TempDir::new().unwrap();
    let dbpath = directory.path().join("scene.sqlite");
    let mut dbbytes = bytes[offset..].to_vec();
    dbbytes.extend_from_slice(&bytes[prefix..offset]);
    fs::write(&dbpath, dbbytes).unwrap();
    let db = Connection::open(&dbpath).unwrap();
    let result = action(&db);
    db.close().unwrap();
    // Keep exactly the existing container prefix while rebuilding rotation.
    let dbbytes = fs::read(&dbpath).unwrap();
    let mut output = bytes[..prefix].to_vec();
    output[14..22].copy_from_slice(&(dbbytes.len() as u64).to_be_bytes());
    output.extend_from_slice(&dbbytes[prefix..]);
    output.extend_from_slice(&dbbytes[..prefix]);
    fs::write(path, output).unwrap();
    result
}

fn pur_header_thumbnail(path: &Path) -> Vec<u8> {
    let bytes = fs::read(path).unwrap();
    let length = u32::from_be_bytes(bytes[104..108].try_into().unwrap()) as usize;
    assert!(length <= bytes.len().saturating_sub(108));
    bytes[108..108 + length].to_vec()
}

fn qt_bytes(row: &rusqlite::Row<'_>, column: usize) -> Vec<u8> {
    match row.get_ref(column).unwrap() {
        rusqlite::types::ValueRef::Blob(bytes) => bytes.to_vec(),
        rusqlite::types::ValueRef::Text(bytes) => std::str::from_utf8(bytes)
            .unwrap()
            .chars()
            .map(|c| c as u8)
            .collect(),
        _ => panic!("unexpected Qt SQL type"),
    }
}
fn sql_qt(bytes: Vec<u8>) -> String {
    bytes.into_iter().map(char::from).collect()
}

#[test]
fn v2_uses_desktop_qt_text_and_independent_rectangle_oracle() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("qt.pur");
    let mut scene = scene();
    for image in scene["images"].as_array_mut().unwrap() {
        image["cropRect"] = Value::Null;
        image["displaySize"] = json!({"width":240,"height":160});
    }
    write_scene(&path, &scene, "pureRefV2").unwrap();
    with_database(&path, |db| {
        for (table, column, expected) in [
            ("items", "transform", "text"),
            ("items", "sort_order", "text"),
            ("items_images", "image_transform", "text"),
            ("items_images", "image_bounds", "text"),
            ("metadata", "view_transform", "text"),
            ("images", "data", "blob"),
            ("pockref_metadata", "json", "blob"),
        ] {
            let actual: String = db
                .query_row(
                    &format!("SELECT typeof({column}) FROM {table} LIMIT 1"),
                    [],
                    |row| row.get(0),
                )
                .unwrap();
            assert_eq!(actual, expected, "{table}.{column}");
        }
        let native = fs::read(fixtures().join("desktop-rectangle-240x160.bin")).unwrap();
        let mut query = db.prepare("SELECT image_bounds FROM items_images").unwrap();
        let mut rows = query.query([]).unwrap();
        while let Some(row) = rows.next().unwrap() {
            assert_eq!(qt_bytes(row, 0), native);
        }
    });
}

#[test]
fn v2_thumbnail_source_is_shared_by_header_and_sqlite_and_is_transient() {
    let directory = TempDir::new().unwrap();
    let fixture =
        fs::read(Path::new(env!("CARGO_MANIFEST_DIR")).join("fixtures/pur-thumbnail.jpg")).unwrap();
    let mut supplied = fixture.clone();
    let comment = b"android scene preview";
    let mut segment = vec![0xff, 0xfe];
    segment.extend_from_slice(&((comment.len() + 2) as u16).to_be_bytes());
    segment.extend_from_slice(comment);
    let end = supplied.len() - 2;
    supplied.splice(end..end, segment);
    let input = directory.path().join("thumbnail-source.bin");
    let mut input_bytes = b"prefix".to_vec();
    input_bytes.extend_from_slice(&supplied);
    input_bytes.extend_from_slice(b"suffix");
    fs::write(&input, input_bytes).unwrap();

    let mut document = scene();
    document["nativeV2ThumbnailSource"] = json!({
        "path":input,
        "offset":6,
        "length":supplied.len() as u64
    });
    let path = directory.path().join("supplied-preview.pur");
    write_scene(&path, &document, "pureRefV2").unwrap();
    assert_eq!(pur_header_thumbnail(&path), supplied);
    with_database(&path, |db| {
        let stored: Vec<u8> = db
            .query_row("SELECT thumbnail FROM metadata", [], |row| row.get(0))
            .unwrap();
        assert_eq!(stored, supplied);
    });
    let first_save = fs::read(&path).unwrap();
    for _ in 0..2 {
        write_scene(&path, &document, "pureRefV2").unwrap();
        assert_eq!(fs::read(&path).unwrap(), first_save);
    }
    let loaded = read_scene_in(&path, directory.path()).unwrap();
    assert!(loaded.get("nativeV2ThumbnailSource").is_none());
    let private: Value =
        serde_json::from_str(loaded["markupSourceMetadata"].as_str().unwrap()).unwrap();
    assert!(private.get("nativeV2ThumbnailSource").is_none());
    cleanup(&loaded);

    let default_path = directory.path().join("default-preview.pur");
    write_scene(&default_path, &scene(), "pureRefV2").unwrap();
    assert_eq!(pur_header_thumbnail(&default_path), fixture);
    with_database(&default_path, |db| {
        let stored: Vec<u8> = db
            .query_row("SELECT thumbnail FROM metadata", [], |row| row.get(0))
            .unwrap();
        assert_eq!(stored, fixture);
    });
}

#[test]
fn v2_rejects_malformed_or_oversized_thumbnail_sources_atomically() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("invalid-thumbnail.pur");
    let fixture =
        fs::read(Path::new(env!("CARGO_MANIFEST_DIR")).join("fixtures/pur-thumbnail.jpg")).unwrap();
    let mut truncated = fixture.clone();
    truncated.pop();
    let mut zero_width = fixture.clone();
    let frame = fixture
        .windows(2)
        .position(|bytes| bytes == [0xff, 0xc0])
        .unwrap();
    zero_width[frame + 7..frame + 9].fill(0);
    let scan = fixture
        .windows(2)
        .position(|bytes| bytes == [0xff, 0xda])
        .unwrap();
    let scan_header_length = u16::from_be_bytes([fixture[scan + 2], fixture[scan + 3]]) as usize;
    let mut empty_scan = fixture[..scan + 2 + scan_header_length].to_vec();
    empty_scan.extend_from_slice(&[0xff, 0xd9]);
    let oversized = vec![0xff; 1024 * 1024 + 1];
    let invalid = [
        ("non-jpeg.jpg", b"not a jpeg".to_vec()),
        ("markers-only.jpg", vec![0xff, 0xd8, 0xff, 0xd9]),
        (
            "truncated-segment.jpg",
            vec![0xff, 0xd8, 0xff, 0xe1, 0xff, 0xff, 0xff, 0xd9],
        ),
        ("zero-width.jpg", zero_width),
        ("empty-scan.jpg", empty_scan),
        ("truncated.jpg", truncated),
        ("oversized.jpg", oversized),
    ];
    for (name, bytes) in invalid {
        let input = directory.path().join(name);
        fs::write(&input, &bytes).unwrap();
        let mut document = scene();
        document["nativeV2ThumbnailSource"] = json!({
            "path":input,
            "offset":0,
            "length":bytes.len() as u64
        });
        let error = write_scene(&path, &document, "pureRefV2").unwrap_err();
        assert!(error.starts_with("unsupported:"), "{error}");
        assert!(!path.exists());
    }
    assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 7);
}

#[test]
fn v2_thumbnail_regions_are_bounded_and_failures_preserve_existing_destination() {
    let directory = TempDir::new().unwrap();
    let input = directory.path().join("thumbnail.jpg");
    let path = directory.path().join("existing.pur");
    let fixture = include_bytes!("../fixtures/pur-thumbnail.jpg");
    fs::write(&input, fixture).unwrap();
    fs::write(&path, b"existing destination").unwrap();
    let invalid = [
        Value::Null,
        json!("inline thumbnail"),
        json!({"path":input,"offset":0}),
        json!({"path":input,"offset":0,"length":"123"}),
        json!({"path":input,"offset":0,"length":-1}),
        json!({"path":input,"offset":0,"length":u64::MAX}),
        json!({"path":input,"offset":0,"length":0}),
        json!({"path":input,"offset":u64::MAX,"length":1}),
        json!({"path":input,"offset":fixture.len(),"length":1}),
        json!({"path":input,"offset":0,"length":fixture.len()+1}),
        json!({"path":input,"length":fixture.len()}),
        json!({"path":directory.path(),"offset":0,"length":1}),
        json!({"offset":0,"length":1}),
    ];
    for reference in invalid {
        let mut document = scene();
        document["nativeV2ThumbnailSource"] = reference;
        let error = write_scene(&path, &document, "pureRefV2").unwrap_err();
        assert!(!error.is_empty());
        assert_eq!(fs::read(&path).unwrap(), b"existing destination");
        assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 2);
    }
}

#[test]
fn native_reset_crop_overrides_private_snapshot_and_crop_metadata() {
    let directory = TempDir::new().unwrap();
    let cropped = directory.path().join("cropped.pur");
    let full = directory.path().join("full.pur");
    let mut scene = scene();
    scene["images"] = json!([image(0)]);
    scene["groups"] = json!([]);
    write_scene(&cropped, &scene, "pureRefV2").unwrap();
    scene["images"][0]["cropRect"] = Value::Null;
    write_scene(&full, &scene, "pureRefV2").unwrap();
    let values = with_database(&full, |db| {
        db.query_row(
            "SELECT image_bounds,image_transform FROM items_images",
            [],
            |row| Ok((qt_bytes(row, 0), qt_bytes(row, 1))),
        )
        .unwrap()
    });
    with_database(&cropped, |db| {
        db.execute(
            "UPDATE items_images SET image_bounds=?1,image_transform=?2",
            params![sql_qt(values.0), sql_qt(values.1)],
        )
        .unwrap();
    });
    let loaded = read_scene_in(&cropped, directory.path()).unwrap();
    assert!(loaded["images"][0]["cropRect"].is_null());
    cleanup(&loaded);
}

#[test]
fn annotations_watermark_and_unknown_metadata_roundtrip() {
    let mut scene = scene();
    scene["markupSourceMetadata"]=json!(json!({"futureRoot":{"data":"retained"},"annotationDocument":{"schemaVersion":2,"items":[],"futureDocument":true}}).to_string());
    scene["markupStrokes"] = json!([{"id":"stroke-a","kind":"arrow","color":0x80123456u32,"lineWidth":2.5,
        "points":[{"x":-25.5,"y":10.25},{"x":50.5,"y":60.25}],"opacity":0.75,"rotation":0.125,
        "locked":true,"zOrder":7,"sourceJson":"{\"futureStroke\":true}","layerId":"layer-a","futureEngineStroke":4}]);
    scene["markupTexts"] = json!([{"id":"note-a","text":"行一\n<行二> & three","position":{"x":12.5,"y":-20.25},
        "color":0xffabcdefu32,"fontSize":24,"rotation":0.25,"opacity":0.5,"locked":false,"zOrder":6,
        "boxSize":{"width":240,"height":120},"sourceJson":null,"textPadding":16,"layerId":"layer-a"}]);
    scene["watermark"] = json!({"source":image(0)["source"],"mimeType":"image/png","name":"logo.png","enabled":true,
        "mode":"TILED","opacity":0.22,"scale":0.28,"rotationDegrees":-25,"spacingX":48,"spacingY":48,"locked":true,"futureWatermark":true});
    for format in ["custom", "pureRefV2"] {
        triple_roundtrip(format, scene.clone(), true);
    }
}

#[test]
fn explicit_work_directory_and_persisted_sources_survive_reader_scope() {
    let directory = TempDir::new().unwrap();
    let scene = read_scene_in(&fixtures().join("desktop-native.pur"), directory.path()).unwrap();
    let files = scene["sourceFiles"].as_array().unwrap();
    assert!(!files.is_empty());
    let canonical = directory.path().canonicalize().unwrap();
    for path in files {
        assert_eq!(
            Path::new(path.as_str().unwrap()).parent(),
            Some(canonical.as_path())
        );
    }
    assert!(!raw(&scene["images"][0]["source"]).is_empty());
    let clone = scene.clone();
    drop(scene);
    assert!(!raw(&clone["images"][0]["source"]).is_empty());
    cleanup(&clone);
}

#[test]
fn rejects_native_drawings_and_rolls_back_extraction_files() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("native.pur");
    fs::copy(fixtures().join("desktop-native.pur"), &path).unwrap();
    with_database(&path, |db| {
        db.execute(
            "INSERT INTO items_drawings(id,strokes) VALUES(999,x'00')",
            [],
        )
        .unwrap();
    });
    let before = fs::read_dir(directory.path()).unwrap().count();
    let error = read_scene_in(&path, directory.path()).unwrap_err();
    assert!(error.starts_with("unsupported:"), "{error}");
    assert_eq!(fs::read_dir(directory.path()).unwrap().count(), before);
}

#[test]
fn failed_writes_preserve_destination_and_report_unsupported() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("existing.pur");
    fs::write(&path, b"original destination").unwrap();
    let original = fs::read(&path).unwrap();
    for format in ["custom", "legacy", "pureRefV2"] {
        let mut invalid = scene();
        invalid["images"][0]["source"]["length"] = json!(u64::MAX);
        assert!(write_scene(&path, &invalid, format).is_err());
        assert_eq!(fs::read(&path).unwrap(), original);
        let mut unsupported = scene();
        unsupported["markupSourceMetadata"] = json!("{\"paperKitMarkup\":\"opaque\"}");
        let error = write_scene(&path, &unsupported, format).unwrap_err();
        assert!(error.starts_with("unsupported:"), "{error}");
        assert_eq!(fs::read(&path).unwrap(), original);
    }
    assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 1);
}

#[test]
fn custom_lazy_region_offsets_above_u32_and_in_place_save() {
    let directory = TempDir::new().unwrap();
    let sparse = directory.path().join("sparse.bin");
    let bytes = raw(&image(0)["source"]);
    let mut file = File::create(&sparse).unwrap();
    let offset = u32::MAX as u64 + 128;
    file.seek(SeekFrom::Start(offset)).unwrap();
    file.write_all(&bytes).unwrap();
    drop(file);
    let mut scene = scene();
    scene["images"] = json!([image(0)]);
    scene["groups"] = json!([]);
    scene["images"][0]["source"] =
        json!({"path":sparse,"offset":offset,"length":bytes.len() as u64,"hash":null});
    let path = directory.path().join("same.pur");
    write_scene(&path, &scene, "custom").unwrap();
    let loaded = read_scene(&path).unwrap();
    write_scene(&path, &loaded, "custom").unwrap();
    let reloaded = read_scene(&path).unwrap();
    assert_eq!(raw(&reloaded["images"][0]["source"]), bytes);
}

#[test]
fn old_custom_version_one_remains_readable_and_truncation_is_an_error() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("v1.pur");
    let mut bytes = Vec::new();
    bytes.extend_from_slice(b"PRFA");
    bytes.extend_from_slice(&1u32.to_le_bytes());
    bytes.extend_from_slice(&0u32.to_le_bytes());
    bytes.extend_from_slice(&(0xff112233u64 << 32).to_le_bytes());
    bytes.extend_from_slice(&0u32.to_le_bytes());
    fs::write(&path, &bytes).unwrap();
    let scene = read_scene(&path).unwrap();
    assert_eq!(scene["version"], 1);
    assert_eq!(scene["backgroundColor"], 0xff112233u32);
    for cut in 0..bytes.len() {
        fs::write(&path, &bytes[..cut]).unwrap();
        assert!(read_scene(&path).is_err(), "cut={cut}");
    }
}

fn rewrite_custom_metadata(path: &Path, edit: impl FnOnce(&mut Value)) {
    let mut bytes = fs::read(path).unwrap();
    let start = (4..bytes.len())
        .find(|offset| {
            bytes[*offset] == b'{'
                && u32::from_le_bytes(bytes[offset - 4..*offset].try_into().unwrap()) as usize
                    == bytes.len() - offset
        })
        .unwrap();
    let mut metadata: Value = serde_json::from_slice(&bytes[start..]).unwrap();
    edit(&mut metadata);
    let replacement = serde_json::to_vec(&metadata).unwrap();
    bytes.truncate(start - 4);
    bytes.extend_from_slice(&(replacement.len() as u32).to_le_bytes());
    bytes.extend_from_slice(&replacement);
    fs::write(path, bytes).unwrap();
}

fn first_custom_state_offset(bytes: &[u8]) -> usize {
    let mut offset = 8;
    let skip_string = |offset: &mut usize| {
        let length = u32::from_le_bytes(bytes[*offset..*offset + 4].try_into().unwrap()) as usize;
        *offset += 4 + length;
    };
    skip_string(&mut offset);
    offset += 12; // Compose color and image count.
    for _ in 0..3 {
        skip_string(&mut offset);
    }
    let length = u32::from_le_bytes(bytes[offset..offset + 4].try_into().unwrap()) as usize;
    offset + 4 + length + 8 // Encoded bytes and intrinsic dimensions.
}

#[test]
fn kotlin_custom_edits_take_precedence_over_retained_rust_snapshot() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("kotlin-edit.pur");
    let mut original = scene();
    original["name"] = json!("Before");
    original["markupTexts"] = json!([{"id":"text","text":"Before","position":{"x":1,"y":2},
        "fontSize":24,"color":0xff123456u32,"boxSize":null,"sourceJson":null}]);
    write_scene(&path, &original, "custom").unwrap();
    let mut bytes = fs::read(&path).unwrap();
    bytes[12..18].copy_from_slice(b"After!");
    let offset = first_custom_state_offset(&bytes);
    bytes[offset..offset + 4].copy_from_slice(&900.5f32.to_le_bytes());
    fs::write(&path, bytes).unwrap();
    rewrite_custom_metadata(&path, |metadata| {
        metadata["annotationDocument"]["items"][0]["text"] = json!("Kotlin edit");
    });
    let loaded = read_scene(&path).unwrap();
    assert_eq!(loaded["name"], "After!");
    assert_eq!(loaded["images"][0]["center"]["x"], 900.5);
    assert_eq!(
        loaded["images"][0]["initialCenter"],
        original["images"][0]["initialCenter"]
    );
    assert_eq!(
        loaded["images"][0]["futureImage"],
        original["images"][0]["futureImage"]
    );
    assert_eq!(loaded["markupTexts"][0]["text"], "Kotlin edit");
}

#[test]
fn desktop_native_annotation_edits_and_deletions_require_platform_fallback() {
    let directory = TempDir::new().unwrap();
    let mut original = scene();
    original["markupTexts"] = json!([{"id":"note","text":"original","position":{"x":1,"y":2},"fontSize":24,"color":0xff123456u32}]);
    for mutation in [
        "UPDATE items_notes SET text='edited'",
        "DELETE FROM items_notes",
    ] {
        let path = directory.path().join("annotation-edit.pur");
        write_scene(&path, &original, "pureRefV2").unwrap();
        let valid = read_scene_in(&path, directory.path()).unwrap();
        cleanup(&valid);
        with_database(&path, |db| {
            db.execute(mutation, []).unwrap();
        });
        let error = read_scene_in(&path, directory.path()).unwrap_err();
        assert!(error.starts_with("unsupported:"), "{error}");
        assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 1);
    }
}

#[test]
fn unsupported_input_cases_fail_atomically() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("unsupported.pur");
    let mut cases = Vec::new();
    let mut cropped = scene();
    cases.push(("legacy", cropped.clone()));
    cropped["images"][0]["cropRect"] = Value::Null;
    cropped["markupStrokes"] = json!([{"id":"stroke","kind":"pen","points":[{"x":0,"y":0},{"x":1,"y":1}],"color":0xff112233u32,"lineWidth":4}]);
    cases.push(("legacy", cropped.clone()));
    let mut unknown = scene();
    unknown["markupStrokes"] = json!([{"id":"stroke","kind":"future-brush","points":[]}]);
    cases.push(("custom", unknown));
    let mut nested = scene();
    nested["requiresGroupFlattening"] = json!(true);
    cases.push(("pureRefV2", nested));
    let mut wide = scene();
    wide["backgroundColorValue"] = json!("1");
    cases.push(("custom", wide));
    let mut future_extension = scene();
    for image in future_extension["images"].as_array_mut().unwrap() {
        image["cropRect"] = Value::Null;
    }
    future_extension["markupSourceMetadata"] =
        json!(json!({"pockrefRustScene":{"schemaVersion":2}}).to_string());
    for format in ["custom", "legacy", "pureRefV2"] {
        cases.push((format, future_extension.clone()));
    }
    for (format, scene) in cases {
        let error = write_scene(&path, &scene, format).unwrap_err();
        assert!(error.starts_with("unsupported:"), "{error}");
        assert!(!path.exists());
    }
    assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 0);
}

#[test]
fn newer_argb_color_overrides_stale_compose_bits_and_large_unknown_numbers_survive() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("color.pur");
    let mut original = scene();
    original["backgroundColor"] = json!(0xffabcdefu32);
    original["futureScene"]["largeFloat"] = json!(1e100);
    write_scene(&path, &original, "custom").unwrap();
    let loaded = read_scene(&path).unwrap();
    assert_eq!(loaded["backgroundColor"], 0xffabcdefu32);
    assert_eq!(
        loaded["backgroundColorValue"],
        (0xffabcdefu64 << 32).to_string()
    );
    assert_eq!(loaded["futureScene"], original["futureScene"]);
}

#[test]
fn empty_groups_and_old_kotlin_group_locks_are_preserved() {
    let directory = TempDir::new().unwrap();
    let mut original = scene();
    original["groups"].as_array_mut().unwrap().push(json!({
        "id":"empty","name":"Empty","imageIds":[],"backgroundColor":0xff123456u32,
        "backgroundOpacity":0.25,"movesAsUnit":true,"positionLocked":false,"futureEmpty":true
    }));
    for format in ["custom", "legacy", "pureRefV2"] {
        let mut input = original.clone();
        if format == "legacy" {
            for image in input["images"].as_array_mut().unwrap() {
                image["cropRect"] = Value::Null;
            }
        }
        triple_roundtrip(format, input, true);
    }
    let path = directory.path().join("old-locks.PUR");
    original["groups"].as_array_mut().unwrap().truncate(1);
    original["groups"][0]["positionLocked"] = json!(false);
    write_scene(&path, &original, "pureRefV2").unwrap();
    with_database(&path, |db| {
        let bytes: Vec<u8> = db
            .query_row("SELECT json FROM pockref_metadata", [], |r| r.get(0))
            .unwrap();
        let mut metadata: Value = serde_json::from_slice(&bytes).unwrap();
        metadata.as_object_mut().unwrap().remove("pockrefRustScene");
        metadata["version"] = json!(1);
        let group = metadata["groups"][0].as_object_mut().unwrap();
        group.remove("movesAsUnit");
        group.remove("positionLocked");
        group.insert("locked".into(), json!(false));
        db.execute(
            "UPDATE pockref_metadata SET json=?1",
            [serde_json::to_vec(&metadata).unwrap()],
        )
        .unwrap();
    });
    let loaded = read_scene_in(&path, directory.path()).unwrap();
    assert_eq!(loaded["groups"][0]["movesAsUnit"], true);
    assert_eq!(loaded["groups"][0]["positionLocked"], false);
    cleanup(&loaded);
}

#[test]
fn nested_empty_native_groups_and_edited_annotation_layers_require_fallback() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("group.PUR");
    for mutation in [
        "INSERT INTO items VALUES(NULL,1,9,0,NULL,-1,NULL,'outer',7); INSERT INTO items_groups VALUES(1,'#00000000',7); INSERT INTO items VALUES(NULL,1,9,0,NULL,7,NULL,'inner',8); INSERT INTO items_groups VALUES(1,'#00000000',8)",
        "UPDATE items SET name='desktop edit' WHERE id=6",
    ] {
        write_scene(&path, &scene(), "pureRefV2").unwrap();
        with_database(&path, |db| {
            db.execute_batch(mutation).unwrap();
        });
        let result = read_scene_in(&path, directory.path());
        assert!(
            result
                .as_ref()
                .is_err_and(|e| e.starts_with("unsupported:")),
            "{result:?}"
        );
        assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 1);
    }
}

#[test]
fn unknown_private_fields_and_v2_file_digest_survive_three_saves() {
    use md5::{Digest, Md5};
    let directory = TempDir::new().unwrap();
    let mut original = scene();
    original["images"][0]["center"]["futurePoint"] = json!("retained");
    original["images"][0]["source"]["hash"] = json!("caller-content-hash");
    original["images"][0]["source"]["futureSource"] = json!({"retained":true});
    original["markupSourceMetadata"] = json!(json!({
        "futurePrivate":{"array":[1,true,{"a":"b"}]},
        "backgroundColor":{"futureColor":true},
        "pockrefRustScene":{"schemaVersion":1,"futureExtension":{"value":123}},
        "images":{"source-0":{"futurePrivateImage":{"enabled":true}}}
    })
    .to_string());
    for format in ["custom", "legacy", "pureRefV2"] {
        let mut current = original.clone();
        if format == "legacy" {
            for image in current["images"].as_array_mut().unwrap() {
                image["cropRect"] = Value::Null;
            }
        }
        let mut previous_digest = None;
        for cycle in 0..3 {
            let path = directory.path().join(format!("{format}-{cycle}.PUR"));
            write_scene(&path, &current, format).unwrap();
            let bytes = fs::read(&path).unwrap();
            let digest = format!("{:x}", Md5::digest(&bytes));
            if let Some(previous) = previous_digest {
                assert_eq!(digest, previous, "{format} cycle {cycle}");
            }
            previous_digest = Some(digest);
            if format == "pureRefV2" {
                let stored: String = bytes[40..104]
                    .chunks_exact(2)
                    .map(|p| char::from_u32(u16::from_be_bytes([p[0], p[1]]) as u32).unwrap())
                    .collect();
                assert_eq!(stored, format!("{:x}", Md5::digest(&bytes[104..])));
            }
            let next = read_scene_in(&path, directory.path()).unwrap();
            let metadata: Value =
                serde_json::from_str(next["markupSourceMetadata"].as_str().unwrap()).unwrap();
            assert_eq!(
                metadata["futurePrivate"],
                json!({"array":[1,true,{"a":"b"}]})
            );
            assert_eq!(
                metadata["pockrefRustScene"]["futureExtension"],
                json!({"value":123})
            );
            assert_eq!(metadata["backgroundColor"]["futureColor"], true);
            if format == "pureRefV2" {
                assert_eq!(
                    metadata["images"]["pur-v2-image-1"]["futurePrivateImage"]["enabled"],
                    true
                );
            }
            assert_eq!(next["images"][0]["source"]["hash"], "caller-content-hash");
            assert_eq!(
                next["images"][0]["source"]["futureSource"]["retained"],
                true
            );
            assert_eq!(next["images"][0]["center"]["futurePoint"], "retained");
            cleanup(&current);
            current = next;
        }
        cleanup(&current);
    }
}

#[test]
fn malformed_private_metadata_returns_errors_and_cleans_extraction_files() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("malformed.pur");
    let cases = [
        json!({"annotationDocument":{"schemaVersion":2,"items":null}}),
        json!({"annotationDocument":{"schemaVersion":2,"items":[{"id":"bad","kind":"pen","points":null}]}}),
        json!({"annotationDocument":{"schemaVersion":2,"items":[],"layers":[null]}}),
        json!({"annotationDocument":{"schemaVersion":2.5,"items":[]}}),
        json!({"images":[]}),
        json!({"groups":[null]}),
        json!({"sharedMarkupNativeItemIDs":["bad"]}),
        json!({"watermark":false}),
        json!({"pockrefRustScene":true}),
        json!({"pockrefRustScene":{"schemaVersion":2,"scene":{}}}),
        json!({"pockrefRustScene":{"scene":{"images":[false]}}}),
        json!({"pockrefRustScene":{"scene":{"images":[],"groups":[null]}}}),
    ];
    for metadata in cases {
        write_scene(&path, &scene(), "pureRefV2").unwrap();
        with_database(&path, |db| {
            db.execute(
                "UPDATE pockref_metadata SET json=?1",
                [serde_json::to_vec(&metadata).unwrap()],
            )
            .unwrap();
        });
        let result = std::panic::catch_unwind(|| read_scene_in(&path, directory.path()));
        assert!(result.is_ok(), "panic for {metadata}");
        assert!(result.unwrap().is_err(), "accepted {metadata}");
        assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 1);
    }
}

#[test]
fn legacy_desktop_twelve_byte_index_returns_explicit_unsupported() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("legacy.PUR");
    let mut original = scene();
    for image in original["images"].as_array_mut().unwrap() {
        image["cropRect"] = Value::Null;
    }
    write_scene(&path, &original, "legacy").unwrap();
    let mut bytes = fs::read(&path).unwrap();
    let index = u64::from_be_bytes(bytes[16..24].try_into().unwrap()) as usize;
    let trailer = bytes[bytes.len() - 12..].to_vec();
    let mut entries = Vec::new();
    for entry in bytes[index..bytes.len() - 12].chunks_exact(20) {
        entries.extend_from_slice(&entry[..4]);
        entries.extend_from_slice(
            &(u64::from_be_bytes(entry[4..12].try_into().unwrap()) as u32).to_be_bytes(),
        );
        entries.extend_from_slice(
            &(u64::from_be_bytes(entry[12..20].try_into().unwrap()) as u32).to_be_bytes(),
        );
    }
    bytes.truncate(index);
    bytes.extend_from_slice(&entries);
    bytes.extend_from_slice(&trailer);
    fs::write(&path, bytes).unwrap();
    let error = read_scene_in(&path, directory.path()).unwrap_err();
    assert!(error.starts_with("unsupported: 12-byte legacy"), "{error}");
    assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 1);
}

#[test]
fn benchmark_mirror_decomposition_and_native_markup_layers_preserve_world_geometry() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("benchmark-native.pur");
    let mut original = scene();
    for (index, image) in original["images"]
        .as_array_mut()
        .unwrap()
        .iter_mut()
        .enumerate()
    {
        image["id"] = json!(format!("benchmark-{index}"));
        image["displaySize"] =
            json!({"width":150.0+index as f64*12.5,"height":120.0+index as f64*8.0});
        image["rotationDegrees"] = json!([-19.0, 33.0, 57.0, 90.0][index]);
        image["scale"] = json!([0.75, 1.0, 1.25, 0.75][index]);
        image["flipX"] = json!(index & 1 != 0);
        image["flipY"] = json!(index & 2 != 0);
    }
    original["groups"][0]["imageIds"] = json!(["benchmark-0", "benchmark-1"]);
    original["markupTexts"] = json!([{"id":"interop-note","text":"Native V2 互通","position":{"x":-125.5,"y":321.25},"fontSize":24,"color":0xff123456u32,"layerId":"layer-a"}]);
    original["markupStrokes"] = json!([{"id":"interop-stroke","points":[{"x":-180.25,"y":250.5},{"x":140.75,"y":250.5}],"color":0xff123456u32,"lineWidth":4,"layerId":"layer-a"}]);
    write_scene(&path, &original, "pureRefV2").unwrap();
    with_database(&path, |db| {
        let mut statement = db
            .prepare("SELECT transform FROM items WHERE id BETWEEN 1 AND 4 ORDER BY id")
            .unwrap();
        let matrices: Vec<Vec<u8>> = statement
            .query_map([], |row| Ok(qt_bytes(row, 0)))
            .unwrap()
            .map(Result::unwrap)
            .collect();
        assert_eq!(matrices.len(), original["images"].as_array().unwrap().len());
        for (index, matrix) in matrices.iter().enumerate() {
            let component = |index: usize| {
                f64::from_be_bytes(matrix[5 + index * 8..13 + index * 8].try_into().unwrap())
            };
            let mut canonical = original["images"][index].clone();
            let scale = canonical["scale"].as_f64().unwrap();
            for axis in ["width", "height"] {
                canonical["displaySize"][axis] =
                    json!(canonical["displaySize"][axis].as_f64().unwrap() * scale);
            }
            canonical["scale"] = json!(1);
            canonical["rotationDegrees"] = json!(component(1).atan2(component(0)).to_degrees());
            canonical["flipX"] = json!(false);
            canonical["flipY"] =
                json!(component(0) * component(4) - component(1) * component(3) < 0.0);
            for (u, v) in [(0.0, 0.0), (1.0, 0.0), (1.0, 1.0), (0.0, 1.0), (0.3, 0.7)] {
                let expected = canvas_point(&original["images"][index], u, v);
                let actual = canvas_point(&canonical, u, v);
                close_enough(expected.0, actual.0);
                close_enough(expected.1, actual.1);
            }
        }
    });
    let loaded = read_scene_in(&path, directory.path()).unwrap();
    assert_eq!(loaded["requiresGroupFlattening"], false);
    assert_eq!(loaded["groups"].as_array().unwrap().len(), 1);
    assert_eq!(loaded["images"].as_array().unwrap().len(), 4);
    for (index, image) in loaded["images"].as_array().unwrap().iter().enumerate() {
        assert_eq!(image["flipX"], original["images"][index]["flipX"]);
        assert_eq!(image["flipY"], original["images"][index]["flipY"]);
        assert_eq!(
            image["rotationDegrees"],
            original["images"][index]["rotationDegrees"]
        );
        assert_eq!(image["scale"], original["images"][index]["scale"]);
    }
    cleanup(&loaded);
}

fn model_attachment(path: &Path, offset: usize, length: usize) -> Value {
    json!({
        "source": {"path": path, "offset": offset, "length": length, "hash": null},
        "view": {"yaw": 35, "pitch": 12, "zoom": 1.75, "panX": 0.25, "panY": -0.5,
            "lightYaw": -35, "lightPitch": 45, "lightIntensity": 2, "whiteModel": true}
    })
}

fn model_bytes() -> Vec<u8> {
    let json = br#"{"asset":{"version":"2.0"},"buffers":[{"byteLength":300000}]}"#;
    let json_length = json.len().next_multiple_of(4);
    let bin_length = 300_000;
    let length = 28 + json_length + bin_length;
    let mut bytes = Vec::with_capacity(length);
    bytes.extend_from_slice(b"glTF");
    bytes.extend_from_slice(&2u32.to_le_bytes());
    bytes.extend_from_slice(&(length as u32).to_le_bytes());
    bytes.extend_from_slice(&(json_length as u32).to_le_bytes());
    bytes.extend_from_slice(b"JSON");
    bytes.extend_from_slice(json);
    bytes.resize(20 + json_length, b' ');
    bytes.extend_from_slice(&(bin_length as u32).to_le_bytes());
    bytes.extend_from_slice(b"BIN\0");
    bytes.resize(length, 0x42);
    bytes
}

#[test]
fn glb_roundtrip_embeds_one_resource_for_multiple_views_in_v8_and_v2() {
    let directory = TempDir::new().unwrap();
    let original = directory.path().join("original.glb");
    let distinct_path = directory.path().join("copied.glb");
    let glb = std::env::var_os("POCKREF_TEST_GLB")
        .map(|path| fs::read(path).unwrap())
        .unwrap_or_else(model_bytes);
    fs::write(&distinct_path, &glb).unwrap();
    fs::write(&original, [b"prefix", glb.as_slice(), b"suffix"].concat()).unwrap();
    let mut board = scene();
    board["images"][0]["model3D"] = model_attachment(&original, 6, glb.len());
    board["images"][1]["model3D"] = model_attachment(&distinct_path, 0, glb.len());
    board["images"][1]["model3D"]["view"]["yaw"] = json!(-90);
    board["images"][1]["model3D"]["view"]["whiteModel"] = json!(false);
    let v8 = directory.path().join("checkpoint.pur");
    let v2 = directory.path().join("compatible.pur");
    write_scene(&v8, &board, "custom").unwrap();
    write_scene(&v2, &board, "pureRefV2").unwrap();
    fs::remove_file(&original).unwrap();
    fs::remove_file(&distinct_path).unwrap();

    let v8_data = fs::read(&v8).unwrap();
    assert_eq!(&v8_data[..8], b"PRFA\x08\0\0\0");
    with_database(&v2, |db| {
        let (distinct, total): (i64, i64) = db
            .query_row(
                "SELECT COUNT(DISTINCT hash), SUM(length(data)) FROM pockref_model_chunks",
                [],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .unwrap();
        assert_eq!((distinct, total), (1, glb.len() as i64));
        let metadata: Vec<u8> = db
            .query_row("SELECT json FROM pockref_metadata", [], |row| row.get(0))
            .unwrap();
        let metadata: Value = serde_json::from_slice(&metadata).unwrap();
        assert!(metadata["pockrefRustScene"]["scene"]["images"][0]
            .get("model3D")
            .is_none());
        assert!(metadata["pockrefModels"]["pur-v2-image-1"]["source"]
            .get("path")
            .is_none());
    });
    for path in [&v8, &v2] {
        let restored = read_scene_in(path, directory.path()).unwrap();
        let one = &restored["images"][0]["model3D"];
        let two = &restored["images"][1]["model3D"];
        assert_eq!(one["source"], two["source"]);
        assert_eq!(raw(&one["source"]), glb);
        assert_eq!(one["view"], board["images"][0]["model3D"]["view"]);
        assert_eq!(two["view"], board["images"][1]["model3D"]["view"]);
        assert!(restored["images"][2]["model3D"].is_null());
        assert_eq!(
            raw(&restored["images"][0]["source"]),
            raw(&board["images"][0]["source"])
        );
        if path == &v8 {
            let start = one["source"]["offset"].as_u64().unwrap() as usize - 80;
            assert_eq!(&v8_data[start..start + 8], b"GLB1\x01\0\0\0");
        }
        cleanup(&restored);
    }
}

#[test]
fn glb_read_rejects_corrupt_embedded_bytes_and_ignores_saved_source_paths() {
    let directory = TempDir::new().unwrap();
    let original = directory.path().join("original.glb");
    let glb = model_bytes();
    fs::write(&original, &glb).unwrap();
    let mut board = scene();
    board["images"][0]["model3D"] = model_attachment(&original, 0, glb.len());
    let output = directory.path().join("board.pur");
    let extract = TempDir::new().unwrap();

    write_scene(&output, &board, "custom").unwrap();
    let mut data = fs::read(&output).unwrap();
    *data.last_mut().unwrap() ^= 1;
    fs::write(&output, data).unwrap();
    assert!(read_scene_in(&output, extract.path())
        .unwrap_err()
        .contains("checksum"));

    write_scene(&output, &board, "pureRefV2").unwrap();
    with_database(&output, |db| {
        let bytes: Vec<u8> = db
            .query_row("SELECT json FROM pockref_metadata", [], |row| row.get(0))
            .unwrap();
        let mut metadata: Value = serde_json::from_slice(&bytes).unwrap();
        let source = &mut metadata["pockrefModels"]["pur-v2-image-1"]["source"];
        source["path"] = json!("/missing/source.glb");
        source["offset"] = json!(u64::MAX);
        metadata["pockrefRustScene"]["scene"]["images"][0]["model3D"] =
            model_attachment(Path::new("/missing/another.glb"), 0, glb.len());
        db.execute(
            "UPDATE pockref_metadata SET json=?1",
            [serde_json::to_vec(&metadata).unwrap()],
        )
        .unwrap();
    });
    let loaded = read_scene_in(&output, extract.path()).unwrap();
    assert_eq!(raw(&loaded["images"][0]["model3D"]["source"]), glb);
    cleanup(&loaded);

    with_database(&output, |db| {
        db.execute("DELETE FROM pockref_model_chunks WHERE chunk_index=1", [])
            .unwrap();
    });
    assert!(read_scene_in(&output, extract.path())
        .unwrap_err()
        .contains("incomplete GLB"));
    assert_eq!(fs::read_dir(extract.path()).unwrap().count(), 0);
}

#[test]
fn glb_v2_requires_previews_for_live_items_and_accepts_desktop_deletion() {
    let directory = TempDir::new().unwrap();
    let extract = TempDir::new().unwrap();
    let original = directory.path().join("original.glb");
    let glb = model_bytes();
    fs::write(&original, &glb).unwrap();
    let mut board = scene();
    board["groups"] = json!([]);
    board["images"][0]["model3D"] = model_attachment(&original, 0, glb.len());
    board["images"][1]["model3D"] = model_attachment(&original, 0, glb.len());
    board["images"][1]["model3D"]["view"]["yaw"] = json!(-90);
    let output = directory.path().join("board.pur");

    for (sql, error) in [
        (
            "UPDATE images SET data = X'' WHERE id = 1",
            "empty native image data",
        ),
        (
            "UPDATE images SET data = NULL WHERE id = 1",
            "external or missing native image data",
        ),
        (
            "DELETE FROM images WHERE id = 1; DELETE FROM items WHERE id = 1",
            "missing preview for GLB item 1",
        ),
    ] {
        write_scene(&output, &board, "pureRefV2").unwrap();
        with_database(&output, |db| db.execute_batch(sql).unwrap());
        assert!(read_scene_in(&output, extract.path())
            .unwrap_err()
            .contains(error));
        assert_eq!(fs::read_dir(extract.path()).unwrap().count(), 0);
    }

    with_database(&output, |db| {
        db.execute("DELETE FROM items_images WHERE id = 1", [])
            .unwrap();
    });
    let restored = read_scene_in(&output, extract.path()).unwrap();
    let images = restored["images"].as_array().unwrap();
    assert_eq!(images.len(), 3);
    assert_eq!(images[0]["id"], board["images"][1]["id"]);
    let model = &images[0]["model3D"];
    assert_eq!(raw(&model["source"]), glb);
    assert_eq!(model["view"], board["images"][1]["model3D"]["view"]);
    cleanup(&restored);
}

#[test]
fn v7_snapshot_cannot_create_a_model_attachment() {
    let directory = TempDir::new().unwrap();
    let path = directory.path().join("legacy-android.pur");
    write_scene(&path, &scene(), "custom").unwrap();
    assert_eq!(&fs::read(&path).unwrap()[..8], b"PRFA\x07\0\0\0");
    rewrite_custom_metadata(&path, |metadata| {
        metadata["pockrefRustScene"]["scene"]["images"][0]["model3D"] =
            model_attachment(Path::new("/untrusted/external-model.glb"), 0, 24);
    });
    let recovered = read_scene(&path).unwrap();
    assert!(recovered["images"][0]["model3D"].is_null());
}
