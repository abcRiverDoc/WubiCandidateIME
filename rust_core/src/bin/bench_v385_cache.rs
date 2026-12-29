//! v3.8.5 cache A/B on the real 810-case corpus.
//!
//! Unlike bench_v384_e2e (which SIMULATED the cache), this bench drives the
//! ACTUAL `cyime_core::cache::CandCache` used by the JNI bridge, side by side
//! with the v3.8.4 "256 entries + clear()" behaviour on identical data.
//!
//! usage: bench_v385_cache <wubi_index.bin> <fixtures_dir> <wubi_prefix.bin> <rounds>
//! Host x86_64 wall time ONLY. No Find N6 / ARM timing is implied.

// v6.6.922: this file is a developer harness, not production code. Silence
// lint noise (lib-only helpers, doc style, range loops) so the workspace
// `clippy --tests` baseline stays clean.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]
use cyime_core::cache::{CandCache, CACHE_MAX};
use cyime_core::{encode_cands, pipeline, query};
use std::collections::HashMap;
use std::env;
use std::fs;
use std::hint::black_box;
use std::io::{BufRead, BufReader};
use std::sync::Arc;
use std::time::Instant;

const LEGACY_MAX: usize = 256;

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

/// The v3.8.4 control group keeps an OWNED `String` key on purpose: allocating
/// that key on every lookup is exactly the cost v4.0.74 removed.
type LegacyKey = (u64, String, u8);

fn assemble(idx: &query::Index, c: &Case, st: &pipeline::UserState) -> Option<Vec<u8>> {
    let rows = pipeline::assemble(idx, &c.code, c.common_only, c.show_extended, st)?;
    Some(black_box(encode_cands(&rows)))
}

/// The v3.8.4 behaviour, kept here as the control group.
struct Legacy {
    map: HashMap<LegacyKey, Arc<Vec<u8>>>,
    hits: u64,
}
impl Legacy {
    fn new() -> Self {
        Self { map: HashMap::with_capacity(LEGACY_MAX), hits: 0 }
    }
}

trait Cache {
    fn lookup(&mut self, gen: u64, flags: u8, code: &str) -> Option<Arc<Vec<u8>>>;
    fn store(&mut self, gen: u64, flags: u8, code: &str, buf: Vec<u8>);
    fn reset(&mut self);
    fn hits(&self) -> u64;
    fn label(&self) -> &'static str;
}

impl Cache for Legacy {
    fn lookup(&mut self, gen: u64, flags: u8, code: &str) -> Option<Arc<Vec<u8>>> {
        // Deliberate allocation: this IS the v3.8.4 behaviour.
        let k: LegacyKey = (gen, code.to_string(), flags);
        let v = self.map.get(&k).cloned();
        if v.is_some() { self.hits += 1; }
        v
    }
    fn store(&mut self, gen: u64, flags: u8, code: &str, buf: Vec<u8>) {
        if self.map.len() >= LEGACY_MAX { self.map.clear(); }
        self.map.insert((gen, code.to_string(), flags), Arc::new(buf));
    }
    fn reset(&mut self) { self.map.clear(); self.hits = 0; }
    fn hits(&self) -> u64 { self.hits }
    fn label(&self) -> &'static str { "v384" }
}

impl Cache for CandCache {
    fn lookup(&mut self, gen: u64, flags: u8, code: &str) -> Option<Arc<Vec<u8>>> {
        self.get(gen, flags, code)
    }
    fn store(&mut self, gen: u64, flags: u8, code: &str, buf: Vec<u8>) {
        let _ = self.insert(gen, flags, code, buf);
    }
    fn reset(&mut self) { self.clear(); self.hits = 0; self.misses = 0; }
    fn hits(&self) -> u64 { self.hits }
    fn label(&self) -> &'static str { "v385" }
}

