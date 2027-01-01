use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;

use rusqlite::{params, Connection, OpenFlags, OptionalExtension};
use serde_json::{json, Value};
use tempfile::NamedTempFile;

use super::binary::{copy_region, Reader, Writer, MAX_METADATA};
use super::qt::{self, Transform};
use super::scene::*;
use super::{custom, markup, models, unsupported, Result, Sources};

const SQLITE_MAGIC: &[u8] = b"SQLite format 3\0";
const THUMBNAIL: &[u8] = include_bytes!("../../fixtures/pur-thumbnail.jpg");
// Android supplies its generated JPEG as a bounded file reference on the save
// snapshot. This transient option never enters persisted private scene metadata.
const THUMBNAIL_SOURCE_KEY: &str = "nativeV2ThumbnailSource";
const MAX_THUMBNAIL_BYTES: usize = 1024 * 1024;

struct Item {
    id: i64,
    parent: i64,
    name: String,
    z: f64,
    locked: bool,
    transform: Transform,
}

pub(super) fn read(_path: &Path, mut r: Reader<File>, sources: &mut Sources) -> Result<Value> {
    let header_end = r.position()?;
    r.seek(header_end + 4)?;
    let hint = r.u64be()?;
    let offset = find_sqlite(&mut r, hint)?;
    let prefix = r
        .length
        .checked_sub(offset)
        .ok_or("invalid SQLite rotation")?;
    if prefix == 0 || prefix >= offset {
        return Err("invalid PureRef v2 SQLite rotation".into());
    }
    let mut database = NamedTempFile::new_in(&sources.directory)?;
    copy_region(&mut r.inner, &mut database, offset, prefix)?;
    copy_region(&mut r.inner, &mut database, prefix, offset - prefix)?;
    database.flush()?;
    let db = Connection::open_with_flags(
        database.path(),
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )?;
    db.execute_batch("PRAGMA query_only=ON; PRAGMA trusted_schema=OFF;")?;
    let metadata = read_metadata(&db)?;
    let mut scene = blank(2);
    let mut items = HashMap::new();
    let mut statement = db.prepare("SELECT id,parent,name,z,locked,transform FROM items")?;
    let mut rows = statement.query([])?;
    while let Some(row) = rows.next()? {
        let id = row.get(0)?;
        if items.len() >= 100_000 {
            return Err("native item count limit exceeded".into());
        }
        let z = row.get::<_, Option<f64>>(3)?.unwrap_or(0.0);
        if !z.is_finite() {
            return Err("invalid native z value".into());
        }
        items.insert(
            id,
            Item {
                id,
                parent: row.get::<_, Option<i64>>(1)?.unwrap_or(-1),
                name: row.get::<_, Option<String>>(2)?.unwrap_or_default(),
                z,
                locked: row.get::<_, Option<i64>>(4)?.unwrap_or(0) != 0,
                transform: Transform::from_payload(&qt::payload(row.get_ref(5)?)?)?,
            },
        );
    }
    drop(rows);
    drop(statement);
    let has_shared = metadata["annotationDocument"].is_object();
    // Decode before extracting image blobs so unsupported native archives return
    // promptly. Sources still roll back if a later native item is unsupported.
    markup::decode(&mut scene, metadata.clone(), sources)?;
    let native_ids: HashSet<i64> = array(&metadata, "sharedMarkupNativeItemIDs")
        .iter()
        .filter_map(Value::as_i64)
        .collect();
    let mut found_native_ids = HashSet::new();
    for table in ["items_notes", "items_drawings"] {
        if table_exists(&db, table)? {
            let mut statement = db.prepare(&format!("SELECT id FROM {table}"))?;
            let ids = statement.query_map([], |row| row.get::<_, i64>(0))?;
            for id in ids {
                let id = id?;
                if !has_shared || !native_ids.contains(&id) {
                    return Err(unsupported(
                        "native note/drawing requires platform font layout or rasterization",
                    ));
                }
                let saved = &metadata[SNAPSHOT_KEY];
                if saved["annotationFingerprint"].as_str()
                    != Some(&fingerprint(&metadata["annotationDocument"])?)
                    || saved["nativeMarkup"][id.to_string()].as_str()
                        != Some(&native_markup_fingerprint(&db, id)?)
                {
                    return Err(unsupported(
                        "native annotation lacks an unchanged shared representation",
                    ));
                }
                found_native_ids.insert(id);
            }
        }
    }
    if native_ids != found_native_ids {
        return Err(unsupported(
            "shared annotations and native annotation items differ",
        ));
    }
    let mut images = Vec::new();
    let source_file = sources.create()?;
    let source_path = source_file.path().to_owned();
    let mut statement=db.prepare("SELECT ii.id,ii.image,im.width,im.height,im.format,ii.image_transform,ii.image_bounds,im.source_type FROM items_images ii JOIN images im ON im.id=ii.image JOIN items it ON it.id=ii.id ORDER BY it.z,ii.id")?;
    let mut rows = statement.query([])?;
    let mut source_regions: HashMap<i64, Value> = HashMap::new();
    let mut represented = HashSet::new();
    while let Some(row) = rows.next()? {
        let id = row.get::<_, i64>(0)?;
        let image_id = row.get::<_, i64>(1)?;
        let width = row.get::<_, i64>(2)? as f64;
        let height = row.get::<_, i64>(3)? as f64;
        if width <= 0.0 || height <= 0.0 {
            return Err("invalid native raster dimensions".into());
        }
        let item = items.get(&id).ok_or("missing image item")?;
        let raster_payload = qt::payload(row.get_ref(5)?)?;
        let raster_transform = if raster_payload.is_empty() {
            Transform::translation(-width / 2.0, -height / 2.0)
        } else {
            Transform::from_payload(&raster_payload)?
        };
        let native_crop = qt::crop_from_path(
            &qt::payload(row.get_ref(6)?)?,
            raster_transform,
            width,
            height,
        )?;
        let combined = world_transform(id, &items)?.then(raster_transform);
        let sx = combined.a.hypot(combined.b);
        let sy = combined.c.hypot(combined.d);
        if ![combined.x, combined.y, sx, sy, sx * width, sy * height]
            .iter()
            .all(|value| value.is_finite())
            || sx <= 0.0
            || sy <= 0.0
        {
            return Err(unsupported(
                "degenerate or overflowing native image transform",
            ));
        }
        let dot = combined.a * combined.c + combined.b * combined.d;
        if dot.abs() > 1e-6 * combined.a.hypot(combined.b) * combined.c.hypot(combined.d) {
            return Err(unsupported("sheared native image transform"));
        }
        let reference = if let Some(reference) = source_regions.get(&image_id) {
            reference.clone()
        } else {
            let mut blob = db
                .blob_open("main", "images", "data", image_id, true)
                .map_err(|_| unsupported("external or missing native image data"))?;
            let length = blob.len() as u64;
            if length == 0 {
                return Err("empty native image data".into());
            }
            let offset = source_file.as_file_mut().stream_position()?;
            let copied = std::io::copy(&mut blob, source_file.as_file_mut())?;
            if copied != length {
                return Err("truncated SQLite image blob".into());
            }
            let reference = source(&source_path, offset, length)?;
            source_regions.insert(image_id, reference.clone());
            reference
        };
        let stable_id = format!("pur-v2-image-{id}");
        let saved = &metadata["images"][&stable_id];
        let full = full_crop(native_crop);
        let crop = if !full {
            crop_json(native_crop)
        } else if !flag(saved, "nativeCropBounds", false)
            && flag(saved, "androidHasCrop", true)
            && saved["cropRect"].is_object()
        {
            let c = &saved["cropRect"];
            let x = number(c, "x", 0.0);
            let y = number(c, "y", 0.0);
            let rect = [
                x,
                y,
                x + number(c, "width", 1.0),
                y + number(c, "height", 1.0),
            ];
            if full_crop(rect) {
                Value::Null
            } else {
                crop_json(rect)
            }
        } else {
            Value::Null
        };
        let center = combined.map(
            width * (native_crop[0] + native_crop[2]) / 2.0,
            height * (native_crop[1] + native_crop[3]) / 2.0,
        );
        let format = row.get::<_, Option<String>>(4)?.unwrap_or_default();
        let mut image = image();
        image["id"] = json!(stable_id);
        image["name"] = json!(if item.name.is_empty() {
            text(saved, "originalFilename", &format!("image_{id}")).to_owned()
        } else {
            item.name.clone()
        });
        image["mimeType"] = json!(match format.to_lowercase().as_str() {
            "png" => "image/png",
            "gif" => "image/gif",
            "webp" => "image/webp",
            "heic" | "heif" => "image/heic",
            "avif" => "image/avif",
            _ => "image/jpeg",
        });
        image["intrinsicWidth"] = json!(width as u32);
        image["intrinsicHeight"] = json!(height as u32);
        image["source"] = reference;
        image["center"] = point(center.0, center.1);
        image["displaySize"] = size(
            (combined.a.hypot(combined.b) * width * (native_crop[2] - native_crop[0])).max(1.0),
            (combined.c.hypot(combined.d) * height * (native_crop[3] - native_crop[1])).max(1.0),
        );
        image["rotationDegrees"] = json!(combined.b.atan2(combined.a).to_degrees());
        image["flipY"] = json!(combined.determinant() < 0.0);
        image["zIndex"] = json!(item.z as i32);
        image["locked"] = json!(item.locked);
        image["cropRect"] = crop;
        image["showsOriginalResolution"] = json!(flag(saved, "showsOriginalResolution", false));
        image["posterizeLevels"] = custom::posterize(number(saved, "posterizeLevels", 0.0) as u32);
        if saved["colorAdjust"].is_object() {
            image["colorAdjust"] = saved["colorAdjust"].clone();
        }
        image["initialCenter"] = image["center"].clone();
        image["initialDisplaySize"] = image["displaySize"].clone();
        crop_validated(&image)?;
        represented.insert(id);
        images.push(image);
    }
    drop(rows);
    drop(statement);
    scene["images"] = json!(images);
    models::read_v2(
        &db,
        source_file.as_file_mut(),
        &source_path,
        &mut scene,
        &metadata,
    )?;
    scene["groups"] = read_groups(&db, &items, &metadata, &represented, &native_ids)?;
    if table_exists(&db, "items_groups")? {
        let mut statement = db.prepare("SELECT id FROM items_groups")?;
        for id in statement.query_map([], |row| row.get::<_, i64>(0))? {
            represented.insert(id?);
        }
    }
    represented.extend(native_ids);
    if items.keys().any(|id| !represented.contains(id)) {
        return Err(unsupported("unrepresented native item"));
    }
    scene["name"] = if metadata["displayName"].is_string() {
        metadata["displayName"].clone()
    } else {
        let path = db
            .query_row("SELECT last_load_path FROM metadata LIMIT 1", [], |row| {
                row.get::<_, Option<String>>(0)
            })
            .optional()?
            .flatten()
            .unwrap_or_default();
        json!(Path::new(&path)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or(""))
    };
    if metadata["backgroundColor"].is_object() {
        scene["backgroundColor"] = json!(from_rgba(&metadata["backgroundColor"], 0xff111111));
        scene["backgroundColorIsPersisted"] = json!(true);
    }
    if metadata["androidDefaultSpacing"].is_object() {
        scene["defaultSpacing"] = metadata["androidDefaultSpacing"].clone();
    }
    let alignment = number(&metadata, "androidDefaultAlignment", 4.0) as i32;
    scene["defaultAlignment"] = json!(if (0..9).contains(&alignment) {
        alignment
    } else {
        4
    });
    restore_snapshot(&mut scene, &metadata, true)?;
    Ok(scene)
}

