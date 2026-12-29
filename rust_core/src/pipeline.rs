//! Native candidate pipeline -- the phone-side equivalent of the PC project's
//! `native_wubi_filter.rs`.
//!
//! On the PC, two Lua filters that ran on EVERY keystroke were re-implemented
//! as one Rust component, with a narrow take-over contract and an explicit
//! fall-back switch (`LRN_NATIVE_FILTER=0`). This module applies the same idea
//! to the Android IME: `DictEngine.candidates()` still does per-keystroke
//! SQLite completion + Java filtering/merging/sorting. Here the whole chain
//! runs over the existing binary index with zero SQL and zero Java collection
//! churn, so one JNI call can return the final candidate list.
//!
//! Contract (deliberately narrow, exactly like `create_native_filter`):
//!   * only lowercase a..z codes of length <= 8 are claimed;
//!   * anything else returns `None` and the caller MUST fall back to Java;
//!   * candidate rows, order and comments are byte-for-byte identical to
//!     `DictEngine.candidates()` -- verified by `verify_pipeline`.
//!
//! This pipeline IS wired into the shipping APK: `NativeCore.candidates()`
//! calls it once per keystroke and `nativeSetUserState` refreshes the snapshot
//! only on user-DB writes. The v3.8 rewrite removes the two O(n^2) habits in
//! `assemble()` (`out.insert(0, ..)` front-inserts and a full linear scan for
//! every learned/positioned word) without changing a single output byte.

use std::collections::VecDeque;

use crate::fnv::{map_with_capacity, set_with_capacity, FnvMap, FnvSet};
use crate::gb2312_l1;
use crate::query::Index;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Cand<'a> {
    pub text: &'a str,
    pub code: &'a str,
    pub comment: &'static str,
    pub user_added: bool,
}

/// Immutable snapshot of everything the Java `UserState` holds. Refreshed only
/// on user-DB writes, never on the keystroke hot path.
#[derive(Default)]
pub struct UserState {
    pub deleted: FnvSet<String>,
    pub force_common: FnvSet<String>,
    pub force_ext: FnvSet<String>,
    /// (text, code) in the same order Java iterates `st.adds`.
    pub adds: Vec<(String, String)>,
    /// (text, code) in the same order Java iterates `st.perm`.
    pub perm: Vec<(String, String)>,
    /// code -> learned texts, already weight DESC / ts ASC, capped at 30.
    pub learned: FnvMap<String, Vec<String>>,
    /// (code, text, target position).
    pub pos: Vec<(String, String, i32)>,
    /// GB2312 set from `split.db` (`WubiSplit.isCommon`).
    pub common: FnvSet<String>,
}

/// Longest五笔code accepted by `assemble()` / `base_rows()`.
pub const MAX_CODE_LEN: usize = 8;

/// Stack-buffer variant of `prefix_upper` used on the keystroke hot path.
/// `assemble()` and `base_rows()` both refuse codes longer than
/// `MAX_CODE_LEN`, so `buf` (`[u8; MAX_CODE_LEN + 1]`) can never overflow.
/// v4.0.75: this removes one `String` allocation per keystroke.
#[inline]
fn prefix_upper_into(code: &str, buf: &mut [u8; MAX_CODE_LEN + 1]) -> usize {
    let n = code.len().min(MAX_CODE_LEN);
    buf[..n].copy_from_slice(&code.as_bytes()[..n]);
    for i in (0..n).rev() {
        if buf[i] != b'z' {
            buf[i] += 1;
            return i + 1;
        }
    }
    buf[n] = b'{';
    n + 1
}

/// Java `DictEngine.prefixUpper`: 'gg'->'gh', 'ggz'->'h', 'zz'->'zz{'.
pub fn prefix_upper(code: &str) -> String {
    let mut cs: Vec<u8> = code.as_bytes().to_vec();
    for i in (0..cs.len()).rev() {
        if cs[i] != b'z' {
            cs[i] += 1;
            cs.truncate(i + 1);
            return String::from_utf8(cs).unwrap_or_default();
        }
    }
    code.to_string() + "{"
}

/// After `VecDeque::remove(at)`, every stored index above `at` shifts down.
/// Text keys are unique here (the Java `seen` set already de-duplicated them),
/// so one O(n) pass keeps the position index exact -- no repeated full scans.
#[inline]
fn shift_after_remove(where_at: &mut FnvMap<&str, usize>, at: usize) {
    for v in where_at.values_mut() {
        if *v > at {
            *v -= 1;
        }
    }
}

