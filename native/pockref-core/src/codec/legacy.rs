use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;

use serde_json::{json, Value};

use super::binary::{Reader, Writer, MAX_METADATA};
use super::scene::*;
use super::{custom, markup, unsupported, Result, Sources};

const IOS_METADATA: &[u8] = b"POCKREF_META_V1";

pub(super) fn read(path: &Path, mut r: Reader<File>, sources: &mut Sources) -> Result<Value> {
    let version_end = r.position()?;
    let count = r.u16be()? as usize;
    r.skip(2)?;
    let index = r.u64be()?;
    if index < 224 || index > r.length {
        return Err("invalid legacy image index".into());
    }
    let mut scene = blank(1);
    let mut index_end = r.length;
    if r.length >= 12 {
        r.seek(r.length - 12)?;
        if r.marker(b"PRBG")? {
            let bits = r.u64be()?;
            scene["backgroundColor"] = json!(color_from_bits(bits)?);
            scene["backgroundColorValue"] = json!(bits.to_string());
            scene["backgroundColorIsPersisted"] = json!(true);
            index_end -= 12;
        }
    }
    if index > index_end {
        return Err("legacy index overlaps background trailer".into());
    }
    let entry_size = if count == 0 {
        if index != index_end {
            return Err(unsupported("unknown legacy trailing records"));
        }
        20
    } else if index_end - index == count as u64 * 20 {
        20
    } else if index_end - index == count as u64 * 12 {
        12
    } else {
        return Err(unsupported("legacy index shape"));
    };
    if version_end > 104 {
        return Err("invalid legacy header".into());
    }
    r.seek(index)?;
    let mut entries = Vec::new();
    for _ in 0..count {
        let id = r.u32be()?;
        let (start, end) = if entry_size == 20 {
            (r.u64be()?, r.u64be()?)
        } else {
            (r.u32be()? as u64, r.u32be()? as u64)
        };
        if start < 224 || end <= start || end > index {
            return Err("invalid legacy image region".into());
        }
        entries.push((id, start, end));
    }
    let mut images = Vec::new();
    for (id, start, end) in &entries {
        let mut image = image();
        let (width, height, mime) = probe(&mut r, *start, *end)?;
        image["id"] = json!(id.to_string());
        image["name"] = json!(format!("image_{id}"));
        image["mimeType"] = json!(mime);
        image["intrinsicWidth"] = json!(width);
        image["intrinsicHeight"] = json!(height);
        image["displaySize"] = size(width as f64, height as f64);
        image["source"] = source(path, *start, end - start)?;
        images.push(image);
    }
    let tail_start = entries.iter().map(|e| e.2).max().unwrap_or(224);
    if index - tail_start > MAX_METADATA as u64 {
        return Err("legacy metadata exceeds 32 MiB".into());
    }
    r.seek(tail_start)?;
    if entry_size == 20 {
        for _ in 0..count {
            let start = r.position()?;
            let end = r.u64be()?;
            if end <= start || end > index {
                return Err("invalid legacy transform end".into());
            }
            let kind = r.utf16()?;
            if kind != "GraphicsImageItem" {
                return Err(unsupported("legacy native item type"));
            }
            let source_name = r.utf16()?;
            let name = r.utf16()?;
            r.skip(8)?;
            let matrix = read_matrix(&mut r)?;
            let x = r.f64be()?;
            let y = r.f64be()?;
            r.skip(8)?;
            let id = r.u32be()?.to_string();
            let z = r.f64be()?;
            let before_crop = read_matrix(&mut r)?;
            let crop_x = r.f64be()?;
            let crop_y = r.f64be()?;
            let crop_scale = r.f64be()?;
            let point_count = r.u32be()? as usize;
            if point_count > 100_000 {
                return Err("legacy path point limit exceeded".into());
            }
            let mut points = Vec::new();
            for _ in 0..point_count {
                let kind = r.u32be()?;
                if kind > 1 {
                    return Err(unsupported("legacy curved crop mask"));
                }
                points.push((r.f64be()?, r.f64be()?));
            }
            if let Some(image) = images.iter_mut().find(|i| text(i, "id", "") == id) {
                let width = number(image, "intrinsicWidth", 1.0);
                let height = number(image, "intrinsicHeight", 1.0);
                image["name"] = json!(if name.is_empty() { &source_name } else { &name });
                image["center"] = point(x, y);
                image["displaySize"] = size(
                    matrix[0].hypot(matrix[2]) * width,
                    matrix[1].hypot(matrix[3]) * height,
                );
                image["rotationDegrees"] = json!(matrix[2].atan2(matrix[0]).to_degrees());
                image["flipX"] = json!(false);
                image["flipY"] = json!(matrix[0] * matrix[3] - matrix[1] * matrix[2] < 0.0);
                image["zIndex"] = json!(z as i32);
                if before_crop != [1.0, 0.0, 0.0, 1.0]
                    || (crop_scale - 1.0).abs() > 1e-8
                    || (crop_x + width / 2.0).abs() > 1e-6
                    || (crop_y + height / 2.0).abs() > 1e-6
                    || !is_full_rectangle(&points, width, height)
                {
                    return Err(unsupported(
                        "legacy native crop transform requires platform codec",
                    ));
                }
                if r.position()? + 28 <= end && r.marker(b"PRCA")? {
                    image["colorAdjust"] = json!({"brightness":r.f64be()?,"contrast":r.f64be()?,"saturation":r.f64be()?});
                }
            }
            if r.position()? > end {
                return Err("legacy transform crosses its boundary".into());
            }
            r.seek(end)?;
        }
    } else if count > 0 {
        // The indexed raster path cannot safely represent unparsed desktop item
        // records, such as native notes and per-image masks.
        return Err(unsupported(
            "12-byte legacy desktop item records require platform codec",
        ));
    }
    for image in &mut images {
        image["initialCenter"] = image["center"].clone();
        image["initialDisplaySize"] = image["displaySize"].clone();
    }
    scene["images"] = json!(images);
    let mut metadata = None;
    if r.position()? < index {
        let folder = r.utf16()?;
        scene["name"] = json!(folder);
        if r.position()? + 4 <= index && !r.marker(IOS_METADATA)? {
            let length = r.u32be()? as u64;
            let end = r
                .position()?
                .checked_add(length)
                .ok_or("metadata overflow")?;
            if length < 20 || end > index {
                return Err(unsupported("legacy scene extension"));
            }
            scene["defaultSpacing"] = size(r.f64be()?, r.f64be()?);
            let alignment = r.u32be()?;
            scene["defaultAlignment"] = json!(if alignment < 9 { alignment } else { 4 });
            custom::read_markup(&mut r, &mut scene)?;
            if r.marker(b"HD01")? {
                let count = r.u32be()? as usize;
                if count > 100_000 {
                    return Err("HD image count exceeds limit".into());
                }
                for index in 0..count {
                    let enabled = r.boolean()?;
                    if let Some(image) = scene["images"].get_mut(index) {
                        image["showsOriginalResolution"] = json!(enabled);
                    }
                }
            }
            if r.marker(b"IMS1")? {
                let count = r.u32be()? as usize;
                if count > 100_000 {
                    return Err("legacy image state count exceeds limit".into());
                }
                for _ in 0..count {
                    let index = r.u32le()? as usize;
                    let image = scene["images"]
                        .get_mut(index)
                        .ok_or("legacy image state index out of range")?;
                    custom::read_image_state(&mut r, image, true)?;
                    image["locked"] = json!(r.boolean()?);
                    image["cropRect"] = custom::read_crop(&mut r)?;
                    image["showsOriginalResolution"] = json!(r.boolean()?);
                }
            }
            if r.marker(b"GRP1")? {
                scene["groups"] = custom::read_groups(&mut r, false)?;
            }
            if r.position()? != end {
                return Err(unsupported("unknown legacy scene extension tail"));
            }
            if r.position()? < index {
                if !r.marker(IOS_METADATA)? {
                    return Err(unsupported("unknown legacy metadata"));
                }
                metadata = Some(read_metadata(&mut r, index)?);
            }
        } else {
            metadata = Some(read_metadata(&mut r, index)?);
        }
    }
    if r.position()? != index {
        return Err("legacy scene metadata crosses index boundary".into());
    }
    if let Some(metadata) = metadata {
        if let Some(name) = metadata.get("displayName") {
            scene["name"] = name.clone();
        }
        if metadata["backgroundColor"].is_object() {
            scene["backgroundColor"] = json!(from_rgba(&metadata["backgroundColor"], 0xff111111));
            scene["backgroundColorIsPersisted"] = json!(true);
        }
        markup::decode(&mut scene, metadata.clone(), sources)?;
        restore_snapshot(&mut scene, &metadata, false)?;
    }
    Ok(scene)
}