fn crop_validated(image: &Value) -> Result<()> {
    crop(image)?;
    Ok(())
}
fn full_crop(c: [f64; 4]) -> bool {
    c.iter()
        .zip([0.0, 0.0, 1.0, 1.0])
        .all(|(a, b)| (a - b).abs() < 1e-6)
}
fn crop_json(c: [f64; 4]) -> Value {
    json!({"left":c[0],"top":c[1],"right":c[2],"bottom":c[3]})
}

fn table_exists(db: &Connection, table: &str) -> Result<bool> {
    Ok(db
        .query_row(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?1",
            [table],
            |row| row.get::<_, i32>(0),
        )
        .optional()?
        .is_some())
}
fn read_metadata(db: &Connection) -> Result<Value> {
    if !table_exists(db, "pockref_metadata")? {
        return Ok(json!({}));
    }
    let mut statement = db.prepare("SELECT json FROM pockref_metadata ORDER BY id LIMIT 1")?;
    let mut rows = statement.query([])?;
    let Some(row) = rows.next()? else {
        return Ok(json!({}));
    };
    let bytes = match row.get_ref(0)? {
        rusqlite::types::ValueRef::Blob(b) | rusqlite::types::ValueRef::Text(b) => b,
        _ => return Err("invalid private metadata type".into()),
    };
    if bytes.len() > MAX_METADATA {
        return Err("private metadata exceeds 32 MiB".into());
    }
    let value: Value = serde_json::from_slice(bytes)?;
    if !value.is_object() {
        return Err("private metadata must be an object".into());
    }
    if let Some(images) = value.get("images") {
        let images = images
            .as_object()
            .ok_or("private image metadata must be an object")?;
        if images.values().any(|image| !image.is_object()) {
            return Err("private image entry must be an object".into());
        }
    }
    if let Some(groups) = value.get("groups") {
        let groups = groups.as_array().ok_or("private groups must be an array")?;
        if groups
            .iter()
            .any(|group| !group.is_object() || !group["imageIds"].is_array())
        {
            return Err("invalid private group metadata".into());
        }
    }
    Ok(value)
}