/// Before `VecDeque::insert(t, ..)`, every stored index >= t shifts up.
#[inline]
fn shift_before_insert(where_at: &mut FnvMap<&str, usize>, t: usize) {
    for v in where_at.values_mut() {
        if *v >= t {
            *v += 1;
        }
    }
}

/// 三档排序开关：默认开；`CYIME_TIER_SORT=0` 关闭（A/B 对照用）。
/// 只读一次，之后是原子读 —— 按键热路径上没有 getenv 的系统调用。
fn tier_sort_on() -> bool {
    static ON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ON.get_or_init(|| {
        std::env::var("CYIME_TIER_SORT")
            .map(|v| v.trim() != "0")
            .unwrap_or(true)
    })
}

/// v4.0.59 学习词按词长加权开关：默认关；`CYIME_LEARN_LEN_WEIGHT=1` 开启。
/// 借鉴青简 `e631d479`（三字及以上整词优先于短词）。只读一次，热路径原子读。
/// 默认关保证与 v4.0.58 逐字节等价；开启只调整「学习词之间」的相对顺序。
fn learn_len_weight_on() -> bool {
    static ON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ON.get_or_init(|| {
        std::env::var("CYIME_LEARN_LEN_WEIGHT")
            .map(|v| v.trim() == "1")
            .unwrap_or(false)
    })
}

/// v4.1.23 用户指示：「把码表四码的单字全部放到最后去」。
/// 默认开；`CYIME_FULL4_LAST=0` 可关（A/B 对照）。只读一次，热路径原子读。
fn full4_last_on() -> bool {
    static ON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ON.get_or_init(|| {
        std::env::var("CYIME_FULL4_LAST")
            .map(|v| v.trim() != "0")
            .unwrap_or(true)
    })
}

/// 「码表四码单字」：单字、码表编码恰为 4 个字母、且不是用户自建/永久词。
/// 词组、简码单字（1~3 码）、用户自建/永久词都不命中。
#[inline]
fn is_full4_table_single(c: &Cand) -> bool {
    !c.user_added && c.code.len() == 4 && c.text.chars().count() == 1
}

/// 稳定地把所有码表四码单字移到候选末尾：其余候选（词组 / 简码单字 /
/// 用户词）相对顺序不变，四码单字彼此之间也保持原有先后（tier 分档、
/// learned 顺序照旧）。没有命中时零分配、只扫一遍。
fn move_full4_single_to_end(out: &mut VecDeque<Cand>) {
    let mut tail: Vec<Cand> = Vec::new();
    let mut i = 0usize;
    while i < out.len() {
        let c = out[i];
        if is_full4_table_single(&c) {
            out.remove(i);
            tail.push(c);
        } else {
            i += 1;
        }
    }
    out.extend(tail);
}

/// v4.0.54（参考包 P0）：单字候选分档。
///
/// 0 = GB2312 一级常用（3755 字，区 16-55）
/// 1 = GB2312 二级次常用（3008 字，区 56-87）
/// 2 = 其余（GBK 生僻 / 繁体 / 扩展区）
///
/// 返回 `None` 表示「不是单字」，调用方不做任何重排 —— 词组有自己的顺序
/// （exact 在前、补全在后），不能被单字分档搅乱。
pub fn char_tier(text: &str, st: &UserState) -> Option<u8> {
    let mut it = text.chars();
    let c = it.next()?;
    if it.next().is_some() {
        return None;
    }
    Some(if gb2312_l1::is_level1(c) {
        0
    } else if st.common.contains(text) {
        1
    } else {
        2
    })
}