fn read_metadata(r: &mut Reader<File>, limit: u64) -> Result<Value> {
    let count = r.u32be()? as usize;
    if r.position()?
        .checked_add(count as u64)
        .is_none_or(|end| end > limit)
    {
        return Err("truncated legacy shared metadata".into());
    }
    let metadata = serde_json::from_slice(&r.bytes(count)?)?;
    Ok(metadata)
}

pub(super) fn write(file: &mut File, scene: &Value) -> Result<()> {
    if array(scene, "images")
        .iter()
        .any(|image| !image["model3D"].is_null())
    {
        return Err(unsupported("legacy PUR cannot store GLB resources"));
    }
    // Legacy has no editable native vector item representation. The Kotlin path
    // renders a desktop overlay, which requires Android graphics/font services.
    if !array(scene, "markupStrokes").is_empty() || !array(scene, "markupTexts").is_empty() {
        return Err(unsupported(
            "legacy desktop annotation overlay requires platform rasterizer",
        ));
    }
    let images = sorted_images(scene);
    if images.len() > u16::MAX as usize {
        return Err("legacy image count exceeds u16".into());
    }
    for image in &images {
        let (format, _) = image_format(&source_prefix(&image["source"])?)?;
        if format == "webp" {
            return Err(unsupported(
                "legacy desktop WebP requires platform PNG conversion",
            ));
        }
        if !image["cropRect"].is_null() {
            return Err(unsupported(
                "legacy desktop crop requires platform renderer",
            ));
        }
    }
    file.write_all(&[0; 224])?;
    let mut records = Vec::new();
    for (index, image) in images.iter().enumerate() {
        let start = file.stream_position()?;
        copy_source(&image["source"], file)?;
        records.push((index as u32, start, file.stream_position()?));
    }
    for (index, image) in images.iter().enumerate() {
        write_transform(file, image, index as u32)?;
    }
    file.utf16(text(scene, "name", ""))?;
    let mut payload = Vec::new();
    payload.f64be(number(&scene["defaultSpacing"], "width", 8.0))?;
    payload.f64be(number(&scene["defaultSpacing"], "height", 8.0))?;
    payload.u32be(number(scene, "defaultAlignment", 4.0) as u32)?;
    custom::write_markup(&mut payload, scene)?;
    payload.write_all(b"HD01")?;
    payload.u32be(images.len() as u32)?;
    for image in &images {
        payload.boolean(flag(image, "showsOriginalResolution", false))?;
    }
    payload.write_all(b"IMS1")?;
    payload.u32be(images.len() as u32)?;
    let mut forward = json!({});
    let mut reverse = json!({});
    for (index, image) in images.iter().enumerate() {
        payload.u32le(index as u32)?;
        custom::write_image_state(&mut payload, image, true)?;
        payload.boolean(flag(image, "locked", false))?;
        custom::write_crop(&mut payload, image)?;
        payload.boolean(flag(image, "showsOriginalResolution", false))?;
        forward[text(image, "id", "")] = json!(index.to_string());
        reverse[index.to_string()] = json!(text(image, "id", ""));
    }
    custom::write_groups(&mut payload, scene, Some(&forward), false)?;
    file.u32be(payload.len() as u32)?;
    file.write_all(&payload)?;
    let mut metadata = markup::metadata(scene)?;
    super::models::clear_metadata(&mut metadata);
    metadata["displayName"] = json!(text(scene, "name", ""));
    let mut background = rgba(argb(&scene["backgroundColor"], 0xff111111));
    merge_missing(&mut background, &metadata["backgroundColor"]);
    metadata["backgroundColor"] = background;
    metadata[SNAPSHOT_KEY] = extension(scene, reverse, json!({}), &metadata)?;
    metadata[SNAPSHOT_KEY]["legacyGroupFlags"] = json!(true);
    let metadata = markup::encoded(&metadata)?;
    file.write_all(IOS_METADATA)?;
    file.u32be(metadata.len() as u32)?;
    file.write_all(&metadata)?;
    let index_offset = file.stream_position()?;
    for (id, start, end) in records {
        file.u32be(id)?;
        file.u64be(start)?;
        file.u64be(end)?;
    }
    file.write_all(b"PRBG")?;
    file.u64be(color_bits(scene, "backgroundColor")?)?;
    file.seek(SeekFrom::Start(0))?;
    file.utf16("1.10")?;
    file.u16be(images.len() as u16)?;
    file.u16be(images.len() as u16)?;
    file.u64be(index_offset)?;
    file.u32be(12)?;
    file.seek(SeekFrom::Start(40))?;
    file.u32be(64)?;
    file.seek(SeekFrom::Start(108))?;
    file.u32be(images.len() as u32)?;
    let bounds = canvas_bounds(&images);
    for value in bounds {
        file.f64be(value)?;
    }
    file.f64be(1.0)?;
    file.seek(SeekFrom::Start(176))?;
    file.f64be(1.0)?;
    file.seek(SeekFrom::Start(208))?;
    file.f64be(1.0)?;
    let length = file.metadata()?.len();
    let checksum = md5_region(file, 108, length - 108)?;
    file.seek(SeekFrom::Start(44))?;
    for unit in checksum.encode_utf16() {
        file.u16be(unit)?;
    }
    Ok(())
}