fn native_markup_fingerprint(db: &Connection, id: i64) -> Result<String> {
    let mut state = Vec::new();
    let mut current = id;
    let mut visited = HashSet::new();
    while current >= 0 {
        if !visited.insert(current) {
            return Err("cyclic native annotation parent chain".into());
        }
        let mut query =
            db.prepare("SELECT parent,opacity,z,locked,transform,name FROM items WHERE id=?1")?;
        let mut rows = query.query([current])?;
        let row = rows
            .next()?
            .ok_or_else(|| unsupported("missing native annotation parent"))?;
        let parent = row.get::<_, Option<i64>>(0)?.unwrap_or(-1);
        state.push(json!([
            current,
            parent,
            row.get::<_, Option<f64>>(1)?,
            row.get::<_, Option<f64>>(2)?,
            row.get::<_, Option<i64>>(3)?,
            qt::payload(row.get_ref(4)?)?,
            row.get::<_, Option<String>>(5)?
        ]));
        if table_exists(db, "items_groups")? {
            let group = db
                .query_row(
                    "SELECT lock_mode,background_color FROM items_groups WHERE id=?1",
                    [current],
                    |row| {
                        Ok((
                            row.get::<_, Option<i64>>(0)?,
                            row.get::<_, Option<String>>(1)?,
                        ))
                    },
                )
                .optional()?;
            state.push(json!(group));
        }
        current = parent;
    }
    if table_exists(db, "items_notes")? {
        let mut query = db.prepare(
            "SELECT fixed_size,background_color,text,style,text_color FROM items_notes WHERE id=?1",
        )?;
        let mut rows = query.query([id])?;
        if let Some(row) = rows.next()? {
            state.push(json!([
                qt::payload(row.get_ref(0)?)?,
                row.get::<_, Option<String>>(1)?,
                row.get::<_, Option<String>>(2)?,
                row.get::<_, Option<i64>>(3)?,
                row.get::<_, Option<String>>(4)?
            ]));
        }
    }
    if table_exists(db, "items_drawings")? {
        let mut query = db.prepare("SELECT strokes FROM items_drawings WHERE id=?1")?;
        let mut rows = query.query([id])?;
        if let Some(row) = rows.next()? {
            state.push(json!(qt::payload(row.get_ref(0)?)?));
        }
    }
    fingerprint(&json!(state))
}

