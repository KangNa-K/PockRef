use std::collections::HashSet;

use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};

use super::binary::MAX_METADATA;
use super::scene::*;
use super::{unsupported, Result, Sources};

const SUPPORTED: &[&str] = &[
    "pen",
    "highlighter",
    "line",
    "arrow",
    "rectangle",
    "ellipse",
    "polygon",
    "text",
];

pub(super) fn metadata(scene: &Value) -> Result<Value> {
    validate(scene)?;
    let mut root = match scene.get("markupSourceMetadata").filter(|v| !v.is_null()) {
        Some(Value::String(s)) => serde_json::from_str::<Value>(s)?,
        Some(_) => return Err("markupSourceMetadata must be a nullable JSON string".into()),
        None => json!({}),
    };
    if !root.is_object() {
        return Err("markup source metadata must contain an object".into());
    }
    check_supported(&root)?;
    let mut document = root
        .get("annotationDocument")
        .filter(|v| v.is_object())
        .cloned()
        .unwrap_or(json!({}));
    let mut items = Vec::new();
    for stroke in array(scene, "markupStrokes") {
        let mut item = original_item(stroke)?;
        common(&mut item, stroke, text(stroke, "kind", "pen"));
        let points = array(stroke, "points");
        item["points"] = json!(points.iter().map(to_pair).collect::<Vec<_>>());
        item["lineWidth"] = json!(number(stroke, "lineWidth", 4.0));
        if matches!(text(stroke, "kind", "pen"), "rectangle" | "ellipse") && !points.is_empty() {
            let a = xy(&points[0])?;
            let b = xy(points.last().unwrap())?;
            item["bounds"] = json!([
                [a.0.min(b.0), a.1.min(b.1)],
                [(b.0 - a.0).abs(), (b.1 - a.1).abs()]
            ]);
        }
        items.push(item);
    }
    for text_item in array(scene, "markupTexts") {
        let mut item = original_item(text_item)?;
        common(&mut item, text_item, "text");
        let font = number(text_item, "fontSize", 80.0);
        let body = text(text_item, "text", "");
        let width = number(
            &text_item["boxSize"],
            "width",
            body.lines().map(|s| s.chars().count()).max().unwrap_or(1) as f64 * font,
        );
        let height = number(
            &text_item["boxSize"],
            "height",
            body.lines().count().max(1) as f64 * font * 1.2,
        );
        let x = number(&text_item["position"], "x", 0.0) - width / 2.0;
        let y = number(&text_item["position"], "y", 0.0) - height / 2.0;
        item["points"] = json!([[x, y], [x + width, y + height]]);
        item["bounds"] = json!([[x, y], [width, height]]);
        item["text"] = json!(body);
        item["textFontSize"] = json!(font);
        item["textPadding"] = json!(number(text_item, "textPadding", 0.0));
        item["lineWidth"] = json!(0);
        items.push(item);
    }
    items.sort_by(|a, b| number(a, "zOrder", 0.0).total_cmp(&number(b, "zOrder", 0.0)));
    document["schemaVersion"] = json!(2);
    document["nativeArchivesAreStale"] = json!(true);
    document["items"] = json!(items);
    let layers = array(scene, "markupLayers");
    document["layers"] = if layers.is_empty() {
        json!([layer()])
    } else {
        json!(layers)
    };
    document["activeLayerId"] = json!(text(scene, "activeMarkupLayerId", DEFAULT_LAYER));
    root["annotationDocument"] = document;
    if let Some(watermark) = scene.get("watermark").filter(|v| !v.is_null()) {
        let mut saved = watermark.clone();
        let bytes = source_bytes(&watermark["source"], 24 * 1024 * 1024)?;
        saved.as_object_mut().unwrap().remove("source");
        saved["imageBase64"] = json!(STANDARD.encode(bytes));
        root["watermark"] = saved;
    } else {
        root.as_object_mut().unwrap().remove("watermark");
    }
    Ok(root)
}