fn read_matrix<R: Read + Seek>(r: &mut Reader<R>) -> Result<[f64; 4]> {
    let a = r.f64be()?;
    let b = r.f64be()?;
    r.skip(8)?;
    let c = r.f64be()?;
    let d = r.f64be()?;
    r.skip(8)?;
    Ok([a, b, c, d])
}
fn write_matrix<W: Write>(w: &mut W, m: [f64; 4]) -> Result<()> {
    for value in [m[0], m[1], 0.0, m[2], m[3], 0.0] {
        w.f64be(value)?;
    }
    Ok(())
}
fn write_transform(file: &mut File, image: &Value, id: u32) -> Result<()> {
    let start = file.stream_position()?;
    file.u64be(0)?;
    file.utf16("GraphicsImageItem")?;
    file.utf16(text(image, "name", ""))?;
    file.utf16(text(image, "name", ""))?;
    file.f64be(1.0)?;
    let width = number(image, "intrinsicWidth", 1.0);
    let height = number(image, "intrinsicHeight", 1.0);
    let sx = number(&image["displaySize"], "width", width) * number(image, "scale", 1.0) / width
        * if flag(image, "flipX", false) {
            -1.0
        } else {
            1.0
        };
    let sy = number(&image["displaySize"], "height", height) * number(image, "scale", 1.0) / height
        * if flag(image, "flipY", false) {
            -1.0
        } else {
            1.0
        };
    let (sin, cos) = number(image, "rotationDegrees", 0.0).to_radians().sin_cos();
    write_matrix(file, [sx * cos, -sy * sin, sx * sin, sy * cos])?;
    file.f64be(number(&image["center"], "x", 0.0))?;
    file.f64be(number(&image["center"], "y", 0.0))?;
    file.f64be(1.0)?;
    file.u32be(id)?;
    file.f64be(number(image, "zIndex", 0.0))?;
    write_matrix(file, [1.0, 0.0, 0.0, 1.0])?;
    file.f64be(-width / 2.0)?;
    file.f64be(-height / 2.0)?;
    file.f64be(1.0)?;
    file.u32be(5)?;
    for (i, (x, y)) in rectangle(width, height).iter().enumerate() {
        file.u32be(if i == 0 { 0 } else { 1 })?;
        file.f64be(*x)?;
        file.f64be(*y)?;
    }
    // PRCA inside a native record causes desktop PureRef 2.1.x to reject
    // the file. Color adjustments live in the scene metadata block instead.
    file.f64be(0.0)?;
    file.u32be(1)?;
    file.u8(0)?;
    file.u64be(u64::MAX)?;
    file.u32be(0)?;
    let end = file.stream_position()?;
    file.seek(SeekFrom::Start(start))?;
    file.u64be(end)?;
    file.seek(SeekFrom::Start(end))?;
    Ok(())
}

