//! v6.6.670 (P1-2 / P1-3): local N-gram next-word prediction + bigram
//! transition scores.
//!
//! Mechanism borrowed from the laoshi IME (see docs/analysis_laoshi_ime_1.0.md):
//! a tiny built-in bigram seed, personal on-device learning of committed
//! word pairs, a time-decay window so stale habits fade, a per-pair weight
//! cap so one repeated word can never dominate, and plain-text export /
//! import. Everything is deterministic pure Rust (timestamps are supplied by
//! the caller), so host tests control the clock exactly.
//!
//! Two consumers live here:
//!   * `query(context, now, limit)` — words shown in the candidate row right
//!     after a commit (P1-2);
//!   * `transition_bonus(prev, next, now)` — extra score for the Wubi sentence
//!     DP in `sentence.rs` so adjacent words that habitually co-occur win ties
//!     (P1-3, the laoshi KenLM/Viterbi idea without the C++ dependency).

use std::borrow::Cow;
use std::collections::HashMap;
use std::sync::{Mutex, MutexGuard, OnceLock};

/// At most this many predictions are offered for one context.
pub const MAX_PREDICT: usize = 3;
/// Learned count saturates here (laoshi `weightCap` idea).
pub const WEIGHT_CAP: u32 = 400;
/// Personal counts lose half their weight every 14 days.
pub const HALF_LIFE_MS: u64 = 14 * 24 * 3600 * 1000;
/// Seed counts are heuristic, not observed, so they are scaled down.
pub const SEED_SCALE: f64 = 0.35;
/// Weight of a bigram bonus inside the sentence DP.
pub const TRANS_WEIGHT: f64 = 0.55;
/// Longest term accepted as a context / prediction (chars).
pub const MAX_TERM_CHARS: usize = 12;
/// Persistence bounds.
pub const MAX_EXPORT_ROWS: usize = 2000;
pub const MAX_IMPORT_ROWS: usize = 4000;

// ---- v6.6.679: query-only ranking normalization (MiniIME 1.62 P4-safe) ----
// A word that is a successor in many different contexts (a function word such
// as "了" / "在于") gets a mild unigram-prior damping; multi-character terms get
// a mild length bonus so short and long words compete fairly. Applied ONLY to
// Predictor::query (association row after a commit). sentence.rs::decode_at and
// transition_bonus are deliberately untouched: the 810-row strict replay and
// all candidate goldens must stay byte-for-byte stable.
/// Damping strength for the global successor-frequency prior.
pub const RANK_FREQ_ALPHA: f64 = 0.18;
/// Per-extra-character bonus for longer successors.
pub const RANK_LEN_BETA: f64 = 0.12;
/// Clamp for the length term (successors are short by construction).
const RANK_MAX_CHARS: usize = 8;

