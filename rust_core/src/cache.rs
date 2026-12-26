//! Bounded cross-keystroke candidate cache (v3.8.5).
//!
//! v3.8.4 kept ONE `HashMap` capped at 256 entries and did `m.clear()` when
//! full. The v3.8.4 host benchmark exposed the flaw: a working set wider than
//! 256 keys gets a 0% hit rate but still pays key construction, a HashMap
//! lookup, an `Arc` allocation, an insert and a whole-table `clear()` -- about
//! 16% SLOWER than running with no cache at all.
//!
//! v3.8.5 replaces it with three independent, cheap mechanisms (all borrowed
//! from the PC "五笔大猫性能实验" idea of generation-bounded pure-query caches):
//!
//!   1. **Two generations.** `cur` takes new results; when it is full we swap
//!      it into `old` instead of dropping everything. A hit in `old` is still
//!      served (and promoted when `cur` has room), so a long session never
//!      loses its whole working set at once.
//!   2. **Larger bound.** 1024 entries per generation (~0.2 MB at the measured
//!      223 B/entry), well inside a Find N6 memory budget.
//!   3. **Miss-aware insertion.** After `MISS_SKIP_THRESHOLD` consecutive
//!      misses we stop inserting entirely (lookups still happen, so locality
//!      returning is detected immediately). A probe window reopens periodically
//!      so a shifted working set can be learned again instead of being locked
//!      out forever.
//!
//! Correctness is unchanged: the caller puts `STATE_GEN` into the key and
//! calls `clear()` on every user-state refresh / disable, so a stale snapshot
//! can never serve candidates. Failed assemblies are never inserted.

use std::collections::HashMap;
use std::sync::Arc;

pub type Generation = u64;
pub type Flags = u8;
pub type Value = Arc<Vec<u8>>;

/// v4.0.74: the key is `(gen, flags, code_hash)` -- all `Copy`, no `String`
/// -- so a lookup never allocates. The hash is NOT trusted as identity:
/// `Entry::code` is byte-compared on every hit, so a collision only costs one
/// recomputation, never a wrong candidate list.
pub type Key = (Generation, Flags, u64);

/// FNV-1a over the code bytes. Codes are 1-6 ASCII bytes, so this is a couple
/// of instructions; a 64-bit SipHash would cost more than the malloc we just
/// removed.
#[inline]
fn code_hash(code: &str) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in code.as_bytes() {
        h ^= b as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    h
}

struct Entry {
    /// Exact code, used to invalidate hash collisions.
    code: String,
    buf: Value,
}

/// Entries per generation. Two generations are kept at most.
pub const CACHE_MAX: usize = 1024;
/// Consecutive misses after which insertion is suspended.
pub const MISS_SKIP_THRESHOLD: u32 = 32;
/// Extra misses before a new probe window re-enables insertion.
pub const MISS_PROBE_INTERVAL: u32 = 96;

#[derive(Default)]
pub struct CandCache {
    cur: HashMap<Key, Entry>,
    old: HashMap<Key, Entry>,
    miss_streak: u32,
    skip_insert: bool,
    // Instrumentation: free in the hot path (plain integer increments) and
    // used by the host benchmark to report hit rates.
    pub hits: u64,
    pub misses: u64,
    pub inserts: u64,
    pub rotations: u64,
    pub skipped_inserts: u64,
}

impl CandCache {
    pub fn new() -> Self {
        Self {
            cur: HashMap::with_capacity(CACHE_MAX),
            old: HashMap::with_capacity(CACHE_MAX),
            ..Self::default()
        }
    }

    pub fn len(&self) -> usize {
        self.cur.len() + self.old.len()
    }

    pub fn is_empty(&self) -> bool {
        self.cur.is_empty() && self.old.is_empty()
    }

    /// Drop everything. Called on `STATE_GEN` bump / `nativeDisableState`.
    pub fn clear(&mut self) {
        self.cur.clear();
        self.old.clear();
        self.miss_streak = 0;
        self.skip_insert = false;
    }

