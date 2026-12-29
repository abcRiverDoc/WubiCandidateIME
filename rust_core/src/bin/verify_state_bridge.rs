//! A/B gate for the P1 JNI state bridge.
//!
//! The Android fast path is: Java serializes UserState -> UTF-8 blob ->
//! `state::parse_blob` -> `pipeline::assemble` -> flat String[].
//! This host test drives the EXACT same parser and assembler over the same
//! fixtures, then compares byte-for-byte with expected.tsv. It also checks
//! that malformed / incomplete blobs are rejected (so the fast path is
//! disabled instead of serving candidates from a partial state).
//!
//! usage: verify_state_bridge <wubi_index.bin> <fixtures_dir> [wubi_prefix.bin]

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
#[path = "../state.rs"]
mod state;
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

fn render(cands: Option<Vec<Cand<'_>>>) -> String {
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

type Row = (String, String, String, String); // kind, a, b, c

fn kind_of(k: &str) -> &'static str {
    match k {
        "deleted" => "D",
        "forceCommon" => "F",
        "forceExt" => "E",
        "add" => "A",
        "perm" => "P",
        "learned" => "L",
        "pos" => "R",
        other => panic!("unknown state kind: {}", other),
    }
}

/// Mirrors DictEngine.serializeUserState(): C first, then kinds in the
/// Java iteration order, all fields escaped, records separated by '\n'.
fn blob_for(common_blob: &str, rows: &[Row]) -> Vec<u8> {
    let mut out = String::with_capacity(24576);
    out.push_str("C\t");
    out.push_str(&state::escape(common_blob));
    out.push('\n');
    for kind in ["D", "F", "E", "A", "P", "L", "R"] {
        for (k, a, b, c) in rows.iter().filter(|r| r.0 == kind) {
            out.push_str(k);
            out.push('\t');
            out.push_str(&state::escape(a));
            if !b.is_empty() || !c.is_empty() || k == "A" || k == "P" || k == "L" || k == "R" {
                out.push('\t');
                out.push_str(&state::escape(b));
            }
            if k == "R" {
                out.push('\t');
                out.push_str(c);
            }
            out.push('\n');
        }
    }
    out.into_bytes()
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 3 {
        eprintln!("usage: verify_state_bridge <wubi_index.bin> <fixtures_dir> [wubi_prefix.bin]");
        std::process::exit(2);
    }
    let dir = &args[2];
    let data = fs::read(&args[1]).expect("cannot read index");
    let idx = Index::from_bytes(data).expect("bad index header");
    if args.len() >= 4 {
        assert!(query::PrefixTable::open(&args[3]), "prefix table rejected");
        eprintln!("prefix table: {} entries (FAST path)",
                  query::get_prefix().unwrap().count());
    }

    // --- escape round-trip, including user text with TAB / newline / slash ---
    let tricky = "中\\文\t含\n换行";
    assert_eq!(state::unescape(&state::escape(tricky)), tricky);
    assert!(state::parse_blob(b"X\tunknown\nC\tabc\n").is_none(),
            "unknown record must be rejected");
    assert!(state::parse_blob(b"D\tabc\n").is_none(),
            "missing common set must be rejected");
    assert!(state::parse_blob(b"C\ta\tb\nD\tx\n").is_none(),
            "truncated common set must be rejected");
    eprintln!("blob guards: escape round-trip OK, malformed blobs rejected");

    let common_blob: String = lines(&format!("{}/common.txt", dir))
        .into_iter()
        .filter(|s| !s.is_empty())
        .collect::<Vec<String>>()
        .join(&state::SEP.to_string());

    let mut by_sid: HashMap<usize, Vec<Row>> = HashMap::new();
    for line in lines(&format!("{}/state.tsv", dir)) {
        if line.is_empty() { continue; }
        let p: Vec<&str> = line.split('\t').collect();
        let sid: usize = p[0].parse().expect("bad state id");
        let a = p.get(2).copied().unwrap_or("");
        let b = p.get(3).copied().unwrap_or("");
        let c = p.get(4).copied().unwrap_or("0");
        by_sid.entry(sid).or_default().push((
            kind_of(p[1]).to_string(), a.to_string(), b.to_string(), c.to_string()));
    }
    for sid in 0..5 {
        by_sid.entry(sid).or_default();
    }

    // Parse every state through the production blob parser.
    let mut states: HashMap<usize, UserState> = HashMap::new();
    for (sid, rows) in &by_sid {
        let blob = blob_for(&common_blob, rows);
        let st = state::parse_blob(&blob)
            .unwrap_or_else(|| panic!("state {} failed to parse", sid));
        assert_eq!(st.common.len(),
                   common_blob.split(state::SEP).filter(|s| !s.is_empty()).count(),
                   "common set size changed");
        states.insert(*sid, st);
    }
    eprintln!("parsed {} state snapshots via the production blob parser", states.len());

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
        let want = expected.get(&cid).unwrap_or_else(|| panic!("no expected row for {}", cid));
        if got != *want {
            bad += 1;
            if bad <= 6 {
                eprintln!("MISMATCH case {} code={:?} state={}\n  want={:?}\n  got ={:?}",
                          cid, code, sid, want, got);
            }
        }
        if got.starts_with("-1\t") { fallback += 1; }
        total += 1;
    }
    println!("STATE BRIDGE VERIFY: {} cases ({} fallbacks), {} mismatches",
             total, fallback, bad);
    if bad > 0 { std::process::exit(1); }
}
