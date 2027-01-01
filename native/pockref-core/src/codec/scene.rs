use std::collections::HashSet;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;

use md5::{Digest, Md5};
use serde_json::{json, Value};
use sha2::Sha256;

use super::binary::{copy_region, MAX_ITEMS};
use super::{unsupported, Error, Result};

pub(super) const SNAPSHOT_KEY: &str = "pockrefRustScene";
pub(super) const DEFAULT_LAYER: &str = "markup-default-layer";

pub(super) fn blank(version: u32) -> Value {
    json!({
        "version":version,"name":"","backgroundColor":0xff111111u32,
        "backgroundColorIsPersisted":false,"images":[],"groups":[],
        "markupStrokes":[],"markupTexts":[],"markupLayers":[layer()],
        "activeMarkupLayerId":DEFAULT_LAYER,"markupSourceMetadata":null,
        "markupCompatibilityWarning":null,"requiresGroupFlattening":false,
        "watermark":null,"defaultSpacing":{"width":8,"height":8},"defaultAlignment":4
    })
}

pub(super) fn layer() -> Value {
    json!({"id":DEFAULT_LAYER,"name":"标记","visible":true,"locked":false,"opacity":1,"zOrder":0})
}

pub(super) fn image() -> Value {
    json!({"id":"","name":"","mimeType":"image/png","intrinsicWidth":1,"intrinsicHeight":1,
        "center":{"x":0,"y":0},"displaySize":{"width":1,"height":1},
        "colorAdjust":{"brightness":0,"contrast":0,"saturation":0},
        "rotationDegrees":0,"scale":1,"flipX":false,"flipY":false,"zIndex":0,
        "initialCenter":{"x":0,"y":0},"initialDisplaySize":{"width":1,"height":1},
        "locked":false,"cropRect":null,"showsOriginalResolution":false,"posterizeLevels":null})
}

pub(super) fn array<'a>(value: &'a Value, key: &str) -> &'a [Value] {
    value
        .get(key)
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[])
}
pub(super) fn text<'a>(value: &'a Value, key: &str, default: &'a str) -> &'a str {
    value.get(key).and_then(Value::as_str).unwrap_or(default)
}
pub(super) fn number(value: &Value, key: &str, default: f64) -> f64 {
    value.get(key).and_then(Value::as_f64).unwrap_or(default)
}
pub(super) fn flag(value: &Value, key: &str, default: bool) -> bool {
    value.get(key).and_then(Value::as_bool).unwrap_or(default)
}
pub(super) fn point(x: f64, y: f64) -> Value {
    json!({"x":x,"y":y})
}
pub(super) fn size(width: f64, height: f64) -> Value {
    json!({"width":width,"height":height})
}
pub(super) fn sorted_images(scene: &Value) -> Vec<&Value> {
    let mut images: Vec<_> = array(scene, "images").iter().collect();
    images.sort_by(|a, b| number(a, "zIndex", 0.0).total_cmp(&number(b, "zIndex", 0.0)));
    images
}

pub(super) fn source(path: &Path, offset: u64, length: u64) -> Result<Value> {
    let path = path.to_str().ok_or("source path is not UTF-8")?;
    Ok(json!({"path":path,"offset":offset,"length":length,"hash":null}))
}

pub(super) fn region(value: &Value) -> Result<(File, u64, u64)> {
    let path = value
        .get("path")
        .and_then(Value::as_str)
        .ok_or("missing source.path")?;
    let offset = value
        .get("offset")
        .and_then(Value::as_u64)
        .ok_or("invalid source.offset (expected u64)")?;
    let length = value
        .get("length")
        .and_then(Value::as_u64)
        .ok_or("invalid source.length (expected u64)")?;
    let file = File::open(path)?;
    if !file.metadata()?.is_file() {
        return Err("source must be a regular file".into());
    }
    let end = offset.checked_add(length).ok_or("source range overflow")?;
    if length == 0 || end > file.metadata()?.len() {
        return Err("source range is empty or exceeds file length".into());
    }
    Ok((file, offset, length))
}

pub(super) fn copy_source<W: Write>(value: &Value, output: &mut W) -> Result<u64> {
    let (mut file, offset, length) = region(value)?;
    copy_region(&mut file, output, offset, length)?;
    Ok(length)
}

