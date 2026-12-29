//! Host-side verifier: compile with `cargo run --bin verify -- <bin> <tsv>`.
//! No JNI, no Android, no third-party crate. Compares the Rust query path
//! against expected rows produced from SQLite by tools/verify_native_index.py.

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
#[path = "../query.rs"]
mod query;

use std::env;
use std::fs;
use std::io::{BufRead, BufReader};

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 3 {
        eprintln!("usage: verify <wubi_index.bin> <expected.tsv>");
        std::process::exit(2);
    }
    let data = fs::read(&args[1]).expect("cannot read index");
    let idx = query::Index::from_bytes(data).expect("bad index header");
    eprintln!("index records: {}", idx.count());

    let file = fs::File::open(&args[2]).expect("cannot read expected.tsv");
    let mut total = 0usize;
    let mut bad = 0usize;
    for line in BufReader::new(file).lines() {
        let line = line.expect("bad tsv line");
        let mut it = line.split('\t');
        let code = it.next().unwrap_or("");
        let want: Vec<&str> = it.collect();
        let got = idx.exact(code.as_bytes(), 120);
        if want != got {
            bad += 1;
            if bad <= 5 {
                eprintln!("MISMATCH [{}] want={:?} got={:?}",
                          code,
                          &want[..want.len().min(3)],
                          &got[..got.len().min(3)]);
            }
        }
        total += 1;
    }
    println!("RUST VERIFY: {} codes, {} mismatches", total, bad);
    if bad > 0 {
        std::process::exit(1);
    }
}
