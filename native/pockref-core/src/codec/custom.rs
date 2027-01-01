use std::fs::File;
use std::io::{Read, Seek, Write};
use std::path::Path;

use serde_json::{json, Value};

use super::binary::{Reader, Writer, MAX_ITEMS};
use super::scene::*;
use super::{markup, models, unsupported, Result, Sources};

pub(super) fn read(path: &Path, file: File, sources: &mut Sources) -> Result<Value> {
    let mut r = Reader::new(file)?;
    r.skip(4)?;
    let version = r.u32le()?;
    if !(1..=8).contains(&version) {
        return Err(unsupported("custom scene version"));
    }
    let mut scene = blank(version);
    scene["name"] = json!(r.utf8()?);
    let bits = r.u64le()?;
    scene["backgroundColor"] = json!(color_from_bits(bits)?);
    scene["backgroundColorValue"] = json!(bits.to_string());
    scene["backgroundColorIsPersisted"] = json!(true);
    let count = r.count(MAX_ITEMS)?;
    let mut images = Vec::new();
    for _ in 0..count {
        let mut image = image();
        image["id"] = json!(r.utf8()?);
        image["name"] = json!(r.utf8()?);
        image["mimeType"] = json!(r.utf8()?);
        let length = r.u32le()? as u64;
        let offset = r.position()?;
        if length == 0 {
            return Err("empty custom image source".into());
        }
        r.skip(length)?;
        image["source"] = source(path, offset, length)?;
        image["intrinsicWidth"] = json!(r.u32le()?);
        image["intrinsicHeight"] = json!(r.u32le()?);
        read_image_state(&mut r, &mut image, false)?;
        if version >= 2 {
            image["locked"] = json!(r.boolean()?);
            image["cropRect"] = read_crop(&mut r)?;
        }
        if version >= 3 {
            image["showsOriginalResolution"] = json!(r.boolean()?);
        }
        if version >= 4 {
            image["posterizeLevels"] = posterize(r.u32le()?);
        }
        image["initialCenter"] = image["center"].clone();
        image["initialDisplaySize"] = image["displaySize"].clone();
        images.push(image);
    }
    scene["images"] = json!(images);
    read_markup(&mut r, &mut scene)?;
    if r.marker(b"SET1")? {
        scene["defaultSpacing"] = size(r.f32le()?, r.f32le()?);
        let alignment = r.u32le()?;
        scene["defaultAlignment"] = json!(if alignment < 9 { alignment } else { 4 });
    }
    if version >= 5 && r.marker(b"GRP1")? {
        scene["groups"] = read_groups(&mut r, version >= 6)?;
    }
    if version >= 7 {
        let metadata: Value = serde_json::from_str(&r.utf8()?)?;
        markup::decode(&mut scene, metadata.clone(), sources)?;
        if version == 8 {
            models::read_custom(&mut r, path, &mut scene, &metadata)?;
        }
        restore_snapshot(&mut scene, &metadata, false)?;
    }
    if r.remaining()? != 0 {
        return Err(unsupported("unknown custom binary tail"));
    }
    Ok(scene)
}

pub(super) fn write(file: &mut File, scene: &Value) -> Result<()> {
    let images = sorted_images(scene);
    let models = models::Prepared::new(&images, |_, image| text(image, "id", "").to_owned())?;
    file.write_all(b"PRFA")?;
    file.u32le(if models.is_empty() { 7 } else { 8 })?;
    file.utf8(text(scene, "name", "Scene"))?;
    file.u64le(color_bits(scene, "backgroundColor")?)?;
    file.u32le(images.len() as u32)?;
    for image in images {
        file.utf8(text(image, "id", ""))?;
        file.utf8(text(image, "name", ""))?;
        file.utf8(text(image, "mimeType", "image/png"))?;
        let (_, _, length) = region(&image["source"])?;
        if length > i32::MAX as u64 {
            return Err(unsupported("custom image length exceeds Kotlin Int limit"));
        }
        file.u32le(length as u32)?;
        copy_source(&image["source"], file)?;
        file.u32le(number(image, "intrinsicWidth", 1.0) as u32)?;
        file.u32le(number(image, "intrinsicHeight", 1.0) as u32)?;
        write_image_state(file, image, false)?;
        file.boolean(flag(image, "locked", false))?;
        write_crop(file, image)?;
        file.boolean(flag(image, "showsOriginalResolution", false))?;
        file.u32le(number(image, "posterizeLevels", 0.0) as u32)?;
    }
    write_markup(file, scene)?;
    file.write_all(b"SET1")?;
    file.f32le(number(&scene["defaultSpacing"], "width", 8.0))?;
    file.f32le(number(&scene["defaultSpacing"], "height", 8.0))?;
    file.u32le(number(scene, "defaultAlignment", 4.0) as u32)?;
    write_groups(file, scene, None, true)?;
    let mut metadata = markup::metadata(scene)?;
    metadata[SNAPSHOT_KEY] = extension(scene, json!({}), json!({}), &metadata)?;
    models.write_metadata(&mut metadata);
    let metadata = markup::encoded(&metadata)?;
    file.utf8(std::str::from_utf8(&metadata).map_err(|_| "invalid metadata UTF-8")?)?;
    models.write_custom(file)
}

