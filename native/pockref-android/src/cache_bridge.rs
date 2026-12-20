use super::{failure, guarded, NativeResult};
use pockref_core::bitmap_policy::{decode_level, BitmapWorkingSet};
use std::sync::{Arc, Mutex};

#[derive(Clone, uniffi::Record)]
pub struct NativeBitmapCost {
    pub image_id: String,
    pub bytes: u64,
}

#[derive(uniffi::Object)]
pub struct NativeBitmapWorkingSet {
    state: Mutex<Option<BitmapWorkingSet>>,
}

#[uniffi::export]
impl NativeBitmapWorkingSet {
    #[uniffi::constructor]
    pub fn new(maximum_count: u32, maximum_bytes: u64) -> NativeResult<Arc<Self>> {
        guarded(|| {
            Ok(Arc::new(Self {
                state: Mutex::new(Some(BitmapWorkingSet::new(
                    maximum_count as usize,
                    maximum_bytes,
                ))),
            }))
        })
    }

    pub fn update(
        &self,
        cached: Vec<NativeBitmapCost>,
        protected: Vec<String>,
    ) -> NativeResult<Vec<String>> {
        guarded(|| {
            self.state
                .lock()
                .map_err(|_| failure(500, "Bitmap executor poisoned"))?
                .as_mut()
                .ok_or_else(|| failure(410, "Bitmap working set is closed"))?
                .update(
                    cached
                        .into_iter()
                        .map(|entry| (entry.image_id, entry.bytes))
                        .collect(),
                    protected,
                )
                .map_err(|error| failure(422, error))
        })
    }

    pub fn close_cache(&self) -> NativeResult<()> {
        guarded(|| {
            self.state
                .lock()
                .map_err(|_| failure(500, "Bitmap executor poisoned"))?
                .take();
            Ok(())
        })
    }
}

#[uniffi::export]
pub fn plan_decode_level(target_side: u32, maximum_level: u32) -> NativeResult<u32> {
    guarded(|| Ok(decode_level(target_side, maximum_level)))
}
