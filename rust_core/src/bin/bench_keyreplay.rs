//! v6.6.683 end-to-end KEY-REPLAY benchmark (borrowed idea: librime rime_bench).
//!
//! Replays a deterministic keyboard corpus (keys, not pre-baked codes) through
//! the same candidate pipeline an IME keystroke takes:
//!   aa KeyDown -> assemble + encode_cands -> candidate list
//!   Backspace  -> drop the last composing letter
//!   Space/1..5 -> commit the highlighted candidate, reset the composing code
//!   Escape     -> abandon the composing code
//!
//! Reported per run (JSON on stdout, one object per run):
//!   keys            total keystrokes replayed
//!   cases           corpus groups replayed
//!   cold_us         first-key latency (empty caches, index already mapped)
//!   p50/p90/p99/max microsecond latency per key (all keystrokes)
//!   p50/p90/p99     per-key latency separated for compose vs commit keys
//!   peak_rss_kb     process peak working set / resident set (OS-reported)
//!   distinct_codes  number of distinct composing codes exercised
//!   sink            64-bit checksum of every produced candidate byte stream
//!                   (keeps the optimizer honest, like `black_box`)
//!
//! The corpus is SHORT and deterministic: percentiles are reproducible on the
//! same host. Host x86_64 wall time only; no Find N6 / ARM timing is implied.
//!
//! usage: bench_keyreplay <index> <fixtures> <prefix> <rounds> [--json]

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
use cyime_core::{encode_cands, pipeline, query};
use std::collections::HashMap;
use std::env;
use std::fs;
use std::hint::black_box;
use std::io::{BufRead, BufReader};
use std::time::Instant;

use pipeline::{Cand, UserState};
use query::Index;

fn lines(path: &str) -> Vec<String> {
    let f = fs::File::open(path).unwrap_or_else(|e| panic!("cannot open {}: {}", path, e));
    BufReader::new(f).lines().map(|l| l.expect("bad line")).collect()
}

/// One keyboard token in the corpus.
#[derive(Clone, Debug, PartialEq)]
enum Key {
    Letter(u8),
    Backspace,
    Commit(usize),
    Escape,
}

fn parse_keys(s: &str) -> Vec<Key> {
    let mut out = Vec::new();
    for tok in s.split_whitespace() {
        let k = match tok {
            "Backspace" => Key::Backspace,
            "Space" => Key::Commit(0),
            "Escape" => Key::Escape,
            "1" => Key::Commit(0),
            "2" => Key::Commit(1),
            "3" => Key::Commit(2),
            "4" => Key::Commit(3),
            "5" => Key::Commit(4),
            _ => {
                let b = tok.as_bytes();
                assert!(b.len() == 1 && b[0].is_ascii_lowercase(),
                        "unknown key token: {}", tok);
                Key::Letter(b[0])
            }
        };
        out.push(k);
    }
    out
}

fn pct(sorted: &[f64], q: f64) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    if q <= 0.0 {
        return sorted[0];
    }
    if q >= 1.0 {
        return sorted[sorted.len() - 1];
    }
    // Nearest-rank on an already sorted sample; deterministic, no RNG.
    let idx = ((sorted.len() as f64 - 1.0) * q).round() as usize;
    sorted[idx.min(sorted.len() - 1)]
}

fn round2(v: f64) -> f64 {
    (v * 100.0).round() / 100.0
}