pub(super) fn posterize(value: u32) -> Value {
    if matches!(value, 2 | 4 | 8 | 16) {
        json!(value)
    } else {
        Value::Null
    }
}

pub(super) fn read_crop<R: Read + Seek>(r: &mut Reader<R>) -> Result<Value> {
    if !r.boolean()? {
        return Ok(Value::Null);
    }
    Ok(json!({"left":r.f32le()?,"top":r.f32le()?,"right":r.f32le()?,"bottom":r.f32le()?}))
}
pub(super) fn write_crop<W: Write>(w: &mut W, image: &Value) -> Result<()> {
    w.boolean(!image["cropRect"].is_null())?;
    if !image["cropRect"].is_null() {
        for v in crop(image)? {
            w.f32le(v)?;
        }
    }
    Ok(())
}

pub(super) fn read_image_state<R: Read + Seek>(
    r: &mut Reader<R>,
    image: &mut Value,
    with_posterize: bool,
) -> Result<()> {
    image["center"] = point(r.f32le()?, r.f32le()?);
    image["displaySize"] = size(r.f32le()?, r.f32le()?);
    image["colorAdjust"] =
        json!({"brightness":r.f32le()?,"contrast":r.f32le()?,"saturation":r.f32le()?});
    if with_posterize {
        image["posterizeLevels"] = posterize(r.u32le()?);
    }
    image["rotationDegrees"] = json!(r.f32le()?);
    image["scale"] = json!(r.f32le()?);
    image["flipX"] = json!(r.boolean()?);
    image["flipY"] = json!(r.boolean()?);
    image["zIndex"] = json!(r.i32le()?);
    Ok(())
}
pub(super) fn write_image_state<W: Write>(
    w: &mut W,
    image: &Value,
    with_posterize: bool,
) -> Result<()> {
    for (obj, keys) in [
        ("center", &["x", "y"][..]),
        ("displaySize", &["width", "height"][..]),
        ("colorAdjust", &["brightness", "contrast", "saturation"][..]),
    ] {
        for key in keys {
            w.f32le(number(&image[obj], key, 0.0))?;
        }
    }
    if with_posterize {
        w.u32le(number(image, "posterizeLevels", 0.0) as u32)?;
    }
    w.f32le(number(image, "rotationDegrees", 0.0))?;
    w.f32le(number(image, "scale", 1.0))?;
    w.boolean(flag(image, "flipX", false))?;
    w.boolean(flag(image, "flipY", false))?;
    w.i32le(number(image, "zIndex", 0.0) as i32)?;
    Ok(())
}

