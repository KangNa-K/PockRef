use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::collections::HashSet;

#[derive(Debug, thiserror::Error)]
pub enum CoreError {
    #[error("invalid input: {0}")]
    InvalidInput(String),
    #[error("scene engine is closed")]
    Closed,
    #[error("I/O error: {0}")]
    Io(String),
    #[error("unsupported: {0}")]
    Unsupported(String),
}

impl From<std::io::Error> for CoreError {
    fn from(error: std::io::Error) -> Self {
        Self::Io(error.to_string())
    }
}

impl From<serde_json::Error> for CoreError {
    fn from(error: serde_json::Error) -> Self {
        Self::InvalidInput(error.to_string())
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SceneSnapshot {
    pub revision: u64,
    pub scene: Value,
    pub can_undo: bool,
    pub can_redo: bool,
}

/// Images and ID-bearing collection fields are incremental deltas. Group and
/// markup collection JSON contains `upsert`, `removedIds`, and `order` only
/// when the ID sequence changes. Markup JSON contains only changed collections
/// or the changed active layer scalar. Metadata JSON contains changed top-level
/// values in `upsert` and deleted top-level keys in `removedKeys`.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ScenePatch {
    pub previous_revision: u64,
    pub revision: u64,
    pub images: Vec<Value>,
    pub removed_image_ids: Vec<String>,
    pub image_order: Option<Vec<String>>,
    pub groups: Option<Value>,
    pub markup: Option<Value>,
    pub metadata: Option<Value>,
    pub can_undo: bool,
    pub can_redo: bool,
}

/// A reference into an immutable source file. Offsets never pass through f64.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq, Hash)]
#[serde(rename_all = "camelCase")]
pub struct SourceRef {
    pub path: String,
    pub offset: u64,
    pub length: u64,
    pub hash: Option<String>,
    #[serde(flatten)]
    pub extra: std::collections::BTreeMap<String, Value>,
}

pub const MARKUP_KEYS: [&str; 4] = [
    "markupStrokes",
    "markupTexts",
    "markupLayers",
    "activeMarkupLayerId",
];

pub(crate) fn invalid(message: impl Into<String>) -> CoreError {
    CoreError::InvalidInput(message.into())
}

pub(crate) fn object<'a>(
    value: &'a Value,
    label: &str,
) -> Result<&'a Map<String, Value>, CoreError> {
    value
        .as_object()
        .ok_or_else(|| invalid(format!("{label} must be an object")))
}

pub(crate) fn array<'a>(value: &'a Value, label: &str) -> Result<&'a Vec<Value>, CoreError> {
    value
        .as_array()
        .ok_or_else(|| invalid(format!("{label} must be an array")))
}

pub(crate) fn id(value: &Value) -> Result<&str, CoreError> {
    value
        .get("id")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| invalid("id must be a nonempty string"))
}

pub(crate) fn number(value: &Value, label: &str) -> Result<f64, CoreError> {
    value
        .as_f64()
        .filter(|n| n.is_finite())
        .ok_or_else(|| invalid(format!("{label} must be a finite number")))
}

pub(crate) fn number_or(value: &Value, key: &str, default: f64) -> Result<f64, CoreError> {
    value.get(key).map_or(Ok(default), |v| number(v, key))
}

pub(crate) fn flag(value: &Value, key: &str) -> bool {
    value.get(key).and_then(Value::as_bool).unwrap_or(false)
}

fn optional_bool(value: &Value, key: &str) -> Result<(), CoreError> {
    if value.get(key).is_some_and(|v| !v.is_boolean()) {
        return Err(invalid(format!("{key} must be a boolean")));
    }
    Ok(())
}

fn optional_string(value: &Value, key: &str, nullable: bool) -> Result<(), CoreError> {
    if value
        .get(key)
        .is_some_and(|v| !(v.is_string() || nullable && v.is_null()))
    {
        return Err(invalid(format!(
            "{key} must be a string{}",
            if nullable { " or null" } else { "" }
        )));
    }
    Ok(())
}

fn color(value: &Value, key: &str) -> Result<(), CoreError> {
    if value
        .get(key)
        .is_some_and(|v| v.as_u64().is_none_or(|n| n > u32::MAX as u64))
    {
        return Err(invalid(format!("{key} must be an unsigned ARGB u32")));
    }
    Ok(())
}

pub(crate) fn validate_point(value: &Value) -> Result<(), CoreError> {
    object(value, "point")?;
    number(&value["x"], "x")?;
    number(&value["y"], "y")?;
    Ok(())
}

fn validate_size(value: &Value, positive: bool) -> Result<(), CoreError> {
    object(value, "size")?;
    for key in ["width", "height"] {
        let n = number(&value[key], key)?;
        if n < 0.0 || positive && n == 0.0 {
            return Err(invalid(format!(
                "{key} must be {}",
                if positive { "positive" } else { "nonnegative" }
            )));
        }
    }
    Ok(())
}

