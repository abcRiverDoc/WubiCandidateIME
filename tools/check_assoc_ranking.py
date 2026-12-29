#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Gate #99 (v6.6.679): query-only association ranking normalization.

MiniIME 1.62.0 P4 "safe variant": a mild unigram-prior damping for successors
that appear in many contexts (function words) plus a mild multi-character
length bonus, applied ONLY to Predictor::query. sentence.rs::decode_at and
transition_bonus are deliberately untouched, so the 810-row strict replay,
candidate_golden.json and the #93 performance budget stay intact. The frozen
quality report from P3 is used as evidence that the decode path did not move
(observation, NOT a CI threshold).

This gate pins the Rust implementation, runs the full Rust unit suite, and
carries fail-first defect samples for the four ways the normalization could
silently regress or leak into the sentence DP.
"""
import io
import json
import math
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from rust_gate_common import Gate, version_ok

G = Gate(99, "assoc-ranking")

ALPHA = 0.18
BETA = 0.12
MAX_CHARS = 8
SEED_SCALE = 0.35


def load_pairs(rs):
    blk = rs.split("const SEED_PAIRS:", 1)[1].split("];", 1)[0]
    return re.findall(r'\("([^"]+)",\s*"([^"]+)",\s*(\d+)\)', blk)


def build(pairs):
    """Distinct (prev, next) rows; freq[next] = number of distinct contexts."""
    d, freq = {}, {}
    for p, n, w in pairs:
        b = d.setdefault(p, {})
        if n in b:
            b[n] = max(b[n], int(w))
        else:
            b[n] = int(w)
            freq[n] = freq.get(n, 0) + 1
    return d, freq


def rank(score, n, freq, alpha=ALPHA, beta=BETA):
    c = min(max(len(n), 1), MAX_CHARS)
    prior = 1.0 + alpha * math.log(1 + freq.get(n, 0))
    length = 1.0 + beta * (c - 1)
    return score * length / prior


def ref_query(d, freq, ctx, limit=3, alpha=ALPHA, beta=BETA):
    rows = []
    for n, w in d.get(ctx, {}).items():
        s = w * SEED_SCALE
        if s > 0.0:
            rows.append((n, rank(s, n, freq, alpha, beta)))
    rows.sort(key=lambda x: (-x[1], x[0]))
    return [n for n, _ in rows[:min(max(limit, 1), 8)]]


def main():
    rs = G.read("rust_core/src/predict.rs")
    sen = G.read("rust_core/src/sentence.rs")
    build_py = G.read("tools/build_apk.py")
    print("== Rust implementation invariants ==")
    for marker in (
            "pub const RANK_FREQ_ALPHA: f64 = 0.18;",
            "pub const RANK_LEN_BETA: f64 = 0.12;",
            "const RANK_MAX_CHARS: usize = 8;",
            "freq: HashMap<String, u32>,",
            "fn rebuild_freq(&mut self)",
            "fn rank_score(&self, score: f64, next: &str) -> f64",
            "let prior = 1.0 + RANK_FREQ_ALPHA * (1.0 + f).ln();",
            "let length = 1.0 + RANK_LEN_BETA * (chars - 1) as f64;",
            "rows.push((next.as_str(), self.rank_score(s, next.as_str())));",
            "*self.freq.entry(n.clone()).or_insert(0) += 1;",
            "self.rebuild_freq();",
            "fn rank_freq_counts_distinct_contexts()",
            "fn rank_score_is_mild_bounded_and_monotone()",
            "fn query_ranking_damps_generic_successors()",
            "fn query_ranking_keeps_seed_goldens()",
            "fn rank_normalization_does_not_touch_transition_bonus()",
            "fn freq_snapshot_rebuilds_after_clear_learned()"):
        G.ok(marker in rs, "predict.rs contains " + marker[:62])
    G.ok(rs.count("*self.freq.entry(n.clone()).or_insert(0) += 1;") >= 2,
         "learn and import both keep the prior snapshot in step")
    G.ok(rs.count("self.rank_score(") == 1,
         "normalized key is used at exactly one call site (query)")

    print("== the sentence DP and transition_bonus stay untouched ==")
    # Isolate transition_bonus' body so a stray normalization call is caught.
    tb = rs.split("pub fn transition_bonus(", 1)[1].split("\n    }", 1)[0]
    G.ok("rank_score" not in tb and "RANK_" not in tb,
         "transition_bonus body has no ranking normalization")
    G.ok("TRANS_WEIGHT * (1.0 + s).ln()" in tb,
         "transition_bonus keeps the original pure transition formula")
    for marker in ("rank_score", "RANK_FREQ_ALPHA", "RANK_LEN_BETA",
                   "rebuild_freq"):
        G.ok(marker not in sen, "sentence.rs free of " + marker)
    G.ok("crate::predict::transition_bonus_in(pd, &pw.text, &w.text, now_ms)" in sen,
         "sentence.rs still calls the pure transition bonus")

    print("== cargo test (host) ==")
    G.cargo("predict")

    print("== Python reference model vs Rust golden vectors ==")
    pairs = load_pairs(rs)
    d, freq = build(pairs)
    G.ok(len(pairs) >= 180 and len(freq) == 117,
         "seed table and distinct-successor count parsed")
    G.ok(freq.get("可以") == 9 and freq.get("的") == 2,
         "prior counts distinct contexts, not duplicate seed rows")
    G.ok(sum(freq.values()) == sum(len(b) for b in d.values()),
         "every live map row contributes exactly one prior unit")
    G.ok(ref_query(d, freq, "我们", 3) == ["的", "可以", "需要"],
         "seed golden top-3 survives normalization")
    G.ok(ref_query(d, freq, "问题", 3)[:2] == ["解决", "在于"],
         "generic successor (freq 3) no longer wins the tie")
    G.ok(ref_query(d, freq, "收到", 3) == ["谢谢", "请", "了"],
         "high-frequency particle sinks to the last slot")
    G.ok(ref_query(d, freq, "请", 4)[0] == "查收"
         and "确认" not in ref_query(d, freq, "请", 4)[:2],
         "freq-4 successor loses its tie against freq-1 successors")
    G.ok(rank(2.0, "了", freq) < rank(2.0, "解决", freq),
         "prior + length separate a generic from a specific successor")

    print("== fail-first defect samples ==")
    # (1) No frequency damping: the original alphabetical tie-break returns.
    G.ok(ref_query(d, freq, "问题", 3, alpha=0.0)[0] != "解决",
         "fail-first: alpha=0 (frequency damping removed) is rejected")
    # (2) No length bonus: the normalized key must change measurably.
    G.ok(abs(rank(2.0, "解决", freq, beta=0.0)
             - rank(2.0, "解决", freq)) > 0.1,
         "fail-first: beta=0 (length bonus removed) is rejected")
    # (3) Over-damping corrupts the frozen seed goldens.
    G.ok(ref_query(d, freq, "我们", 3, alpha=1.5) != ["的", "可以", "需要"],
         "fail-first: unbounded damping breaks the seed golden")
    # (4) Frequency counted as total rows instead of distinct successors.
    flat = {n: 1 for n in freq}
    G.ok(ref_query(d, freq, "问题", 3)[0] == "解决"
         and ref_query(d, flat, "问题", 3)[0] == "在于",
         "fail-first: flat prior (no distinct-context count) is rejected")
    # (5) Leaking normalization into the DP must be caught by the text check.
    G.ok("rank_score" not in tb and "rank_score" not in sen,
         "fail-first: DP leak would be rejected by the isolation checks")
    G.ok(rank(3.0, "了", freq) > rank(2.0, "了", freq),
         "control: ranking key stays monotone in the raw decayed score")

    print("== P3 frozen quality report is unchanged (observation, not a gate) ==")
    p = subprocess.run([sys.executable, os.path.join(ROOT, "tools",
                        "eval_candidate_quality.py"), "--json"],
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    G.ok(p.returncode == 0, "frozen quality report still runs")
    try:
        out = json.loads(p.stdout.decode("utf-8", "replace"))
    except Exception:
        out = {}
    # v6.6.918: re-frozen after the dictionary release (standard 98 table
    # replacing the personal-polluted copy): top1 0.8833, mrr 0.9111.
    G.ok(out.get("cases") == 60 and out.get("uncovered") == 0
         and abs(out.get("top1", 0) - 0.8833) < 0.0001
         and abs(out.get("mrr", 0) - 0.9111) < 0.0001,
         "decode-path metrics identical to the v6.6.918 dictionary freeze")
    ev = G.read("tools/eval_candidate_quality.py")
    G.ok("OBSERVATION ONLY" in ev and "NOT a CI gate" in ev,
         "report keeps its observation-only contract")

    print("== version + wiring ==")
    G.ok(version_ok(G.read("src/AndroidManifest.xml")),
         "manifest version is current (>= baseline)")
    G.ok("check_assoc_ranking.py" in build_py,
         "gate #99 wired into build_apk.py")
    G.ok("check_perf_budget.py" in build_py,
         "performance budget gate #93 still runs")
    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
