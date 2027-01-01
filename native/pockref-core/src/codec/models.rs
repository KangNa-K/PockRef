use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;

use rusqlite::{params, Connection};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use super::binary::{Reader, Writer, MAX_ITEMS};
use super::scene::{region, source, text};
use super::Result;
use crate::model::{validate_model_3d, MAX_GLB_BYTES, MIN_GLB_BYTES};

// The metadata carries only content descriptors. The file reader rebuilds paths.
const METADATA_KEY: &str = "pockrefModels";
const CHUNK_SIZE: usize = 256 * 1024;
const JSON_CHUNK: u32 = 0x4e4f534a;

#[derive(Clone, PartialEq, Eq, Hash)]
struct Resource {
    hash: String,
    length: u64,
}

impl Resource {
    fn new(hash: &str, length: u64) -> Result<Self> {
        if hash.len() != 64
            || !hash
                .bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
            || !(MIN_GLB_BYTES..=MAX_GLB_BYTES).contains(&length)
        {
            return Err("invalid GLB resource descriptor".into());
        }
        Ok(Self {
            hash: hash.to_owned(),
            length,
        })
    }

    fn source(&self, file: &Path, offset: u64) -> Result<Value> {
        let mut reference = source(file, offset, self.length)?;
        reference["hash"] = json!(self.hash);
        Ok(reference)
    }

    fn verify(&self, reference: &Value, consume: impl FnMut(&[u8]) -> Result<()>) -> Result<()> {
        if reference["length"].as_u64() != Some(self.length)
            || stream(reference, consume)? != self.hash
        {
            return Err("GLB resource checksum or length mismatch".into());
        }
        Ok(())
    }
}

pub(super) struct Prepared<'a> {
    metadata: Value,
    resources: Vec<(Resource, &'a Value)>,
}