/// Peak resident set size in KiB, or 0 when the OS cannot report it.
/// Windows: GetProcessMemoryInfo(PeakWorkingSetSize) via a tiny kernel32 FFI
/// (no external crate: cyime_core stays dependency-free on the host).
/// Linux: /proc/self/status VmHWM.
/// Other: 0 (honest "unknown", never a fabricated number).
fn peak_rss_kb() -> u64 {
    #[cfg(target_os = "windows")]
    {
        #[repr(C)]
        struct ProcessMemoryCounters {
            cb: u32,
            page_fault_count: u32,
            peak_working_set_size: usize,
            working_set_size: usize,
            quota_peak_paged_pool_usage: usize,
            quota_paged_pool_usage: usize,
            quota_peak_non_paged_pool_usage: usize,
            quota_non_paged_pool_usage: usize,
            pagefile_usage: usize,
            peak_pagefile_usage: usize,
        }
        extern "system" {
            fn GetCurrentProcess() -> *mut core::ffi::c_void;
            fn K32GetProcessMemoryInfo(
                process: *mut core::ffi::c_void,
                counters: *mut ProcessMemoryCounters,
                cb: u32,
            ) -> i32;
        }
        let mut c = ProcessMemoryCounters {
            cb: core::mem::size_of::<ProcessMemoryCounters>() as u32,
            page_fault_count: 0,
            peak_working_set_size: 0,
            working_set_size: 0,
            quota_peak_paged_pool_usage: 0,
            quota_paged_pool_usage: 0,
            quota_peak_non_paged_pool_usage: 0,
            quota_non_paged_pool_usage: 0,
            pagefile_usage: 0,
            peak_pagefile_usage: 0,
        };
        let ok = unsafe {
            K32GetProcessMemoryInfo(GetCurrentProcess(), &mut c,
                                    core::mem::size_of::<ProcessMemoryCounters>() as u32)
        };
        if ok != 0 {
            return (c.peak_working_set_size / 1024) as u64;
        }
        0
    }
    #[cfg(target_os = "linux")]
    {
        if let Ok(txt) = fs::read_to_string("/proc/self/status") {
            for line in txt.lines() {
                if let Some(rest) = line.strip_prefix("VmHWM:") {
                    if let Some(num) = rest.split_whitespace().next() {
                        if let Ok(v) = num.parse::<u64>() {
                            return v;
                        }
                    }
                }
            }
        }
        return 0;
    }
    #[cfg(not(any(target_os = "windows", target_os = "linux")))]
    {
        0
    }
}