/// Built-in bigram seed of common Mandarin word pairs (prev -> next).
/// Covers daily chat, office communication, prose writing and technical work
/// so a fresh install offers useful predictions before personal learning kicks
/// in. Every (prev, next) key must appear at most once (pinned by a unit test).
const SEED_PAIRS: &[(&str, &str, u32)] = &[
    // --- daily chat (original golden contexts kept intact) ---
    ("我们", "的", 8), ("我们", "可以", 6), ("我们", "需要", 5),
    ("我们", "一起", 4), ("我们", "继续", 4), ("中国", "人民", 6),
    ("人民", "的", 5), ("今天", "天气", 6), ("今天", "下午", 4),
    ("今天", "晚上", 4), ("明天", "见", 5), ("明天", "继续", 4),
    ("谢谢", "大家", 6), ("谢谢", "你", 5), ("大家", "辛苦", 4),
    ("请", "稍等", 5), ("请", "问", 5), ("请问", "一下", 6),
    ("一下", "怎么", 4), ("收到", "请", 5), ("收到", "谢谢", 6),
    ("工作", "顺利", 4), ("好的", "谢谢", 5), ("好的", "马上", 4),
    ("马上", "出发", 4), ("没有", "问题", 6), ("问题", "解决", 4),
    ("天气", "不错", 4), ("天气", "很好", 4), ("时间", "安排", 4),
    ("这个", "问题", 5), ("可以", "吗", 5), ("什么", "时候", 5),
    ("怎么", "办", 4), ("好的", "可以", 4), ("不客气", "再见", 4),
    ("麻烦", "你了", 4), ("已经", "完成", 4),
    ("正在", "处理", 4), ("稍等", "片刻", 4), ("回复", "一下", 4),
    ("你", "好", 6), ("你", "可以", 4), ("我", "觉得", 5),
    ("我", "想", 5), ("我", "需要", 4), ("他", "们", 5),
    ("她", "们", 4), ("这", "个", 5), ("那", "个", 4),
    ("这里", "有", 4), ("那里", "有", 4), ("吃饭", "了", 5),
    ("吃饭", "吗", 4), ("起床", "了", 4), ("睡觉", "了", 4),
    ("天气", "热", 4), ("天气", "冷", 4), ("周末", "一起", 4),
    ("周末", "有空", 4), ("有空", "一起", 4), ("好久", "不见", 5),
    ("最近", "怎么样", 5), ("最近", "忙", 4), ("身体", "健康", 5),
    ("一路", "顺风", 5), ("祝", "你", 5), ("希望", "可以", 4),
    ("希望", "尽快", 4), ("期待", "回复", 5),
    // --- office communication ---
    ("请", "查收", 5), ("请", "确认", 5), ("请", "反馈", 4),
    ("请", "帮忙", 4), ("请", "联系", 4), ("麻烦", "确认", 4),
    ("麻烦", "处理", 4), ("辛苦", "了", 5), ("已经", "收到", 5),
    ("收到", "了", 4), ("稍后", "回复", 5), ("稍后", "联系", 4),
    ("尽快", "回复", 5), ("尽快", "处理", 5), ("关于", "这个", 5),
    ("关于", "此事", 4), ("按照", "要求", 5), ("根据", "情况", 4),
    ("目前", "进度", 5), ("目前", "没有", 4), ("需要", "确认", 5),
    ("需要", "处理", 4), ("需要", "时间", 4), ("可以", "安排", 4),
    ("可以", "考虑", 4), ("可以", "直接", 4), ("建议", "如下", 5),
    ("建议", "使用", 4), ("注意", "安全", 5), ("注意", "保存", 4),
    ("注意", "身体", 5), ("记得", "保存", 5), ("不要", "忘记", 5),
    ("不要", "担心", 4), ("没", "问题", 4), ("完全", "同意", 5),
    ("同意", "这个", 4), ("支持", "这个", 4), ("支持", "一下", 4),
    ("下次", "再", 4), ("回头", "再说", 4), ("回头", "联系", 4),
    ("具体", "情况", 5), ("具体", "如下", 4), ("详细", "内容", 4),
    ("相关", "资料", 5), ("相关", "信息", 4), ("附件", "如下", 5),
    ("以上", "内容", 4), ("如有", "问题", 6), ("如有", "需要", 5),
    ("欢迎", "交流", 4), ("欢迎", "反馈", 4),
    // --- prose / logical connectives ---
    ("因为", "所以", 6), ("虽然", "但是", 6), ("不但", "而且", 5),
    ("如果", "那么", 5), ("不仅", "还", 5), ("首先", "需要", 5),
    ("其次", "需要", 4), ("最后", "确认", 4), ("总之", "来说", 5),
    ("这样", "一来", 5), ("这样", "可以", 4), ("因此", "需要", 5),
    ("所以", "我们", 4), ("但是", "需要", 4), ("而且", "可以", 4),
    ("其实", "不是", 4), ("其实", "可以", 4), ("比如", "说", 5),
    ("例如", "如下", 4), ("重点", "在于", 5), ("关键", "在于", 5),
    ("主要", "原因", 5), ("根本", "原因", 4), ("结果", "表明", 5),
    ("数据", "显示", 5), ("情况", "如下", 4), ("问题", "在于", 4),
    ("方法", "如下", 5), ("步骤", "如下", 5), ("结论", "是", 5),
    // --- technical / development ---
    ("代码", "如下", 5), ("代码", "可以", 4), ("程序", "运行", 5),
    ("系统", "运行", 5), ("系统", "支持", 4), ("功能", "已经", 4),
    ("功能", "可以", 4), ("接口", "返回", 5), ("接口", "调用", 5),
    ("参数", "设置", 4), ("配置", "文件", 5), ("配置", "如下", 4),
    ("日志", "显示", 5), ("测试", "通过", 6), ("测试", "结果", 5),
    ("测试", "失败", 4), ("编译", "通过", 5), ("编译", "失败", 4),
    ("构建", "成功", 5), ("构建", "失败", 4), ("版本", "更新", 5),
    ("版本", "号", 4), ("数据", "库", 4), ("文件", "路径", 5),
    ("文件", "保存", 4), ("错误", "原因", 5), ("错误", "信息", 4),
    ("修复", "了", 4), ("修复", "这个", 4), ("性能", "优化", 5),
    ("内存", "占用", 5), ("启动", "速度", 4), ("运行", "正常", 5),
    ("部署", "到", 4), ("需要", "重启", 4),
];