/// 只在「单字占用的那些槽位」之间做稳定分档排序：词条、前缀补全、以及随后
/// 追加的用户词/学习词的位置一格都不动。`sort_by_key` 是稳定排序，同档内
/// 保持词库原有顺序（weight DESC, ord ASC），所以同一档里不会出现「越排越乱」。
fn stable_tier_sort<'a>(out: &mut VecDeque<Cand<'a>>, st: &UserState) {
    // v4.0.75: ONE char_tier call per single-char slot (the old code called
    // it twice: `is_some()` and then `unwrap_or(2)` again) and a stable
    // three-bucket counting pass instead of sort_by_key. The key range is
    // fixed at {0,1,2}, so counting sort is O(n) and preserves equal-key order
    // exactly like the previous stable sort -- same output bytes, fewer
    // `st.common.contains()` probes and no comparison closures.
    let mut slots: Vec<(usize, u8)> = Vec::with_capacity(out.len());
    for (i, c) in out.iter().enumerate() {
        if let Some(t) = char_tier(c.text, st) {
            slots.push((i, t));
        }
    }
    if slots.len() < 2 {
        return;
    }
    let mut ordered: Vec<Cand<'a>> = Vec::with_capacity(slots.len());
    for tier in 0u8..=2 {
        for &(i, t) in &slots {
            if t == tier {
                ordered.push(out[i]);
            }
        }
    }
    for (k, &(i, _)) in slots.iter().enumerate() {
        out[i] = ordered[k];
    }
}

/// Base candidate rows -- exact hits first, then prefix completion -- in
/// EXACTLY the order `DictEngine` builds its `base` list. Flattened as
/// `(text, code)` pairs so one JNI call can replace both SQLite queries.
///
/// This is the deliberately narrow production take-over: user overrides,
/// learned phrases, common/extended filtering and sorting stay in Java (they
/// are cheap and correctness-critical). Only the two per-keystroke SQL
/// queries move to native. Returns `None` for anything the native index
/// cannot claim (non-lowercase codes, >8 letters), so custom schemas and
/// unusual input always fall back to SQLite unchanged.
#[allow(dead_code)] // used by the lib/JNI path; bin harnesses include this file directly
pub fn base_rows<'a>(
    idx: &'a Index,
    code: &'a str,
    exact_limit: usize,
    prefix_limit: usize,
    total_cap: usize,
) -> Option<Vec<(&'a str, &'a str)>> {
    if code.is_empty()
        || code.len() > 8
        || !code.bytes().all(|b| b.is_ascii_lowercase())
    {
        return None;
    }
    // Without the offline table the live top-K scan is slower than SQLite.
    // Refuse the whole fast path rather than silently regressing latency.
    crate::query::get_prefix()?;
    let cb = code.as_bytes();
    let mut out: Vec<(&'a str, &'a str)> = Vec::with_capacity(48);
    for r in idx.exact_rows(cb, exact_limit) {
        out.push((r.text, code));
    }
    if out.len() < 12 {
        let mut ubuf = [0u8; MAX_CODE_LEN + 1];
        let ulen = prefix_upper_into(code, &mut ubuf);
        for r in idx.prefix_rows(cb, &ubuf[..ulen], prefix_limit) {
            if out.len() >= total_cap { break; }
            out.push((r.text, r.code));
        }
    }
    Some(out)
}

/// v6.6.899: `DictEngine.candidates` common/extended filter loop, moved out
/// of Java. Pure decision over parallel candidate arrays plus the user-state
/// sets and the `split.db` common set.
///
/// Returns `(kept, tail)` index lists: `kept` is the filtered list in input
/// order, `tail` is the `〔扩〕` extended tail appended when `show_extended`.
/// The caller applies the indices to its own `Cand` objects. When `kept` is
/// empty and the input was non-empty, the caller applies its 3-row fallback
/// (`〔扩〕`) as before.
pub fn filter_common(
    texts: &[String],
    user_added: &[bool],
    deleted: &[String],
    force_common: &[String],
    force_ext: &[String],
    common_set: &[String],
    common_only: bool,
    show_extended: bool,
) -> (Vec<usize>, Vec<usize>) {
    let mut deleted_set = crate::fnv::set_with_capacity(deleted.len());
    for t in deleted {
        deleted_set.insert(t.as_str());
    }
    let mut fc = crate::fnv::set_with_capacity(force_common.len());
    for t in force_common {
        fc.insert(t.as_str());
    }
    let mut fe = crate::fnv::set_with_capacity(force_ext.len());
    for t in force_ext {
        fe.insert(t.as_str());
    }
    let mut common = crate::fnv::set_with_capacity(common_set.len());
    for t in common_set {
        common.insert(t.as_str());
    }
    let mut kept: Vec<usize> = Vec::with_capacity(texts.len());
    let mut tail: Vec<usize> = Vec::new();
    for (i, text_ref) in texts.iter().enumerate() {
        let text = text_ref.as_str();
        if !deleted.is_empty() && deleted_set.contains(text) {
            continue;
        }
        if common_only
            && !user_added.get(i).copied().unwrap_or(false)
            && text.chars().count() == 1
        {
            let forced_common = fc.contains(text);
            let forced_ext = fe.contains(text);
            let keep = forced_common || (!forced_ext && common.contains(text));
            if !keep {
                if show_extended {
                    tail.push(i);
                }
                continue;
            }
        }
        kept.push(i);
    }
    (kept, tail)
}