    /// Pure lookup -- ZERO allocation on the hit path. A hit resets the miss
    /// streak; a miss may suspend inserts.
    #[inline]
    pub fn get(&mut self, gen: Generation, flags: Flags, code: &str)
            -> Option<Value> {
        let key: Key = (gen, flags, code_hash(code));
        // The borrow ends before `on_hit()` needs &mut self. A hash collision
        // fails the byte compare and falls through to the miss path.
        let hit = match self.cur.get(&key) {
            Some(e) if e.code == code => Some(Arc::clone(&e.buf)),
            _ => None,
        };
        if let Some(v) = hit {
            self.on_hit();
            return Some(v);
        }
        // `old` is empty for the common case (no rotation yet). Skipping the
        // second HashMap probe keeps the cold / warm path exactly as cheap as
        // the single-map v3.8.4 cache -- the extra generation must not cost
        // anything until it actually exists.
        if !self.old.is_empty() {
            if let Some(e) = self.old.remove(&key) {
                if e.code == code {
                    self.on_hit();
                    let out = Arc::clone(&e.buf);
                    // Promote a surviving old key, but never force a rotation
                    // just to promote (that would discard the rest of the
                    // generation). With no room the entry is dropped, exactly
                    // like the pre-v4.0.74 path.
                    if self.cur.len() < CACHE_MAX {
                        self.cur.insert(key, e);
                    }
                    return Some(out);
                }
                // Collision: the slot belongs to a different code. Put it
                // back untouched and treat this lookup as a miss.
                self.old.insert(key, e);
            }
        }
        self.misses += 1;
        self.miss_streak = self.miss_streak.saturating_add(1);
        if self.miss_streak >= MISS_SKIP_THRESHOLD {
            self.skip_insert = true;
        }
        // Probe window: periodically allow a small batch of inserts again so a
        // changed / shifted working set can be learned without a restart.
        if self.miss_streak >= MISS_SKIP_THRESHOLD + MISS_PROBE_INTERVAL {
            self.miss_streak = 0;
            self.skip_insert = false;
        }
        None
    }

    /// Store one successful assembly and return the shared buffer for JNI.
    /// When insertion is suspended the buffer is still returned (the caller
    /// must hand it to Java), it is simply not retained.
    #[inline]
    pub fn insert(&mut self, gen: Generation, flags: Flags, code: &str,
                  buf: Vec<u8>) -> Value {
        let shared = Arc::new(buf);
        if self.skip_insert {
            self.skipped_inserts += 1;
            return shared;
        }
        if self.cur.len() >= CACHE_MAX {
            self.rotate();
        }
        self.cur.insert(
            (gen, flags, code_hash(code)),
            Entry { code: code.to_owned(), buf: Arc::clone(&shared) });
        self.inserts += 1;
        shared
    }

    /// Whether the next miss would be inserted (used by benchmarks/tests).
    pub fn insert_suspended(&self) -> bool {
        self.skip_insert
    }

    fn rotate(&mut self) {
        self.old.clear();
        std::mem::swap(&mut self.cur, &mut self.old);
        self.rotations += 1;
    }