pub(super) fn validate(scene: &Value) -> Result<()> {
    validate_layers(scene.get("markupLayers"))?;
    let mut ids = HashSet::new();
    let mut point_count = 0usize;
    for key in ["markupStrokes", "markupTexts"] {
        for item in array(scene, key) {
            let id = text(item, "id", "");
            if !item.is_object() || id.trim().is_empty() || id.len() > 1024 || !ids.insert(id) {
                return Err("invalid or duplicate annotation ID".into());
            }
            if item
                .get("color")
                .is_some_and(|color| color.as_u64().is_none_or(|color| color > u32::MAX as u64))
            {
                return Err("annotation colors must be unsigned ARGB u32".into());
            }
            if key == "markupStrokes" {
                let kind = text(item, "kind", "pen");
                if !SUPPORTED.contains(&kind) || kind == "text" {
                    return Err(unsupported("stroke kind"));
                }
                let points = item["points"]
                    .as_array()
                    .ok_or("stroke points must be an array")?;
                point_count = point_count
                    .checked_add(points.len())
                    .ok_or("annotation point count overflow")?;
                if point_count > 2_000_000 {
                    return Err("annotation point limit exceeded".into());
                }
                for point in points {
                    xy(point)?;
                }
                if !(0.01..=10000.0).contains(&number(item, "lineWidth", 4.0)) {
                    return Err("invalid annotation line width".into());
                }
            } else {
                xy(&item["position"])?;
                if !(0.01..=10000.0).contains(&number(item, "fontSize", 80.0))
                    || text(item, "text", "").len() > 1_000_000
                {
                    return Err("invalid annotation text size".into());
                }
                if let Some(size) = item.get("boxSize").filter(|v| !v.is_null()) {
                    if !size.is_object()
                        || number(size, "width", -1.0) < 0.0
                        || number(size, "height", -1.0) < 0.0
                    {
                        return Err("invalid annotation text box".into());
                    }
                }
            }
        }
    }
    Ok(())
}

fn original_item(value: &Value) -> Result<Value> {
    let item = match value.get("sourceJson").and_then(Value::as_str) {
        Some(source) => serde_json::from_str(source)?,
        None => json!({}),
    };
    if !item.is_object() {
        return Err("sourceJson must encode an object".into());
    }
    Ok(item)
}

fn common(item: &mut Value, source: &Value, kind: &str) {
    for key in ["id", "locked", "layerId"] {
        item[key] = source.get(key).cloned().unwrap_or(match key {
            "locked" => json!(false),
            "layerId" => json!(DEFAULT_LAYER),
            _ => json!(""),
        });
    }
    item["kind"] = json!(kind);
    item["color"] = rgba(argb(&source["color"], 0xffe53935));
    item["opacity"] = json!(number(source, "opacity", 1.0).clamp(0.0, 1.0));
    item["rotation"] = json!(number(source, "rotation", 0.0));
    item["zOrder"] = json!(number(source, "zOrder", 0.0) as i32);
}

fn check_supported(root: &Value) -> Result<()> {
    if !root.is_object() {
        return Err("shared metadata must be an object".into());
    }
    let doc = &root["annotationDocument"];
    if !doc.is_null() && !doc.is_object() {
        return Err("annotationDocument must be an object".into());
    }
    if !doc.is_null()
        && doc
            .get("schemaVersion")
            .is_some_and(|v| v.as_u64().is_none_or(|v| !(1..=2).contains(&v)))
    {
        return Err(unsupported("annotation document schema version"));
    }
    if !doc.is_null() {
        let items = doc["items"]
            .as_array()
            .ok_or("annotation items must be an array")?;
        if items.len() > 100_000 {
            return Err("annotation item limit exceeded".into());
        }
        for item in items {
            if !item.is_object() || !item["points"].is_array() {
                return Err("invalid annotation item or points".into());
            }
        }
        validate_layers(doc.get("layers"))?;
    }
    if root
        .get("watermark")
        .is_some_and(|v| !v.is_null() && !v.is_object())
    {
        return Err("watermark metadata must be an object".into());
    }
    if let Some(ids) = root.get("sharedMarkupNativeItemIDs") {
        let ids = ids
            .as_array()
            .ok_or("native annotation IDs must be an array")?;
        let mut seen = HashSet::new();
        if ids
            .iter()
            .any(|id| id.as_i64().is_none_or(|id| id < 0 || !seen.insert(id)))
        {
            return Err("invalid or duplicate native annotation ID".into());
        }
    }
    for (archive, converted) in [
        ("markupLayer", "includesPencilKitContent"),
        ("paperKitMarkup", "includesPaperKitContent"),
    ] {
        if !root[archive].is_null()
            && !flag(doc, "nativeArchivesAreStale", false)
            && !flag(doc, converted, false)
        {
            return Err(unsupported(
                "unconverted platform-native annotation archive",
            ));
        }
    }
    for item in array(doc, "items") {
        if !SUPPORTED.contains(&text(item, "kind", "")) {
            return Err(unsupported("annotation kind"));
        }
    }
    Ok(())
}

fn validate_layers(layers: Option<&Value>) -> Result<()> {
    let Some(layers) = layers else {
        return Ok(());
    };
    let layers = layers
        .as_array()
        .ok_or("annotation layers must be an array")?;
    let mut seen = HashSet::new();
    for layer in layers {
        let id = text(layer, "id", "");
        if !layer.is_object() || id.trim().is_empty() || id.len() > 1024 || !seen.insert(id) {
            return Err("invalid or duplicate annotation layer ID".into());
        }
    }
    Ok(())
}