fn rectangle(width: f64, height: f64) -> [(f64, f64); 5] {
    [
        (-width / 2.0, -height / 2.0),
        (width / 2.0, -height / 2.0),
        (width / 2.0, height / 2.0),
        (-width / 2.0, height / 2.0),
        (-width / 2.0, -height / 2.0),
    ]
}
fn is_full_rectangle(points: &[(f64, f64)], width: f64, height: f64) -> bool {
    (points.len() == 4 || points.len() == 5)
        && points
            .iter()
            .zip(rectangle(width, height))
            .all(|(a, b)| (a.0 - b.0).abs() < 1e-6 && (a.1 - b.1).abs() < 1e-6)
}
fn canvas_bounds(images: &[&Value]) -> [f64; 4] {
    if images.is_empty() {
        return [-10000.0, -10000.0, 10000.0, 10000.0];
    }
    let mut bounds = [
        f64::INFINITY,
        f64::INFINITY,
        f64::NEG_INFINITY,
        f64::NEG_INFINITY,
    ];
    for image in images {
        let x = number(&image["center"], "x", 0.0);
        let y = number(&image["center"], "y", 0.0);
        let w = number(&image["displaySize"], "width", 1.0) * number(image, "scale", 1.0) / 2.0;
        let h = number(&image["displaySize"], "height", 1.0) * number(image, "scale", 1.0) / 2.0;
        bounds[0] = bounds[0].min(x - w - 1000.0);
        bounds[1] = bounds[1].min(y - h - 1000.0);
        bounds[2] = bounds[2].max(x + w + 1000.0);
        bounds[3] = bounds[3].max(y + h + 1000.0);
    }
    bounds
}

