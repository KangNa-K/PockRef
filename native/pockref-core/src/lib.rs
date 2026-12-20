//! Platform-independent scene editing, geometry, file codecs and bounded caches.
pub mod bitmap_policy;
pub mod cache;
pub mod codec;
pub mod engine;
pub mod geometry;
pub mod model;

pub use engine::SceneEngine;
pub use model::{CoreError, ScenePatch, SceneSnapshot};
