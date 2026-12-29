//! v3.8.4 host micro-benchmark for the two Rust hot-path changes.
//!
//! Measures the per-keystroke marshalling chain, NOT device latency:
//!   OLD = materialise `Vec<(String, String, &str, bool)>` (2 owned Strings per
//!         row, i.e. 72 mallocs on a 36-row list) + encode_candidates
//!   NEW = encode_cands straight from the borrowed `Cand` rows (one buffer)
//!   HIT = the cross-key cache path (HashMap lookup + Arc clone), i.e. what
//!         replaces the WHOLE assemble+encode chain on a repeated query.
//!
//! usage: cargo run --release --bin bench_v384_encode -- [rounds]
//! Output is host-side wall time; Find N6 real-device timing is NOT measured.

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
use cyime_core::pipeline::Cand;
use cyime_core::{encode_cands, encode_candidates};
use std::collections::HashMap;
use std::hint::black_box;
use std::sync::Arc;
use std::time::Instant;

fn main() {
    let rounds: usize = std::env::args()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(200_000);

    // A typical full candidate list (36 rows), text/code owned OUTSIDE the
    // measurement so both paths see exactly the same borrowed data.
    let texts: Vec<String> = (0..36).map(|i| format!("候选词{:02}", i)).collect();
    let codes: Vec<String> = (0..36).map(|i| format!("abcd{:02}", i)).collect();
    let rows: Vec<Cand<'_>> = texts
        .iter()
        .zip(codes.iter())
        .enumerate()
        .map(|(i, (t, c))| Cand {
            text: t.as_str(),
            code: c.as_str(),
            comment: if i % 5 == 0 { "〔补全〕" } else { "" },
            user_added: i % 7 == 0,
        })
        .collect();

    let materialise = || -> Vec<(String, String, &str, bool)> {
        rows.iter()
            .map(|r| (r.text.to_string(), r.code.to_string(), r.comment, r.user_added))
            .collect()
    };

    // Byte identity is a hard precondition: the Java decoder is shared.
    assert_eq!(encode_candidates(&materialise()), encode_cands(&rows));

    for _ in 0..2000 {
        black_box(encode_candidates(&materialise()));
        black_box(encode_cands(&rows));
    }

    let t = Instant::now();
    for _ in 0..rounds {
        let m = materialise();
        black_box(encode_candidates(&m));
    }
    let old_ns = t.elapsed().as_nanos();

    let t = Instant::now();
    for _ in 0..rounds {
        black_box(encode_cands(&rows));
    }
    let new_ns = t.elapsed().as_nanos();

    // Simulated cache hit: what a repeated (code, flags, generation) costs.
    let mut cache: HashMap<(u64, String, u8), Arc<Vec<u8>>> = HashMap::new();
    cache.insert((0, "abcd".to_string(), 0), Arc::new(encode_cands(&rows)));
    let key: (u64, String, u8) = (0, "abcd".to_string(), 0);
    let t = Instant::now();
    for _ in 0..rounds {
        let hit = cache.get(&key).cloned().unwrap();
        black_box(hit.as_slice());
    }
    let hit_ns = t.elapsed().as_nanos();

    let f = rounds as f64;
    println!("rows_per_key=36 rounds={} byte_identical=true", rounds);
    println!("OLD materialise+encode : {:8.1} ns/key  ({:.2} us)", old_ns as f64 / f, old_ns as f64 / f / 1000.0);
    println!("NEW zero-copy encode   : {:8.1} ns/key  ({:.2} us)", new_ns as f64 / f, new_ns as f64 / f / 1000.0);
    println!("CACHE hit (no assemble): {:8.1} ns/key  ({:.2} us)", hit_ns as f64 / f, hit_ns as f64 / f / 1000.0);
    println!("encode saving          : {:6.2}x", old_ns as f64 / new_ns as f64);
    println!("NOTE: host numbers only. The skipped assemble() cost is measured");
    println!("      separately by bench_p3_encode; no Find N6 timing here.");
}
