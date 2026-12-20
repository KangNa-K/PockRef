use pockref_core::cache::*;

fn start<K: std::fmt::Debug>(decision: RequestDecision<K>) -> RequestToken<K> {
    match decision {
        RequestDecision::Start(token) => token,
        other => panic!("expected start, got {other:?}"),
    }
}

#[test]
fn cache_enforces_byte_budget_and_lru_access_order() {
    let mut cache = ByteLru::new(10);
    assert!(cache.insert("a", 1, 4));
    assert!(cache.insert("b", 2, 4));
    assert_eq!(cache.get(&"a"), Some(&1));
    assert!(cache.insert("c", 3, 4));
    assert!(cache.contains(&"a") && cache.contains(&"c"));
    assert!(!cache.contains(&"b"));
    assert_eq!(cache.used_bytes(), 8);
}

#[test]
fn peek_does_not_refresh_and_replacement_updates_weight() {
    let mut cache = ByteLru::new(10);
    cache.insert("a", 1, 4);
    cache.insert("b", 2, 4);
    assert_eq!(cache.peek(&"a"), Some(&1));
    cache.insert("c", 3, 4);
    assert!(!cache.contains(&"a"));
    cache.insert("b", 20, 2);
    assert_eq!(cache.used_bytes(), 6);
    assert_eq!(cache.get(&"b"), Some(&20));
}

#[test]
fn oversized_replacement_is_rejected_without_evicting_old_value() {
    let mut cache = ByteLru::new(10);
    cache.insert("a", 1, 4);
    assert!(!cache.insert("a", 2, 11));
    assert_eq!(cache.peek(&"a"), Some(&1));
    assert!(!cache.insert("b", 2, 0));
    assert_eq!(cache.len(), 1);
}

#[test]
fn resize_remove_and_clear_have_exact_accounting() {
    let mut cache = ByteLru::new(100);
    for id in 0..10 {
        cache.insert(id, id, 10);
    }
    cache.set_budget(25);
    assert_eq!(cache.used_bytes(), 20);
    assert_eq!(cache.len(), 2);
    assert_eq!(cache.remove(&9), Some(9));
    assert_eq!(cache.used_bytes(), 10);
    cache.clear();
    assert_eq!(cache.used_bytes(), 0);
    assert!(cache.is_empty());
    cache.set_budget(0);
    assert!(!cache.insert(1, 1, 1));
}

#[test]
fn repeated_requests_are_coalesced_until_completion() {
    let mut pending = PendingRequests::new();
    let token = start(pending.request("a", 0).unwrap());
    for _ in 0..10 {
        assert_eq!(pending.request("a", 0).unwrap(), RequestDecision::Coalesced);
    }
    assert_eq!(pending.len(), 1);
    assert!(pending.complete(&token));
    assert!(!pending.complete(&token));
    assert!(pending.is_empty());
}

#[test]
fn generation_carries_wanted_work_and_drops_stale_results() {
    let mut pending = PendingRequests::new();
    let a = start(pending.request("a", 0).unwrap());
    let b = start(pending.request("b", 0).unwrap());
    let generation = pending.advance_generation(["a"]).unwrap();
    assert_eq!(generation, 1);
    assert_eq!(
        pending.request("a", generation).unwrap(),
        RequestDecision::Coalesced
    );
    assert_eq!(pending.request("c", 0).unwrap(), RequestDecision::Stale);
    assert!(!pending.complete(&b));
    assert!(pending.complete(&a));
}

#[test]
fn failed_request_retry_is_immune_to_old_completion_in_same_generation() {
    let mut pending = PendingRequests::new();
    let old = start(pending.request("a", 0).unwrap());
    assert!(pending.fail(&old));
    let retry = start(pending.request("a", 0).unwrap());
    assert_ne!(old.request_id, retry.request_id);
    assert!(!pending.complete(&old));
    assert_eq!(pending.len(), 1);
    assert!(pending.complete(&retry));
}

#[test]
fn canceled_then_rerequested_key_rejects_previous_generation_completion() {
    let mut pending = PendingRequests::new();
    let old = start(pending.request("a", 0).unwrap());
    pending.advance_generation([]).unwrap();
    let generation = pending.advance_generation(["a"]).unwrap();
    let retry = start(pending.request("a", generation).unwrap());
    assert!(!pending.complete(&old));
    assert!(pending.complete(&retry));
}

#[test]
fn request_cache_caches_only_current_completions_and_retries_oversized_items() {
    let mut cache = RequestCache::new(10);
    let token = match cache.request("a", 0).unwrap() {
        CacheRequest::Start(token) => token,
        _ => panic!(),
    };
    assert_eq!(cache.request("a", 0).unwrap(), CacheRequest::Coalesced);
    assert!(cache.complete(&token, vec![1, 2, 3], 3));
    assert_eq!(cache.request("a", 0).unwrap(), CacheRequest::Cached);
    let token = match cache.request("b", 0).unwrap() {
        CacheRequest::Start(token) => token,
        _ => panic!(),
    };
    cache.pending.advance_generation(["a"]).unwrap();
    assert!(!cache.complete(&token, vec![9], 1));
    assert!(!cache.cache.contains(&"b"));
    let token = match cache.request("b", 1).unwrap() {
        CacheRequest::Start(token) => token,
        _ => panic!(),
    };
    assert!(!cache.complete(&token, vec![0; 20], 20));
    assert!(cache.pending.is_empty());
    assert!(matches!(
        cache.request("b", 1).unwrap(),
        CacheRequest::Start(_)
    ));
}

#[test]
fn recency_bookkeeping_is_bounded_under_frequent_hits() {
    let mut cache = ByteLru::new(2);
    cache.insert("a", 1, 1);
    cache.insert("b", 2, 1);
    for _ in 0..10_000 {
        assert_eq!(cache.get(&"a"), Some(&1));
    }
    cache.insert("c", 3, 1);
    assert_eq!(cache.len(), 2);
    assert!(cache.contains(&"a"));
    assert!(!cache.contains(&"b"));
}
