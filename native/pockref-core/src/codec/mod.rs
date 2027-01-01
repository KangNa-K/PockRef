//! PUR interoperability using the Kotlin camelCase scene JSON contract.
//!
//! Image sources are bounded, file-backed regions. Custom/legacy reads reference
//! the input itself. V2 blobs and embedded watermarks are extracted to persisted
//! temporary files and returned in `sourceFiles` (an array of absolute paths).
//! These files intentionally outlive this module and its file handles. The caller
//! must retain them until every scene/image reader is closed, then remove them.
//! An unsuccessful read removes its own extraction files.
//!
//! Unsupported native annotations and masks return `unsupported: ...`, allowing
//! the platform codec to take over. The codec performs ordinary container I/O.
//!
//! Custom PRFA versions 1 through 8 are readable. Scenes with GLBs use version 8. Legacy
//! supports the 20-byte image index with unmasked raster transforms. Its 12-byte
//! desktop records, native item kinds, cropped saves, annotation overlay saves
//! and WebP conversion require the platform codec. Packed wide-gamut Compose
//! colors also require platform conversion for custom and legacy containers.
//!
//! PureRef V2 supports normal SQLite containers, rectangular crops and affine
//! image/group transforms. Nested or mixed-content groups, projective/sheared
//! images, external image data and nonrectangular masks return unsupported.
//! Native notes/drawings require fingerprint-verified shared metadata. Older
//! Kotlin native annotations therefore use the platform fallback. SQLite writes
//! support each image up to i32::MAX bytes and accept a caller-generated JPEG
//! preview, with a neutral JPEG fallback for host callers.

mod binary;
mod custom;
mod legacy;
mod markup;
mod models;
mod qt;
mod scene;
mod v2;

use std::fmt;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use serde_json::Value;
use tempfile::NamedTempFile;

type Result<T> = std::result::Result<T, Error>;

#[derive(Debug)]
struct Error(String);

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        self.0.fmt(f)
    }
}

impl std::error::Error for Error {}

macro_rules! error_from {
    ($($ty:ty),*) => {$(
        impl From<$ty> for Error {
            fn from(value: $ty) -> Self { Self(value.to_string()) }
        }
    )*};
}

error_from!(
    std::io::Error,
    serde_json::Error,
    rusqlite::Error,
    String,
    &str
);

fn unsupported(message: &str) -> Error {
    Error(format!("unsupported: {message}"))
}

/// Read a normal custom, legacy, or PureRef 2.x scene using the host temporary
/// directory. Android callers should provide their cache directory to
/// [`read_scene_in`].
pub fn read_scene(path: &Path) -> std::result::Result<Value, String> {
    read_scene_in(path, &std::env::temp_dir())
}

/// Read using an application-owned, writable cache directory. Extracted source
/// files remain valid after this call and after a reader/session is closed.
/// The directory must already exist. The caller owns removal of `sourceFiles`
/// after externalizing the regions or closing all consumers of those files.
pub fn read_scene_in(path: &Path, work_dir: &Path) -> std::result::Result<Value, String> {
    read(path, work_dir).map_err(|error| error.to_string())
}

fn read(path: &Path, work_dir: &Path) -> Result<Value> {
    let path = path.canonicalize()?;
    let mut file = File::open(&path)?;
    let mut magic = [0; 4];
    file.read_exact(&mut magic)?;
    file.seek(SeekFrom::Start(0))?;
    let mut sources = Sources::new(work_dir)?;
    let mut scene = if &magic == b"PRFA" {
        custom::read(&path, file, &mut sources)?
    } else {
        let mut reader = binary::Reader::new(file)?;
        let version = reader.utf16()?;
        if version.starts_with("2.") {
            v2::read(&path, reader, &mut sources)?
        } else if version.starts_with("1.") {
            legacy::read(&path, reader, &mut sources)?
        } else {
            return Err(unsupported("unrecognized PUR container version"));
        }
    };
    scene::validate(&scene)?;
    markup::validate(&scene)?;
    sources.finish(&mut scene)?;
    Ok(scene)
}

/// Atomically save a scene. Accepted format names are `custom`, `legacy`, and
/// `pureRefV2`. Input regions are copied while the old destination still exists.
/// For V2 saves, `nativeV2ThumbnailSource` optionally supplies a `{path,offset,length}`
/// file reference to a structurally validated JPEG of at most 1 MiB. The caller
/// owns its lifetime through this call. This option is omitted from saved metadata.
pub fn write_scene(path: &Path, scene: &Value, format: &str) -> std::result::Result<(), String> {
    write(path, scene, format).map_err(|error| error.to_string())
}

fn write(path: &Path, scene: &Value, format: &str) -> Result<()> {
    if !matches!(format, "custom" | "legacy" | "pureRefV2") {
        return Err(unsupported("format must be custom, legacy, or pureRefV2"));
    }
    scene::validate(scene)?;
    let parent = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let mut temporary = NamedTempFile::new_in(parent)?;
    match format {
        "custom" => custom::write(temporary.as_file_mut(), scene)?,
        "legacy" => legacy::write(temporary.as_file_mut(), scene)?,
        "pureRefV2" => v2::write(temporary.as_file_mut(), scene, parent)?,
        _ => unreachable!(),
    }
    temporary.as_file_mut().flush()?;
    temporary.as_file().sync_all()?;
    temporary
        .persist(path)
        .map_err(|error| Error(error.to_string()))?;
    File::open(parent)?.sync_all()?;
    Ok(())
}

struct Sources {
    directory: PathBuf,
    files: Vec<NamedTempFile>,
}

impl Sources {
    fn new(directory: &Path) -> Result<Self> {
        let directory = directory.canonicalize()?;
        if !directory.is_dir() {
            return Err("work_dir must be a directory".into());
        }
        Ok(Self {
            directory,
            files: Vec::new(),
        })
    }

    fn create(&mut self) -> Result<&mut NamedTempFile> {
        self.files.push(
            tempfile::Builder::new()
                .prefix("pockref-source-")
                .suffix(".bin")
                .tempfile_in(&self.directory)?,
        );
        Ok(self.files.last_mut().unwrap())
    }

    fn bytes(&mut self, bytes: &[u8]) -> Result<Value> {
        let file = self.create()?;
        file.write_all(bytes)?;
        scene::source(file.path(), 0, bytes.len() as u64)
    }

    fn finish(mut self, scene: &mut Value) -> Result<()> {
        // Persist only after parsing succeeds, and roll back partial keeps.
        let mut paths: Vec<PathBuf> = Vec::new();
        for temporary in self.files.drain(..) {
            if let Err(error) = temporary.as_file().sync_all() {
                for path in paths {
                    let _ = std::fs::remove_file(path);
                }
                return Err(error.into());
            }
            match temporary.keep() {
                Ok((_, path)) => paths.push(path),
                Err(error) => {
                    for path in paths {
                        let _ = std::fs::remove_file(path);
                    }
                    return Err(Error(error.to_string()));
                }
            }
        }
        if !paths.is_empty() {
            scene["sourceFiles"] = serde_json::to_value(paths)?;
        }
        Ok(())
    }
}