fn world_transform(id: i64, items: &HashMap<i64, Item>) -> Result<Transform> {
    let mut transform = Transform::identity();
    let mut id = id;
    let mut visited = HashSet::new();
    while id >= 0 {
        if !visited.insert(id) {
            return Err("cyclic native item parent chain".into());
        }
        let item = items.get(&id).ok_or("missing native item parent")?;
        transform = item.transform.then(transform);
        id = item.parent;
    }
    Ok(transform)
}

fn read_groups(
    db: &Connection,
    items: &HashMap<i64, Item>,
    metadata: &Value,
    image_ids: &HashSet<i64>,
    native_ids: &HashSet<i64>,
) -> Result<Value> {
    if !table_exists(db, "items_groups")? {
        return Ok(json!([]));
    }
    let mut statement = db.prepare("SELECT g.id,g.lock_mode,g.background_color FROM items_groups g JOIN items i ON i.id=g.id ORDER BY i.z,g.id")?;
    let mut rows = statement.query([])?;
    let mut groups = Vec::new();
    while let Some(row) = rows.next()? {
        let id = row.get::<_, i64>(0)?;
        let item = items.get(&id).ok_or("group item missing")?;
        let mut members: Vec<_> = items
            .values()
            .filter(|child| child.parent == id && image_ids.contains(&child.id))
            .collect();
        members.sort_by(|a, b| a.z.total_cmp(&b.z).then(a.id.cmp(&b.id)));
        let group_ids: HashSet<_> = items
            .values()
            .filter(|child| child.parent == id)
            .map(|i| i.id)
            .collect();
        let raw = row.get::<_, Option<String>>(2)?.unwrap_or_default();
        let argb = parse_color(&raw).unwrap_or(0);
        let lock_mode = row.get::<_, Option<i64>>(1)?.unwrap_or(0) != 0;
        let saved_layer = &metadata[SNAPSHOT_KEY]["nativeLayers"][id.to_string()];
        if !saved_layer.is_null() {
            if !members.is_empty()
                || group_ids.iter().any(|child| !native_ids.contains(child))
                || saved_layer.as_str() != Some(&native_markup_fingerprint(db, id)?)
            {
                return Err(unsupported("native annotation layer changed"));
            }
            continue;
        }
        // Kotlin writers use consecutive native layer IDs after their images
        // and nonempty image groups. Verify that shape for older metadata.
        let old_layer = array(&metadata["annotationDocument"], "layers")
            .iter()
            .enumerate()
            .any(|(index, layer)| {
                id == (image_ids.len() + array(metadata, "groups").len() + index + 1) as i64
                    && item.parent < 0
                    && members.is_empty()
                    && group_ids.iter().all(|child| native_ids.contains(child))
                    && item.name == text(layer, "name", "标记")
                    && item.locked == flag(layer, "locked", false)
                    && lock_mode
                    && argb == 0
                    && item.transform.is_identity()
            });
        if old_layer {
            continue;
        }
        if group_ids.iter().any(|id| !image_ids.contains(id)) || item.parent >= 0 {
            return Err(unsupported("nested or mixed-content native group"));
        }
        let ids: Vec<_> = members
            .iter()
            .map(|i| format!("pur-v2-image-{}", i.id))
            .collect();
        let mut group = json!({"id":format!("pur-v2-group-{id}"),"name":item.name,"imageIds":ids,
            "backgroundColor":argb|0xff000000,"backgroundOpacity":(argb>>24) as f64/255.0,
            "movesAsUnit":lock_mode,"positionLocked":item.locked});
        if let Some(saved) = array(metadata, "groups").iter().find(|g| {
            let a: HashSet<_> = array(g, "imageIds")
                .iter()
                .filter_map(Value::as_str)
                .collect();
            let b: HashSet<_> = ids.iter().map(String::as_str).collect();
            a == b
                && (!a.is_empty() || metadata[SNAPSHOT_KEY]["groupIds"][id.to_string()] == g["id"])
        }) {
            let color = from_rgba(&saved["backgroundColor"], 0xff000000);
            let opacity = number(saved, "backgroundOpacity", 0.0).clamp(0.0, 1.0);
            if !text(saved, "id", "").is_empty() {
                group["id"] = saved["id"].clone();
            }
            let saved_locked = flag(saved, "positionLocked", flag(saved, "locked", item.locked));
            let moves = if number(metadata, "version", 1.0) < 2.0
                && lock_mode == saved_locked
                && item.locked == saved_locked
            {
                true
            } else {
                lock_mode
            };
            group["movesAsUnit"] = json!(moves);
            let expected_alpha = ((color >> 24) as f64 * opacity).round() as u32;
            if item.name == text(saved, "name", &item.name)
                && moves == flag(saved, "movesAsUnit", true)
                && item.locked == saved_locked
                && (color & 0xffffff) == (argb & 0xffffff)
                && expected_alpha == (argb >> 24)
            {
                group["backgroundColor"] = json!(color);
                group["backgroundOpacity"] = json!(opacity);
            }
            merge_missing(&mut group, saved);
        }
        groups.push(group);
    }
    groups.sort_by_key(|group| {
        array(metadata, "groups")
            .iter()
            .position(|saved| saved["id"] == group["id"])
            .unwrap_or(usize::MAX)
    });
    Ok(json!(groups))
}
fn parse_color(value: &str) -> Option<u32> {
    let hex = value.strip_prefix('#')?;
    match hex.len() {
        8 => u32::from_str_radix(hex, 16).ok(),
        6 => u32::from_str_radix(hex, 16).ok().map(|v| v | 0xff000000),
        _ => None,
    }
}

