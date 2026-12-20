//! Byte-budgeted LRU and generation-aware asynchronous request coalescing.
//! Values may be host bitmap handles or owned bytes. The host reports their cost.
use crate::model::{invalid, CoreError};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::hash::Hash;

struct Entry<V> {
    value: V,
    bytes: usize,
    tick: u64,
}

pub struct ByteLru<K, V> {
    entries: HashMap<K, Entry<V>>,
    order: BTreeMap<u64, K>,
    budget: usize,
    used: usize,
    clock: u64,
}

impl<K: Clone + Eq + Hash, V> ByteLru<K, V> {
    pub fn new(budget_bytes: usize) -> Self {
        Self {
            entries: HashMap::new(),
            order: BTreeMap::new(),
            budget: budget_bytes,
            used: 0,
            clock: 0,
        }
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }
    pub fn used_bytes(&self) -> usize {
        self.used
    }
    pub fn budget_bytes(&self) -> usize {
        self.budget
    }
    pub fn contains(&self, key: &K) -> bool {
        self.entries.contains_key(key)
    }
    pub fn peek(&self, key: &K) -> Option<&V> {
        self.entries.get(key).map(|entry| &entry.value)
    }

    pub fn get(&mut self, key: &K) -> Option<&V> {
        let tick = self.entries.get(key)?.tick;
        self.order.remove(&tick);
        let tick = self.next_tick();
        self.order.insert(tick, key.clone());
        let entry = self.entries.get_mut(key).unwrap();
        entry.tick = tick;
        Some(&entry.value)
    }

    /// Returns false if the item cannot fit. Existing entries survive rejection.
    /// Zero-cost entries are rejected to keep entry count bounded by the budget.
    pub fn insert(&mut self, key: K, value: V, bytes: usize) -> bool {
        if bytes == 0 || bytes > self.budget {
            return false;
        }
        self.remove(&key);
        while self.used > self.budget - bytes {
            let Some((_, oldest)) = self.order.first_key_value() else {
                break;
            };
            let oldest = oldest.clone();
            self.remove(&oldest);
        }
        let tick = self.next_tick();
        self.used += bytes;
        self.order.insert(tick, key.clone());
        self.entries.insert(key, Entry { value, bytes, tick });
        true
    }

    pub fn remove(&mut self, key: &K) -> Option<V> {
        let entry = self.entries.remove(key)?;
        self.order.remove(&entry.tick);
        self.used -= entry.bytes;
        Some(entry.value)
    }

    pub fn set_budget(&mut self, budget_bytes: usize) {
        self.budget = budget_bytes;
        while self.used > self.budget {
            let Some((_, oldest)) = self.order.first_key_value() else {
                break;
            };
            let oldest = oldest.clone();
            self.remove(&oldest);
        }
    }

    pub fn clear(&mut self) {
        self.entries.clear();
        self.order.clear();
        self.used = 0;
    }

    fn next_tick(&mut self) -> u64 {
        if self.clock == u64::MAX {
            let order = std::mem::take(&mut self.order);
            self.clock = 0;
            for (_, key) in order {
                self.clock += 1;
                self.entries.get_mut(&key).unwrap().tick = self.clock;
                self.order.insert(self.clock, key);
            }
        }
        self.clock += 1;
        self.clock
    }
}

/// A unique lease identifies a single attempt, even after failure and retry in
/// the same viewport generation. Late completions cannot finish a newer attempt.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RequestToken<K> {
    pub key: K,
    pub generation: u64,
    pub request_id: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RequestDecision<K> {
    Start(RequestToken<K>),
    Coalesced,
    Stale,
}

struct Pending {
    request_id: u64,
    started_generation: u64,
    wanted_generation: u64,
}

pub struct PendingRequests<K> {
    generation: u64,
    next_id: u64,
    entries: HashMap<K, Pending>,
}

impl<K: Clone + Eq + Hash> Default for PendingRequests<K> {
    fn default() -> Self {
        Self::new()
    }
}