// ---- v6.6.677: phrase-level continuation table -------------------------
// Borrowed idea from MiniIME 1.62.0 `next_phrases.tsv` / NextWordPredictor:
// a trigger phrase maps to a few short continuations, matched on the LONGEST
// suffix of the last clause. Unlike the upstream project this table is tiny,
// project-authored and static (no corpus, no license / provenance chain).
// Only Predictor::query consumes it; sentence.rs and transition_bonus stay
// untouched so the 810-row strict replay and the Rust goldens are unaffected.
const PHRASE_RULES: &[(&str, &[&str])] = &[
    ("今天", &["天气不错", "下午见", "晚上见"]),
    ("今天天气", &["不错", "很好"]),
    ("谢谢", &["不客气", "非常感谢"]),
    ("谢谢大家", &["的支持", "的关心"]),
    ("收到", &["马上处理", "稍后回复"]),
    ("请", &["稍等", "查收", "确认"]),
    ("请问", &["一下", "怎么"]),
    ("好的", &["马上", "没问题"]),
    ("马上", &["出发", "处理", "回复"]),
    ("问题", &["已解决", "需要确认"]),
    ("这个", &["问题", "可以"]),
    ("因为", &["所以", "需要调整"]),
    ("如果", &["可以", "建议"]),
    ("建议", &["如下", "先确认"]),
    ("麻烦", &["你了", "确认一下"]),
    ("祝", &["你", "工作顺利"]),
    ("周末", &["愉快", "一起"]),
    ("注意", &["安全", "身体"]),
    ("时间", &["安排", "有点紧"]),
    ("目前", &["进度", "没有"]),
    ("已经", &["完成", "收到"]),
    ("需要", &["确认", "处理"]),
    ("希望", &["尽快", "可以"]),
    ("期待", &["回复", "合作"]),
    ("关于", &["这个", "此事"]),
    ("根据", &["情况", "要求"]),
    ("按照", &["要求", "计划"]),
    ("尽快", &["回复", "处理"]),
    ("稍后", &["回复", "联系"]),
    ("辛苦", &["各位", "辛苦了"]),
    ("好久", &["不见"]),
    ("最近", &["怎么样", "比较忙"]),
    ("天气", &["不错", "很好"]),
    ("一路", &["顺风"]),
    ("身体", &["健康"]),
    ("工作", &["顺利"]),
    ("会议", &["纪要", "安排"]),
    ("文件", &["保存", "路径"]),
    ("代码", &["如下", "已提交"]),
    ("测试", &["通过", "用例"]),
    ("版本", &["号", "更新"]),
    ("错误", &["原因", "信息"]),
    ("性能", &["优化", "瓶颈"]),
];
/// Clause separators: only the text after the LAST one is considered.
const PHRASE_PUNCT: &[char] = &[
    ',', '，', '。', '！', '？', '；', ';', '：', ':', '、', '!', '?', '\n',
];
/// A negator right before the trigger suppresses canned continuations.
const PHRASE_NEGATORS: &[char] = &['不', '没', '别', '甭', '勿', '无'];
/// Metadiscourse quoted speech: "别说谢谢" must not offer "不客气".
const PHRASE_META_PREFIX: &[&str] = &[
    "别说", "不要说", "不是说", "别跟我说", "谈不上",
];
/// Sentence-final particles are never useful continuation chips.
const PHRASE_PARTICLES: &[&str] = &[
    "啊", "呀", "呢", "吧", "哦", "嘛", "啦", "哟", "呗", "吗", "了", "的",
];

fn last_clause(text: &str) -> &str {
    let mut start = 0usize;
    for (i, ch) in text.char_indices() {
        if PHRASE_PUNCT.contains(&ch) {
            start = i + ch.len_utf8(); // always a char boundary
        }
    }
    &text[start..]
}

fn is_particle_word(s: &str) -> bool {
    // Only a standalone particle is useless as a chip ("的关心" is a real
    // continuation and must survive). MiniIME filters single-character
    // particles from its candidate pool, not every word starting with one.
    PHRASE_PARTICLES.contains(&s)
}

/// Phrase continuations for the tail of `text`: longest suffix match inside
/// the last clause, negation / metadiscourse suppressed, particles filtered,
/// duplicates removed and capped at `limit`. Returns borrowed static strings
/// so `query` allocates only for the chips it actually shows.
pub fn phrase_continuations(text: &str, limit: usize) -> Vec<&'static str> {
    let lim = limit.clamp(1, 8);
    let seg = last_clause(text);
    let mut best: Option<(&'static str, &'static [&'static str])> = None;
    for &(trig, cands) in PHRASE_RULES {
        if !trig.is_empty() && seg.ends_with(trig) {
            let better = match best {
                Some((b, _)) => trig.len() > b.len(),
                None => true,
            };
            if better {
                best = Some((trig, cands));
            }
        }
    }
    let (trig, cands) = match best {
        Some(v) => v,
        None => return Vec::new(),
    };
    let cut = seg.len() - trig.len(); // ends_with guarantees a char boundary
    let prefix = &seg[..cut];
    if prefix.chars().last().map_or(false, |c| PHRASE_NEGATORS.contains(&c))
        || PHRASE_META_PREFIX.iter().any(|m| prefix.ends_with(m))
    {
        return Vec::new();
    }
    let mut out: Vec<&'static str> = Vec::new();
    for &c in cands {
        if c.is_empty() || is_particle_word(c) || out.contains(&c) {
            continue;
        }
        out.push(c);
        if out.len() >= lim {
            break;
        }
    }
    out
}

#[derive(Debug, Clone, Copy, Default)]
struct Rec {
    seed: u32,
    cnt: u32,
    ts_ms: u64,
}

impl Rec {
    fn score(&self, now_ms: u64) -> f64 {
        let age = now_ms.saturating_sub(self.ts_ms);
        let decay = if self.cnt == 0 {
            0.0
        } else if age == 0 {
            1.0
        } else {
            0.5f64.powf(age as f64 / HALF_LIFE_MS as f64)
        };
        self.seed as f64 * SEED_SCALE + self.cnt as f64 * decay
    }
}

/// Trims and validates a committed term: control chars / whitespace are
/// removed, symbols-only strings are rejected, and very long strings (whole
/// sentences) are not used as prediction context.
pub fn sanitize_term(raw: &str) -> Option<String> {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        if ch.is_control() || ch.is_whitespace() {
            continue;
        }
        out.push(ch);
    }
    let n = out.chars().count();
    if n == 0 || n > MAX_TERM_CHARS {
        return None;
    }
    let content = out
        .chars()
        .any(|c| c.is_ascii_alphanumeric() || ('\u{4e00}'..='\u{9fff}').contains(&c));
    if !content {
        return None;
    }
    Some(out)
}

