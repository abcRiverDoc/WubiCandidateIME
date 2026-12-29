//! Host-side micro-benchmark for the native exact-code lookup.
//!
//! Usage: bench <wubi_index.bin> <codes.txt> <rounds>
//! Emits one JSON line. No JNI, no Android, no third-party crate: this measures
//! exactly the same `Index::exact()` that the JNI bridge calls on device, minus
//! the Java<->native String[] conversion (reported separately in the report).

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
#[path = "../query.rs"]
mod query;

use std::env;
use std::fs;
use std::hint::black_box;
use std::time::Instant;

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 4 {
        eprintln!("usage: bench <wubi_index.bin> <codes.txt> <rounds>");
        std::process::exit(2);
    }

    let t0 = Instant::now();
    let data = fs::read(&args[1]).expect("cannot read index");
    let idx = query::Index::from_bytes(data).expect("bad index header");
    let load_ms = t0.elapsed().as_secs_f64() * 1000.0;

    let codes: Vec<Vec<u8>> = fs::read_to_string(&args[2])
        .expect("cannot read codes file")
        .lines()
        .filter(|l| !l.is_empty())
        .map(|l| l.as_bytes().to_vec())
        .collect();
    let rounds: usize = args[3].parse().expect("bad rounds");
    if codes.is_empty() || rounds == 0 {
        eprintln!("no codes / no rounds");
        std::process::exit(2);
    }

    // Warm up both the branch predictor and the page cache.
    let mut sink: usize = 0;
    for _ in 0..3 {
        for c in &codes {
            sink = sink.wrapping_add(idx.exact(c, 120).len());
        }
    }

    let t = Instant::now();
    for _ in 0..rounds {
        for c in &codes {
            sink = sink.wrapping_add(
                black_box(idx.exact(black_box(c.as_slice()), 120)).len());
        }
    }
    let elapsed = t.elapsed().as_secs_f64();
    let queries = (codes.len() * rounds) as f64;

    println!(
        "{{\"records\":{},\"codes\":{},\"queries\":{},\"total_ms\":{:.3},\"us_per_query\":{:.4},\"load_ms\":{:.3},\"sink\":{}}}",
        idx.count(),
        codes.len(),
        queries as u64,
        elapsed * 1000.0,
        elapsed * 1e6 / queries,
        load_ms,
        sink
    );
}