/// (elapsed_ns, hit_rate, hit_rate_of_last_pass_is_not_separated)
fn run<C: Cache>(
    cache: &mut C,
    cases: &[Case],
    states: &HashMap<usize, pipeline::UserState>,
    idx: &query::Index,
    rounds: usize,
    wide: bool,
    fresh_only: bool,
) -> (u128, f64, u64) {
    cache.reset();
    let mut queries = 0u64;
    let t = Instant::now();
    for _ in 0..rounds {
        for c in cases {
            let gen = if wide { c.sid as u64 } else { 0 };
            let f = flags(c);
            queries += 1;
            if !fresh_only {
                if let Some(v) = cache.lookup(gen, f, &c.code) {
                    black_box(v.as_slice());
                    continue;
                }
            }
            let st = states.get(&c.sid).unwrap();
            if let Some(buf) = assemble(idx, c, st) {
                black_box(buf.as_slice());
                if !fresh_only { cache.store(gen, f, &c.code, buf); }
            }
        }
    }
    let ns = t.elapsed().as_nanos();
    (ns, cache.hits() as f64 / queries as f64, queries)
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 5 {
        eprintln!("usage: bench_v385_cache <index> <fixtures> <prefix> <rounds>");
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

    let cases: Vec<Case> = lines(&format!("{}/cases.tsv", dir))
        .iter().filter(|l| !l.is_empty())
        .map(|l| {
            let p: Vec<&str> = l.split('\t').collect();
            Case {
                code: p[1].to_string(),
                common_only: p[2] == "1",
                show_extended: p[3] == "1",
                sid: p[4].parse().expect("bad sid"),
            }
        }).collect();

    // Warm the CPU / allocator so both groups start from the same state.
    for _ in 0..2 {
        for c in &cases {
            let st = states.get(&c.sid).unwrap();
            black_box(assemble(&idx, c, st));
        }
    }

    // Correctness: a cache hit must be byte-identical to a fresh assembly,
    // and clear() (STATE_GEN bump) must make the old key unreachable.
    {
        let c = &cases[0];
        let st = states.get(&c.sid).unwrap();
        let fresh = assemble(&idx, c, st).expect("fixture must assemble");
        let mut cc = CandCache::new();
        let f = flags(c);
        cc.store(0, f, &c.code, fresh.clone());
        let hit = cc.lookup(0, f, &c.code).expect("cache insert failed");
        assert_eq!(hit.as_slice(), fresh.as_slice());
        cc.reset();
        assert!(cc.lookup(0, f, &c.code).is_none());
    }

    let mut legacy = Legacy::new();
    let mut modern = CandCache::new();

    let (nocache_ns, _, n0) = run(&mut modern, &cases, &states, &idx, rounds, false, true);
    let (l_cold, l_cold_hit, _) = run(&mut legacy, &cases, &states, &idx, 1, false, false);
    let (m_cold, m_cold_hit, _) = run(&mut modern, &cases, &states, &idx, 1, false, false);
    let (l_warm, l_warm_hit, nw) = run(&mut legacy, &cases, &states, &idx, rounds, false, false);
    let (m_warm, m_warm_hit, _) = run(&mut modern, &cases, &states, &idx, rounds, false, false);
    let (l_wide, l_wide_hit, nwide) = run(&mut legacy, &cases, &states, &idx, rounds, true, false);
    let (m_wide, m_wide_hit, _) = run(&mut modern, &cases, &states, &idx, rounds, true, false);

    let us = |ns: u128, n: u64| ns as f64 / n as f64 / 1000.0;
    println!(
        "{{\"cases\":{},\"rounds\":{},\"legacy_max\":{},\"v385_max\":{},\"nocache_us_per_key\":{:.4},\"cold\":{{\"v384_us\":{:.4},\"v385_us\":{:.4},\"v384_hit\":{:.4},\"v385_hit\":{:.4}}},\"warm\":{{\"v384_us\":{:.4},\"v385_us\":{:.4},\"v384_hit\":{:.4},\"v385_hit\":{:.4}}},\"wide\":{{\"v384_us\":{:.4},\"v385_us\":{:.4},\"v384_hit\":{:.4},\"v385_hit\":{:.4},\"v385_vs_nocache_x\":{:.3},\"v385_vs_v384_x\":{:.3}}},\"byte_identical\":true,\"gen_invalidation_ok\":true,\"label\":\"{}\"}}",
        cases.len(), rounds, LEGACY_MAX, CACHE_MAX,
        us(nocache_ns, n0),
        us(l_cold, cases.len() as u64), us(m_cold, cases.len() as u64), l_cold_hit, m_cold_hit,
        us(l_warm, nw), us(m_warm, nw), l_warm_hit, m_warm_hit,
        us(l_wide, nwide), us(m_wide, nwide), l_wide_hit, m_wide_hit,
        nocache_ns as f64 / m_wide as f64,
        l_wide as f64 / m_wide as f64,
        modern.label());
}