pub(super) fn read_markup<R: Read + Seek>(r: &mut Reader<R>, scene: &mut Value) -> Result<()> {
    if !r.marker(b"MRK1")? {
        return Ok(());
    }
    let count = r.count(MAX_ITEMS)?;
    let mut strokes = Vec::new();
    let mut points_total = 0usize;
    for index in 0..count {
        let id = r.utf8()?;
        let color = color_from_bits(r.u64le()?)?;
        let width = r.f32le()?;
        let count = r.count(2_000_000)?;
        points_total += count;
        if points_total > 2_000_000 {
            return Err("annotation point limit exceeded".into());
        }
        let mut points = Vec::new();
        for _ in 0..count {
            points.push(point(r.f32le()?, r.f32le()?));
        }
        strokes.push(json!({"id":id,"color":color,"lineWidth":width,"points":points,"kind":"pen",
            "opacity":1,"rotation":0,"locked":false,"zOrder":index,"sourceJson":null,"layerId":DEFAULT_LAYER}));
    }
    let count = r.count(MAX_ITEMS)?;
    let mut texts = Vec::new();
    for index in 0..count {
        texts.push(json!({"id":r.utf8()?,"text":r.utf8()?,"position":point(r.f32le()?,r.f32le()?),
            "color":color_from_bits(r.u64le()?)?,"fontSize":r.f32le()?,"rotation":0,"opacity":1,
            "locked":false,"zOrder":index,"boxSize":null,"sourceJson":null,"textPadding":0,"layerId":DEFAULT_LAYER}));
    }
    scene["markupStrokes"] = json!(strokes);
    scene["markupTexts"] = json!(texts);
    Ok(())
}
pub(super) fn write_markup<W: Write>(w: &mut W, scene: &Value) -> Result<()> {
    w.write_all(b"MRK1")?;
    let strokes = array(scene, "markupStrokes");
    w.u32le(strokes.len() as u32)?;
    for stroke in strokes {
        w.utf8(text(stroke, "id", ""))?;
        w.u64le((argb(&stroke["color"], 0xffe53935) as u64) << 32)?;
        w.f32le(number(stroke, "lineWidth", 4.0))?;
        let points = array(stroke, "points");
        w.u32le(points.len() as u32)?;
        for point in points {
            w.f32le(number(point, "x", 0.0))?;
            w.f32le(number(point, "y", 0.0))?;
        }
    }
    let texts = array(scene, "markupTexts");
    w.u32le(texts.len() as u32)?;
    for note in texts {
        w.utf8(text(note, "id", ""))?;
        w.utf8(text(note, "text", ""))?;
        w.f32le(number(&note["position"], "x", 0.0))?;
        w.f32le(number(&note["position"], "y", 0.0))?;
        w.u64le((argb(&note["color"], 0xffe53935) as u64) << 32)?;
        w.f32le(number(note, "fontSize", 80.0))?;
    }
    Ok(())
}

pub(super) fn read_groups<R: Read + Seek>(r: &mut Reader<R>, moves: bool) -> Result<Value> {
    let count = r.count(10_000)?;
    let mut groups = Vec::new();
    for _ in 0..count {
        let id = r.utf8()?;
        let name = r.utf8()?;
        let count = r.count(10_000)?;
        if count == 0 {
            return Err("empty binary group".into());
        }
        let members = (0..count).map(|_| r.utf8()).collect::<Result<Vec<_>>>()?;
        let color = color_from_bits(r.u64le()?)?;
        let opacity = r.f32le()?.clamp(0.0, 1.0);
        let locked = r.boolean()?;
        let moves = if moves { r.boolean()? } else { true };
        groups.push(
            json!({"id":id,"name":name,"imageIds":members,"backgroundColor":color,
            "backgroundOpacity":opacity,"positionLocked":locked,"movesAsUnit":moves}),
        );
    }
    Ok(json!(groups))
}
pub(super) fn write_groups<W: Write>(
    w: &mut W,
    scene: &Value,
    id_map: Option<&Value>,
    moves: bool,
) -> Result<()> {
    w.write_all(b"GRP1")?;
    let groups: Vec<_> = array(scene, "groups")
        .iter()
        .filter(|g| !array(g, "imageIds").is_empty())
        .collect();
    w.u32le(groups.len() as u32)?;
    for group in groups {
        w.utf8(text(group, "id", ""))?;
        w.utf8(text(group, "name", "组"))?;
        let members = array(group, "imageIds");
        w.u32le(members.len() as u32)?;
        for id in members {
            let id = id.as_str().ok_or("invalid group image ID")?;
            w.utf8(id_map.and_then(|map| map[id].as_str()).unwrap_or(id))?;
        }
        w.u64le((argb(&group["backgroundColor"], 0xff000000) as u64) << 32)?;
        w.f32le(number(group, "backgroundOpacity", 0.0).clamp(0.0, 1.0))?;
        w.boolean(flag(group, "positionLocked", false))?;
        if moves {
            w.boolean(flag(group, "movesAsUnit", true))?;
        }
    }
    Ok(())
}