pub(super) fn source_bytes(value: &Value, limit: usize) -> Result<Vec<u8>> {
    let (mut file, offset, length) = region(value)?;
    if length > limit as u64 {
        return Err("source exceeds metadata attachment limit".into());
    }
    file.seek(SeekFrom::Start(offset))?;
    let mut bytes = Vec::with_capacity(length as usize);
    file.take(length).read_to_end(&mut bytes)?;
    if bytes.len() as u64 != length {
        return Err("truncated source".into());
    }
    Ok(bytes)
}

pub(super) fn source_prefix(value: &Value) -> Result<Vec<u8>> {
    let (mut file, offset, length) = region(value)?;
    file.seek(SeekFrom::Start(offset))?;
    let mut data = vec![0; length.min(64) as usize];
    file.read_exact(&mut data)?;
    Ok(data)
}

pub(super) fn image_format(bytes: &[u8]) -> Result<(&'static str, &'static str)> {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        return Ok(("PNG", "image/png"));
    }
    if bytes.starts_with(b"\xff\xd8\xff") {
        return Ok(("JPEG", "image/jpeg"));
    }
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        return Ok(("gif", "image/gif"));
    }
    if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return Ok(("webp", "image/webp"));
    }
    Err(unsupported("image requires platform decoding/transcoding"))
}

pub(super) fn argb(value: &Value, fallback: u32) -> u32 {
    value
        .as_u64()
        .and_then(|v| u32::try_from(v).ok())
        .unwrap_or(fallback)
}
pub(super) fn rgba(value: u32) -> Value {
    json!({"r":value>>16&255,"g":value>>8&255,"b":value&255,"a":value>>24})
}
pub(super) fn from_rgba(value: &Value, fallback: u32) -> u32 {
    if value.is_number() {
        return argb(value, fallback);
    }
    if !value.is_object() {
        return fallback;
    }
    let channel = |key: &str, shift: u32| {
        number(value, key, ((fallback >> shift) & 255u32) as f64).clamp(0.0, 255.0) as u32
    };
    channel("a", 24) << 24 | channel("r", 16) << 16 | channel("g", 8) << 8 | channel("b", 0)
}
pub(super) fn color_bits(value: &Value, color_key: &str) -> Result<u64> {
    if let Some(bits) = value.get("backgroundColorValue").and_then(Value::as_str) {
        let bits = bits.parse::<u64>().map_err(|e| Error(e.to_string()))?;
        let color = color_from_bits(bits)?;
        if color == argb(&value[color_key], 0xff000000) {
            return Ok(bits);
        }
    }
    Ok((argb(&value[color_key], 0xff000000) as u64) << 32)
}
pub(super) fn color_from_bits(bits: u64) -> Result<u32> {
    if bits & 0x3f != 0 {
        return Err(unsupported(
            "wide-gamut Compose Color requires platform conversion",
        ));
    }
    Ok((bits >> 32) as u32)
}

pub(super) fn snapshot(scene: &Value) -> Value {
    let mut value = scene.clone();
    let object = value.as_object_mut().unwrap();
    object.remove("sourceFiles");
    object.remove("markupSourceMetadata");
    for image in value["images"].as_array_mut().into_iter().flatten() {
        image.as_object_mut().unwrap().remove("model3D");
        if let Some(source) = image["source"].as_object_mut() {
            for key in ["path", "offset", "length"] {
                source.remove(key);
            }
        }
    }
    if let Some(watermark) = value["watermark"].as_object_mut() {
        if let Some(source) = watermark.get_mut("source").and_then(Value::as_object_mut) {
            for key in ["path", "offset", "length"] {
                source.remove(key);
            }
        }
    }
    value
}