fn find_sqlite(r: &mut Reader<File>, hint: u64) -> Result<u64> {
    if hint.checked_add(16).is_some_and(|p| p <= r.length) {
        r.seek(hint)?;
        if r.marker(SQLITE_MAGIC)? {
            return Ok(hint);
        }
    }
    r.seek(0)?;
    let mut overlap = Vec::new();
    let mut offset = 0u64;
    let mut buffer = vec![0; 256 * 1024];
    loop {
        let count = r.inner.read(&mut buffer)?;
        if count == 0 {
            break;
        }
        let mut chunk = overlap.clone();
        chunk.extend_from_slice(&buffer[..count]);
        if let Some(position) = chunk
            .windows(SQLITE_MAGIC.len())
            .position(|v| v == SQLITE_MAGIC)
        {
            return Ok(offset - overlap.len() as u64 + position as u64);
        }
        overlap = chunk[chunk.len().saturating_sub(15)..].to_vec();
        offset += count as u64;
    }
    Err(unsupported("normal SQLite payload not found"))
}

pub(super) fn write(file: &mut File, scene: &Value, parent: &Path) -> Result<()> {
    let thumbnail = thumbnail(scene)?;
    let mut persisted_scene = Cow::Borrowed(scene);
    if scene.get(THUMBNAIL_SOURCE_KEY).is_some() {
        persisted_scene
            .to_mut()
            .as_object_mut()
            .unwrap()
            .remove(THUMBNAIL_SOURCE_KEY);
    }
    let scene = persisted_scene.as_ref();
    let images = sorted_images(scene);
    let mut database = NamedTempFile::new_in(parent)?;
    let mut db = Connection::open(database.path())?;
    db.execute_batch("PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;")?;
    create_schema(&db)?;
    {
        let tx = db.transaction()?;
        insert_scene(&tx, scene, &images, &thumbnail)?;
        tx.commit()?;
    }
    db.close().map_err(|(_, e)| e)?;
    database.as_file_mut().flush()?;
    let length = database.as_file().metadata()?.len();
    let mut header = std::io::Cursor::new(vec![0; 108]);
    header.utf16("2.1")?;
    header.u16be(images.len().min(0xffff) as u16)?;
    header.seek(SeekFrom::Start(14))?;
    header.u64be(length)?;
    header.seek(SeekFrom::Start(24))?;
    header.utf16("2.1.2")?;
    header.seek(SeekFrom::Start(36))?;
    header.u32be(64)?;
    header.seek(SeekFrom::Start(104))?;
    header.u32be(thumbnail.len() as u32)?;
    let mut prefix = header.into_inner();
    prefix.extend_from_slice(&thumbnail);
    if prefix.len() as u64 >= length {
        return Err("SQLite database too small for PureRef prefix".into());
    }
    file.write_all(&prefix)?;
    copy_region(
        database.as_file_mut(),
        file,
        prefix.len() as u64,
        length - prefix.len() as u64,
    )?;
    copy_region(database.as_file_mut(), file, 0, prefix.len() as u64)?;
    let checksum = md5_region(file, 104, length + prefix.len() as u64 - 104)?;
    file.seek(SeekFrom::Start(40))?;
    for unit in checksum.encode_utf16() {
        file.u16be(unit)?;
    }
    Ok(())
}