/// Borrowed fast path for already-clean terms (the common case on the hot
/// path), falling back to `sanitize_term` only when whitespace/control chars
/// actually need stripping. Keeps `query` and `transition_bonus` allocation-free.
fn sanitize_cow(raw: &str) -> Option<Cow<'_, str>> {
    let owned = if raw.chars().any(|c| c.is_control() || c.is_whitespace()) {
        Some(sanitize_term(raw)?)
    } else {
        None
    };
    let s: &str = match &owned {
        Some(v) => v.as_str(),
        None => raw,
    };
    let n = s.chars().count();
    if n == 0 || n > MAX_TERM_CHARS {
        return None;
    }
    let content = s
        .chars()
        .any(|c| c.is_ascii_alphanumeric() || ('\u{4e00}'..='\u{9fff}').contains(&c));
    if !content {
        return None;
    }
    match owned {
        Some(v) => Some(Cow::Owned(v)),
        None => Some(Cow::Borrowed(raw)),
    }
}

/// Pure predictor state; the global singleton below wraps this in a mutex.
/// Rows are indexed by context (`prev`) so `query` visits only that context's
/// bucket instead of scanning the whole table, and `transition_bonus` needs no
/// String allocation for its key.
#[derive(Debug, Default)]
pub struct Predictor {
    map: HashMap<String, Vec<(String, Rec)>>,
    /// How many distinct contexts offer each successor (unigram prior proxy).
    freq: HashMap<String, u32>,
    rows: usize,
}

impl Predictor {
    pub fn new() -> Self {
        let mut p = Predictor::default();
        for &(prev, next, w) in SEED_PAIRS {
            let bucket = p.map.entry(prev.to_string()).or_default();
            if let Some((_, e)) = bucket.iter_mut().find(|(n, _)| n == next) {
                e.seed = e.seed.max(w);
            } else {
                bucket.push((
                    next.to_string(),
                    Rec {
                        seed: w,
                        cnt: 0,
                        ts_ms: 0,
                    },
                ));
                p.rows += 1;
                // Count distinct contexts, not duplicate seed rows.
                *p.freq.entry(next.to_string()).or_insert(0) += 1;
            }
        }
        p
    }

    /// Recompute the successor-frequency snapshot after a bulk state change.
    /// O(rows), called only on clear_learned -- never on the query hot path.
    fn rebuild_freq(&mut self) {
        self.freq.clear();
        for bucket in self.map.values() {
            for (n, _) in bucket {
                *self.freq.entry(n.clone()).or_insert(0) += 1;
            }
        }
    }

    /// Association-row ranking key. Damps generic successors and mildly
    /// rewards longer ones. Pure: no state mutation, no allocation.
    fn rank_score(&self, score: f64, next: &str) -> f64 {
        let chars = next.chars().count().clamp(1, RANK_MAX_CHARS);
        let f = self.freq.get(next).copied().unwrap_or(0) as f64;
        let prior = 1.0 + RANK_FREQ_ALPHA * (1.0 + f).ln();
        let length = 1.0 + RANK_LEN_BETA * (chars - 1) as f64;
        score * length / prior
    }

    /// Records one committed transition (`prev` -> `next`). Returns true when
    /// both terms are acceptable and the row was updated.
    pub fn learn(&mut self, prev: &str, next: &str, now_ms: u64) -> bool {
        let p = match sanitize_term(prev) {
            Some(v) => v,
            None => return false,
        };
        let n = match sanitize_term(next) {
            Some(v) => v,
            None => return false,
        };
        let bucket = self.map.entry(p).or_default();
        if let Some((_, e)) = bucket.iter_mut().find(|(nx, _)| nx == &n) {
            if e.cnt < WEIGHT_CAP {
                e.cnt += 1;
            }
            e.ts_ms = now_ms;
        } else {
            // Keep the frequency snapshot in step with newly learned words.
            *self.freq.entry(n.clone()).or_insert(0) += 1;
            bucket.push((
                n,
                Rec {
                    seed: 0,
                    cnt: 1,
                    ts_ms: now_ms,
                },
            ));
            self.rows += 1;
        }
        true
    }