pub(super) fn decode(scene: &mut Value, mut root: Value, sources: &mut Sources) -> Result<()> {
    check_supported(&root)?;
    if let Some(doc) = root.get("annotationDocument").filter(|v| v.is_object()) {
        if doc["items"]
            .as_array()
            .is_none_or(|items| items.len() > 100_000)
        {
            return Err("invalid annotation items or item count limit exceeded".into());
        }
        let mut layers = array(doc, "layers").to_vec();
        if layers.is_empty() {
            layers.push(layer());
        }
        let mut layer_ids = HashSet::new();
        layers.retain(|l| layer_ids.insert(text(l, "id", DEFAULT_LAYER).to_owned()));
        let fallback = text(&layers[0], "id", DEFAULT_LAYER).to_owned();
        let active = text(doc, "activeLayerId", &fallback);
        scene["activeMarkupLayerId"] = json!(if layer_ids.contains(active) {
            active
        } else {
            &fallback
        });
        scene["markupLayers"] = json!(layers);
        let mut strokes = Vec::new();
        let mut texts = Vec::new();
        let mut ids = HashSet::new();
        let mut count = 0usize;
        for (index, item) in array(doc, "items").iter().enumerate() {
            let id = text(item, "id", "");
            if id.trim().is_empty() || id.len() > 1024 || !ids.insert(id) {
                return Err("invalid or duplicate annotation ID".into());
            }
            let kind = text(item, "kind", "");
            let mut points: Vec<_> = array(item, "points")
                .iter()
                .map(from_pair)
                .collect::<Result<_>>()?;
            count = count
                .checked_add(points.len())
                .ok_or("annotation point count overflow")?;
            if count > 2_000_000 {
                return Err("annotation point limit exceeded".into());
            }
            if matches!(kind, "rectangle" | "ellipse") && item["bounds"].is_array() {
                let (x, y, w, h) = bounds(&item["bounds"])?;
                points = vec![point(x, y), point(x + w, y + h)];
            }
            let layer_id = text(item, "layerId", &fallback);
            let mut common = json!({"id":id,"color":from_rgba(&item["color"],0xffe53935),
                "opacity":number(item,"opacity",1.0).clamp(0.0,1.0),"rotation":number(item,"rotation",0.0),
                "locked":flag(item,"locked",false),"zOrder":number(item,"zOrder",index as f64) as i32,
                "layerId":if layer_ids.contains(layer_id) {layer_id} else {&fallback},"sourceJson":item.to_string()});
            if kind == "text" {
                let (x, y, w, h) = if item["bounds"].is_array() {
                    bounds(&item["bounds"])?
                } else {
                    let (x, y) = points.first().map(xy).transpose()?.unwrap_or((0.0, 0.0));
                    (x, y, 0.0, 0.0)
                };
                let font = number(item, "textFontSize", if h > 0.0 { h / 2.0 } else { 24.0 });
                if !(0.01..=10000.0).contains(&font) || text(item, "text", "").len() > 1_000_000 {
                    return Err("invalid annotation text size".into());
                }
                common["text"] = json!(text(item, "text", ""));
                common["position"] = point(x + w / 2.0, y + h / 2.0);
                common["fontSize"] = json!(font);
                common["boxSize"] = if item["bounds"].is_array() {
                    size(w, h)
                } else {
                    Value::Null
                };
                common["textPadding"] = json!(number(item, "textPadding", 0.0).max(0.0));
                texts.push(common);
            } else {
                let width = number(item, "lineWidth", 4.0);
                if !(0.01..=10000.0).contains(&width) {
                    return Err("invalid annotation line width".into());
                }
                common["kind"] = json!(kind);
                common["lineWidth"] = json!(width);
                common["points"] = json!(points);
                strokes.push(common);
            }
        }
        scene["markupStrokes"] = json!(strokes);
        scene["markupTexts"] = json!(texts);
    }
    if let Some(watermark) = root.get_mut("watermark").filter(|v| v.is_object()) {
        if let Some(encoded) = watermark.get("imageBase64").and_then(Value::as_str) {
            if encoded.len() > 33_554_432 {
                return Err("watermark exceeds attachment limit".into());
            }
            let filtered: Vec<_> = encoded
                .bytes()
                .filter(|c| !c.is_ascii_whitespace())
                .collect();
            let bytes = STANDARD
                .decode(filtered)
                .map_err(|_| "invalid watermark base64")?;
            if bytes.is_empty() || bytes.len() > 24 * 1024 * 1024 {
                return Err("invalid watermark attachment length".into());
            }
            watermark.as_object_mut().unwrap().remove("imageBase64");
            watermark["source"] = sources.bytes(&bytes)?;
        }
        if !watermark["source"].is_null() {
            scene["watermark"] = watermark.clone();
        }
    }
    // Source metadata keeps unknown keys but refers to the extracted watermark.
    scene["markupSourceMetadata"] = json!(root.to_string());
    Ok(())
}

