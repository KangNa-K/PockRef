use crate::model::{invalid, CoreError};
use std::collections::{HashMap, HashSet};

pub const DECODE_LADDER: [u32; 6] = [128, 256, 512, 1024, 2048, 4096];

pub fn decode_level(target: u32, maximum: u32) -> u32 {
    if maximum >= 6 {
        return 6;
    }
    DECODE_LADDER[..=maximum as usize]
        .iter()
        .position(|side| *side >= target)
        .map_or(maximum, |index| index as u32)
}

struct Entry {
    bytes: u64,
    access: u64,
}

/// The host retains bitmap handles. Protected viewport entries keep the same
/// lifetime as the Android working set, including when they exceed its budget.
pub struct BitmapWorkingSet {
    entries: HashMap<String, Entry>,
    clock: u64,
    maximum_count: usize,
    maximum_bytes: u64,
}

impl BitmapWorkingSet {
    pub fn new(maximum_count: usize, maximum_bytes: u64) -> Self {
        Self {
            entries: HashMap::new(),
            clock: 0,
            maximum_count,
            maximum_bytes,
        }
    }

    pub fn update(
        &mut self,
        cached: Vec<(String, u64)>,
        protected: Vec<String>,
    ) -> Result<Vec<String>, CoreError> {
        let cached_ids: HashSet<_> = cached.iter().map(|(id, _)| id.as_str()).collect();
        if cached_ids.len() != cached.len() || cached.iter().any(|(_, bytes)| *bytes == 0) {
            return Err(invalid("bitmap entries need unique IDs and positive costs"));
        }
        self.entries
            .retain(|id, _| cached_ids.contains(id.as_str()));
        for (id, bytes) in cached {
            if let Some(entry) = self.entries.get_mut(&id) {
                entry.bytes = bytes;
            } else {
                let access = self.next_access();
                self.entries.insert(id, Entry { bytes, access });
            }
        }
        let protected_ids: HashSet<_> = protected.iter().map(String::as_str).collect();
        for id in &protected {
            if self.entries.contains_key(id) {
                let access = self.next_access();
                self.entries.get_mut(id).unwrap().access = access;
            }
        }
        let mut cost: u128 = self.entries.values().map(|entry| entry.bytes as u128).sum();
        let mut evicted = Vec::new();
        while self.entries.len() > self.maximum_count || cost > self.maximum_bytes as u128 {
            let Some((id, _)) = self
                .entries
                .iter()
                .filter(|(id, _)| !protected_ids.contains(id.as_str()))
                .min_by_key(|(_, entry)| entry.access)
            else {
                break;
            };
            let id = id.clone();
            cost -= self.entries.remove(&id).unwrap().bytes as u128;
            evicted.push(id);
        }
        Ok(evicted)
    }

    fn next_access(&mut self) -> u64 {
        if self.clock == u64::MAX {
            let mut order: Vec<_> = self
                .entries
                .iter()
                .map(|(id, entry)| (id.clone(), entry.access))
                .collect();
            order.sort_by_key(|(_, access)| *access);
            self.clock = 0;
            for (id, _) in order {
                self.clock += 1;
                self.entries.get_mut(&id).unwrap().access = self.clock;
            }
        }
        self.clock += 1;
        self.clock
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ladder_uses_the_smallest_allowed_rung() {
        for maximum in 0..6 {
            for target in [1, 128, 129, 256, 513, 2048, 4097, u32::MAX] {
                let expected = DECODE_LADDER
                    .iter()
                    .take(maximum as usize + 1)
                    .position(|side| *side >= target)
                    .map_or(maximum, |value| value as u32);
                assert_eq!(decode_level(target, maximum), expected);
            }
        }
        assert_eq!(decode_level(1, 6), 6);
    }

    #[test]
    fn protected_entries_and_access_order_match_android() {
        let mut cache = BitmapWorkingSet::new(2, 8);
        let entries = || vec![("a".into(), 4), ("b".into(), 4), ("c".into(), 4)];
        assert_eq!(
            cache.update(entries(), vec!["a".into()]).unwrap(),
            vec!["b"]
        );
        assert_eq!(
            cache
                .update(vec![("a".into(), 4), ("c".into(), 4)], vec!["c".into()])
                .unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            cache.update(entries(), vec!["b".into()]).unwrap(),
            vec!["a"]
        );
        let all = vec!["a".into(), "b".into(), "c".into()];
        assert!(cache.update(entries(), all).unwrap().is_empty());
        assert_eq!(
            cache.update(Vec::new(), Vec::new()).unwrap(),
            Vec::<String>::new()
        );
    }
}