fn create_schema(db: &Connection) -> Result<()> {
    db.execute_batch("
        CREATE TABLE images (width INTEGER,source_type INTEGER,source TEXT,checksum TEXT,origin TEXT,data BLOB,format TEXT,height INTEGER,id INTEGER PRIMARY KEY);
        CREATE TABLE items (comment INTEGER,opacity REAL,z REAL,locked INTEGER,sort_order BLOB,parent INTEGER,transform BLOB,name TEXT,id INTEGER PRIMARY KEY);
        CREATE TABLE items_drawings (strokes BLOB,id INTEGER PRIMARY KEY);
        CREATE TABLE items_groups (lock_mode INTEGER,background_color TEXT,id INTEGER PRIMARY KEY);
        CREATE TABLE items_images (playback_frame INTEGER,playback_state INTEGER,flags INTEGER,image_bounds BLOB,playback_speed REAL,image_transform BLOB,image INTEGER,id INTEGER PRIMARY KEY);
        CREATE TABLE items_notes (fixed_size TEXT,background_color TEXT,text TEXT,style INTEGER,text_color TEXT,id INTEGER PRIMARY KEY);
        CREATE TABLE metadata (last_save_path TEXT,last_load_checksum TEXT,thumbnail BLOB,saved INTEGER,vertical_scroll INTEGER,last_load_path TEXT,horizontal_scroll INTEGER,scene_rect TEXT,view_transform TEXT,application_version TEXT,id INTEGER PRIMARY KEY);
        CREATE TABLE pockref_metadata (json BLOB,id INTEGER PRIMARY KEY);
    ")?;
    Ok(())
}

fn thumbnail(scene: &Value) -> Result<Vec<u8>> {
    let Some(reference) = scene.get(THUMBNAIL_SOURCE_KEY) else {
        return Ok(THUMBNAIL.to_vec());
    };
    let length = reference["length"]
        .as_u64()
        .ok_or("invalid V2 thumbnail source.length (expected u64)")?;
    if length > MAX_THUMBNAIL_BYTES as u64 {
        return Err(unsupported("V2 thumbnail exceeds 1 MiB"));
    }
    let bytes = source_bytes(reference, MAX_THUMBNAIL_BYTES)?;
    validate_jpeg_thumbnail(&bytes)?;
    Ok(bytes)
}

fn validate_jpeg_thumbnail(bytes: &[u8]) -> Result<()> {
    let invalid = || unsupported("invalid V2 thumbnail JPEG");
    if bytes.len() < 4 || !bytes.starts_with(&[0xff, 0xd8]) {
        return Err(invalid());
    }

    let mut position = 2usize;
    let mut has_frame = false;
    let mut has_scan = false;
    while position < bytes.len() {
        if bytes[position] != 0xff {
            return Err(invalid());
        }
        position += 1;
        while position < bytes.len() && bytes[position] == 0xff {
            position += 1;
        }
        let marker = *bytes.get(position).ok_or_else(invalid)?;
        position += 1;
        if marker == 0xd9 {
            return if position == bytes.len() && has_frame && has_scan {
                Ok(())
            } else {
                Err(invalid())
            };
        }
        if marker == 0xd8 || marker == 0x00 || (0xd0..=0xd7).contains(&marker) {
            return Err(invalid());
        }
        if marker == 0x01 {
            continue;
        }
        let segment_length = u16::from_be_bytes(
            bytes
                .get(position..position + 2)
                .ok_or_else(invalid)?
                .try_into()
                .unwrap(),
        ) as usize;
        if segment_length < 2 {
            return Err(invalid());
        }
        let segment_end = position.checked_add(segment_length).ok_or_else(invalid)?;
        if segment_end > bytes.len() {
            return Err(invalid());
        }
        let payload = &bytes[position + 2..segment_end];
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
            if payload.len() < 6 {
                return Err(invalid());
            }
            let height = u16::from_be_bytes([payload[1], payload[2]]);
            let width = u16::from_be_bytes([payload[3], payload[4]]);
            let components = payload[5] as usize;
            if width == 0 || height == 0 || components == 0 || segment_length != 8 + 3 * components
            {
                return Err(invalid());
            }
            has_frame = true;
        }
        position = segment_end;
        if marker == 0xda {
            if !has_frame
                || payload.is_empty()
                || !(1..=4).contains(&payload[0])
                || segment_length != 6 + 2 * payload[0] as usize
            {
                return Err(invalid());
            }
            has_scan = true;
            let scan_start = position;
            loop {
                if position >= bytes.len() {
                    return Err(invalid());
                }
                if bytes[position] != 0xff {
                    position += 1;
                    continue;
                }
                let marker_start = position;
                position += 1;
                while position < bytes.len() && bytes[position] == 0xff {
                    position += 1;
                }
                let scan_marker = *bytes.get(position).ok_or_else(invalid)?;
                if scan_marker == 0x00 || (0xd0..=0xd7).contains(&scan_marker) {
                    position += 1;
                    continue;
                }
                if marker_start == scan_start {
                    return Err(invalid());
                }
                position = marker_start;
                break;
            }
        }
    }
    Err(invalid())
}

