//! Real-data verifier for the v4.0.54 three-tier single-character order.
//!
//! Usage: check_tiers <wubi_index.bin> <common.txt> [--dump]
//!
//! Reads the shipping binary index plus the GB2312 char list, runs the real
//! `assemble()` pipeline for a fixed code set and asserts that the tier of
//! single-character candidates never decreases. Run it once with the switch
//! on and once with `CYIME_TIER_SORT=0`, diff the dumps to see what moved.

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
#[path = "../query.rs"]
mod query;
#[path = "../gb2312_l1.rs"]
mod gb2312_l1;
#[path = "../pipeline.rs"]
mod pipeline;
#[path = "../fnv.rs"]
mod fnv;

use pipeline::{assemble, char_tier, UserState};
use query::Index;
use std::env;
use std::fs;
use std::process::exit;

const CODES: &[&str] = &[
    "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m",
    "n", "o", "p", "q", "r", "s", "t", "u", "v", "w", "x", "y", "z",
    "aa", "ab", "ad", "ag", "ai", "an", "aw", "bb", "dd", "ee", "ff",
    "gg", "hh", "ii", "jj", "kk", "ll", "mm", "nn", "oo", "pp", "qq",
    "rr", "ss", "tt", "uu", "vv", "ww", "xx", "yy", "zz", "ui", "ni",
    "wo", "ta", "de", "shi", "zhong", "guo", "khlg", "aaaa", "utq",
];

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 3 {
        eprintln!("usage: check_tiers <wubi_index.bin> <common.txt> [--dump]");
        exit(2);
    }
    let dump = args.iter().any(|a| a == "--dump");
    let data = fs::read(&args[1]).expect("cannot read index");
    let idx = Index::from_bytes(data).expect("bad index header");
    let common = fs::read_to_string(&args[2]).expect("cannot read common.txt");

    let mut st = UserState::default();
    for line in common.lines() {
        let t = line.trim();
        if !t.is_empty() {
            st.common.insert(t.to_string());
        }
    }
    if st.common.len() < 1000 {
        eprintln!("common.txt too small: {}", st.common.len());
        exit(2);
    }

    let mut violations = 0usize;
    let mut chars_total = 0usize;
    let mut codes_ok = 0usize;
    for &code in CODES {
        let cands = match assemble(&idx, code, false, false, &st) {
            Some(v) => v,
            None => {
                eprintln!("[WARN] code not claimed: {}", code);
                continue;
            }
        };
        codes_ok += 1;
        let mut last: i8 = -1;
        let mut row = String::new();
        for c in &cands {
            if let Some(t) = char_tier(c.text, &st) {
                chars_total += 1;
                if (t as i8) < last {
                    violations += 1;
                    if violations <= 8 {
                        eprintln!("[FAIL] {} tier {} after {} : {}",
                                  code, t, last, c.text);
                    }
                }
                last = t as i8;
                row.push_str(&format!("{}:{} ", c.text, t));
            }
        }
        if dump {
            println!("{}\t{}", code, row.trim_end());
        }
    }

    println!("codes={} chars={} violations={}", codes_ok, chars_total, violations);
    if violations > 0 {
        exit(1);
    }
    println!("[OK] single-character tiers are non-decreasing");
}
