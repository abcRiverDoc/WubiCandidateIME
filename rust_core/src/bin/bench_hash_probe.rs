//! v66.1 host probe: `HashSet<String>` (std SipHash) vs `FnvSet<String>` for
//! the exact probe `assemble()` performs every keystroke:
//! `st.common.contains(cand.text)` / `st.deleted.contains(...)` etc.
//!
//! Same process, same real GB2312 word list, both orders, so machine-load
//! drift cannot fake a win.
//!
//! usage: bench_hash_probe <fixtures_dir> [rounds]
//! Host x86_64 wall time ONLY. No Find N6 / ARM timing is implied.

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
use cyime_core::fnv::FnvSet;
use std::collections::HashSet;
use std::env;
use std::fs;
use std::hint::black_box;
use std::io::{BufRead, BufReader};
use std::time::Instant;

fn lines(path: &str) -> Vec<String> {
    let f = fs::File::open(path).unwrap_or_else(|e| panic!("cannot open {}: {}", path, e));
    BufReader::new(f)
        .lines()
        .map(|l| l.expect("bad line"))
        .filter(|s| !s.is_empty())
        .collect()
}

fn main() {
    let args: Vec<String> = env::args().collect();
    let dir = args.get(1).cloned().unwrap_or_else(|| "fixtures".to_string());
    let rounds: usize = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(2000);

    let words = lines(&format!("{}/common.txt", dir));
    assert!(words.len() > 100, "common.txt too small: {}", words.len());

    // Build both sets from the SAME data.
    let sip: HashSet<String> = words.iter().cloned().collect();
    let fnv: FnvSet<String> = words.iter().cloned().collect();

    // The probe corpus: 36 real words (a typical candidate list length),
    // cycling so the loop is long enough to time.
    let probe: Vec<&str> = words.iter().take(36).map(|s| s.as_str()).collect();
    let n = rounds * probe.len();

    // Warm up branch predictors / caches.
    for _ in 0..2 {
        for q in &probe {
            black_box(sip.contains(*q));
            black_box(fnv.contains(*q));
        }
    }

    let sip_pass = || -> f64 {
        let t = Instant::now();
        for _ in 0..rounds {
            for q in &probe {
                black_box(sip.contains(*q));
            }
        }
        t.elapsed().as_nanos() as f64 / n as f64
    };
    let fnv_pass = || -> f64 {
        let t = Instant::now();
        for _ in 0..rounds {
            for q in &probe {
                black_box(fnv.contains(*q));
            }
        }
        t.elapsed().as_nanos() as f64 / n as f64
    };

    let a1 = sip_pass();
    let b1 = fnv_pass();
    let b2 = fnv_pass();
    let a2 = sip_pass();

    let a = a1.min(a2);
    let b = b1.min(b2);
    println!("siphash contains : {:.2} / {:.2} ns -> min {:.2}", a1, a2, a);
    println!("fnv     contains : {:.2} / {:.2} ns -> min {:.2}", b1, b2, b);
    println!(
        "{{\"siphash_ns\":{:.2},\"fnv_ns\":{:.2},\"ratio\":{:.3},\"faster\":\"{}\",\"set_size\":{},\"probes\":{}}}",
        a, b, b / a,
        if b < a { "fnv" } else { "siphash" },
        words.len(), probe.len()
    );
}
