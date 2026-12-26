//! v66.1: zero-dependency FNV-1a hasher for the keystroke hot path.
//!
//! `std`'s default `RandomState` is SipHash-1-3: built for DoS resistance on
//! untrusted keys. Our keys are dictionary / user-word strings that never come
//! from the network, and `assemble()` does up to 4 `contains()` probes per
//! candidate row (30-40 rows per keystroke). On 3-9 byte UTF-8 keys FNV-1a
//! needs a handful of xor/mul steps where SipHash pays its setup cost, so the
//! switch is pure win and needs no crate (`fnv` / `rustc-hash` are the usual
//! external options; `BuildHasherDefault` lets us do it in std alone).
//!
//! Collision safety does not change: `HashSet`/`HashMap` still compare keys
//! with `Eq` after the hash bucket match, so a collision only costs a probe.

use std::collections::{HashMap, HashSet};
use std::hash::{BuildHasherDefault, Hasher};

/// FNV-1a, 64-bit.
#[derive(Clone, Copy)]
pub struct Fnv1a(u64);

impl Default for Fnv1a {
    #[inline]
    fn default() -> Self {
        // FNV offset basis.
        Fnv1a(0xcbf2_9ce4_8422_2325)
    }
}

impl Hasher for Fnv1a {
    #[inline]
    fn finish(&self) -> u64 {
        self.0
    }

    #[inline]
    fn write(&mut self, bytes: &[u8]) {
        let mut h = self.0;
        for &b in bytes {
            h ^= b as u64;
            h = h.wrapping_mul(0x0000_0100_0000_01b3);
        }
        self.0 = h;
    }

    /// `Hash for str` calls `write(bytes)` then `write_u8(0xff)`. Overriding
    /// the integer paths keeps `HashSet<&str>`/`HashSet<String>` fast without
    /// falling back to the byte-at-a-time loop for the length/prefix bytes.
    #[inline]
    fn write_u8(&mut self, n: u8) {
        self.write(&[n]);
    }

    #[inline]
    fn write_usize(&mut self, n: usize) {
        self.write(&n.to_le_bytes());
    }
}

pub type FnvBuild = BuildHasherDefault<Fnv1a>;
pub type FnvSet<T> = HashSet<T, FnvBuild>;
pub type FnvMap<K, V> = HashMap<K, V, FnvBuild>;

/// `HashSet::with_capacity` only exists for `RandomState`; this keeps the
/// call sites short.
#[inline]
pub fn set_with_capacity<T>(n: usize) -> FnvSet<T> {
    FnvSet::with_capacity_and_hasher(n, FnvBuild::default())
}

#[inline]
pub fn map_with_capacity<K, V>(n: usize) -> FnvMap<K, V> {
    FnvMap::with_capacity_and_hasher(n, FnvBuild::default())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_reference_fnv1a_vectors() {
        // Published FNV-1a 64-bit test vectors.
        fn h(bytes: &[u8]) -> u64 {
            let mut s = Fnv1a::default();
            s.write(bytes);
            s.finish()
        }
        assert_eq!(h(b""), 0xcbf2_9ce4_8422_2325);
        assert_eq!(h(b"a"), 0xaf63_dc4c_8601_ec8c);
        assert_eq!(h(b"foobar"), 0x85944171f73967e8);
    }

    #[test]
    fn str_keys_hash_and_compare_normally() {
        let mut s: FnvSet<&str> = FnvSet::default();
        s.insert("冰");
        s.insert("阔");
        assert!(s.contains("冰"));
        assert!(!s.contains("瘠"));
        assert_eq!(s.len(), 2);
    }

    #[test]
    fn capacity_helpers_work() {
        let mut s = set_with_capacity::<String>(64);
        s.insert("x".to_string());
        assert!(s.contains("x"));
        let mut m = map_with_capacity::<&str, usize>(8);
        m.insert("y", 1);
        assert_eq!(m.get("y"), Some(&1));
    }
}