    /// Top `limit` next words for `context`, highest decayed score first.
    pub fn query(&self, context: &str, now_ms: u64, limit: usize) -> Vec<String> {
        let ctx = match sanitize_cow(context) {
            Some(v) => v,
            None => return Vec::new(),
        };
        // v6.6.677: an unseen context no longer returns immediately -- the
        // phrase-continuation table can still fill the empty candidate slots.
        let bucket: &[(String, Rec)] = match self.map.get(ctx.as_ref()) {
            Some(b) => b.as_slice(),
            None => &[],
        };
        let lim = limit.clamp(1, 8);
        let mut rows: Vec<(&str, f64)> = Vec::with_capacity(bucket.len());
        for (next, rec) in bucket {
            let s = rec.score(now_ms);
            if s > 0.0 {
                // v6.6.679: only the association row uses the normalized key.
                rows.push((next.as_str(), self.rank_score(s, next.as_str())));
            }
        }
        rows.sort_by(|a, b| {
            b.1.partial_cmp(&a.1)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| a.0.cmp(b.0))
        });
        rows.truncate(lim);
        let mut out: Vec<String> = rows.into_iter().map(|(w, _)| w.to_string()).collect();
        // v6.6.677: bigram results keep their exact order and priority; the
        // phrase table only fills slots that would otherwise stay empty. A
        // full bucket (the hot path in bench_predict) never enters this path.
        if out.len() < lim {
            for phrase in phrase_continuations(ctx.as_ref(), lim - out.len()) {
                if out.len() >= lim {
                    break;
                }
                if !out.iter().any(|x| x.as_str() == phrase) {
                    out.push(phrase.to_string());
                }
            }
        }
        out
    }

    /// Extra DP score for `prev` followed by `next` (0.0 when unseen).
    pub fn transition_bonus(&self, prev: &str, next: &str, now_ms: u64) -> f64 {
        let bucket = match self.map.get(prev) {
            Some(b) => b,
            None => return 0.0,
        };
        match bucket.iter().find(|(n, _)| n == next) {
            Some((_, rec)) => {
                let s = rec.score(now_ms);
                if s <= 0.0 {
                    0.0
                } else {
                    TRANS_WEIGHT * (1.0 + s).ln()
                }
            }
            None => 0.0,
        }
    }

    /// Learned rows only (cnt > 0), `prev\tnext\tcnt\tts_ms`, top by count.
    pub fn export(&self) -> String {
        let mut rows: Vec<(&str, &str, u32, u64)> = Vec::new();
        for (p, bucket) in &self.map {
            for (n, r) in bucket {
                if r.cnt > 0 {
                    rows.push((p.as_str(), n.as_str(), r.cnt, r.ts_ms));
                }
            }
        }
        rows.sort_by(|a, b| b.2.cmp(&a.2).then_with(|| a.0.cmp(b.0)).then_with(|| a.1.cmp(b.1)));
        rows.truncate(MAX_EXPORT_ROWS);
        let mut out = String::new();
        for (p, n, c, ts) in rows {
            out.push_str(p);
            out.push('\t');
            out.push_str(n);
            out.push('\t');
            out.push_str(&c.to_string());
            out.push('\t');
            out.push_str(&ts.to_string());
            out.push('\n');
        }
        out
    }

    /// Merges exported rows back in (max keeps existing seed weights).
    pub fn import(&mut self, data: &str) -> usize {
        let mut added = 0usize;
        for line in data.lines() {
            if self.rows >= MAX_IMPORT_ROWS + SEED_PAIRS.len() {
                break;
            }
            let parts: Vec<&str> = line.split('\t').collect();
            if parts.len() != 4 {
                continue;
            }
            let (p, n) = match (sanitize_term(parts[0]), sanitize_term(parts[1])) {
                (Some(a), Some(b)) => (a, b),
                _ => continue,
            };
            let cnt: u32 = match parts[2].parse::<u32>() {
                Ok(v) if v > 0 => v.min(WEIGHT_CAP),
                _ => continue,
            };
            let ts: u64 = match parts[3].parse::<u64>() {
                Ok(v) => v,
                Err(_) => continue,
            };
            let bucket = self.map.entry(p).or_default();
            if let Some((_, e)) = bucket.iter_mut().find(|(nx, _)| nx == &n) {
                if cnt > e.cnt {
                    e.cnt = cnt;
                    e.ts_ms = ts;
                }
            } else {
                // Imported successors are part of the unigram prior too.
                *self.freq.entry(n.clone()).or_insert(0) += 1;
                bucket.push((
                    n,
                    Rec {
                        seed: 0,
                        cnt,
                        ts_ms: ts,
                    },
                ));
                self.rows += 1;
            }
            added += 1;
        }
        added
    }

    pub fn clear_learned(&mut self) {
        let mut kept = 0usize;
        self.map.retain(|_, bucket| {
            bucket.retain(|(_, r)| r.cnt == 0);
            kept += bucket.len();
            !bucket.is_empty()
        });
        self.rows = kept;
        // Learned-only successors vanished; dropping stale prior mass keeps
        // the ranking key derived from current state, not from history.
        self.rebuild_freq();
    }

    pub fn learned_len(&self) -> usize {
        self.map
            .values()
            .map(|b| b.iter().filter(|(_, r)| r.cnt > 0).count())
            .sum()
    }
}

// ---- process-wide slot used by the JNI façade and the sentence DP --------
static PREDICT: OnceLock<Mutex<Predictor>> = OnceLock::new();

fn global() -> MutexGuard<'static, Predictor> {
    let m = PREDICT.get_or_init(|| Mutex::new(Predictor::new()));
    match m.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    }
}

/// Wall clock in milliseconds (callers pass this in from Java so host tests
/// can drive time explicitly instead of sleeping).
pub fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn learn(prev: &str, next: &str, now: u64) -> bool {
    global().learn(prev, next, now)
}

pub fn query(context: &str, now: u64, limit: usize) -> Vec<String> {
    global().query(context, now, limit)
}

/// Runs `f` with one lock acquisition on the global predictor. Used by the
/// sentence DP so a whole decode does not re-lock on every word transition.
pub fn with_predictor<R>(f: impl FnOnce(&Predictor) -> R) -> R {
    f(&global())
}

/// Pure transition score with a caller-supplied predictor (see `with_predictor`).
pub fn transition_bonus_in(p: &Predictor, prev: &str, next: &str, now_ms: u64) -> f64 {
    p.transition_bonus(prev, next, now_ms)
}

pub fn transition_bonus(prev: &str, next: &str, now: u64) -> f64 {
    global().transition_bonus(prev, next, now)
}