fn insert_scene(db: &Connection, scene: &Value, images: &[&Value], thumbnail: &[u8]) -> Result<()> {
    let pseudo_path = format!("/PockRef/{}.pur", text(scene, "name", "Untitled"));
    use md5::{Digest, Md5};
    let checksum = format!("{:x}", Md5::digest(pseudo_path.as_bytes()));
    db.execute(
        "INSERT INTO metadata VALUES('/PockRef',?1,?2,0,0,?3,0,'',?4,'2.1.2',0)",
        params![
            checksum,
            thumbnail,
            pseudo_path,
            qt::sql(Transform::identity().payload()?)
        ],
    )?;
    let groups: Vec<_> = array(scene, "groups").iter().collect();
    let mut layers = array(scene, "markupLayers").to_vec();
    if layers.is_empty() {
        layers.push(layer());
    }
    let mut group_items = HashMap::new();
    let mut layer_items = HashMap::new();
    for (index, group) in groups.iter().enumerate() {
        let id = (images.len() + index + 1) as i64;
        let max_z = images
            .iter()
            .filter(|i| array(group, "imageIds").contains(&i["id"]))
            .map(|i| number(i, "zIndex", 0.0))
            .fold(0.0, f64::max);
        insert_item(
            db,
            id,
            text(group, "name", "组"),
            max_z,
            flag(group, "positionLocked", false),
            -1,
            Transform::identity(),
            1.0,
        )?;
        let color = argb(&group["backgroundColor"], 0xff000000);
        let alpha = ((color >> 24) as f64 * number(group, "backgroundOpacity", 0.0).clamp(0.0, 1.0))
            .round() as u32;
        db.execute(
            "INSERT INTO items_groups VALUES(?1,?2,?3)",
            params![
                i32::from(flag(group, "movesAsUnit", true)),
                format!("#{:08x}", (color & 0xffffff) | (alpha << 24)),
                id
            ],
        )?;
        group_items.insert(text(group, "id", "").to_owned(), id);
    }
    let max_z = images
        .iter()
        .map(|i| number(i, "zIndex", 0.0))
        .fold(0.0, f64::max);
    for (index, layer) in layers.iter().enumerate() {
        let id = (images.len() + groups.len() + index + 1) as i64;
        insert_item(
            db,
            id,
            text(layer, "name", "标记"),
            max_z + number(layer, "zOrder", 0.0) / 1000.0,
            flag(layer, "locked", false),
            -1,
            Transform::identity(),
            1.0,
        )?;
        db.execute("INSERT INTO items_groups VALUES(1,'#00000000',?1)", [id])?;
        layer_items.insert(text(layer, "id", DEFAULT_LAYER).to_owned(), id);
    }
    let mut image_metadata = json!({});
    let mut reverse = json!({});
    let mut geometry = json!({});
    for (index, image) in images.iter().enumerate() {
        let id = (index + 1) as i64;
        let (format, _) = image_format(&source_prefix(&image["source"])?)?;
        let (mut input, offset, length) = region(&image["source"])?;
        if length > i32::MAX as u64 {
            return Err(unsupported("image exceeds SQLite incremental blob limit"));
        }
        let checksum = md5_region(&mut input, offset, length)?;
        db.execute(
            "INSERT INTO images VALUES(?1,1,NULL,?2,NULL,zeroblob(?3),?4,?5,?6)",
            params![
                number(image, "intrinsicWidth", 1.0) as i64,
                checksum,
                length as i64,
                format,
                number(image, "intrinsicHeight", 1.0) as i64,
                id
            ],
        )?;
        {
            let mut blob = db.blob_open("main", "images", "data", id, false)?;
            copy_region(&mut input, &mut blob, offset, length)?;
        }
        let parent = groups
            .iter()
            .find(|g| array(g, "imageIds").contains(&image["id"]))
            .and_then(|g| group_items.get(text(g, "id", "")))
            .copied()
            .unwrap_or(-1);
        let crop = crop(image)?;
        let width = number(image, "intrinsicWidth", 1.0);
        let height = number(image, "intrinsicHeight", 1.0);
        let cw = width * (crop[2] - crop[0]);
        let ch = height * (crop[3] - crop[1]);
        insert_item(
            db,
            id,
            text(image, "name", ""),
            number(image, "zIndex", 0.0),
            flag(image, "locked", false),
            parent,
            Transform::image(image, cw, ch),
            1.0,
        )?;
        db.execute(
            "INSERT INTO items_images VALUES(0,?1,1,?2,1.0,?3,?4,?4)",
            params![
                if format == "gif" { 3 } else { 0 },
                qt::sql(qt::rectangle(cw, ch)?),
                qt::sql(
                    Transform::translation(
                        -width * (crop[0] + crop[2]) / 2.0,
                        -height * (crop[1] + crop[3]) / 2.0
                    )
                    .payload()?
                ),
                id
            ],
        )?;
        let stable_id = format!("pur-v2-image-{id}");
        reverse[&stable_id] = json!(text(image, "id", ""));
        geometry[&stable_id] = native_geometry(image);
        let mut saved = json!({"opacity":1,"locked":flag(image,"locked",false),"isFavorite":false,
            "originalFilename":text(image,"name",""),"showsOriginalResolution":flag(image,"showsOriginalResolution",false),
            "androidHasCrop":!image["cropRect"].is_null(),"nativeCropBounds":true,
            "cropRect":{"x":crop[0],"y":crop[1],"width":crop[2]-crop[0],"height":crop[3]-crop[1]},
            "colorAdjust":image["colorAdjust"],"posterizeLevels":number(image,"posterizeLevels",0.0) as u32});
        merge_missing(&mut saved, &original_image_metadata(scene, image));
        image_metadata[stable_id] = saved;
    }
    let mut next = (images.len() + groups.len() + layers.len() + 1) as i64;
    let mut native_ids = Vec::new();
    for (index, note) in array(scene, "markupTexts").iter().enumerate() {
        let id = next;
        next += 1;
        native_ids.push(id);
        let angle = number(note, "rotation", 0.0);
        let (sin, cos) = angle.sin_cos();
        let transform = Transform {
            a: cos,
            b: sin,
            c: -sin,
            d: cos,
            x: number(&note["position"], "x", 0.0),
            y: number(&note["position"], "y", 0.0),
        };
        let layer = layer_items
            .get(text(note, "layerId", DEFAULT_LAYER))
            .copied()
            .unwrap_or(*layer_items.values().min().unwrap());
        insert_item(
            db,
            id,
            "",
            max_z + index as f64 + 1.0,
            flag(note, "locked", false),
            layer,
            transform,
            number(note, "opacity", 1.0),
        )?;
        let body = text(note, "text", "");
        let font = number(note, "fontSize", 80.0);
        let width = number(
            &note["boxSize"],
            "width",
            body.lines().map(|l| l.chars().count()).max().unwrap_or(1) as f64 * font,
        )
        .max(1.0);
        let height = number(
            &note["boxSize"],
            "height",
            body.lines().count().max(1) as f64 * font,
        )
        .max(1.0);
        let color = argb(&note["color"], 0xffe53935);
        db.execute(
            "INSERT INTO items_notes VALUES(?1,NULL,?2,1,?3,?4)",
            params![
                qt::sql(qt::size_payload(width, height)?),
                format!(
                    "<p style=\"font-size:{font}px;color:#{:06x}\">{}</p>",
                    color & 0xffffff,
                    escape_html(body)
                ),
                format!("#{color:08x}"),
                id
            ],
        )?;
    }
    for (index, stroke) in array(scene, "markupStrokes").iter().enumerate() {
        if array(stroke, "points").is_empty() {
            continue;
        }
        let id = next;
        next += 1;
        native_ids.push(id);
        let layer = layer_items
            .get(text(stroke, "layerId", DEFAULT_LAYER))
            .copied()
            .unwrap_or(*layer_items.values().min().unwrap());
        insert_item(
            db,
            id,
            &format!("PockRef {}", text(stroke, "kind", "pen")),
            max_z + array(scene, "markupTexts").len() as f64 + index as f64 + 1.0,
            flag(stroke, "locked", false),
            layer,
            Transform::identity(),
            number(stroke, "opacity", 1.0),
        )?;
        db.execute(
            "INSERT INTO items_drawings VALUES(?1,?2)",
            params![qt::sql(qt::drawing(stroke)?), id],
        )?;
    }
    let models = models::Prepared::new(images, |index, _| format!("pur-v2-image-{}", index + 1))?;
    models.write_v2(db)?;
    let mut metadata = markup::metadata(scene)?;
    models.write_metadata(&mut metadata);
    metadata["version"] = json!(2);
    metadata["displayName"] = json!(text(scene, "name", ""));
    if metadata["canvasSize"].is_null() {
        metadata["canvasSize"] = json!([4096, 4096]);
    }
    let mut background = rgba(argb(&scene["backgroundColor"], 0xff111111));
    merge_missing(&mut background, &metadata["backgroundColor"]);
    metadata["backgroundColor"] = background;
    metadata["backgroundFollowsSystem"] = json!(false);
    metadata["annotationsVisible"] = json!(true);
    metadata["markupsHidden"] = json!(false);
    metadata["androidDefaultSpacing"] = scene
        .get("defaultSpacing")
        .cloned()
        .unwrap_or(size(8.0, 8.0));
    metadata["androidDefaultAlignment"] = json!(number(scene, "defaultAlignment", 4.0) as i32);
    metadata["images"] = image_metadata;
    let previous_groups = metadata["groups"].clone();
    metadata["groups"] = json!(groups
        .iter()
        .map(|g| {
            let mut saved = (*g).clone();
            saved["imageIds"] = json!(array(g, "imageIds")
                .iter()
                .filter_map(|id| images
                    .iter()
                    .position(|i| i["id"] == *id)
                    .map(|index| format!("pur-v2-image-{}", index + 1)))
                .collect::<Vec<_>>());
            saved["backgroundColor"] = rgba(argb(&g["backgroundColor"], 0xff000000));
            if let Some(previous) = previous_groups
                .as_array()
                .and_then(|groups| groups.iter().find(|group| group["id"] == g["id"]))
            {
                merge_missing(&mut saved, previous);
            }
            saved
        })
        .collect::<Vec<_>>());
    metadata["sharedMarkupNativeItemIDs"] = json!(native_ids);
    metadata[SNAPSHOT_KEY] = extension(scene, reverse, geometry, &metadata)?;
    for (original_id, native_id) in group_items {
        metadata[SNAPSHOT_KEY]["groupIds"][native_id.to_string()] = json!(original_id);
    }
    for native_id in layer_items.values() {
        metadata[SNAPSHOT_KEY]["nativeLayers"][native_id.to_string()] =
            json!(native_markup_fingerprint(db, *native_id)?);
    }
    for id in native_ids {
        metadata[SNAPSHOT_KEY]["nativeMarkup"][id.to_string()] =
            json!(native_markup_fingerprint(db, id)?);
    }
    db.execute(
        "INSERT INTO pockref_metadata VALUES(?1,1)",
        [markup::encoded(&metadata)?],
    )?;
    Ok(())
}