/// v6.6.899: `DictEngine.sinkLearnedWords` — stable-partition auto-learned
/// words back behind the built-in order (frequency-first mode).
///
/// `texts` / `user_added` are parallel arrays of the native candidate list;
/// `learned` is the per-code learned word list. Returns `Some(indices)` of the
/// reordered entries only when at least one word moved; `None` = caller keeps
/// the original order (also what a no-op returns, keeping the hot path free).
pub fn sink_learned(texts: &[String], user_added: &[bool], learned: &[String])
    -> Option<Vec<usize>>
{
    if learned.is_empty() || texts.len() < 2 {
        return None;
    }
    let mut is_learned = crate::fnv::set_with_capacity(learned.len());
    for t in learned {
        is_learned.insert(t.as_str());
    }
    let mut order: Vec<usize> = (0..texts.len()).collect();
    let mut tail: Vec<usize> = Vec::new();
    for i in (0..texts.len()).rev() {
        if !user_added.get(i).copied().unwrap_or(false)
            && is_learned.contains(texts[i].as_str())
        {
            order.remove(i);
            tail.push(i);
        }
    }
    if tail.is_empty() {
        return None;
    }
    tail.reverse();
    order.extend(tail);
    // Identity order = nothing actually moved -> keep the Java path untouched.
    if order.iter().enumerate().all(|(i, &v)| i == v) {
        return None;
    }
    Some(order)
}

