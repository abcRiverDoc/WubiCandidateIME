//! P3 benchmark: measure the incremental cost of the one-shot byte[] transport
//! on top of assemble(), and the byte count that now crosses the JNI boundary
//! (replacing 4 Java Strings per candidate).
//!
//! usage: bench_p3_encode <wubi_index.bin> <fixtures_dir> <wubi_prefix.bin> <rounds>

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
use cyime_core::{encode_candidates, pipeline, query};
use std::collections::HashMap;
use std::env;
use std::fs;
use std::hint::black_box;
use std::io::{BufRead, BufReader};
use std::time::Instant;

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
        eprintln!("usage: bench_p3_encode <index> <fixtures> <prefix> <rounds>");
        std::process::exit(2);
    }
    let dir = &args[2];
    let rounds: usize = args[4].parse().expect("bad rounds");
    let idx = query::Index::from_bytes(fs::read(&args[1]).expect("read index"))
        .expect("bad index");
    assert!(query::PrefixTable::open(&args[3]), "prefix table rejected");

    let common: cyime_core::fnv::FnvSet<String> = lines(&format!("{}/common.txt", dir))
        .into_iter().filter(|s| !s.is_empty()).collect();
    let mut states: HashMap<usize, pipeline::UserState> = HashMap::new();
    for line in lines(&format!("{}/state.tsv", dir)) {
        if line.is_empty() { continue; }
        let p: Vec<&str> = line.split('\t').collect();
        let sid: usize = p[0].parse().expect("bad sid");
        let st = states.entry(sid).or_insert_with(|| {
            pipeline::UserState { common: common.clone(), ..Default::default() }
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
            pipeline::UserState { common: common.clone(), ..Default::default() }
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

    // warm up
    for _ in 0..3 {
        for c in &cases {
            let st = states.get(&c.sid).unwrap();
            let r = pipeline::assemble(&idx, &c.code, c.common_only, c.show_extended, st);
            if let Some(v) = r {
                let m: Vec<(String, String, &str, bool)> = v
                    .iter().map(|x| (x.text.to_string(), x.code.to_string(), x.comment, x.user_added))
                    .collect();
                black_box(encode_candidates(&m));
            }
        }
    }

    let mut asm_ns = 0u128;
    let mut enc_ns = 0u128;
    let mut bytes = 0usize;
    let mut strings = 0usize;
    let mut rows = 0usize;
    let mut queries = 0usize;
    for _ in 0..rounds {
        for c in &cases {
            let st = states.get(&c.sid).unwrap();
            let t = Instant::now();
            let r = pipeline::assemble(&idx, &c.code, c.common_only, c.show_extended, st);
            asm_ns += t.elapsed().as_nanos();
            if let Some(v) = r {
                rows += v.len();
                strings += v.len() * 4;
                let m: Vec<(String, String, &str, bool)> = v
                    .into_iter().map(|x| (x.text.to_string(), x.code.to_string(), x.comment, x.user_added))
                    .collect();
                let t = Instant::now();
                let buf = black_box(encode_candidates(&m));
                enc_ns += t.elapsed().as_nanos();
                bytes += buf.len();
            }
            queries += 1;
        }
    }
    let n = queries as f64;
    println!(concat!(
        "{{\"cases\":{},\"queries\":{},\"assemble_us\":{:.4},\"encode_us\":{:.4},",
        "\"native_total_us\":{:.4},\"bytes_per_key\":{:.2},",
        "\"strings_per_key\":{:.2},\"rows_per_key\":{:.2}}}"
    ),
        cases.len(), queries,
        asm_ns as f64 / n / 1000.0,
        enc_ns as f64 / n / 1000.0,
        (asm_ns + enc_ns) as f64 / n / 1000.0,
        bytes as f64 / n,
        strings as f64 / n,
        rows as f64 / n);
}