// Restore opaque scene/image properties from private metadata. Sources always
// come from the current container. V2 callers supply native-derived geometry.
pub(super) fn restore_snapshot(scene: &mut Value, metadata: &Value, native: bool) -> Result<()> {
    let Some(saved) = metadata.get(SNAPSHOT_KEY).filter(|v| !v.is_null()) else {
        return Ok(());
    };
    if !saved.is_object() {
        return Err("invalid Rust scene extension".into());
    }
    if saved
        .get("schemaVersion")
        .is_some_and(|v| v.as_u64() != Some(1))
    {
        return Err(unsupported("Rust scene extension schema version"));
    }
    let saved_scene = &saved["scene"];
    if !saved_scene.is_object() {
        return Err("invalid Rust scene extension".into());
    }
    for key in [
        "images",
        "groups",
        "markupStrokes",
        "markupTexts",
        "markupLayers",
    ] {
        if let Some(values) = saved_scene.get(key) {
            let values = values
                .as_array()
                .ok_or("invalid array in Rust scene extension")?;
            if values.iter().any(|item| !item.is_object()) {
                return Err("invalid item in Rust scene extension".into());
            }
        }
    }
    let images = scene["images"].as_array_mut().unwrap();
    for image in images {
        let native_id = text(image, "id", "").to_owned();
        let original_id = saved["imageIds"][&native_id].as_str().unwrap_or(&native_id);
        if let Some(original) = array(saved_scene, "images")
            .iter()
            .find(|i| text(i, "id", "") == original_id)
        {
            let mut source = image["source"].clone();
            if let Some(metadata) = original["source"].as_object() {
                for (key, value) in metadata {
                    if !matches!(key.as_str(), "path" | "offset" | "length") {
                        source[key] = value.clone();
                    }
                }
            }
            let geometry = image.clone();
            let baseline = if native {
                saved["geometry"][&native_id].clone()
            } else {
                geometry_state(original)
            };
            let mut current_geometry = geometry_state(image);
            merge_missing(&mut current_geometry, &baseline);
            let unchanged = near_json(&baseline, &current_geometry);
            let verified_model = image.as_object_mut().unwrap().remove("model3D");
            merge_missing(image, original);
            image["id"] = json!(original_id);
            if unchanged {
                for (key, value) in original.as_object().unwrap() {
                    image[key] = value.clone();
                }
            } else {
                // The original reset state remains useful after a desktop edit.
                for key in ["initialCenter", "initialDisplaySize"] {
                    if !original[key].is_null() {
                        image[key] = original[key].clone();
                    }
                }
                image["locked"] = geometry["locked"].clone();
            }
            image["source"] = source;
            // Only the dedicated resource reader may establish a binary model reference.
            image.as_object_mut().unwrap().remove("model3D");
            if let Some(model) = verified_model {
                image["model3D"] = model;
            }
        }
    }
    let mut original_groups = array(saved_scene, "groups").to_vec();
    let mut group_baseline = original_groups.clone();
    group_baseline.retain(|group| !array(group, "imageIds").is_empty());
    if !native && saved["legacyGroupFlags"] == true {
        for group in &mut group_baseline {
            group["movesAsUnit"] = json!(true);
        }
    }
    for group in scene["groups"].as_array_mut().unwrap() {
        for id in group["imageIds"].as_array_mut().into_iter().flatten() {
            if let Some(original) = id.as_str().and_then(|id| saved["imageIds"][id].as_str()) {
                *id = json!(original);
            }
        }
        if let Some(original) = array(saved_scene, "groups")
            .iter()
            .find(|g| g["id"] == group["id"])
        {
            merge_missing(group, original);
        }
    }
    merge_missing(scene, saved_scene);
    let unchanged_markup = saved["annotationFingerprint"].as_str()
        == Some(&fingerprint(&metadata["annotationDocument"])?);
    for key in ["markupStrokes", "markupTexts", "markupLayers"] {
        for item in scene[key].as_array_mut().into_iter().flatten() {
            if let Some(original) = array(saved_scene, key)
                .iter()
                .find(|i| i["id"] == item["id"])
            {
                merge_missing(item, original);
                // A sourceJson string is the original shared item envelope, not
                // a second mutable representation of the decoded geometry.
                if unchanged_markup {
                    *item = original.clone();
                }
            }
        }
    }
    if !native {
        // The binary custom/legacy blocks have no external native item editor.
        // Their extension retains exact initial state, empty groups, layer/item
        // properties and future fields alongside Kotlin's compatibility blocks.
        for key in ["name", "defaultSpacing", "defaultAlignment"] {
            if near_json(&scene[key], &saved_scene[key]) {
                scene[key] = saved_scene[key].clone();
            }
        }
        let mut current_groups = scene["groups"].clone();
        // Unknown group fields have already been merged into the current rows.
        for group in current_groups.as_array_mut().unwrap() {
            if let Some(baseline) = group_baseline.iter_mut().find(|g| g["id"] == group["id"]) {
                merge_missing(baseline, group);
            }
        }
        if near_json(&current_groups, &json!(group_baseline)) {
            scene["groups"] = json!(std::mem::take(&mut original_groups));
        }
    }
    if let (Some(saved), Some(current)) = (
        saved_scene["watermark"].as_object(),
        scene["watermark"].as_object_mut(),
    ) {
        for (key, value) in saved {
            current.entry(key.clone()).or_insert_with(|| value.clone());
        }
        if let (Some(source), Some(saved_source)) = (
            current.get_mut("source").and_then(Value::as_object_mut),
            saved.get("source").and_then(Value::as_object),
        ) {
            for (key, value) in saved_source {
                if !matches!(key.as_str(), "path" | "offset" | "length") {
                    source.insert(key.clone(), value.clone());
                }
            }
        }
    }
    if !saved_scene["version"].is_null() {
        scene["version"] = saved_scene["version"].clone();
    }
    if scene["backgroundColor"] == saved_scene["backgroundColor"]
        && !saved_scene["backgroundColorValue"].is_null()
    {
        let bits = saved_scene["backgroundColorValue"]
            .as_str()
            .and_then(|bits| bits.parse::<u64>().ok());
        if bits.is_some_and(|bits| {
            bits & 0x3f != 0 || (bits >> 32) as u32 == argb(&scene["backgroundColor"], 0)
        }) {
            scene["backgroundColorValue"] = saved_scene["backgroundColorValue"].clone();
        }
    }
    Ok(())
}

