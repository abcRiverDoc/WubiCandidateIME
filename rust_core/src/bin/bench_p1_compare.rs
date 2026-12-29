//! P1 A/B: the shipping path BEFORE (nativeBase + Java post-processing) vs
//! AFTER (nativeCandidates / full Rust pipeline).
//!
//! Measures on the host:
//!   * native time per candidate for base_rows() and assemble()
//!   * the number of Java String objects each JNI call must create
//!     (base_rows -> [text, code]; assemble -> [text, code, comment, flag])
//!   * final candidate counts on both sides
//!
//! usage: bench_p1_compare <wubi_index.bin> <fixtures_dir> <wubi_prefix.bin> <rounds>

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
#[path = "../pipeline.rs"]
mod pipeline;
#[path = "../fnv.rs"]
mod fnv;
#[path = "../query.rs"]
mod query;
// v4.0.74: pipeline.rs gained `use crate::gb2312_l1` in v4.0.54; this host
// bench pulls sources in by path, so the module must exist at the crate root.
#[path = "../gb2312_l1.rs"]
mod gb2312_l1;

use std::collections::HashMap;
use std::env;
use std::fs;
use std::hint::black_box;
use std::io::{BufRead, BufReader};
use std::time::Instant;

use pipeline::UserState;
use query::Index;

fn lines(path: &str) -> Vec<String> {
    let f = fs::File::open(path).unwrap_or_else(|e| panic!("cannot open {}: {}", path, e));
    BufReader::new(f).lines().map(|l| l.expect("bad line")).collect()
}

struct Case {
    code: String,
    common_only: bool,
    show_extended: bool,
    sid: usize,
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 5 {
        eprintln!("usage: bench_p1_compare <index> <fixtures> <prefix> <rounds>");
        std::process::exit(2);
    }
    let dir = &args[2];
    let rounds: usize = args[4].parse().expect("bad rounds");
    let idx = Index::from_bytes(fs::read(&args[1]).expect("read index"))
        .expect("bad index");
    assert!(query::PrefixTable::open(&args[3]), "prefix table rejected");

    let common: fnv::FnvSet<String> = lines(&format!("{}/common.txt", dir))
        .into_iter().filter(|s| !s.is_empty()).collect();
    let mut states: HashMap<usize, UserState> = HashMap::new();
    for line in lines(&format!("{}/state.tsv", dir)) {
        if line.is_empty() { continue; }
        let p: Vec<&str> = line.split('\t').collect();
        let sid: usize = p[0].parse().expect("bad sid");
        let st = states.entry(sid).or_insert_with(|| {
            UserState { common: common.clone(), ..Default::default() }
        });
        let a = p.get(2).copied().unwrap_or("");
        let b = p.get(3).copied().unwrap_or("");
        match p[1] {
            "deleted" => { st.deleted.insert(a.to_string()); }
            "forceCommon" => { st.force_common.insert(a.to_string()); }
            "forceExt" => { st.force_ext.insert(a.to_string()); }
            "add" => st.adds.push((a.to_string(), b.to_string())),
            "perm" => st.perm.push((a.to_string(), b.to_string())),
            "learned" => st.learned.entry(a.to_string()).or_default().push(b.to_string()),
            "pos" => st.pos.push((a.to_string(), b.to_string(),
                                  p.get(4).copied().unwrap_or("0").parse().unwrap_or(0))),
            x => panic!("unknown state kind {}", x),
        }
    }
    for sid in 0..5 {
        states.entry(sid).or_insert_with(|| {
            UserState { common: common.clone(), ..Default::default() }
        });
    }

    let cases: Vec<Case> = lines(&format!("{}/cases.tsv", dir)).iter()
        .filter(|l| !l.is_empty())
        .map(|l| {
            let p: Vec<&str> = l.split('\t').collect();
            Case {
                code: p[1].to_string(),
                common_only: p[2] == "1",
                show_extended: p[3] == "1",
                sid: p[4].parse().expect("bad sid"),
            }
        }).collect();

    for _ in 0..3 {
        for c in &cases {
            let st = states.get(&c.sid).unwrap();
            black_box(pipeline::base_rows(&idx, &c.code, 120, 24, 36));
            black_box(pipeline::assemble(&idx, &c.code, c.common_only,
                                         c.show_extended, st));
        }
    }

    let mut base_ns = 0u128;
    let mut asm_ns = 0u128;
    let mut base_strings = 0usize;
    let mut asm_strings = 0usize;
    let mut base_rows = 0usize;
    let mut asm_rows = 0usize;
    let mut queries = 0usize;
    for _ in 0..rounds {
        for c in &cases {
            let st = states.get(&c.sid).unwrap();
            let t = Instant::now();
            let b = black_box(pipeline::base_rows(&idx, &c.code, 120, 24, 36));
            base_ns += t.elapsed().as_nanos();
            if let Some(v) = b {
                base_strings += v.len() * 2;
                base_rows += v.len();
            }
            let t = Instant::now();
            let a = black_box(pipeline::assemble(&idx, &c.code, c.common_only,
                                                 c.show_extended, st));
            asm_ns += t.elapsed().as_nanos();
            if let Some(v) = a {
                asm_strings += v.len() * 4;
                asm_rows += v.len();
            }
            queries += 1;
        }
    }
    let n = queries as f64;
    println!(concat!(
        "{{\"cases\":{},\"queries\":{},\"base_us\":{:.4},\"assemble_us\":{:.4},",
        "\"base_strings_per_key\":{:.2},\"assemble_strings_per_key\":{:.2},",
        "\"base_rows_per_key\":{:.2},\"final_rows_per_key\":{:.2}}}"
    ),
             cases.len(), queries,
             base_ns as f64 / n / 1000.0, asm_ns as f64 / n / 1000.0,
             base_strings as f64 / n, asm_strings as f64 / n,
             base_rows as f64 / n, asm_rows as f64 / n);
}