/// Returns `None` when the caller must fall back to the Java/SQLite path.
pub fn assemble<'a>(
    idx: &'a Index,
    code: &'a str,
    common_only: bool,
    show_extended: bool,
    st: &'a UserState,
) -> Option<Vec<Cand<'a>>> {
    if code.is_empty()
        || code.len() > 8
        || !code.bytes().all(|b| b.is_ascii_lowercase())
    {
        return None;
    }
    let cb = code.as_bytes();

    // ---- exact + prefix completion, both straight off the binary index ----
    let mut base: Vec<Cand<'a>> = Vec::with_capacity(48);
    for r in idx.exact_rows(cb, 120) {
        base.push(Cand { text: r.text, code, comment: "", user_added: false });
    }
    if base.len() < 12 {
        let mut ubuf = [0u8; MAX_CODE_LEN + 1];
        let ulen = prefix_upper_into(code, &mut ubuf);
        let upper = &ubuf[..ulen];
        for r in idx.prefix_rows(cb, upper, 24) {
            if base.len() >= 36 { break; }
            base.push(Cand {
                text: r.text,
                code: r.code,
                comment: "〔补全〕",
                user_added: false,
            });
        }
    }

    // ---- common/extended filtering (Java lines 443-478) -------------------
    // Java's emergency fallback uses the PRE-FILTER base list, so keep its
    // first three rows before the consumer loop moves `base`.
    let base_nonempty = !base.is_empty();
    // v4.0.74: 3-slot stack array instead of a heap `Vec`. assemble() runs on
    // every cache miss but the fallback is only consumed when the filtered
    // list comes out empty, so the allocation was almost always wasted.
    let mut fallback3: [Option<Cand<'a>>; 3] = [None; 3];
    for (i, c) in base.iter().take(3).enumerate() {
        fallback3[i] = Some(*c);
    }
    // VecDeque: user-added / permanent words go to the FRONT. `push_front` is
    // O(1); the old `Vec::insert(0, ..)` memmove'd the whole list per word.
    let mut out: VecDeque<Cand<'a>> = VecDeque::with_capacity(64);
    let mut seen: FnvSet<&'a str> = set_with_capacity(base.len() + 16);
    // v4.0.76: no capacity up front. This tail is only filled when the caller
    // asks for common-only + show-extended AND some single char is filtered
    // out -- the default keystroke never touches it, so `with_capacity(16)`
    // was a 512-byte allocation per key for nothing.
    let mut extended_tail: Vec<Cand<'a>> = Vec::new();
    // v4.0.80: hoist the emptiness tests OUT of the per-candidate loop.
    // `deleted` / `force_common` / `force_ext` are empty for almost every user,
    // yet the old loop hashed every candidate row against all three sets --
    // up to 3 x 36 FNV probes per keystroke for lookups that can only miss.
    // An empty set makes `contains` provably false, so skipping is exact.
    let has_deleted = !st.deleted.is_empty();
    let has_force_common = !st.force_common.is_empty();
    let has_force_ext = !st.force_ext.is_empty();
    for mut cand in base {
        if has_deleted && st.deleted.contains(cand.text) { continue; }
        if common_only && !cand.user_added && cand.text.chars().count() == 1 {
            let forced_common = has_force_common && st.force_common.contains(cand.text);
            let forced_ext = has_force_ext && st.force_ext.contains(cand.text);
            let keep = forced_common || (!forced_ext && st.common.contains(cand.text));
            if !keep {
                if show_extended {
                    cand.comment = "〔扩〕";
                    extended_tail.push(cand);
                }
                continue;
            }
        }
        out.push_back(cand);
        seen.insert(cand.text);
    }
    for tail in extended_tail {
        out.push_back(tail);
        seen.insert(tail.text);
    }
    if out.is_empty() && base_nonempty {
        // Java uses `base.get(0..3)` verbatim and overwrites the comment.
        for mut c in fallback3.into_iter().flatten() {
            c.comment = "〔扩〕";
            out.push_back(c);
            seen.insert(c.text);
        }
    }

    // ---- v4.0.54: 三档排序（一级 > 二级 > 生僻）-------------------------
    // 参考包 P0：PC 端 `native_wubi_filter.rs` 已把二元过滤升级成三级，
    // 「不用在看不到生僻字和常用字被挤下去之间二选一」。这里补上同一口径：
    // 单字稳定分档，翻页仍能看到生僻字，只是排在后面。
    // 工程纪律要求「改动可开关、可实测」：CYIME_TIER_SORT=0 关掉，用于 A/B。
    if tier_sort_on() {
        stable_tier_sort(&mut out, st);
    }

    // ---- user-added words first (Java lines 480-499) ----------------------
    for (text, ccode) in &st.adds {
        if !ccode.starts_with(code) { continue; }
        if seen.insert(text.as_str()) {
            out.push_front(Cand {
                text: text.as_str(),
                code: ccode.as_str(),
                comment: "〔自建〕",
                user_added: true,
            });
        }
    }
    let mut perm_count = 0usize;
    let mut taken = 0;
    for (text, ccode) in &st.perm {
        if taken >= 60 { break; }
        if !ccode.starts_with(code) { continue; }
        taken += 1;
        if seen.insert(text.as_str()) {
            out.push_front(Cand {
                text: text.as_str(),
                code: ccode.as_str(),
                comment: "〔永久〕",
                user_added: true,
            });
            perm_count += 1;
        }
    }

    // ---- one text->position index for BOTH reorder stages -----------------
    // The old code called `index_of_text(&out, ..)` (a full linear scan) once
    // per learned word and once per position record. Build the map once and
    // maintain it with two O(n) index passes around every remove/insert.
    //
    // v4.0.75: build it LAZILY. Most keystrokes have neither a learned phrase
    // for this code nor any position record, and in that case the old
    // unconditional map cost one allocation plus one insert per candidate row
    // for a structure nobody ever read. `FnvMap::default()` allocates nothing.
    let learned_here = st.learned.get(code);
    let need_pos_index = learned_here.is_some() || !st.pos.is_empty();
    let mut where_at: FnvMap<&'a str, usize> = if need_pos_index {
        let mut m = map_with_capacity(out.len() + 8);
        for (i, c) in out.iter().enumerate() {
            m.insert(c.text, i);
        }
        m
    } else {
        FnvMap::default()
    };

    // ---- learned phrases bubble up (Java lines 501-515) -------------------
    // v4.0.75: reuse the lookup already done for `need_pos_index` instead of
    // hashing the same key twice.
    if let Some(learned) = learned_here {
        // v4.0.59: 可选的词长加权——3 字及以上 > 2 字 > 1 字，稳定排序保留
        // 同长内的 weight DESC/ts ASC。默认关时直接走 learned.iter()（零分配、
        // 与 v4.0.58 逐字节等价）；仅开启时才收集并排序。
        if learn_len_weight_on() {
            let mut weighted: Vec<&String> = learned.iter().collect();
            weighted.sort_by_key(|t| std::cmp::Reverse(t.chars().count().min(3)));
            let mut pos = perm_count;
            for lt in weighted {
                let at = match where_at.get(lt.as_str()).copied() { Some(i) => i, None => continue };
                if at == pos { continue; }
                let moved = match out.remove(at) { Some(c) => c, None => continue };
                let key = moved.text;
                where_at.remove(key);
                shift_after_remove(&mut where_at, at);
                let target = pos.min(out.len());
                out.insert(target, moved);
                shift_before_insert(&mut where_at, target);
                where_at.insert(key, target);
                pos += 1;
            }
        } else {
            let mut pos = perm_count;
            for lt in learned {
                let at = match where_at.get(lt.as_str()).copied() { Some(i) => i, None => continue };
                if at == pos { continue; }
                let moved = match out.remove(at) { Some(c) => c, None => continue };
                let key = moved.text;
                where_at.remove(key);
                shift_after_remove(&mut where_at, at);
                let target = pos.min(out.len());
                out.insert(target, moved);
                shift_before_insert(&mut where_at, target);
                where_at.insert(key, target);
                pos += 1;
            }
        }
    }

    // ---- explicit position records (Java lines 519-528) -------------------
    for (ccode, text, target) in &st.pos {
        if ccode.as_str() != code { continue; }
        let at = match where_at.get(text.as_str()).copied() { Some(i) => i, None => continue };
        let moved = match out.remove(at) { Some(c) => c, None => continue };
        let key = moved.text;
        where_at.remove(key);
        shift_after_remove(&mut where_at, at);
        let t = (*target).max(0) as usize;
        let t = t.min(out.len());
        out.insert(t, moved);
        shift_before_insert(&mut where_at, t);
        where_at.insert(key, t);
    }

    // ---- v4.1.23: 码表四码单字垫底（用户指示：全部放到最后去）-------------
    // 放在 learned / 显式 pos 之后做最后一步：词组、用户词、AI 候选（Java
    // 合并）都排在四码单字前面；单字内部顺序保持稳定。默认开，可开关。
    if full4_last_on() {
        move_full4_single_to_end(&mut out);
    }

    Some(out.into_iter().collect())
}

