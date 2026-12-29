//! v4.0.80 host probe: cost of probing three EMPTY hash sets once per
//! candidate row, versus skipping them with an `is_empty()` guard.
//!
//! `assemble()` filters every candidate against `st.deleted`,
//! `st.force_common` and `st.force_ext`. Almost every user leaves those empty,
//! yet an empty `HashSet::contains` still hashes the key before discovering the
//! table has no buckets -- so the old loop paid a full FNV probe per row per
//! set for a lookup that can only miss.
//!
//! Same process, both orders, so machine-load drift cannot fake a win.
//!
//! usage: bench_filter_guard [rounds]

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
use cyime_core::fnv::FnvSet;
use std::hint::black_box;
use std::time::Instant;

const ROWS: usize = 36;

fn main() {
    let rounds: usize = std::env::args().nth(1)
        .and_then(|s| s.parse().ok()).unwrap_or(20000);

    // The realistic case: a user who never deleted / forced a word.
    let deleted: FnvSet<String> = FnvSet::default();
    let force_common: FnvSet<String> = FnvSet::default();
    let force_ext: FnvSet<String> = FnvSet::default();
    let probes: Vec<String> = (0..ROWS)
        .map(|i| ["冰", "阔", "瘠", "们", "的", "一"][i % 6].to_string())
        .collect();
    let n = (rounds * ROWS) as f64;

    // A: the pre-v4.0.80 loop -- three unconditional probes per row.
    let unguarded = || -> f64 {
        let t = Instant::now();
        for _ in 0..rounds {
            for q in &probes {
                black_box(deleted.contains(q.as_str()));
                black_box(force_common.contains(q.as_str()));
                black_box(force_ext.contains(q.as_str()));
            }
        }
        t.elapsed().as_nanos() as f64 / n
    };
    // B: the v4.0.80 loop -- one `is_empty()` branch per KEY, not per row.
    let guarded = || -> f64 {
        let t = Instant::now();
        for _ in 0..rounds {
            let d = !deleted.is_empty();
            let fc = !force_common.is_empty();
            let fe = !force_ext.is_empty();
            for q in &probes {
                if d { black_box(deleted.contains(q.as_str())); }
                if fc { black_box(force_common.contains(q.as_str())); }
                if fe { black_box(force_ext.contains(q.as_str())); }
            }
        }
        t.elapsed().as_nanos() as f64 / n
    };

    // Warm up.
    black_box(unguarded());
    black_box(guarded());

    let a1 = unguarded();
    let b1 = guarded();
    let b2 = guarded();
    let a2 = unguarded();

    let a = a1.min(a2);
    let b = b1.min(b2);
    println!("3 unguarded probes/row : {:.2} / {:.2} ns/row -> min {:.2}", a1, a2, a);
    println!("guarded (sets empty)   : {:.2} / {:.2} ns/row -> min {:.2}", b1, b2, b);
    println!("saved per keystroke    : {:.0} ns over {} rows", (a - b) * ROWS as f64, ROWS);
    println!(
        "{{\"unguarded_ns_per_row\":{:.3},\"guarded_ns_per_row\":{:.3},\"rows\":{},\"saved_ns_per_key\":{:.0}}}",
        a, b, ROWS, (a - b) * ROWS as f64
    );
}
