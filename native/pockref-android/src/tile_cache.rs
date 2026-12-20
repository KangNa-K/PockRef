use super::{failure, guarded, NativeResult};
use pockref_core::cache::{CacheRequest, RequestCache, RequestToken};
use std::collections::HashSet;
use std::sync::{Arc, Mutex};

#[derive(Clone, Debug, uniffi::Record)]
pub struct NativeTileLease {
    pub key: String,
    pub generation: u64,
    pub request_id: u64,
}

impl NativeTileLease {
    fn token(&self) -> RequestToken<String> {
        RequestToken {
            key: self.key.clone(),
            generation: self.generation,
            request_id: self.request_id,
        }
    }
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct NativeTileBatch {
    pub requests: Vec<NativeTileLease>,
    pub evicted_keys: Vec<String>,
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct NativeTileCompletion {
    pub accepted: bool,
    pub evicted_keys: Vec<String>,
}

struct State {
    cache: RequestCache<String, ()>,
    resident: HashSet<String>,
}

impl State {
    fn evictions(&mut self) -> Vec<String> {
        let evicted: Vec<_> = self
            .resident
            .iter()
            .filter(|key| !self.cache.cache.contains(key))
            .cloned()
            .collect();
        for key in &evicted {
            self.resident.remove(key);
        }
        evicted
    }
}

/// Owns cache costs and request leases. Android retains the actual Bitmap values.
#[derive(uniffi::Object)]
pub struct NativeTileCache {
    state: Mutex<Option<State>>,
}

impl NativeTileCache {
    fn with_state<T>(&self, action: impl FnOnce(&mut State) -> NativeResult<T>) -> NativeResult<T> {
        guarded(|| {
            let mut state = self
                .state
                .lock()
                .map_err(|_| failure(500, "Tile cache executor poisoned"))?;
            action(
                state
                    .as_mut()
                    .ok_or_else(|| failure(410, "Tile cache is closed"))?,
            )
        })
    }
}

#[uniffi::export]
impl NativeTileCache {
    #[uniffi::constructor]
    pub fn new(budget_bytes: u64) -> NativeResult<Arc<Self>> {
        guarded(|| {
            let budget = usize::try_from(budget_bytes)
                .map_err(|_| failure(400, "Cache budget too large"))?;
            Ok(Arc::new(Self {
                state: Mutex::new(Some(State {
                    cache: RequestCache::new(budget),
                    resident: HashSet::new(),
                })),
            }))
        })
    }

    pub fn prepare(&self, keys: Vec<String>) -> NativeResult<NativeTileBatch> {
        self.with_state(|state| {
            let generation = state
                .cache
                .pending
                .advance_generation(keys.iter().cloned())
                .map_err(|error| failure(422, error))?;
            let mut requests = Vec::new();
            for key in keys {
                if let CacheRequest::Start(token) = state
                    .cache
                    .request(key, generation)
                    .map_err(|error| failure(422, error))?
                {
                    requests.push(NativeTileLease {
                        key: token.key,
                        generation: token.generation,
                        request_id: token.request_id,
                    });
                }
            }
            Ok(NativeTileBatch {
                requests,
                evicted_keys: state.evictions(),
            })
        })
    }

    pub fn complete(
        &self,
        lease: NativeTileLease,
        bytes: u64,
    ) -> NativeResult<NativeTileCompletion> {
        self.with_state(|state| {
            let bytes =
                usize::try_from(bytes).map_err(|_| failure(400, "Bitmap cost too large"))?;
            let accepted = state.cache.complete(&lease.token(), (), bytes);
            if accepted {
                state.resident.insert(lease.key);
            }
            Ok(NativeTileCompletion {
                accepted,
                evicted_keys: state.evictions(),
            })
        })
    }

    pub fn fail(&self, lease: NativeTileLease) -> NativeResult<()> {
        self.with_state(|state| {
            state.cache.pending.fail(&lease.token());
            Ok(())
        })
    }

    pub fn pending_count(&self) -> NativeResult<u64> {
        self.with_state(|state| Ok(state.cache.pending.len() as u64))
    }

    pub fn close_cache(&self) -> NativeResult<()> {
        guarded(|| {
            self.state
                .lock()
                .map_err(|_| failure(500, "Tile cache executor poisoned"))?
                .take();
            Ok(())
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn eviction_and_late_completion_keep_host_handles_consistent() {
        let cache = NativeTileCache::new(8).unwrap();
        let first = cache.prepare(vec!["a".into()]).unwrap().requests.remove(0);
        assert!(cache.prepare(vec!["a".into()]).unwrap().requests.is_empty());
        assert!(cache.complete(first, 8).unwrap().accepted);
        let second = cache.prepare(vec!["b".into()]).unwrap().requests.remove(0);
        assert_eq!(cache.complete(second, 8).unwrap().evicted_keys, vec!["a"]);
        let stale = cache.prepare(vec!["c".into()]).unwrap().requests.remove(0);
        cache.prepare(Vec::new()).unwrap();
        assert!(!cache.complete(stale, 1).unwrap().accepted);
        assert_eq!(cache.pending_count().unwrap(), 0);
    }
}