fn reject_inline_bytes(value: &Value) -> Result<(), CoreError> {
    for key in [
        "imageBytes",
        "rawBytes",
        "base64",
        "bytes",
        "imageByteOffset",
        "imageByteLength",
    ] {
        if value.get(key).is_some() {
            return Err(invalid(format!(
                "{key} is forbidden in engine JSON; use a source file reference"
            )));
        }
    }
    Ok(())
}

pub fn validate_source(value: &Value) -> Result<(), CoreError> {
    object(value, "source")?;
    reject_inline_bytes(value)?;
    if value["path"].as_str().is_none_or(str::is_empty) {
        return Err(invalid("source.path must be a nonempty file path"));
    }
    if value["path"]
        .as_str()
        .is_some_and(|p| p.starts_with("data:") || p.contains("://"))
    {
        return Err(invalid("source.path must refer to a local file"));
    }
    let offset = value["offset"]
        .as_u64()
        .ok_or_else(|| invalid("source.offset must be u64"))?;
    let length = value["length"]
        .as_u64()
        .ok_or_else(|| invalid("source.length must be u64"))?;
    offset
        .checked_add(length)
        .ok_or_else(|| invalid("source range overflows u64"))?;
    if !value["hash"].is_string() && !value["hash"].is_null() {
        return Err(invalid("source.hash must be a string or null"));
    }
    Ok(())
}

pub(crate) const MIN_GLB_BYTES: u64 = 24;
pub(crate) const MAX_GLB_BYTES: u64 = 64 * 1024 * 1024;

pub(crate) fn validate_model_3d(model: &Value) -> Result<(), CoreError> {
    object(model, "model3D")?;
    reject_inline_bytes(model)?;
    validate_source(&model["source"])?;
    if !matches!(
        model["source"]["length"].as_u64(),
        Some(MIN_GLB_BYTES..=MAX_GLB_BYTES)
    ) {
        return Err(invalid("invalid GLB source length"));
    }
    let view = &model["view"];
    object(view, "3D view")?;
    for (key, range) in [
        ("yaw", -360.0..=360.0),
        ("pitch", -90.0..=90.0),
        ("zoom", 0.3..=5.0),
        ("panX", -1.0..=1.0),
        ("panY", -1.0..=1.0),
        ("lightYaw", -180.0..=180.0),
        ("lightPitch", -90.0..=90.0),
        ("lightIntensity", 0.0..=3.0),
    ] {
        if !range.contains(&(number(&view[key], key)? as f32)) {
            return Err(invalid(format!(
                "3D view.{key} is outside its supported range"
            )));
        }
    }
    if !view["whiteModel"].is_boolean() {
        return Err(invalid("3D view.whiteModel must be a boolean"));
    }
    Ok(())
}

pub fn validate_image(image: &Value) -> Result<(), CoreError> {
    object(image, "image")?;
    id(image)?;
    reject_inline_bytes(image)?;
    for key in ["name", "mimeType"] {
        if !image[key].is_string() {
            return Err(invalid(format!("image.{key} must be a string")));
        }
    }
    for key in ["intrinsicWidth", "intrinsicHeight"] {
        if image[key]
            .as_u64()
            .is_none_or(|n| n == 0 || n > i32::MAX as u64)
        {
            return Err(invalid(format!("{key} must be a positive i32")));
        }
    }
    validate_point(&image["center"])?;
    validate_size(&image["displaySize"], true)?;
    if let Some(v) = image.get("initialCenter") {
        validate_point(v)?;
    }
    if let Some(v) = image.get("initialDisplaySize") {
        validate_size(v, true)?;
    }
    let scale = number_or(image, "scale", 1.0)?;
    if scale <= 0.0 {
        return Err(invalid("image.scale must be positive"));
    }
    for axis in ["width", "height"] {
        if !(number(&image["displaySize"][axis], axis)? * scale).is_finite() {
            return Err(invalid("scaled image size overflows"));
        }
    }
    number_or(image, "rotationDegrees", 0.0)?;
    for key in ["flipX", "flipY", "locked", "showsOriginalResolution"] {
        optional_bool(image, key)?;
    }
    if image.get("zIndex").is_some_and(|v| v.as_i64().is_none()) {
        return Err(invalid("zIndex must be an integer"));
    }
    if let Some(adjust) = image.get("colorAdjust") {
        object(adjust, "colorAdjust")?;
        for key in ["brightness", "contrast", "saturation"] {
            number_or(adjust, key, 0.0)?;
        }
    }
    if let Some(crop) = image.get("cropRect").filter(|v| !v.is_null()) {
        object(crop, "cropRect")?;
        let left = number(&crop["left"], "crop.left")?;
        let top = number(&crop["top"], "crop.top")?;
        let right = number(&crop["right"], "crop.right")?;
        let bottom = number(&crop["bottom"], "crop.bottom")?;
        if left < 0.0 || top < 0.0 || right > 1.0 || bottom > 1.0 || right <= left || bottom <= top
        {
            return Err(invalid("cropRect must be a nonempty normalized rectangle"));
        }
    }
    if let Some(level) = image.get("posterizeLevels").filter(|v| !v.is_null()) {
        if !matches!(level.as_u64(), Some(2 | 4 | 8 | 16)) {
            return Err(invalid("posterizeLevels must be null, 2, 4, 8 or 16"));
        }
    }
    if let Some(model) = image.get("model3D").filter(|value| !value.is_null()) {
        validate_model_3d(model)?;
    }
    validate_source(&image["source"])
}