fn render(rows: &[Cand<'_>]) -> Vec<u8> {
    encode_cands(rows)
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 5 {
        eprintln!("usage: bench_keyreplay <index> <fixtures> <prefix> <rounds> [--json]");
        std::process::exit(2);
    }
    let fixtures = &args[2];
    let rounds: usize = args[4].parse().expect("bad rounds");
    let json_only = args.iter().any(|a| a == "--json");
    let idx = Index::from_bytes(fs::read(&args[1]).expect("read index")).expect("bad index");
    assert!(query::PrefixTable::open(&args[3]), "prefix table rejected");

    // Same UserState fixtures the strict replay uses (common.txt + state.tsv).
    let common: cyime_core::fnv::FnvSet<String> = lines(&format!("{}/common.txt", fixtures))
        .into_iter()
        .filter(|s| !s.is_empty())
        .collect();
    let mut states: HashMap<usize, UserState> = HashMap::new();
    for line in lines(&format!("{}/state.tsv", fixtures)) {
        if line.is_empty() {
            continue;
        }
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
    let base_state_ref: Option<&UserState> = states.get(&0);
    let owned_base: UserState;
    let base_state: &UserState = match base_state_ref {
        Some(s) => s,
        None => {
            owned_base = UserState { common: common.clone(), ..Default::default() };
            &owned_base
        }
    };

    // Corpus: group <TAB> keys. Groups are replayed in file order; every token
    // is one real keystroke.
    let mut groups: Vec<(String, Vec<Key>)> = Vec::new();
    for line in lines(&format!("{}/kbd_corpus.tsv", fixtures)) {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut it = line.splitn(2, '\t');
        let g = it.next().unwrap_or("");
        let k = it.next().unwrap_or("");
        assert!(!g.is_empty() && !k.is_empty(), "bad corpus line: {}", line);
        groups.push((g.to_string(), parse_keys(k)));
    }
    assert!(!groups.is_empty(), "empty keyboard corpus");

    // Canonical replay: walk every group, timing each keystroke. The compose
    // path allocates `String`s only at the end of a word; the common case is a
    // prefix code extended one letter at a time.
    let mut samples: Vec<f64> = Vec::new();
    let mut compose_us: Vec<f64> = Vec::new();
    let mut commit_us: Vec<f64> = Vec::new();
    let mut distinct: cyime_core::fnv::FnvSet<String> = cyime_core::fnv::FnvSet::default();
    let mut sink: u64 = 0;
    let mut cold_us = 0.0f64;
    let mut first_key = true;

    for _ in 0..rounds {
        for (_g, keys) in groups.iter() {
            let mut code = String::new();
            for k in keys {
                let t0 = Instant::now();
                let mut buf: Vec<u8> = Vec::new();
                match k {
                    Key::Letter(b) => {
                        code.push(*b as char);
                        if code.len() <= pipeline::MAX_CODE_LEN {
                            distinct.insert(code.clone());
                            if let Some(rows) =
                                pipeline::assemble(&idx, &code, false, false, base_state)
                            {
                                buf = black_box(render(&rows));
                            }
                        }
                    }
                    Key::Backspace => {
                        code.pop();
                        if !code.is_empty() {
                            if let Some(rows) =
                                pipeline::assemble(&idx, &code, false, false, base_state)
                            {
                                buf = black_box(render(&rows));
                            }
                        }
                    }
                    Key::Commit(sel) => {
                        // Space / digit commits: the candidate list for the
                        // current composing code is re-read (the IME has to
                        // know what it is committing), then the code resets.
                        if !code.is_empty() {
                            if let Some(rows) =
                                pipeline::assemble(&idx, &code, false, false, base_state)
                            {
                                if let Some(row) = rows.get(*sel) {
                                    buf = black_box(row.text.as_bytes().to_vec());
                                }
                            }
                        }
                        code.clear();
                    }
                    Key::Escape => {
                        code.clear();
                    }
                }
                let us = t0.elapsed().as_secs_f64() * 1e6;
                if first_key {
                    cold_us = us;
                    first_key = false;
                }
                samples.push(us);
                match k {
                    Key::Letter(_) | Key::Backspace => compose_us.push(us),
                    Key::Commit(_) => commit_us.push(us),
                    Key::Escape => {}
                }
                for b in &buf {
                    sink = sink.wrapping_mul(1099511628211).wrapping_add(*b as u64);
                }
            }
        }
    }

    let mut sorted = samples.clone();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let mut csorted = compose_us.clone();
    csorted.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let mut psorted = commit_us.clone();
    psorted.sort_by(|a, b| a.partial_cmp(b).unwrap());

    let peak = peak_rss_kb();
    let json = format!(
        "{{\"keys\":{},\"cases\":{},\"rounds\":{},\"cold_us\":{},\"p50_us\":{},\
         \"p90_us\":{},\"p99_us\":{},\"max_us\":{},\"compose_p50_us\":{},\
         \"compose_p90_us\":{},\"compose_p99_us\":{},\"commit_p50_us\":{},\
         \"distinct_codes\":{},\"peak_rss_kb\":{},\"sink\":{}}}",
        samples.len(),
        groups.len(),
        rounds,
        round2(cold_us),
        round2(pct(&sorted, 0.50)),
        round2(pct(&sorted, 0.90)),
        round2(pct(&sorted, 0.99)),
        round2(*sorted.last().unwrap_or(&0.0)),
        round2(pct(&csorted, 0.50)),
        round2(pct(&csorted, 0.90)),
        round2(pct(&csorted, 0.99)),
        round2(pct(&psorted, 0.50)),
        distinct.len(),
        peak,
        sink,
    );
    if json_only {
        println!("{}", json);
    } else {
        println!("{}", json);
        eprintln!(
            "keys={} p50={:.2}us p90={:.2}us p99={:.2}us max={:.2}us peak_rss={}KiB",
            samples.len(),
            pct(&sorted, 0.50),
            pct(&sorted, 0.90),
            pct(&sorted, 0.99),
            sorted.last().copied().unwrap_or(0.0),
            peak
        );
    }
}