pub(super) fn extension(
    scene: &Value,
    image_ids: Value,
    geometry: Value,
    metadata: &Value,
) -> Result<Value> {
    let mut extension = metadata[SNAPSHOT_KEY].clone();
    if extension.is_null() {
        extension = json!({});
    }
    if !extension.is_object() {
        return Err("invalid Rust scene extension".into());
    }
    if extension
        .get("schemaVersion")
        .is_some_and(|version| version.as_u64() != Some(1))
    {
        return Err(unsupported("Rust scene extension schema version"));
    }
    // Regenerate fields tied to current native rows while retaining future
    // extension properties. Removed rows must not leave stale correspondence.
    for key in [
        "nativeMarkup",
        "nativeLayers",
        "groupIds",
        "legacyGroupFlags",
    ] {
        extension.as_object_mut().unwrap().remove(key);
    }
    extension["schemaVersion"] = json!(1);
    extension["scene"] = snapshot(scene);
    extension["imageIds"] = image_ids;
    extension["geometry"] = geometry;
    extension["annotationFingerprint"] = json!(fingerprint(&metadata["annotationDocument"])?);
    Ok(extension)
}

pub(super) fn fingerprint(value: &Value) -> Result<String> {
    Ok(format!("{:x}", Sha256::digest(serde_json::to_vec(value)?)))
}

pub(super) fn merge_missing(target: &mut Value, saved: &Value) {
    if let (Some(target), Some(saved)) = (target.as_object_mut(), saved.as_object()) {
        for (key, value) in saved {
            match target.get_mut(key) {
                Some(existing) => merge_missing(existing, value),
                None => {
                    target.insert(key.clone(), value.clone());
                }
            }
        }
    }
}

pub(super) fn geometry_state(image: &Value) -> Value {
    json!({"center":image["center"],"displaySize":image["displaySize"],"rotationDegrees":image["rotationDegrees"],
        "scale":image["scale"],"flipX":image["flipX"],"flipY":image["flipY"],"cropRect":image["cropRect"],
        "locked":image["locked"],"zIndex":image["zIndex"],"name":image["name"],
        "colorAdjust":image["colorAdjust"],"posterizeLevels":image["posterizeLevels"],
        "showsOriginalResolution":image["showsOriginalResolution"]})
}

fn near_json(a: &Value, b: &Value) -> bool {
    match (a, b) {
        (Value::Number(a), Value::Number(b)) => {
            let a = a.as_f64().unwrap();
            let b = b.as_f64().unwrap();
            (a - b).abs() <= 1e-5 || a as f32 == b as f32
        }
        (Value::Array(a), Value::Array(b)) => {
            a.len() == b.len() && a.iter().zip(b).all(|(a, b)| near_json(a, b))
        }
        (Value::Object(a), Value::Object(b)) => {
            a.len() == b.len()
                && a.iter()
                    .all(|(k, v)| b.get(k).is_some_and(|b| near_json(v, b)))
        }
        _ => a == b,
    }
}