fn unique_ids<'a>(values: &'a [Value], label: &str) -> Result<HashSet<&'a str>, CoreError> {
    let mut ids = HashSet::new();
    for item in values {
        object(item, label)?;
        if !ids.insert(id(item)?) {
            return Err(invalid(format!("duplicate {label} id")));
        }
    }
    Ok(ids)
}

pub(crate) fn validate_groups(groups: &Value, images: &[Value]) -> Result<(), CoreError> {
    validate_group_records(groups)?;
    let groups = array(groups, "groups")?;
    let image_ids: HashSet<_> = images.iter().filter_map(|v| v["id"].as_str()).collect();
    for group in groups {
        for member in group["imageIds"].as_array().unwrap() {
            if !image_ids.contains(member.as_str().unwrap()) {
                return Err(invalid("group contains a missing image id"));
            }
        }
    }
    Ok(())
}

/// Validate structure immediately, then references at the transaction boundary.
pub(crate) fn validate_group_records(groups: &Value) -> Result<(), CoreError> {
    let groups = array(groups, "groups")?;
    unique_ids(groups, "group")?;
    for group in groups {
        optional_string(group, "name", false)?;
        color(group, "backgroundColor")?;
        let opacity = number_or(group, "backgroundOpacity", 0.0)?;
        if !(0.0..=1.0).contains(&opacity) {
            return Err(invalid("group opacity must be within 0..1"));
        }
        for key in ["movesAsUnit", "positionLocked"] {
            optional_bool(group, key)?;
        }
        let mut members = HashSet::new();
        for member in array(&group["imageIds"], "imageIds")? {
            let member = member
                .as_str()
                .ok_or_else(|| invalid("imageIds must contain strings"))?;
            if member.is_empty() || !members.insert(member) {
                return Err(invalid("group contains an empty or duplicate image id"));
            }
        }
    }
    Ok(())
}

pub(crate) fn validate_markup(scene: &Value) -> Result<(), CoreError> {
    let layers = array(&scene["markupLayers"], "markupLayers")?;
    let layer_ids = unique_ids(layers, "markup layer")?;
    for layer in layers {
        optional_string(layer, "name", false)?;
        for key in ["visible", "locked"] {
            optional_bool(layer, key)?;
        }
        let opacity = number_or(layer, "opacity", 1.0)?;
        if !(0.0..=1.0).contains(&opacity) {
            return Err(invalid("layer opacity must be within 0..1"));
        }
    }
    let active = scene["activeMarkupLayerId"]
        .as_str()
        .ok_or_else(|| invalid("activeMarkupLayerId must be a string"))?;
    if !layer_ids.is_empty() && !layer_ids.contains(active) {
        return Err(invalid("active markup layer does not exist"));
    }
    let mut markup_ids = HashSet::new();
    for key in ["markupStrokes", "markupTexts"] {
        for item in array(&scene[key], key)? {
            object(item, key)?;
            if !markup_ids.insert(id(item)?) {
                return Err(invalid("duplicate markup id"));
            }
            color(item, "color")?;
            optional_bool(item, "locked")?;
            optional_string(item, "sourceJson", true)?;
            if let Some(layer) = item.get("layerId") {
                if layer.as_str().is_none_or(|s| !layer_ids.contains(s)) {
                    return Err(invalid("markup layer does not exist"));
                }
            }
            let opacity = number_or(item, "opacity", 1.0)?;
            if !(0.0..=1.0).contains(&opacity) {
                return Err(invalid("markup opacity must be within 0..1"));
            }
            number_or(item, "rotation", 0.0)?;
            if key == "markupStrokes" {
                for point in array(&item["points"], "stroke points")? {
                    validate_point(point)?;
                }
                if number_or(item, "lineWidth", 4.0)? <= 0.0 {
                    return Err(invalid("lineWidth must be positive"));
                }
            } else {
                if !item["text"].is_string() {
                    return Err(invalid("markup text must be a string"));
                }
                validate_point(&item["position"])?;
                if number_or(item, "fontSize", 80.0)? <= 0.0 {
                    return Err(invalid("fontSize must be positive"));
                }
                if number_or(item, "textPadding", 0.0)? < 0.0 {
                    return Err(invalid("textPadding must be nonnegative"));
                }
                if let Some(size) = item.get("boxSize").filter(|v| !v.is_null()) {
                    validate_size(size, true)?;
                }
            }
        }
    }
    Ok(())
}