pub fn export() -> String {
    global().export()
}

pub fn import(data: &str) -> bool {
    let added = global().import(data);
    added > 0
}

pub fn clear_learned() {
    global().clear_learned();
}

pub fn learned_len() -> usize {
    global().learned_len()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seeds_produce_predictions() {
        let p = Predictor::new();
        let q = p.query("我们", 0, 3);
        assert_eq!(q.len(), 3);
        assert_eq!(q[0], "的");
        assert!(q.contains(&"可以".to_string()));
        assert!(p.query("不存在的词", 0, 3).is_empty());
        assert!(p.query("", 0, 3).is_empty());
        assert!(p.transition_bonus("我们", "可以", 0) > 0.0);
        assert_eq!(p.transition_bonus("我们", "不存在", 0), 0.0);
    }

    #[test]
    fn rank_freq_counts_distinct_contexts() {
        let p = Predictor::new();
        // "可以" is offered by 9 distinct seed contexts, "的" by 2.
        assert_eq!(p.freq.get("可以").copied(), Some(9));
        assert_eq!(p.freq.get("的").copied(), Some(2));
        // One prior unit per live map row (no mass for disappeared terms).
        let total: u32 = p.freq.values().sum();
        assert_eq!(total as usize, p.rows);
        assert_eq!(p.freq.len(), 117);
    }

    #[test]
    fn rank_score_is_mild_bounded_and_monotone() {
        let p = Predictor::new();
        let generic = p.rank_score(2.0, "了");     // freq 6, 1 char
        let specific = p.rank_score(2.0, "解决");  // freq 1, 2 chars
        assert!(generic < 2.0, "generic successor is damped");
        assert!(specific > generic, "prior + length separate the two");
        assert!((specific - 2.0).abs() < 0.1,
                "length bonus offsets the mild prior instead of inflating it");
        assert!(p.rank_score(3.0, "了") > generic, "monotone in raw score");
        assert!(p.rank_score(2.0, "") > 0.0, "empty term is clamped to 1 char");
    }

    #[test]
    fn query_ranking_damps_generic_successors() {
        let p = Predictor::new();
        // Old tie-break put "在于" (freq 3) first; the prior now prefers
        // the more specific "解决" (freq 1) at equal raw score.
        assert_eq!(p.query("问题", 0, 3)[..2], ["解决", "在于"]);
        // "了" (freq 6) must not outrank the concrete follow-ups of "收到".
        let q = p.query("收到", 0, 3);
        assert_eq!(q[0], "谢谢");
        assert_eq!(q[2], "了");
        // "确认" (freq 4) no longer ties the three freq-1 successors of "请".
        let q = p.query("请", 0, 4);
        assert_eq!(q[0], "查收");
        assert!(!q[..2].contains(&"确认".to_string()));
    }

    #[test]
    fn query_ranking_keeps_seed_goldens() {
        let p = Predictor::new();
        // Golden vectors from gate #88 must survive the normalization.
        assert_eq!(p.query("我们", 0, 3), vec!["的", "可以", "需要"]);
        let t = 1_000_000u64;
        let mut p2 = Predictor::new();
        for _ in 0..40 {
            assert!(p2.learn("今天", "开会", t));
        }
        assert_eq!(p2.query("今天", t, 3)[0], "开会");
    }

    #[test]
    fn rank_normalization_does_not_touch_transition_bonus() {
        let p = Predictor::new();
        // Still TRANS_WEIGHT * ln(1 + raw decayed score), untouched by prior.
        let raw = 8.0f64 * SEED_SCALE;
        let want = TRANS_WEIGHT * (1.0 + raw).ln();
        assert!((p.transition_bonus("我们", "的", 0) - want).abs() < 1e-12);
        assert_eq!(p.rank_score(raw, "的") > 0.0, true);
    }

    #[test]
    fn freq_snapshot_rebuilds_after_clear_learned() {
        let mut p = Predictor::new();
        let base = p.rows;
        p.learn("苹果", "手机", 10_000_000);
        assert_eq!(p.freq.get("手机").copied(), Some(1));
        assert_eq!(p.rows, base + 1);
        p.clear_learned();
        assert_eq!(p.rows, base);
        assert_eq!(p.freq.get("手机"), None, "stale prior mass removed");
        let total: u32 = p.freq.values().sum();
        assert_eq!(total as usize, p.rows);
    }

    #[test]
    fn learned_pair_outranks_seed_after_repetition() {
        let mut p = Predictor::new();
        let t = 1_000_000u64;
        for _ in 0..40 {
            assert!(p.learn("今天", "开会", t));
        }
        assert_eq!(p.learned_len(), 1);
        let q = p.query("今天", t, 3);
        assert_eq!(q[0], "开会");
        assert!(q.contains(&"天气".to_string()));
    }

    #[test]
    fn time_decay_reorders_stale_habits() {
        let mut p = Predictor::new();
        let t0 = 10_000_000u64;
        for _ in 0..5 {
            p.learn("苹果", "手机", t0);
        }
        let later = t0 + HALF_LIFE_MS; // 14 days later: 5 -> 2.5
        for _ in 0..3 {
            p.learn("苹果", "电脑", later); // fresh 3.0 beats stale 2.5
        }
        let q = p.query("苹果", later, 2);
        assert_eq!(q[0], "电脑");
        assert_eq!(q[1], "手机");
        // One more half-life: 手机 5*0.25=1.25 vs 电脑 3*0.5=1.5 -> 电脑 stays
        // first, and the stale row keeps decaying monotonically.
        let much_later = later + HALF_LIFE_MS;
        assert_eq!(p.query("苹果", much_later, 2)[0], "电脑");
        let b_fresh = p.transition_bonus("苹果", "手机", t0);
        let b_later = p.transition_bonus("苹果", "手机", later);
        assert!(b_fresh > b_later && b_later > 0.0);
    }

    #[test]
    fn weight_cap_saturates() {
        let mut p = Predictor::new();
        for i in 0..(WEIGHT_CAP + 50) {
            p.learn("文章", "写完", 1 + i as u64);
        }
        let exp = p.export();
        assert!(exp.contains("\t400\t"), "export keeps capped cnt: {}", exp);
        assert!(!exp.contains("\t401\t"));
    }

    #[test]
    fn transition_bonus_decays_with_age() {
        let mut p = Predictor::new();
        let t0 = 5_000u64;
        for _ in 0..10 {
            p.learn("我们", "一起", t0);
        }
        let fresh = p.transition_bonus("我们", "一起", t0);
        let stale = p.transition_bonus("我们", "一起", t0 + 4 * HALF_LIFE_MS);
        assert!(fresh > stale);
        assert!(stale > 0.0);
    }

    #[test]
    fn export_import_roundtrip_and_clear() {
        let mut p = Predictor::new();
        let t = 777_000u64;
        for _ in 0..9 {
            p.learn("谢谢", "支持", t);
        }
        let exp = p.export();
        assert!(exp.contains("谢谢\t支持\t9\t777000"));
        let mut q = Predictor::new();
        assert_eq!(q.learned_len(), 0);
        assert_eq!(q.import(&exp), 1);
        assert_eq!(q.learned_len(), 1);
        assert_eq!(q.query("谢谢", t, 1)[0], "支持");
        // malformed lines are ignored, other rows still import
        let mut r = Predictor::new();
        assert_eq!(r.import("bad\n\t\t\t\n谢谢\t支持\t0\t1\n谢谢\t支持\t3\t10\n"), 1);
        assert_eq!(r.query("谢谢", 10, 1)[0], "支持");
        q.clear_learned();
        assert_eq!(q.learned_len(), 0);
        // seeds survive clear_learned
        assert_eq!(q.query("我们", 0, 1)[0], "的");
    }

    #[test]
    fn seed_pairs_are_unique_and_cover_real_contexts() {
        let mut seen = std::collections::HashSet::new();
        for &(prev, next, w) in SEED_PAIRS {
            assert!(w > 0, "zero-weight seed: {} -> {}", prev, next);
            assert!(sanitize_term(prev).is_some(), "invalid seed prev: {}", prev);
            assert!(sanitize_term(next).is_some(), "invalid seed next: {}", next);
            assert!(
                seen.insert((prev, next)),
                "duplicate seed pair: {} -> {}",
                prev,
                next
            );
        }
        assert!(SEED_PAIRS.len() >= 180, "seed coverage too small");
        let p = Predictor::new();
        assert_eq!(p.query("测试", 0, 3)[0], "通过");
        assert_eq!(p.query("代码", 0, 3)[0], "如下");
        assert_eq!(p.query("因为", 0, 3)[0], "所以");
        assert_eq!(p.query("如有", 0, 3)[0], "问题");
        assert!(p.query("注意", 0, 3).contains(&"身体".to_string()));
        // Original golden contexts stay stable after the seed expansion.
        assert_eq!(p.query("我们", 0, 3)[0], "的");
        assert!(p.query("我们", 0, 3).contains(&"可以".to_string()));
        assert_eq!(p.query("今天", 0, 3)[0], "天气");
        assert!(p.query("谢谢", 0, 3).contains(&"大家".to_string()));
    }

    #[test]
    fn import_survives_truncation_and_garbage_without_losing_seeds() {
        let mut p = Predictor::new();
        let t = 42_000u64;
        for _ in 0..5 {
            p.learn("测试", "通过", t);
        }
        for _ in 0..3 {
            p.learn("代码", "如下", t + 1);
        }
        let exp = p.export();
        assert!(exp.lines().count() >= 2);
        // Every char-boundary prefix of an exported file (crash mid-write) is
        // either partial or complete rows; import must never panic, never
        // invent rows beyond complete lines, and never drop the seed table.
        let mut boundaries = 0usize;
        for (idx, _) in exp
            .char_indices()
            .chain(std::iter::once((exp.len(), ' ')))
        {
            if !exp.is_char_boundary(idx) {
                continue;
            }
            boundaries += 1;
            let complete = exp[..idx].lines().filter(|l| l.contains('\t')).count();
            let mut q = Predictor::new();
            let n = q.import(&exp[..idx]);
            assert!(n <= complete, "prefix at {idx} invented rows: {n} > {complete}");
            assert_eq!(q.query("我们", 0, 1)[0], "的");
            assert_eq!(q.query("今天", 0, 1)[0], "天气");
            if idx == exp.len() {
                assert_eq!(n, 2);
                assert_eq!(q.learned_len(), 2);
                assert_eq!(q.query("测试", t, 1)[0], "通过");
            }
        }
        assert!(boundaries > 20, "truncation sweep actually ran");

        // Garbage / overflowing / wrong-arity lines are ignored line by line;
        // the one valid line still imports.
        let garbage = concat!(
            "\u{fffd}\u{0}\t\t\t\n",
            "A\tB\tC\tD\tE\n",
            "测试\t通过\t999999999999999999999\tnot-a-ts\n",
            "测试\t通过\t0\t1\n",
            "测试\t通过\t3\tunknownts\n",
            "测试\t通过\t3\t7\n",
        );
        let mut r = Predictor::new();
        assert_eq!(r.import(garbage), 1);
        assert_eq!(r.learned_len(), 1);
        assert_eq!(r.query("测试", 7, 1)[0], "通过");
    }

    #[test]
    fn phrase_rules_are_well_formed() {
        let mut seen = std::collections::HashSet::new();
        for &(trig, cands) in PHRASE_RULES {
            assert!(!trig.is_empty() && trig.chars().count() <= 8,
                    "bad trigger: {}", trig);
            assert!(sanitize_term(trig).is_some(), "invalid trigger: {}", trig);
            assert!(seen.insert(trig), "duplicate trigger: {}", trig);
            assert!(!cands.is_empty() && cands.len() <= 4,
                    "bad candidate count for {}", trig);
            for &c in cands {
                assert!(!c.is_empty());
                assert!(sanitize_term(c).is_some(), "invalid continuation: {}", c);
                assert!(!is_particle_word(c), "particle continuation: {}", c);
            }
        }
        assert!(PHRASE_RULES.len() >= 24, "phrase coverage too small");
    }

    #[test]
    fn phrase_continuations_longest_suffix_and_comma_aware() {
        assert_eq!(phrase_continuations("今天天气", 3), vec!["不错", "很好"]);
        assert_eq!(phrase_continuations("好的，麻烦收到", 3),
                   vec!["马上处理", "稍后回复"]);
        // Only the clause after the last punctuation can trigger.
        assert_eq!(phrase_continuations("谢谢，今天天气", 3),
                   vec!["不错", "很好"]);
        assert!(phrase_continuations("谢谢，不要", 3).is_empty());
        assert!(phrase_continuations("完全不存在的上下文", 3).is_empty());
        assert_eq!(phrase_continuations("今天天气", 1), vec!["不错"]);
    }

    #[test]
    fn phrase_continuations_suppress_negation_and_particles() {
        assert!(phrase_continuations("没收到", 3).is_empty());
        assert!(phrase_continuations("不要说谢谢", 3).is_empty());
        assert!(phrase_continuations("别说收到", 3).is_empty());
        assert!(phrase_continuations("不是说今天", 3).is_empty());
        assert!(phrase_continuations("别跟我说收到", 3).is_empty());
        // Particles lead no continuation, and never become a trigger.
        assert!(PHRASE_RULES.iter().all(|&(_, cs)| cs.iter()
                .all(|c| !is_particle_word(c))));
        assert!(phrase_continuations("天气啊", 3).is_empty());
    }

    #[test]
    fn query_fills_empty_slots_with_phrase_rules() {
        let p = Predictor::new();
        // No bigram bucket -> filled from the phrase table.
        assert_eq!(p.query("会议", 0, 3),
                   vec!["纪要".to_string(), "安排".to_string()]);
        // Bigram results keep their exact priority; a full bucket never grows.
        let q = p.query("我们", 0, 3);
        assert_eq!(q.len(), 3);
        assert_eq!(q[0], "的");
        // Comma-aware context and negation suppression flow through query.
        assert_eq!(p.query("谢谢，今天天气", 0, 3)[0], "不错");
        assert!(p.query("不要说谢谢", 0, 3).is_empty());
        assert!(p.query("不存在的词", 0, 3).is_empty());
    }

    #[test]
    fn sanitize_rules() {
        assert_eq!(sanitize_term("  你好 "), Some("你好".to_string()));
        assert_eq!(sanitize_term("a b"), Some("ab".to_string()));
        assert_eq!(sanitize_term(""), None);
        assert_eq!(sanitize_term("   "), None);
        assert_eq!(sanitize_term("，。！"), None);
        assert_eq!(sanitize_term("这是一个很长很长的句子超过十二个字"), None);
        assert!(sanitize_term("WiFi").is_some());
        assert!(!Predictor::new().learn("，。", "你好", 0));
    }

    #[test]
    #[ignore = "run with: cargo test --release --offline --lib bench_predict -- --ignored --nocapture"]
    fn bench_predict() {
        use std::time::Instant;
        let now = 1_700_000_000_000u64;
        let mut p = Predictor::new();
        for i in 0..1000u64 {
            p.learn(
                &format!("词{}", i % 200),
                &format!("后继{}", i % 17),
                now,
            );
        }
        let n = 20_000;
        let t = Instant::now();
        let mut sink = 0usize;
        for _ in 0..n {
            sink += p.query("我们", now, 3).len();
        }
        let q_us = t.elapsed().as_secs_f64() * 1e6 / n as f64;

        let t = Instant::now();
        let mut bsink = 0.0f64;
        for _ in 0..n {
            bsink += p.transition_bonus("我们", "可以", now);
        }
        let b_us = t.elapsed().as_secs_f64() * 1e6 / n as f64;
        println!(
            "BENCH predict: query={:.3} us/call, transition_bonus={:.3} us/call, sink={}/{}",
            q_us, b_us, sink, bsink as usize
        );
    }
}
