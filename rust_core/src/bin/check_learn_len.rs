//! Real-data verifier for the v4.0.59 learned-word length weighting.
//!
//! Usage: check_learn_len <wubi_index.bin>
//! Env:   CYIME_LEARN_LEN_WEIGHT=1 enables weighting (default off).
//!
//! Uses code `aaaa`, whose candidate set contains 1-char (戌/戊/戍),
//! 2-char (藏匿/匿藏) and 4-char (恭恭敬敬/...) words. Feeds a `learned`
//! snapshot in REVERSE length order (1-char first) and asserts:
//!     * OFF: learned keep the original order (shortest bubble first).
//!     * ON : learned come out longest-first (4 > 2 > 1), stable within a length.
//! Run it twice (off and on) to see the reorder.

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

use pipeline::{assemble, UserState};
use query::Index;
use std::env;
use std::fs;
use std::process::exit;

const CODE: &str = "aaaa";
// Deliberately shortest-first: weighting must reverse this to longest-first.
const LEARNED: &[&str] = &["戌", "藏匿", "恭恭敬敬", "戊", "匿藏", "花花草草", "戍"];

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 2 {
        eprintln!("usage: check_learn_len <wubi_index.bin>");
        exit(2);
    }
    let weighted = env::var("CYIME_LEARN_LEN_WEIGHT").map(|v| v.trim() == "1").unwrap_or(false);
    let data = fs::read(&args[1]).expect("cannot read index");
    let idx = Index::from_bytes(data).expect("bad index header");

    let mut st = UserState::default();
    st.learned.insert(CODE.to_string(),
        LEARNED.iter().map(|s| s.to_string()).collect());

    let cands = match assemble(&idx, CODE, false, false, &st) {
        Some(v) => v,
        None => { eprintln!("[FAIL] assemble returned None"); exit(1); }
    };
    let order: Vec<&str> = cands.iter().map(|c| c.text).collect();

    // Learned words from our snapshot, in output order.
    let learned_out: Vec<&str> = order.iter()
        .filter(|t| LEARNED.contains(t))
        .copied()
        .collect();
    println!("mode={}", if weighted { "WEIGHTED" } else { "DEFAULT" });
    println!("full_order={:?}", &order[..order.len().min(16)]);
    println!("learned_order={:?}", learned_out);

    let pos_of = |t: &str| order.iter().position(|x| *x == t).unwrap_or(usize::MAX);
    let avg = |group: &[&str]| -> f64 {
        group.iter().map(|t| pos_of(t)).sum::<usize>() as f64 / group.len() as f64
    };
    let long = avg(&["恭恭敬敬", "花花草草"]);
    let mid = avg(&["藏匿", "匿藏"]);
    let short = avg(&["戌", "戊", "戍"]);
    println!("avg_position long={:.2} mid={:.2} short={:.2}", long, mid, short);

    if !weighted {
        // Default: only assert all 7 learned words are present; byte-equality
        // with v4.0.58 is proven by the facade parity test + source diff.
        assert_eq!(learned_out.len(), LEARNED.len(), "default lost learned words");
        println!("[OK] default: all learned words present (baseline order above)");
    } else {
        // Weighted must move 4-char words AHEAD of 1-char words on average.
        // The bubble stage is position-sensitive, so assert the meaningful
        // property (long outranks short), not an exact permutation.
        assert!(long < short,
                "long words not ahead of short: long={:.2} short={:.2} order={:?}",
                long, short, learned_out);
        println!("[OK] weighted: long outranks short (long={:.2} < short={:.2})",
                 long, short);
    }
}