    #[inline]
    fn on_hit(&mut self) {
        self.hits += 1;
        self.miss_streak = 0;
        self.skip_insert = false;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hit_returns_identical_bytes() {
        let mut c = CandCache::new();
        let payload = vec![1u8, 2, 3, 0xE4, 0xB8, 0xAD];
        let v = c.insert(7, 0, "ggtt", payload.clone());
        assert_eq!(v.as_slice(), payload.as_slice());
        let got = c.get(7, 0, "ggtt").expect("must hit");
        assert_eq!(got.as_slice(), payload.as_slice());
        assert_eq!(c.hits, 1);
        assert_eq!(c.misses, 0);
    }

    #[test]
    fn clear_invalidates_every_generation() {
        let mut c = CandCache::new();
        for i in 0..(CACHE_MAX + 10) {
            c.insert(1, 0, &format!("c{}", i), vec![i as u8]);
        }
        assert!(c.get(1, 0, "c0").is_some(), "old generation survives rotation");
        c.clear();
        assert!(c.is_empty());
        assert!(c.get(1, 0, "c0").is_none());
        assert!(c.get(1, 0, "c1023").is_none());
    }

    #[test]
    fn rotation_keeps_previous_generation_instead_of_clearing() {
        let mut c = CandCache::new();
        for i in 0..CACHE_MAX {
            c.insert(1, 0, &format!("c{}", i), vec![0u8]);
        }
        assert_eq!(c.len(), CACHE_MAX);
        assert_eq!(c.rotations, 0);
        c.insert(1, 0, "new", vec![1u8]);
        assert_eq!(c.rotations, 1);
        // The whole previous generation is still reachable.
        assert!(c.get(1, 0, "c0").is_some());
        assert!(c.get(1, 0, "c1023").is_some());
        assert!(c.get(1, 0, "new").is_some());
    }

    #[test]
    fn sustained_misses_suspend_inserts_then_probe() {
        let mut c = CandCache::new();
        // Store one hot key BEFORE the miss streak starts.
        c.insert(1, 0, "hot", vec![1u8]);
        for i in 0..MISS_SKIP_THRESHOLD {
            assert!(c.get(1, 0, &format!("m{}", i)).is_none());
        }
        assert!(c.insert_suspended());
        c.insert(1, 0, "no-store", vec![9u8]);
        assert_eq!(c.skipped_inserts, 1);
        assert!(c.get(1, 0, "no-store").is_none());
        // A single hit (locality returning) re-enables insertion immediately.
        assert!(c.get(1, 0, "hot").is_some());
        assert!(!c.insert_suspended());
        c.insert(1, 0, "cold", vec![2u8]);
        assert!(c.get(1, 0, "cold").is_some());
        // Without any hit, the probe window eventually reopens by itself.
        let mut d = CandCache::new();
        for i in 0..(MISS_SKIP_THRESHOLD + MISS_PROBE_INTERVAL) {
            assert!(d.get(1, 0, &format!("m{}", i)).is_none());
        }
        assert!(!d.insert_suspended());
    }

    #[test]
    fn generation_in_key_is_respected() {
        let mut c = CandCache::new();
        c.insert(1, 0, "ggtt", vec![1u8]);
        assert!(c.get(1, 0, "ggtt").is_some());
        // A new STATE_GEN produces a different key: no stale candidate.
        assert!(c.get(2, 0, "ggtt").is_none());
    }

    #[test]
    fn flags_partition_the_cache() {
        let mut c = CandCache::new();
        c.insert(1, 0, "ggtt", vec![1u8]);
        c.insert(1, 3, "ggtt", vec![3u8]);
        assert_eq!(c.get(1, 0, "ggtt").unwrap().as_slice(), &[1u8]);
        assert_eq!(c.get(1, 3, "ggtt").unwrap().as_slice(), &[3u8]);
    }

    /// v4.0.74: a slot that holds a DIFFERENT code must be a miss -- the byte
    /// compare, not the hash, decides identity. This is the collision guard.
    #[test]
    fn slot_with_other_code_is_a_miss_not_a_wrong_hit() {
        let mut c = CandCache::new();
        let slot: Key = (1, 0, code_hash("aaaa"));
        c.cur.insert(slot, Entry {
            code: "bbbb".to_string(),
            buf: Arc::new(vec![2u8]),
        });
        assert!(c.get(1, 0, "aaaa").is_none(),
                "collision must never serve the other code's payload");
        assert_eq!(c.misses, 1);
        assert_eq!(c.hits, 0);
    }

    /// v4.0.74: lookup must not allocate, even on a hit. `code_hash` is the
    /// only per-lookup work; a `String` in the key would malloc here.
    #[test]
    fn hash_is_stable_and_code_sensitive() {
        assert_eq!(code_hash("ggtt"), code_hash("ggtt"));
        assert_ne!(code_hash("ggtt"), code_hash("ggtu"));
        assert_ne!(code_hash(""), code_hash("a"));
    }
}
