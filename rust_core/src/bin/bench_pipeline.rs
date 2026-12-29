//! Host-side micro-benchmark: current native call vs the whole native pipeline.
//!
//! usage: bench_pipeline <wubi_index.bin> <fixtures_dir> <rounds>
//! Emits one JSON line. No JNI, no Android, no third-party crate.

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
    if args.len() < 4 {
        eprintln!("usage: bench_pipeline <wubi_index.bin> <fixtures_dir> <rounds> [wubi_prefix.bin]");
        std::process::exit(2);
    }
    let dir = &args[2];
    let rounds: usize = args[3].parse().expect("bad rounds");
    let data = fs::read(&args[1]).expect("cannot read index");
    let idx = Index::from_bytes(data).expect("bad index header");
    let fast = if args.len() >= 5 { query::PrefixTable::open(&args[4]) } else { false };

    let common: fnv::FnvSet<String> = lines(&format!("{}/common.txt", dir))
        .into_iter().filter(|s| !s.is_empty()).collect();
    let mut states: HashMap<usize, UserState> = HashMap::new();
    for line in lines(&format!("{}/state.tsv", dir)) {
        if line.is_empty() { continue; }
        let p: Vec<&str> = line.split('\t').collect();
        let sid: usize = p[0].parse().unwrap();
        let st = states.entry(sid).or_insert_with(|| {
            UserState { common: common.clone(), ..Default::default() }
        });
        let (a, b) = (p.get(2).copied().unwrap_or(""), p.get(3).copied().unwrap_or(""));
        match p[1] {
            "deleted" => { st.deleted.insert(a.to_string()); }
            "forceCommon" => { st.force_common.insert(a.to_string()); }
            "forceExt" => { st.force_ext.insert(a.to_string()); }
            "add" => st.adds.push((a.to_string(), b.to_string())),
            "perm" => st.perm.push((a.to_string(), b.to_string())),
            "learned" => st.learned.entry(a.to_string()).or_default().push(b.to_string()),
            "pos" => st.pos.push((a.to_string(), b.to_string(),
                                 p.get(4).copied().unwrap_or("0").parse().unwrap_or(0))),
            _ => {}
        }
    }
    for sid in 0..5 {
        states.entry(sid).or_insert_with(|| {
            UserState { common: common.clone(), ..Default::default() }
        });
    }
    let cases: Vec<Case> = lines(&format!("{}/cases.tsv", dir))
        .into_iter()
        .filter(|l| !l.is_empty())
        .map(|l| {
            let p: Vec<&str> = l.split('\t').collect();
            Case {
                code: p[1].to_string(),
                common_only: p[2] == "1",
                show_extended: p[3] == "1",
                sid: p[4].parse().unwrap(),
            }
        })
        .filter(|c| pipeline::assemble(&idx, &c.code, c.common_only, c.show_extended,
                                       states.get(&c.sid).unwrap()).is_some())
        .collect();
    if cases.is_empty() || rounds == 0 { eprintln!("no cases"); std::process::exit(2); }

    let mut sink: usize = 0;
    for _ in 0..3 {
        for c in &cases {
            sink = sink.wrapping_add(idx.exact(c.code.as_bytes(), 120).len());
            sink = sink.wrapping_add(
                pipeline::assemble(&idx, &c.code, c.common_only, c.show_extended,
                                   states.get(&c.sid).unwrap()).unwrap().len());
        }
    }

    let t = Instant::now();
    for _ in 0..rounds {
        for c in &cases {
            sink = sink.wrapping_add(
                black_box(idx.exact(black_box(c.code.as_bytes()), 120)).len());
        }
    }
    let exact = t.elapsed().as_secs_f64();

    let t = Instant::now();
    for _ in 0..rounds {
        for c in &cases {
            sink = sink.wrapping_add(
                black_box(pipeline::assemble(
                    black_box(&idx),
                    black_box(c.code.as_str()),
                    c.common_only,
                    c.show_extended,
                    black_box(states.get(&c.sid).unwrap()),
                )).unwrap().len());
        }
    }
    let full = t.elapsed().as_secs_f64();

    let t = Instant::now();
    for _ in 0..rounds {
        for c in &cases {
            let upper = pipeline::prefix_upper(&c.code);
            sink = sink.wrapping_add(
                black_box(idx.prefix_rows(c.code.as_bytes(), upper.as_bytes(), 24)).len());
        }
    }
    let prefix = t.elapsed().as_secs_f64();

    let n = (cases.len() * rounds) as f64;
    println!(
        "{{\"records\":{},\"cases\":{},\"queries\":{},\"exact_us\":{:.4},\"pipeline_us\":{:.4},\"prefix_rows_us\":{:.4},\"prefix_table\":{},\"sink\":{}}}",
        idx.count(), cases.len(), n as u64,
        exact * 1e6 / n, full * 1e6 / n, prefix * 1e6 / n, fast, sink
    );
}
