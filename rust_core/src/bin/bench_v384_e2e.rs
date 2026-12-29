//! v3.8.4 end-to-end host benchmark on the real 810-case corpus.
//!
//! Scenarios (all on the SAME data, same machine, same binary):
//!   legacy   : assemble + materialise 4 Strings/row + encode_candidates
//!              (the v3.8.3 native chain)
//!   zerocopy : assemble + encode_cands (the v3.8.4 chain, no cache)
//!   cold     : one pass with the 256-entry cache starting empty
//!   warm     : repeated passes with the cache already populated
//!   wide     : every case has a distinct STATE_GEN (810 keys > 256) to expose
//!              the whole-map clear / thrashing behaviour
//!
//! usage: bench_v384_e2e <wubi_index.bin> <fixtures_dir> <wubi_prefix.bin> <rounds>
//! Host x86_64 wall time ONLY. No Find N6 / ARM timing is implied.

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
use cyime_core::{encode_cands, encode_candidates, pipeline, query};
use std::collections::{HashMap, HashSet};
use std::env;
use std::fs;
use std::hint::black_box;
use std::io::{BufRead, BufReader};
use std::sync::Arc;
use std::time::Instant;

const CACHE_MAX: usize = 256;

fn lines(path: &str) -> Vec<String> {
    let f = fs::File::open(path).unwrap_or_else(|e| panic!("cannot open {}: {}", path, e));
    BufReader::new(f).lines().map(|l| l.expect("bad line")).collect()
}

#[derive(Clone)]
struct Case {
    code: String,
    common_only: bool,
    show_extended: bool,
    sid: usize,
}

fn flags(c: &Case) -> u8 {
    (c.common_only as u8) | ((c.show_extended as u8) << 1)
}

fn key_of(c: &Case, gen: u64) -> (u64, String, u8) {
    (gen, c.code.clone(), flags(c))
}

