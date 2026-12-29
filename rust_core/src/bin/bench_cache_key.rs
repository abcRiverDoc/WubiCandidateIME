//! v4.0.74 host micro-benchmark: cache-key cost, owned `String` vs
//! `(gen, flags, FNV hash)`.
//!
//! Why this exists: before v4.0.74 `facade::candidates()` built
//! `(gen, code.to_owned(), flags)` for EVERY lookup, so even a cache hit paid
//! one malloc + copy. The FNV key is all `Copy`; the exact code is
//! byte-compared inside the cache, so a collision is a miss, never a wrong
//! candidate list.
//!
//! Both schemes run in ONE process, in both orders, on the same key set, so
//! machine load drift cannot fake a win (the real-data bench_v385_cache run
//! showed `nocache` drifting 26% between runs).
//!
//! usage: bench_cache_key        (no args, no fixtures, no third-party crates)
//! Host x86_64 wall time ONLY. No Find N6 / ARM timing is implied.

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
use std::collections::HashMap;
use std::hint::black_box;
use std::sync::Arc;
use std::time::Instant;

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
    code: String,
    #[allow(dead_code)]
    buf: Arc<Vec<u8>>,
}

fn main() {
    // Realistic 五笔 code lengths: 1-4 ASCII bytes, 200 distinct values.
    let mut codes: Vec<String> = Vec::new();
    for len in 1..=4usize {
        for i in 0..50 {
            let s: String = (0..len)
                .map(|k| (b'a' + ((i * 7 + k * 3) % 26) as u8) as char)
                .collect();
            codes.push(s);
        }
    }

    let payload: Arc<Vec<u8>> = Arc::new(vec![7u8; 96]);
    let mut owned: HashMap<(u64, String, u8), Arc<Vec<u8>>> = HashMap::with_capacity(1024);
    let mut hashed: HashMap<(u64, u8, u64), Entry> = HashMap::with_capacity(1024);
    for c in &codes {
        owned.insert((0, c.clone(), 0), Arc::clone(&payload));
        hashed.insert((0, 0, code_hash(c)), Entry {
            code: c.clone(),
            buf: Arc::clone(&payload),
        });
    }

    let n = 4_000_000usize;

    // Warm the allocator / branch predictors.
    for _ in 0..2 {
        for c in &codes {
            black_box(owned.contains_key(&(0, c.clone(), 0)));
            let k = (0, 0, code_hash(c));
            black_box(hashed.get(&k).map(|e| e.code == *c).unwrap_or(false));
        }
    }

    let owned_pass = |map: &HashMap<(u64, String, u8), Arc<Vec<u8>>>| -> f64 {
        let t = Instant::now();
        for i in 0..n {
            let c = &codes[i % codes.len()];
            black_box(map.contains_key(&(0, c.clone(), 0)));
        }
        t.elapsed().as_nanos() as f64 / n as f64
    };
    let hashed_pass = |map: &HashMap<(u64, u8, u64), Entry>| -> f64 {
        let t = Instant::now();
        for i in 0..n {
            let c = &codes[i % codes.len()];
            let k = (0, 0, code_hash(c));
            black_box(map.get(&k).map(|e| e.code == *c).unwrap_or(false));
        }
        t.elapsed().as_nanos() as f64 / n as f64
    };

    let a1 = owned_pass(&owned);
    let b1 = hashed_pass(&hashed);
    let b2 = hashed_pass(&hashed);
    let a2 = owned_pass(&owned);

    let a = a1.min(a2);
    let b = b1.min(b2);
    println!("owned-string key : {:.2} / {:.2} ns  -> min {:.2}", a1, a2, a);
    println!("fnv-hash key     : {:.2} / {:.2} ns  -> min {:.2}", b1, b2, b);
    println!(
        "{{\"owned_ns\":{:.2},\"hashed_ns\":{:.2},\"ratio\":{:.3},\"faster\":\"{}\",\"keys\":{}}}",
        a, b, b / a,
        if b < a { "hashed" } else { "owned" },
        codes.len()
    );
}