#[cfg(test)]
mod tier_tests {
    use super::*;

    /// v4.0.75: the stack-buffer variant must be byte-identical to the
    /// allocating one, including the all-'z' overflow case ('zz' -> 'zz{').
    #[test]
    fn prefix_upper_into_matches_string_version() {
        for c in ["a", "u", "ui", "gg", "ggz", "zz", "zzz", "za",
                  "zzzzzzzz", "abcdefg", "abcdefgh"] {
            let mut buf = [0u8; MAX_CODE_LEN + 1];
            let n = prefix_upper_into(c, &mut buf);
            assert_eq!(&buf[..n], prefix_upper(c).as_bytes(), "code={}", c);
        }
    }

    /// v4.0.75: the counting-sort rewrite must keep the exact stable order the
    /// old `sort_by_key` produced, and must not move non-single-char rows.
    #[test]
    fn tier_sort_is_stable_and_leaves_words_in_place() {
        let mut st = UserState::default();
        st.common.insert("瘠".to_string());   // GB2312 level-2 -> tier 1
        let mk = |t: &'static str| Cand {
            text: t, code: "x", comment: "", user_added: false,
        };
        let mut out = VecDeque::from(vec![
            mk("瘠"),           // slot 0, tier 1
            mk("冰"),           // slot 1, tier 0
            mk("\u{20000}"),    // slot 2, tier 2
            mk("我们"),         // slot 3, not a single char -> stays put
            mk("冰"),           // slot 4, tier 0
        ]);
        stable_tier_sort(&mut out, &st);
        assert_eq!(out[3].text, "我们", "word row must not move");
        assert_eq!(out[0].text, "冰");
        assert_eq!(out[1].text, "冰");
        assert_eq!(out[2].text, "瘠");
        assert_eq!(out[4].text, "\u{20000}");
    }

    #[test]
    fn single_chars_are_tiered_words_are_not() {
        let mut st = UserState::default();
        st.common.insert("瘠".to_string());   // 二级
        st.common.insert("冰".to_string());   // 一级
        assert_eq!(char_tier("冰", &st), Some(0));
        assert_eq!(char_tier("瘠", &st), Some(1));
        assert_eq!(char_tier("\u{20000}", &st), Some(2)); // 扩展 B 区
        assert_eq!(char_tier("我们", &st), None);          // 词组不参与
        assert_eq!(char_tier("", &st), None);
    }

    /// v4.1.23: 码表四码单字全部稳定垫底；词组/简码/用户自建词位置不动。
    #[test]
    fn full4_table_single_chars_move_to_end_stably() {
        let mk = |t: &'static str, c: &'static str, cm: &'static str, added: bool| Cand {
            text: t, code: c, comment: cm, user_added: added,
        };
        let mut out = VecDeque::from(vec![
            mk("雨", "fghy", "", false),          // 四码单字 -> 末尾
            mk("你好", "wqvb", "", false),        // 词组 -> 不动
            mk("进一步说", "fghy", "", false),    // 词组 -> 不动
            mk("地", "fbn", "", false),           // 简码单字（3 码）-> 不动
            mk("某", "abcd", "〔自建〕", true),   // 用户自建 -> 不动
            mk("圷", "fghy", "", false),          // 四码单字 -> 末尾（保持先后）
            mk("戌", "aaaa", "〔补全〕", false),  // 四码补全单字 -> 末尾
        ]);
        move_full4_single_to_end(&mut out);
        let got: Vec<&str> = out.iter().map(|c| c.text).collect();
        assert_eq!(got, vec!["你好", "进一步说", "地", "某", "雨", "圷", "戌"]);
    }

    #[test]
    fn full4_move_is_noop_without_targets() {
        let mk = |t: &'static str, c: &'static str| Cand {
            text: t, code: c, comment: "", user_added: false,
        };
        let mut out = VecDeque::from(vec![mk("你好", "wqvb"), mk("世界", "anlj")]);
        move_full4_single_to_end(&mut out);
        assert_eq!(out.iter().map(|c| c.text).collect::<Vec<_>>(), vec!["你好", "世界"]);
        let mut empty: VecDeque<Cand> = VecDeque::new();
        move_full4_single_to_end(&mut empty);
        assert!(empty.is_empty());
        let mut one = VecDeque::from(vec![mk("雨", "fghy")]);
        move_full4_single_to_end(&mut one);
        assert_eq!(one[0].text, "雨");
    }

    #[test]
    fn sink_learned_matches_java_stable_partition() {
        let texts: Vec<String> = vec![
            "我们".to_string(), "我的".to_string(), "伟大".to_string(), "我国".to_string(),
        ];
        let added = vec![false, false, false, false];
        // Learned words sink to the tail in their original relative order.
        let learned: Vec<String> = vec!["伟大".to_string(), "我们".to_string()];
        let order = sink_learned(&texts, &added, &learned).unwrap();
        assert_eq!(order, vec![1, 3, 0, 2]);
        // Nothing learned for this code -> None (no reorder).
        assert!(sink_learned(&texts, &added, &[]).is_none());
        // User-added words are never moved.
        let mut added2 = added.clone();
        added2[0] = true;
        let order2 = sink_learned(&texts, &added2, &learned).unwrap();
        assert_eq!(order2, vec![0, 1, 3, 2]);
        // Already at the tail -> identity order -> None.
        let learned3: Vec<String> = vec!["我国".to_string()];
        assert!(sink_learned(&texts, &added, &learned3).is_none());
    }

    #[test]
    fn filter_common_matches_java_rules() {
        let texts: Vec<String> = vec![
            "我们".to_string(), "中".to_string(), "𠀀".to_string(), "的".to_string(),
        ];
        let added = vec![false, false, false, false];
        let deleted: Vec<String> = vec!["我们".to_string()];
        let common_set: Vec<String> = vec!["的".to_string()];
        let (kept, tail) = filter_common(
            &texts, &added, &deleted, &[], &[], &common_set, true, true);
        // 我们 deleted; 中 filtered to extended tail; 𠀀 extended tail; 的 kept.
        assert_eq!(kept, vec![3]);
        assert_eq!(tail, vec![1, 2]);
        let (kept2, tail2) = filter_common(
            &texts, &added, &deleted, &["中".to_string()], &[], &common_set, true, true);
        assert_eq!(kept2, vec![1, 3]);
        assert_eq!(tail2, vec![2]);
        let (kept3, tail3) = filter_common(
            &texts, &added, &deleted, &[], &[], &common_set, false, true);
        assert_eq!(kept3, vec![1, 2, 3]);
        assert!(tail3.is_empty());
    }
}