pub(crate) fn validate_metadata(scene: &Value) -> Result<(), CoreError> {
    color(scene, "backgroundColor")?;
    optional_string(scene, "name", false)?;
    for key in ["markupSourceMetadata", "markupCompatibilityWarning"] {
        optional_string(scene, key, true)?;
    }
    if let Some(bits) = scene.get("backgroundColorValue").filter(|v| !v.is_null()) {
        if bits.as_str().and_then(|s| s.parse::<u64>().ok()).is_none() {
            return Err(invalid(
                "backgroundColorValue must be a decimal u64 string or null",
            ));
        }
    }
    for key in [
        "backgroundColorIsPersisted",
        "requiresGroupFlattening",
        "globalImageLock",
    ] {
        optional_bool(scene, key)?;
    }
    optional_string(scene, "editingGroupId", true)?;
    if let Some(version) = scene.get("version") {
        if version.as_u64().is_none() {
            return Err(invalid("scene version must be an unsigned integer"));
        }
    }
    if let Some(spacing) = scene.get("defaultSpacing") {
        validate_size(spacing, false)?;
    }
    if scene
        .get("defaultAlignment")
        .is_some_and(|v| v.as_u64().is_none_or(|n| n > 8))
    {
        return Err(invalid("defaultAlignment must be an ordinal within 0..8"));
    }
    if let Some(watermark) = scene.get("watermark").filter(|v| !v.is_null()) {
        object(watermark, "watermark")?;
        reject_inline_bytes(watermark)?;
        validate_source(&watermark["source"])?;
        for key in ["name", "mimeType"] {
            optional_string(watermark, key, false)?;
        }
        for key in ["enabled", "locked"] {
            optional_bool(watermark, key)?;
        }
        let opacity = number_or(watermark, "opacity", 0.22)?;
        if !(0.0..=1.0).contains(&opacity) {
            return Err(invalid("watermark opacity must be within 0..1"));
        }
        if number_or(watermark, "scale", 0.28)? <= 0.0 {
            return Err(invalid("watermark scale must be positive"));
        }
        for key in ["rotationDegrees", "spacingX", "spacingY"] {
            number_or(watermark, key, 0.0)?;
        }
    }
    Ok(())
}

/// Fill absent legacy scene fields while retaining all unknown data verbatim.
pub fn normalize_scene(mut scene: Value) -> Result<Value, CoreError> {
    let root = scene
        .as_object_mut()
        .ok_or_else(|| invalid("scene must be an object"))?;
    let defaults = json!({
        "version":1, "name":"Scene", "backgroundColor":4294967295_u32,
        "backgroundColorValue":null, "backgroundColorIsPersisted":false,
        "images":[], "groups":[], "markupStrokes":[], "markupTexts":[],
        "markupLayers":[{"id":"markup-default-layer", "name":"标记", "visible":true, "locked":false, "opacity":1.0, "zOrder":0}],
        "activeMarkupLayerId":"markup-default-layer", "markupSourceMetadata":null,
        "markupCompatibilityWarning":null, "requiresGroupFlattening":false,
        "watermark":null, "defaultSpacing":{"width":8.0,"height":8.0}, "defaultAlignment":4
    });
    for (key, value) in defaults.as_object().unwrap() {
        root.entry(key.clone()).or_insert_with(|| value.clone());
    }
    validate_scene(&scene)?;
    Ok(scene)
}

pub fn validate_scene(scene: &Value) -> Result<(), CoreError> {
    object(scene, "scene")?;
    let images = array(&scene["images"], "images")?;
    unique_ids(images, "image")?;
    for image in images {
        validate_image(image)?;
    }
    validate_groups(&scene["groups"], images)?;
    validate_markup(scene)?;
    validate_metadata(scene)
}

/// Object overlays preserve extension fields at every nesting level.
pub(crate) fn merge_object(target: &mut Value, update: &Value) {
    if let (Some(target), Some(update)) = (target.as_object_mut(), update.as_object()) {
        for (key, value) in update {
            match target.get_mut(key) {
                Some(old) if old.is_object() && value.is_object() => merge_object(old, value),
                _ => {
                    target.insert(key.clone(), value.clone());
                }
            }
        }
    }
}