pub(super) fn encoded(metadata: &Value) -> Result<Vec<u8>> {
    let bytes = serde_json::to_vec(metadata)?;
    if bytes.len() > MAX_METADATA {
        return Err("PUR metadata exceeds 32 MiB".into());
    }
    Ok(bytes)
}

fn xy(value: &Value) -> Result<(f64, f64)> {
    let x = value
        .get("x")
        .and_then(Value::as_f64)
        .ok_or("invalid point.x")?;
    let y = value
        .get("y")
        .and_then(Value::as_f64)
        .ok_or("invalid point.y")?;
    if x.abs() > 10_000_000.0 || y.abs() > 10_000_000.0 {
        return Err("annotation coordinate limit exceeded".into());
    }
    Ok((x, y))
}
fn to_pair(value: &Value) -> Value {
    json!([number(value, "x", 0.0), number(value, "y", 0.0)])
}
fn from_pair(value: &Value) -> Result<Value> {
    let x = value
        .get(0)
        .and_then(Value::as_f64)
        .ok_or("invalid annotation point")?;
    let y = value
        .get(1)
        .and_then(Value::as_f64)
        .ok_or("invalid annotation point")?;
    let p = point(x, y);
    xy(&p)?;
    Ok(p)
}
fn bounds(value: &Value) -> Result<(f64, f64, f64, f64)> {
    let origin = from_pair(&value[0])?;
    let size = from_pair(&value[1])?;
    let (x, y) = xy(&origin)?;
    let (w, h) = xy(&size)?;
    if w < 0.0 || h < 0.0 {
        return Err("negative annotation bounds".into());
    }
    Ok((x, y, w, h))
}

pub(super) fn polylines(stroke: &Value) -> Result<Vec<Vec<(f64, f64)>>> {
    let mut points = array(stroke, "points")
        .iter()
        .map(xy)
        .collect::<Result<Vec<_>>>()?;
    let kind = text(stroke, "kind", "pen");
    if !SUPPORTED.contains(&kind) || kind == "text" {
        return Err(unsupported("stroke kind"));
    }
    if points.is_empty() {
        return Ok(Vec::new());
    }
    if points.len() == 1 {
        points.push(points[0]);
    }
    let a = points[0];
    let b = *points.last().unwrap();
    let center = (
        (points.iter().map(|p| p.0).fold(f64::INFINITY, f64::min)
            + points.iter().map(|p| p.0).fold(f64::NEG_INFINITY, f64::max))
            / 2.0,
        (points.iter().map(|p| p.1).fold(f64::INFINITY, f64::min)
            + points.iter().map(|p| p.1).fold(f64::NEG_INFINITY, f64::max))
            / 2.0,
    );
    let mut paths = match kind {
        "rectangle" if points.len() < 5 => vec![vec![a, (b.0, a.1), b, (a.0, b.1), a]],
        "ellipse" if points.len() < 8 => vec![(0..=96)
            .map(|i| {
                let angle = i as f64 * 2.0 * std::f64::consts::PI / 96.0;
                (
                    center.0 + (b.0 - a.0).abs() / 2.0 * angle.cos(),
                    center.1 + (b.1 - a.1).abs() / 2.0 * angle.sin(),
                )
            })
            .collect()],
        "line" => vec![vec![a, b]],
        "arrow" => {
            let length = (b.0 - a.0).hypot(b.1 - a.1);
            if length < 0.001 {
                vec![vec![a, b]]
            } else {
                let unit = ((b.0 - a.0) / length, (b.1 - a.1) / length);
                let head = (number(stroke, "lineWidth", 4.0) * 4.0)
                    .max(length * 0.12)
                    .min(length * 0.4);
                vec![
                    vec![a, b],
                    vec![
                        (
                            b.0 - unit.0 * head - unit.1 * head * 0.5,
                            b.1 - unit.1 * head + unit.0 * head * 0.5,
                        ),
                        b,
                        (
                            b.0 - unit.0 * head + unit.1 * head * 0.5,
                            b.1 - unit.1 * head - unit.0 * head * 0.5,
                        ),
                    ],
                ]
            }
        }
        _ => vec![points],
    };
    let angle = number(stroke, "rotation", 0.0);
    let (sin, cos) = angle.sin_cos();
    for p in paths.iter_mut().flatten() {
        let x = p.0 - center.0;
        let y = p.1 - center.1;
        *p = (center.0 + x * cos - y * sin, center.1 + x * sin + y * cos);
    }
    Ok(paths)
}