fn original_image_metadata(scene: &Value, image: &Value) -> Value {
    let Some(source) = scene["markupSourceMetadata"].as_str() else {
        return Value::Null;
    };
    let Ok(metadata) = serde_json::from_str::<Value>(source) else {
        return Value::Null;
    };
    let id = text(image, "id", "");
    let previous = metadata[SNAPSHOT_KEY]["imageIds"]
        .as_object()
        .and_then(|ids| ids.iter().find(|(_, v)| v.as_str() == Some(id)))
        .map(|(k, _)| k.as_str())
        .unwrap_or(id);
    metadata["images"][previous].clone()
}

fn native_geometry(image: &Value) -> Value {
    let mut native = image.clone();
    let c = crop(image).unwrap();
    let transform = Transform::image(
        image,
        number(image, "intrinsicWidth", 1.0) * (c[2] - c[0]),
        number(image, "intrinsicHeight", 1.0) * (c[3] - c[1]),
    );
    native["displaySize"] = size(
        number(&image["displaySize"], "width", 1.0) * number(image, "scale", 1.0),
        number(&image["displaySize"], "height", 1.0) * number(image, "scale", 1.0),
    );
    native["rotationDegrees"] = json!(transform.b.atan2(transform.a).to_degrees());
    native["scale"] = json!(1);
    native["flipX"] = json!(false);
    native["flipY"] = json!(transform.determinant() < 0.0);
    if full_crop(c) {
        native["cropRect"] = Value::Null;
    }
    geometry_state(&native)
}

#[allow(clippy::too_many_arguments)]
fn insert_item(
    db: &Connection,
    id: i64,
    name: &str,
    z: f64,
    locked: bool,
    parent: i64,
    transform: Transform,
    opacity: f64,
) -> Result<()> {
    db.execute(
        "INSERT INTO items VALUES(NULL,?1,?2,?3,?4,?5,?6,?7,?8)",
        params![
            opacity,
            z,
            i32::from(locked),
            qt::sql(qt::sort_order(id)?),
            parent,
            qt::sql(transform.payload()?),
            name,
            id
        ],
    )?;
    Ok(())
}
fn escape_html(body: &str) -> String {
    body.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&#39;")
        .replace('\n', "<br/>")
}