pub(super) fn validate(scene: &Value) -> Result<()> {
    if !scene.is_object() {
        return Err("scene must be a JSON object".into());
    }
    validate_numbers(scene)?;
    if flag(scene, "requiresGroupFlattening", false) {
        return Err(unsupported("scene requires group flattening"));
    }
    if !scene["markupCompatibilityWarning"].is_null() {
        return Err(unsupported("scene contains unsupported annotations"));
    }
    for key in ["backgroundColor"] {
        if let Some(value) = scene.get(key) {
            if value.as_u64().is_none_or(|v| v > u32::MAX as u64) {
                return Err("colors must be unsigned ARGB u32".into());
            }
        }
    }
    let mut ids = HashSet::new();
    for image in array(scene, "images") {
        if !image.is_object()
            || text(image, "id", "").is_empty()
            || !ids.insert(text(image, "id", ""))
        {
            return Err("invalid or duplicate image ID".into());
        }
        reject_inline(image)?;
        region(&image["source"])?;
        for key in ["intrinsicWidth", "intrinsicHeight"] {
            if image[key]
                .as_u64()
                .is_none_or(|v| v == 0 || v > i32::MAX as u64)
            {
                return Err("invalid intrinsic image dimensions".into());
            }
        }
        for key in ["width", "height"] {
            if number(&image["displaySize"], key, 0.0) <= 0.0 {
                return Err("invalid display size".into());
            }
        }
        if number(image, "scale", 1.0) <= 0.0 {
            return Err("image scale must be positive".into());
        }
        crop(image)?;
    }
    let mut memberships = HashSet::new();
    let mut groups = HashSet::new();
    for group in array(scene, "groups") {
        if !group.is_object()
            || text(group, "id", "").is_empty()
            || !groups.insert(text(group, "id", ""))
        {
            return Err("invalid or duplicate group ID".into());
        }
        if group
            .get("backgroundColor")
            .is_some_and(|color| color.as_u64().is_none_or(|color| color > u32::MAX as u64))
        {
            return Err("group colors must be unsigned ARGB u32".into());
        }
        for member in array(group, "imageIds") {
            let id = member.as_str().ok_or("group member must be an image ID")?;
            if !ids.contains(id) || !memberships.insert(id) {
                return Err("missing or multiply grouped image".into());
            }
        }
    }
    if let Some(watermark) = scene.get("watermark").filter(|v| !v.is_null()) {
        reject_inline(watermark)?;
        region(&watermark["source"])?;
    }
    for key in [
        "images",
        "groups",
        "markupStrokes",
        "markupTexts",
        "markupLayers",
    ] {
        if let Some(value) = scene.get(key) {
            if !value.is_array() || array(scene, key).len() > MAX_ITEMS {
                return Err("invalid scene array or item limit exceeded".into());
            }
        }
    }
    Ok(())
}

fn reject_inline(value: &Value) -> Result<()> {
    if ["imageBytes", "imageBase64", "bytes", "base64"]
        .iter()
        .any(|key| value.get(key).is_some())
    {
        return Err("engine image data must use file-backed source references".into());
    }
    Ok(())
}

fn validate_numbers(value: &Value) -> Result<()> {
    match value {
        Value::Number(n) if n.as_f64().is_none_or(|n| !n.is_finite()) => {
            Err("non-finite scene number".into())
        }
        Value::Array(values) => values.iter().try_for_each(validate_numbers),
        Value::Object(values) => values.values().try_for_each(validate_numbers),
        _ => Ok(()),
    }
}

pub(super) fn crop(image: &Value) -> Result<[f64; 4]> {
    if image["cropRect"].is_null() {
        return Ok([0.0, 0.0, 1.0, 1.0]);
    }
    let c = &image["cropRect"];
    let result = [
        number(c, "left", -1.0),
        number(c, "top", -1.0),
        number(c, "right", -1.0),
        number(c, "bottom", -1.0),
    ];
    if result[0] < 0.0
        || result[1] < 0.0
        || result[2] > 1.0
        || result[3] > 1.0
        || result[2] <= result[0]
        || result[3] <= result[1]
    {
        return Err("invalid normalized crop rectangle".into());
    }
    Ok(result)
}

pub(super) fn md5_region(file: &mut File, offset: u64, length: u64) -> Result<String> {
    file.seek(SeekFrom::Start(offset))?;
    let mut reader = file.take(length);
    let mut digest = Md5::new();
    let mut buffer = [0; 64 * 1024];
    loop {
        let count = reader.read(&mut buffer)?;
        if count == 0 {
            break;
        }
        digest.update(&buffer[..count]);
    }
    if reader.limit() != 0 {
        return Err("truncated checksum region".into());
    }
    Ok(format!("{:x}", digest.finalize()))
}
