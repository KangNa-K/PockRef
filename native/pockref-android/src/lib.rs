use pockref_core::engine::SceneEngine;
use serde_json::Value;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::{Arc, Mutex};

mod cache_bridge;
mod geometry_bridge;
mod snap_bridge;
mod tile_cache;

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum NativeCoreError {
    #[error("Core error v1/{code}: {detail}")]
    Failure { code: u32, detail: String },
}

type NativeResult<T> = Result<T, NativeCoreError>;

fn failure(code: u32, message: impl ToString) -> NativeCoreError {
    NativeCoreError::Failure {
        code,
        detail: message.to_string(),
    }
}

fn guarded<T>(operation: impl FnOnce() -> NativeResult<T>) -> NativeResult<T> {
    catch_unwind(AssertUnwindSafe(operation))
        .unwrap_or_else(|_| Err(failure(500, "Rust panic contained at the scene boundary")))
}

fn parse_json(json: &str) -> NativeResult<Value> {
    serde_json::from_str(json).map_err(|error| failure(400, error))
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct NativeSnapshot {
    pub revision: u64,
    pub scene_json: String,
    pub can_undo: bool,
    pub can_redo: bool,
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct NativePatch {
    pub previous_revision: u64,
    pub revision: u64,
    pub images_json: String,
    pub removed_image_ids: Vec<String>,
    pub image_order: Option<Vec<String>>,
    pub groups_json: Option<String>,
    pub markup_json: Option<String>,
    pub metadata_json: Option<String>,
    pub can_undo: bool,
    pub can_redo: bool,
}

#[derive(Clone, Copy, Debug, uniffi::Record)]
pub struct NativeRect {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
}

#[derive(Clone, Copy, Debug, uniffi::Record)]
pub struct NativeSize {
    pub width: f32,
    pub height: f32,
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct NativeTile {
    pub image_id: String,
    pub column: u32,
    pub row: u32,
    pub source_left: u32,
    pub source_top: u32,
    pub source_width: u32,
    pub source_height: u32,
}

fn native_snapshot(snapshot: pockref_core::model::SceneSnapshot) -> NativeSnapshot {
    NativeSnapshot {
        revision: snapshot.revision,
        scene_json: snapshot.scene.to_string(),
        can_undo: snapshot.can_undo,
        can_redo: snapshot.can_redo,
    }
}

fn native_patch(patch: pockref_core::model::ScenePatch) -> NativePatch {
    NativePatch {
        previous_revision: patch.previous_revision,
        revision: patch.revision,
        images_json: Value::Array(patch.images).to_string(),
        removed_image_ids: patch.removed_image_ids,
        image_order: patch.image_order,
        groups_json: patch.groups.map(|value| value.to_string()),
        markup_json: patch.markup.map(|value| value.to_string()),
        metadata_json: patch.metadata.map(|value| value.to_string()),
        can_undo: patch.can_undo,
        can_redo: patch.can_redo,
    }
}

/// The mutex is also the ordering boundary for edit, gesture, history and save.
#[derive(uniffi::Object)]
pub struct RustSceneSession {
    engine: Mutex<Option<SceneEngine>>,
}

impl RustSceneSession {
    fn with_engine<T>(
        &self,
        operation: impl FnOnce(&mut SceneEngine) -> NativeResult<T>,
    ) -> NativeResult<T> {
        guarded(|| {
            let mut guard = self
                .engine
                .lock()
                .map_err(|_| failure(500, "Scene executor poisoned"))?;
            let engine = guard
                .as_mut()
                .ok_or_else(|| failure(410, "Scene is closed"))?;
            operation(engine)
        })
    }
}

#[uniffi::export]
impl RustSceneSession {
    #[uniffi::constructor]
    pub fn new(initial_scene_json: String) -> NativeResult<Arc<Self>> {
        guarded(|| {
            let engine = SceneEngine::new(parse_json(&initial_scene_json)?)
                .map_err(|error| failure(422, error))?;
            Ok(Arc::new(Self {
                engine: Mutex::new(Some(engine)),
            }))
        })
    }

    pub fn snapshot(&self) -> NativeResult<NativeSnapshot> {
        self.with_engine(|engine| Ok(native_snapshot(engine.snapshot())))
    }

    pub fn synchronize(&self, scene_json: String) -> NativeResult<NativeSnapshot> {
        self.with_engine(|engine| {
            engine
                .synchronize(parse_json(&scene_json)?)
                .map_err(|error| failure(422, error))?;
            Ok(native_snapshot(engine.snapshot()))
        })
    }

    pub fn apply(&self, command_json: String) -> NativeResult<NativePatch> {
        self.with_engine(|engine| {
            engine
                .apply(parse_json(&command_json)?)
                .map(native_patch)
                .map_err(|error| failure(422, error))
        })
    }

    pub fn apply_gesture_batch(&self, samples: Vec<String>) -> NativeResult<NativePatch> {
        self.with_engine(|engine| {
            let samples = samples
                .iter()
                .map(|json| parse_json(json))
                .collect::<NativeResult<Vec<_>>>()?;
            engine
                .apply_gesture_batch(samples)
                .map(native_patch)
                .map_err(|error| failure(422, error))
        })
    }

    pub fn plan_visible_tiles(
        &self,
        image_json: String,
        viewport: NativeRect,
    ) -> NativeResult<Vec<NativeTile>> {
        self.with_engine(|_| visible_tiles(image_json, viewport))
    }

    pub fn open_scene(&self, path: String) -> NativeResult<NativeSnapshot> {
        self.with_engine(|engine| {
            let scene = pockref_core::codec::read_scene(Path::new(&path))
                .map_err(|error| failure(415, error))?;
            engine
                .synchronize(scene)
                .map_err(|error| failure(422, error))?;
            Ok(native_snapshot(engine.snapshot()))
        })
    }

    pub fn open_scene_in(&self, path: String, directory: String) -> NativeResult<NativeSnapshot> {
        self.with_engine(|engine| {
            let scene = pockref_core::codec::read_scene_in(Path::new(&path), Path::new(&directory))
                .map_err(|error| failure(415, error))?;
            engine
                .synchronize(scene)
                .map_err(|error| failure(422, error))?;
            Ok(native_snapshot(engine.snapshot()))
        })
    }

    pub fn save(&self, path: String, format: String) -> NativeResult<()> {
        self.with_engine(|engine| {
            pockref_core::codec::write_scene(Path::new(&path), &engine.snapshot().scene, &format)
                .map_err(|error| failure(507, error))
        })
    }

    pub fn close_session(&self) -> NativeResult<()> {
        guarded(|| {
            self.engine
                .lock()
                .map_err(|_| failure(500, "Scene executor poisoned"))?
                .take();
            Ok(())
        })
    }
}

#[uniffi::export]
pub fn create_scene() -> NativeResult<Arc<RustSceneSession>> {
    RustSceneSession::new(
        serde_json::json!({
            "version": 4, "name": "Untitled", "images": [], "groups": [],
            "markupStrokes": [], "markupTexts": [], "markupLayers": []
        })
        .to_string(),
    )
}

#[uniffi::export]
pub fn rotated_footprint(
    width: f32,
    height: f32,
    rotation_degrees: f32,
) -> NativeResult<NativeSize> {
    guarded(|| {
        if !width.is_finite()
            || !height.is_finite()
            || !rotation_degrees.is_finite()
            || width < 0.0
            || height < 0.0
        {
            return Err(failure(400, "Invalid rectangle dimensions or rotation"));
        }
        let angle = f64::from(rotation_degrees).to_radians();
        let cos = angle.cos().abs() as f32;
        let sin = angle.sin().abs() as f32;
        Ok(NativeSize {
            width: cos * width + sin * height,
            height: sin * width + cos * height,
        })
    })
}

#[uniffi::export]
pub fn visible_tiles(image_json: String, viewport: NativeRect) -> NativeResult<Vec<NativeTile>> {
    guarded(|| {
        let image = parse_json(&image_json)?;
        // The core validates finite coordinates and clips the viewport before enumeration.
        let requests = pockref_core::geometry::visible_tiles(
            &image,
            pockref_core::geometry::Rect {
                left: f64::from(viewport.left),
                top: f64::from(viewport.top),
                right: f64::from(viewport.right),
                bottom: f64::from(viewport.bottom),
            },
        )
        .map_err(|error| failure(422, error))?;
        Ok(requests
            .into_iter()
            .map(|request| NativeTile {
                image_id: request.image_id,
                column: request.column,
                row: request.row,
                source_left: request.source_left,
                source_top: request.source_top,
                source_width: request.source_width,
                source_height: request.source_height,
            })
            .collect())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn closed_session_reports_error_and_close_is_idempotent() {
        let session = create_scene().unwrap();
        session.close_session().unwrap();
        session.close_session().unwrap();
        assert!(session.snapshot().is_err());
    }

    #[test]
    fn bad_json_returns_a_versioned_error() {
        assert!(RustSceneSession::new("{".to_string()).is_err());
    }

    #[test]
    fn contains_panics_at_boundary() {
        let result: NativeResult<()> = guarded(|| panic!("test panic"));
        assert!(matches!(
            result,
            Err(NativeCoreError::Failure { code: 500, .. })
        ));
    }

    #[test]
    fn concurrent_callers_receive_a_contiguous_revision_sequence() {
        let session = create_scene().unwrap();
        let workers: Vec<_> = (0..8)
            .map(|worker| {
                let session = Arc::clone(&session);
                std::thread::spawn(move || {
                    (0..32)
                        .map(|index| {
                            let patch = session.apply(serde_json::json!({
                        "type":"setMetadata", "metadata":{"name":format!("{worker}-{index}")}
                    }).to_string()).unwrap();
                            (patch.previous_revision, patch.revision)
                        })
                        .collect::<Vec<_>>()
                })
            })
            .collect();
        let mut revisions: Vec<_> = workers
            .into_iter()
            .flat_map(|worker| worker.join().unwrap())
            .collect();
        revisions.sort_unstable();
        for (index, pair) in revisions.into_iter().enumerate() {
            assert_eq!(pair, (index as u64, index as u64 + 1));
        }
        assert_eq!(session.snapshot().unwrap().revision, 256);
    }
}