impl<K: Clone + Eq + Hash> PendingRequests<K> {
    pub fn new() -> Self {
        Self {
            generation: 0,
            next_id: 0,
            entries: HashMap::new(),
        }
    }
    pub fn generation(&self) -> u64 {
        self.generation
    }
    pub fn len(&self) -> usize {
        self.entries.len()
    }
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    /// Carry still-needed requests into a new viewport, coalescing their work.
    /// The caller cancels dropped native jobs when its platform supports that.
    pub fn advance_generation(
        &mut self,
        wanted: impl IntoIterator<Item = K>,
    ) -> Result<u64, CoreError> {
        let generation = self
            .generation
            .checked_add(1)
            .ok_or_else(|| invalid("request generation exhausted"))?;
        let wanted: HashSet<_> = wanted.into_iter().collect();
        self.entries.retain(|key, pending| {
            if wanted.contains(key) {
                pending.wanted_generation = generation;
                true
            } else {
                false
            }
        });
        self.generation = generation;
        Ok(generation)
    }

    pub fn request(&mut self, key: K, generation: u64) -> Result<RequestDecision<K>, CoreError> {
        if generation != self.generation {
            return Ok(RequestDecision::Stale);
        }
        if self.entries.contains_key(&key) {
            return Ok(RequestDecision::Coalesced);
        }
        let request_id = self
            .next_id
            .checked_add(1)
            .ok_or_else(|| invalid("request id exhausted"))?;
        self.next_id = request_id;
        self.entries.insert(
            key.clone(),
            Pending {
                request_id,
                started_generation: generation,
                wanted_generation: generation,
            },
        );
        Ok(RequestDecision::Start(RequestToken {
            key,
            generation,
            request_id,
        }))
    }

    /// Returns true only for a currently wanted, matching completion.
    pub fn complete(&mut self, token: &RequestToken<K>) -> bool {
        let Some(pending) = self.entries.get(&token.key) else {
            return false;
        };
        if pending.request_id != token.request_id || pending.started_generation != token.generation
        {
            return false;
        }
        let wanted = pending.wanted_generation == self.generation;
        self.entries.remove(&token.key);
        wanted
    }

    pub fn fail(&mut self, token: &RequestToken<K>) -> bool {
        self.complete(token)
    }
    pub fn cancel(&mut self, key: &K) -> bool {
        self.entries.remove(key).is_some()
    }
    pub fn clear(&mut self) {
        self.entries.clear();
    }
}

/// Keys must include immutable source identity and decode parameters as well as
/// the tile coordinate. Reusing an image ID alone across sources is insufficient.
pub struct RequestCache<K, V> {
    pub cache: ByteLru<K, V>,
    pub pending: PendingRequests<K>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CacheRequest<K> {
    Cached,
    Start(RequestToken<K>),
    Coalesced,
    Stale,
}

impl<K: Clone + Eq + Hash, V> RequestCache<K, V> {
    pub fn new(budget_bytes: usize) -> Self {
        Self {
            cache: ByteLru::new(budget_bytes),
            pending: PendingRequests::new(),
        }
    }

    pub fn request(&mut self, key: K, generation: u64) -> Result<CacheRequest<K>, CoreError> {
        if generation != self.pending.generation() {
            return Ok(CacheRequest::Stale);
        }
        if self.cache.get(&key).is_some() {
            return Ok(CacheRequest::Cached);
        }
        Ok(match self.pending.request(key, generation)? {
            RequestDecision::Start(token) => CacheRequest::Start(token),
            RequestDecision::Coalesced => CacheRequest::Coalesced,
            RequestDecision::Stale => CacheRequest::Stale,
        })
    }

    pub fn complete(&mut self, token: &RequestToken<K>, value: V, bytes: usize) -> bool {
        if !self.pending.complete(token) {
            return false;
        }
        self.cache.insert(token.key.clone(), value, bytes)
    }
}