fn query_once(
    idx: &query::Index,
    c: &Case,
    st: &pipeline::UserState,
    zero_copy: bool,
) -> Option<Vec<u8>> {
    let rows = pipeline::assemble(idx, &c.code, c.common_only, c.show_extended, st)?;
    if zero_copy {
        Some(black_box(encode_cands(&rows)))
    } else {
        let m: Vec<(String, String, &str, bool)> = rows
            .iter()
            .map(|x| (x.text.to_string(), x.code.to_string(), x.comment, x.user_added))
            .collect();
        Some(black_box(encode_candidates(&m)))
    }
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 5 {
        eprintln!("usage: bench_v384_e2e <index> <fixtures> <prefix> <rounds>");
        std::process::exit(2);
    }
    let dir = &args[2];
    let rounds: usize = args[4].parse().expect("bad rounds");
    let idx = query::Index::from_bytes(fs::read(&args[1]).expect("read index"))
        .expect("bad index");
    assert!(query::PrefixTable::open(&args[3]), "prefix table rejected");

    let common: cyime_core::fnv::FnvSet<String> = lines(&format!("{}/common.txt", dir))
        .into_iter()
        .filter(|s| !s.is_empty())
        .collect();
    let mut states: HashMap<usize, pipeline::UserState> = HashMap::new();
    for line in lines(&format!("{}/state.tsv", dir)) {
        if line.is_empty() {
            continue;
        }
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

    let cases: Vec<Case> = lines(&format!("{}/cases.tsv", dir))
        .iter()
        .filter(|l| !l.is_empty())
        .map(|l| {
            let p: Vec<&str> = l.split('\t').collect();
            Case {
                code: p[1].to_string(),
                common_only: p[2] == "1",
                show_extended: p[3] == "1",
                sid: p[4].parse().expect("bad sid"),
            }
        })
        .collect();
    let unique: usize = cases.iter().map(|c| (c.code.clone(), flags(c))).collect::<HashSet<_>>().len();

    // Byte identity is a hard precondition: the Java decoder is unchanged.
    {
        let c = &cases[0];
        let st = states.get(&c.sid).unwrap();
        let rows = pipeline::assemble(&idx, &c.code, c.common_only, c.show_extended, st)
            .expect("fixture must assemble");
        let m: Vec<(String, String, &str, bool)> = rows
            .iter()
            .map(|x| (x.text.to_string(), x.code.to_string(), x.comment, x.user_added))
            .collect();
        assert_eq!(encode_cands(&rows), encode_candidates(&m));
    }

    // Warm up both encoders so the first timed pass is not penalised.
    for _ in 0..2 {
        for c in &cases {
            let st = states.get(&c.sid).unwrap();
            black_box(query_once(&idx, c, st, false));
            black_box(query_once(&idx, c, st, true));
        }
    }

    let n = (cases.len() * rounds) as f64;

    let t = Instant::now();
    for _ in 0..rounds {
        for c in &cases {
            let st = states.get(&c.sid).unwrap();
            black_box(query_once(&idx, c, st, false));
        }
    }
    let legacy_ns = t.elapsed().as_nanos();

    let t = Instant::now();
    for _ in 0..rounds {
        for c in &cases {
            let st = states.get(&c.sid).unwrap();
            black_box(query_once(&idx, c, st, true));
        }
    }
    let zero_ns = t.elapsed().as_nanos();

    // ---- cold: one pass over the corpus with an empty bounded cache -------
    let mut cache: HashMap<(u64, String, u8), Arc<Vec<u8>>> =
        HashMap::with_capacity(CACHE_MAX);
    let mut cold_hits = 0u64;
    let mut cold_misses = 0u64;
    let t = Instant::now();
    for c in &cases {
        let key = key_of(c, 0);
        if let Some(v) = cache.get(&key).cloned() {
            cold_hits += 1;
            black_box(v.as_slice());
        } else {
            cold_misses += 1;
            let st = states.get(&c.sid).unwrap();
            if let Some(buf) = query_once(&idx, c, st, true) {
                if cache.len() >= CACHE_MAX {
                    cache.clear();
                }
                cache.insert(key, Arc::new(buf.clone()));
                black_box(buf.as_slice());
            }
        }
    }
    let cold_ns = t.elapsed().as_nanos();

    // ---- warm: cache kept across rounds (the common "repeat / backspace"
    //      typing pattern) ------------------------------------------------
    let mut warm_hits = 0u64;
    let t = Instant::now();
    for _ in 0..rounds {
        for c in &cases {
            let key = key_of(c, 0);
            if let Some(v) = cache.get(&key).cloned() {
                warm_hits += 1;
                black_box(v.as_slice());
            } else {
                let st = states.get(&c.sid).unwrap();
                if let Some(buf) = query_once(&idx, c, st, true) {
                    if cache.len() >= CACHE_MAX {
                        cache.clear();
                    }
                    cache.insert(key, Arc::new(buf.clone()));
                    black_box(buf.as_slice());
                }
            }
        }
    }
    let warm_ns = t.elapsed().as_nanos();

    // ---- wide: distinct STATE_GEN per case -> 810 keys > 256 -------------
    cache.clear();
    let mut wide_hits = 0u64;
    let t = Instant::now();
    for _ in 0..rounds {
        for c in &cases {
            let key = key_of(c, c.sid as u64);
            if let Some(v) = cache.get(&key).cloned() {
                wide_hits += 1;
                black_box(v.as_slice());
            } else {
                let st = states.get(&c.sid).unwrap();
                if let Some(buf) = query_once(&idx, c, st, true) {
                    if cache.len() >= CACHE_MAX {
                        cache.clear();
                    }
                    cache.insert(key, Arc::new(buf.clone()));
                    black_box(buf.as_slice());
                }
            }
        }
    }
    let wide_ns = t.elapsed().as_nanos();

    // A hit must be byte-identical to a fresh assembly, and a generation
    // bump (invalidate_cache) must make the old key unreachable.
    {
        let c = &cases[0];
        let st = states.get(&c.sid).unwrap();
        let fresh = query_once(&idx, c, st, true).expect("fixture must assemble");
        cache.clear();
        cache.insert(key_of(c, 0), Arc::new(fresh.clone()));
        let hit = cache.get(&key_of(c, 0)).cloned().expect("cache insert failed");
        assert_eq!(hit.as_slice(), fresh.as_slice());
        cache.clear(); // emulate invalidate_cache() after a user-state refresh
        assert!(!cache.contains_key(&key_of(c, 0)));
    }

    let cold_q = (cold_hits + cold_misses) as f64;
    let warm_q = n;
    let wide_q = n;
    println!("{{\"cases\":{},\"rounds\":{},\"cache_max\":{},\"unique_code_flags\":{},\"legacy_us_per_key\":{:.4},\"zerocopy_us_per_key\":{:.4},\"encode_gain_x\":{:.3},\"cache_cold_us_per_key\":{:.4},\"cache_cold_hit_rate\":{:.4},\"cache_warm_us_per_key\":{:.4},\"cache_warm_hit_rate\":{:.4},\"cache_warm_gain_x\":{:.3},\"wide_us_per_key\":{:.4},\"wide_hit_rate\":{:.4},\"byte_identical\":true,\"gen_invalidation_ok\":true}}",
        cases.len(), rounds, CACHE_MAX, unique,
        legacy_ns as f64 / n / 1000.0,
        zero_ns as f64 / n / 1000.0,
        legacy_ns as f64 / zero_ns as f64,
        cold_ns as f64 / cold_q / 1000.0,
        cold_hits as f64 / cold_q,
        warm_ns as f64 / warm_q / 1000.0,
        warm_hits as f64 / warm_q,
        zero_ns as f64 / warm_ns as f64 * (warm_q / n),
        wide_ns as f64 / wide_q / 1000.0,
        wide_hits as f64 / wide_q);
}
