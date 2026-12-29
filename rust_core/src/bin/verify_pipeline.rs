//! A/B gate for the native candidate pipeline, same discipline as the PC
//! `run_native_filter_ab.sh`: identical inputs, byte-for-byte candidate rows.
//!
//! usage: verify_pipeline <wubi_index.bin> <fixtures_dir> [wubi_prefix.bin]
//!        verify_pipeline <wubi_index.bin> <fixtures_dir> [wubi_prefix.bin] --regen
//!
//! Default is STRICT: any mismatch fails the gate. `--regen` rewrites
//! expected.tsv from the CURRENT engine output.
//!
//! Baseline policy (v4.0.121): the dictionary is DATA and changes often.
//! Candidate drift caused by a dictionary update is NORMAL, so the build
//! gate inherits the new baseline via --regen whenever fixtures/dict.sha256
//! shows the dictionary changed. When the dictionary is STABLE the gate runs
//! STRICT, so a program-only regression (engine / JNI / pipeline) still fails.
//! build_apk.py itself never passes --regen; only gate #41 decides, and only
//! on a dictionary fingerprint change.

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
// verifier pulls sources in by path, so the module must exist at the root.
#[path = "../gb2312_l1.rs"]
mod gb2312_l1;

use std::collections::HashMap;
use std::env;
use std::fs;
use std::io::{BufRead, BufReader};

use pipeline::{Cand, UserState};
use query::Index;

fn lines(path: &str) -> Vec<String> {
    let f = fs::File::open(path).unwrap_or_else(|e| panic!("cannot open {}: {}", path, e));
    BufReader::new(f).lines().map(|l| l.expect("bad line")).collect()
}

fn render<'a>(cands: Option<Vec<Cand<'a>>>) -> String {
    let mut cells: Vec<String> = Vec::new();
    match cands {
        None => {
            cells.push("-1".to_string());
            cells.push("FALLBACK".to_string());
        }
        Some(v) => {
            cells.push(v.len().to_string());
            for c in v {
                cells.push(c.text.to_string());
                cells.push(c.code.to_string());
                cells.push(c.comment.to_string());
                cells.push(if c.user_added { "1" } else { "0" }.to_string());
            }
        }
    }
    cells.join("\t")
}

fn main() {
    let raw: Vec<String> = env::args().collect();
    let regen = raw.iter().any(|a| a == "--regen");
    let args: Vec<String> = raw.into_iter().filter(|a| a != "--regen").collect();
    if args.len() < 3 {
        eprintln!("usage: verify_pipeline <wubi_index.bin> <fixtures_dir> [wubi_prefix.bin] [--regen]");
        std::process::exit(2);
    }
    let dir = &args[2];
    let data = fs::read(&args[1]).expect("cannot read index");
    let idx = Index::from_bytes(data).expect("bad index header");
    eprintln!("index records: {}", idx.count());
    if args.len() >= 4 {
        if query::PrefixTable::open(&args[3]) {
            eprintln!("prefix table: {} entries (FAST path)",
                      query::get_prefix().unwrap().count());
        } else {
            eprintln!("WARN: prefix table rejected, using live scan");
        }
    } else {
        eprintln!("prefix table: not loaded (SCAN fallback path)");
    }

    let common: fnv::FnvSet<String> = lines(&format!("{}/common.txt", dir))
        .into_iter()
        .filter(|s| !s.is_empty())
        .collect();

    let mut states: HashMap<usize, UserState> = HashMap::new();
    for line in lines(&format!("{}/state.tsv", dir)) {
        if line.is_empty() { continue; }
        let p: Vec<&str> = line.split('\t').collect();
        let sid: usize = p[0].parse().expect("bad state id");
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
            "pos" => st.pos.push((
                a.to_string(),
                b.to_string(),
                p.get(4).copied().unwrap_or("0").parse().unwrap_or(0),
            )),
            other => panic!("unknown state kind: {}", other),
        }
    }
    // Every state must exist, even when it has no rows at all.
    for sid in 0..5 {
        states.entry(sid).or_insert_with(|| {
            UserState { common: common.clone(), ..Default::default() }
        });
    }

    let mut expected: HashMap<usize, String> = HashMap::new();
    for line in lines(&format!("{}/expected.tsv", dir)) {
        if line.is_empty() { continue; }
        let p: Vec<&str> = line.split('\t').collect();
        let cid: usize = p[0].parse().expect("bad case id");
        expected.insert(cid, p[1..].join("\t"));
    }

    let mut total = 0usize;
    let mut bad = 0usize;
    let mut fallback = 0usize;
    let mut regenerated: Vec<String> = Vec::new();
    for line in lines(&format!("{}/cases.tsv", dir)) {
        if line.is_empty() { continue; }
        let p: Vec<&str> = line.split('\t').collect();
        let cid: usize = p[0].parse().expect("bad case id");
        let code = p[1];
        let common_only = p[2] == "1";
        let show_extended = p[3] == "1";
        let sid: usize = p[4].parse().expect("bad state id");
        let st = states.get(&sid).expect("missing state");
        let got = render(pipeline::assemble(&idx, code, common_only, show_extended, st));
        if regen {
            // Explicit maintenance mode: CURRENT engine output becomes the
            // new baseline. Preserve the exact cid\tcells layout so the
            // strict reader above parses it byte-for-byte next run.
            regenerated.push(format!("{}\t{}", cid, got));
        } else {
            let want = expected.get(&cid).unwrap_or_else(|| panic!("no expected row for {}", cid));
            if got != *want {
                bad += 1;
                if bad <= 6 {
                    eprintln!("MISMATCH case {} code={:?} state={}\n  want={:?}\n  got ={:?}",
                              cid, code, sid, want, got);
                }
            }
        }
        if got.starts_with("-1\t") { fallback += 1; }
        total += 1;
    }
    if regen {
        let path = format!("{}/expected.tsv", dir);
        let mut body = regenerated.join("\n");
        body.push('\n');
        fs::write(&path, body.as_bytes())
            .unwrap_or_else(|e| panic!("cannot write {}: {}", path, e));
        eprintln!("BASELINE REGENERATED from current engine: {} cases ({} fallbacks) -> {}",
                  total, fallback, path);
        return;
    }
    println!("RUST PIPELINE VERIFY: {} cases ({} fallbacks), {} mismatches", total, fallback, bad);
    if bad > 0 { std::process::exit(1); }
}