fn probe(r: &mut Reader<File>, start: u64, end: u64) -> Result<(u32, u32, &'static str)> {
    r.seek(start)?;
    let bytes = r.bytes((end - start).min(64) as usize)?;
    let (_, mime) = image_format(&bytes)?;
    let be32 = |i| u32::from_be_bytes(bytes[i..i + 4].try_into().unwrap());
    let size = if mime == "image/png" && bytes.len() >= 24 {
        (be32(16), be32(20))
    } else if mime == "image/gif" && bytes.len() >= 10 {
        (
            u16::from_le_bytes([bytes[6], bytes[7]]) as u32,
            u16::from_le_bytes([bytes[8], bytes[9]]) as u32,
        )
    } else if mime == "image/webp" {
        if bytes.len() >= 30 && &bytes[12..16] == b"VP8X" {
            let u24 =
                |i| bytes[i] as u32 | (bytes[i + 1] as u32) << 8 | (bytes[i + 2] as u32) << 16;
            (u24(24) + 1, u24(27) + 1)
        } else {
            return Err(unsupported(
                "legacy WebP dimensions require platform decoder",
            ));
        }
    } else if mime == "image/jpeg" {
        r.seek(start + 2)?;
        let mut found = None;
        while r.position()? + 4 <= end {
            if r.u8()? != 0xff {
                continue;
            }
            let mut marker = r.u8()?;
            while marker == 0xff {
                marker = r.u8()?;
            }
            if marker == 0xda || marker == 0xd9 {
                break;
            }
            if marker == 0x01 || (0xd0..=0xd8).contains(&marker) {
                continue;
            }
            let length = r.u16be()? as u64;
            if length < 2
                || r.position()?
                    .checked_add(length - 2)
                    .is_none_or(|p| p > end)
            {
                return Err("invalid JPEG frame region".into());
            }
            if matches!(
                marker,
                0xc0 | 0xc1
                    | 0xc2
                    | 0xc3
                    | 0xc5
                    | 0xc6
                    | 0xc7
                    | 0xc9
                    | 0xca
                    | 0xcb
                    | 0xcd
                    | 0xce
                    | 0xcf
            ) {
                r.skip(1)?;
                let height = r.u16be()? as u32;
                let width = r.u16be()? as u32;
                found = Some((width, height));
                break;
            }
            r.skip(length - 2)?;
        }
        found.ok_or("JPEG dimensions not found")?
    } else {
        return Err(unsupported("legacy image dimensions"));
    };
    if size.0 == 0 || size.1 == 0 {
        return Err("invalid raster dimensions".into());
    }
    Ok((size.0, size.1, mime))
}