impl<'a> Prepared<'a> {
    pub(super) fn new(
        images: &[&'a Value],
        persisted_id: impl Fn(usize, &Value) -> String,
    ) -> Result<Self> {
        let mut output = Self {
            metadata: json!({}),
            resources: Vec::new(),
        };
        let mut by_source = HashMap::new();
        let mut by_hash = HashSet::new();
        for (index, image) in images.iter().enumerate() {
            let model = &image["model3D"];
            if model.is_null() {
                continue;
            }
            validate_model_3d(model).map_err(|err| err.to_string())?;
            let reference = &model["source"];
            let key = (
                reference["path"].as_str().unwrap(),
                reference["offset"].as_u64().unwrap(),
                reference["length"].as_u64().unwrap(),
            );
            let hash = match by_source.entry(key) {
                std::collections::hash_map::Entry::Occupied(entry) => entry.into_mut(),
                std::collections::hash_map::Entry::Vacant(entry) => {
                    entry.insert(stream(reference, |_| Ok(()))?)
                }
            };
            if reference["hash"]
                .as_str()
                .is_some_and(|saved| saved != hash.as_str())
            {
                return Err("GLB source checksum mismatch".into());
            }
            let resource = Resource::new(hash, key.2)?;
            if by_hash.insert(resource.clone()) {
                output.resources.push((resource, reference));
            }
            output.metadata[persisted_id(index, image)] = json!({
                "source": {"hash": hash, "length": key.2},
                "view": model["view"]
            });
        }
        Ok(output)
    }

    pub(super) fn is_empty(&self) -> bool {
        self.resources.is_empty()
    }

    pub(super) fn write_metadata(&self, metadata: &mut Value) {
        clear_metadata(metadata);
        if !self.is_empty() {
            metadata[METADATA_KEY] = self.metadata.clone();
        }
    }

    pub(super) fn write_custom(&self, file: &mut File) -> Result<()> {
        if self.is_empty() {
            return Ok(());
        }
        file.write_all(b"GLB1")?;
        file.u32le(self.resources.len() as u32)?;
        for (resource, reference) in &self.resources {
            file.utf8(&resource.hash)?;
            file.u32le(resource.length as u32)?;
            resource.verify(reference, |bytes| {
                file.write_all(bytes)?;
                Ok(())
            })?;
        }
        Ok(())
    }

    pub(super) fn write_v2(&self, db: &Connection) -> Result<()> {
        if self.is_empty() {
            return Ok(());
        }
        db.execute_batch(
            "CREATE TABLE pockref_model_chunks (hash TEXT NOT NULL, chunk_index INTEGER NOT NULL, \
             data BLOB NOT NULL, PRIMARY KEY(hash, chunk_index)) WITHOUT ROWID",
        )?;
        let mut statement = db.prepare("INSERT INTO pockref_model_chunks VALUES (?1, ?2, ?3)")?;
        for (resource, reference) in &self.resources {
            let mut index = 0;
            resource.verify(reference, |bytes| {
                statement.execute(params![resource.hash, index, bytes])?;
                index += 1;
                Ok(())
            })?;
        }
        Ok(())
    }
}

pub(super) fn clear_metadata(metadata: &mut Value) {
    metadata.as_object_mut().unwrap().remove(METADATA_KEY);
}

pub(super) fn read_custom(
    reader: &mut Reader<File>,
    path: &Path,
    scene: &mut Value,
    metadata: &Value,
) -> Result<()> {
    if !reader.marker(b"GLB1")? {
        return Err("missing custom GLB resource block".into());
    }
    let image_count = scene["images"].as_array().unwrap().len();
    let count = reader.count(image_count.min(MAX_ITEMS))?;
    if count == 0 {
        return Err("empty custom GLB resource block".into());
    }
    let mut sources = HashMap::new();
    for _ in 0..count {
        let resource = Resource::new(&reader.utf8()?, reader.u32le()? as u64)?;
        let offset = reader.position()?;
        reader.skip(resource.length)?;
        let reference = resource.source(path, offset)?;
        resource.verify(&reference, |_| Ok(()))?;
        if sources.insert(resource, reference).is_some() {
            return Err("duplicate GLB resource".into());
        }
    }
    let (attached, used) = attach(scene, metadata, |resource| {
        sources
            .get(resource)
            .cloned()
            .ok_or_else(|| "missing GLB resource".into())
    })?;
    if used != count || metadata[METADATA_KEY].as_object().map(|map| map.len()) != Some(attached) {
        return Err("invalid custom GLB associations".into());
    }
    Ok(())
}

pub(super) fn read_v2(
    db: &Connection,
    output: &mut File,
    path: &Path,
    scene: &mut Value,
    metadata: &Value,
) -> Result<()> {
    let Some(models) = metadata.get(METADATA_KEY) else {
        return Ok(());
    };
    let models = models.as_object().ok_or("invalid GLB associations")?;
    let mut missing: HashSet<&str> = models.keys().map(String::as_str).collect();
    for image in scene["images"].as_array().unwrap() {
        missing.remove(text(image, "id", ""));
    }
    if !missing.is_empty() {
        // Desktop deletion can leave stale associations in the private metadata.
        let mut statement = db.prepare("SELECT id FROM items_images")?;
        let mut rows = statement.query([])?;
        while let Some(row) = rows.next()? {
            let id: i64 = row.get(0)?;
            if missing.contains(format!("pur-v2-image-{id}").as_str()) {
                return Err(format!("missing preview for GLB item {id}").into());
            }
        }
    }
    attach(scene, metadata, |resource| {
        let mut statement = db.prepare(
            "SELECT chunk_index, CASE WHEN length(data) BETWEEN 1 AND ?1 THEN data END
             FROM pockref_model_chunks WHERE hash = ?2 ORDER BY chunk_index",
        )?;
        let mut rows = statement.query(params![CHUNK_SIZE, resource.hash])?;
        let offset = output.stream_position()?;
        let mut copied = 0;
        let mut index = 0;
        while let Some(row) = rows.next()? {
            let expected = (resource.length - copied).min(CHUNK_SIZE as u64);
            let bytes = row.get_ref(1)?.as_blob().map_err(|_| "invalid GLB chunk")?;
            if expected == 0 || row.get::<_, i64>(0)? != index || bytes.len() as u64 != expected {
                return Err("invalid GLB chunk length or index".into());
            }
            output.write_all(bytes)?;
            copied += expected;
            index += 1;
        }
        if copied != resource.length {
            return Err("incomplete GLB resource".into());
        }
        let reference = resource.source(path, offset)?;
        resource.verify(&reference, |_| Ok(()))?;
        Ok(reference)
    })?;
    Ok(())
}

fn attach(
    scene: &mut Value,
    metadata: &Value,
    mut resolve: impl FnMut(&Resource) -> Result<Value>,
) -> Result<(usize, usize)> {
    let Some(models) = metadata.get(METADATA_KEY) else {
        return Ok((0, 0));
    };
    let models = models.as_object().ok_or("invalid GLB associations")?;
    let mut resolved = HashMap::new();
    let mut attached = 0;
    for image in scene["images"].as_array_mut().unwrap() {
        let Some(model) = models.get(text(image, "id", "")) else {
            continue;
        };
        let saved = &model["source"];
        let resource = Resource::new(
            saved["hash"].as_str().ok_or("missing GLB hash")?,
            saved["length"].as_u64().ok_or("missing GLB length")?,
        )?;
        let source = match resolved.entry(resource) {
            std::collections::hash_map::Entry::Occupied(entry) => entry.into_mut(),
            std::collections::hash_map::Entry::Vacant(entry) => {
                let reference = resolve(entry.key())?;
                entry.insert(reference)
            }
        };
        let model = json!({"source":source,"view":model["view"]});
        validate_model_3d(&model).map_err(|err| err.to_string())?;
        image["model3D"] = model;
        attached += 1;
    }
    Ok((attached, resolved.len()))
}

fn stream(reference: &Value, mut consume: impl FnMut(&[u8]) -> Result<()>) -> Result<String> {
    let (mut input, offset, length) = region(reference)?;
    if !(MIN_GLB_BYTES..=MAX_GLB_BYTES).contains(&length) {
        return Err("invalid GLB length".into());
    }
    let mut reader = Reader::new(&mut input)?;
    reader.seek(offset)?;
    if !reader.marker(b"glTF")? || reader.u32le()? != 2 || reader.u32le()? as u64 != length {
        return Err("invalid GLB header".into());
    }
    let end = offset + length;
    let mut first = true;
    while reader.position()? < end {
        if end - reader.position()? < 8 {
            return Err("incomplete GLB chunk header".into());
        }
        let size = reader.u32le()? as u64;
        let kind = reader.u32le()?;
        if !size.is_multiple_of(4)
            || size > end - reader.position()?
            || first && (kind != JSON_CHUNK || size == 0)
        {
            return Err("invalid GLB chunk".into());
        }
        reader.skip(size)?;
        first = false;
    }
    input.seek(SeekFrom::Start(offset))?;
    let mut digest = Sha256::new();
    let mut buffer = vec![0; CHUNK_SIZE];
    let mut remaining = length;
    while remaining > 0 {
        let count = remaining.min(CHUNK_SIZE as u64) as usize;
        let bytes = &mut buffer[..count];
        input.read_exact(bytes)?;
        digest.update(&*bytes);
        consume(bytes)?;
        remaining -= count as u64;
    }
    Ok(format!("{:x}", digest.finalize()))
}
