//! v4.0.56 — the single stable façade of the native core.
//!
//! This module is the ONLY place that talks to the internal `query`,
//! `pipeline`, `state` and `cache` modules. The JNI bridge depends on this
//! façade alone: it sees only owned, platform-neutral values (`bool`, `String`,
//! `Vec<(String, String)>`, `Arc<Vec<u8>>`) and never constructs or reads an
//! internal type. Reorganising the internals therefore cannot change the JNI
//! surface, which is the "single façade crate / one-sided dependency" goal
//! from WindInputAndroid's architecture — achieved IN-CRATE so the existing
//! four-ABI, 16KB-aligned build chain stays byte-for-byte intact.
//!
//! The façade owns the cross-keystroke state that used to live in the bridge:
//!   * the user-state snapshot + readiness flag,
//!   * the state generation counter and the candidate cache.
//! Because they move as one unit with the logic that uses them, the bridge no
//! longer knows anything about cache keys, generations or state parsing.

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock, RwLock, Arc};

use crate::cache::CandCache;

static USER_STATE: OnceLock<RwLock<crate::pipeline::UserState>> = OnceLock::new();
/// Guards against serving candidates from a stale / absent user snapshot.
static STATE_READY: AtomicBool = AtomicBool::new(false);
static STATE_GEN: AtomicU64 = AtomicU64::new(0);
static CAND_CACHE: OnceLock<Mutex<CandCache>> = OnceLock::new();

fn state_slot() -> &'static RwLock<crate::pipeline::UserState> {
    USER_STATE.get_or_init(|| RwLock::new(crate::pipeline::UserState::default()))
}

fn cache_map() -> MutexGuard<'static, CandCache> {
    match CAND_CACHE.get_or_init(|| Mutex::new(CandCache::new())).lock() {
        Ok(g) => g,
        // A poisoned mutex must never wedge the IME input loop.
        Err(e) => e.into_inner(),
    }
}

#[inline]
fn invalidate_cache() {
    STATE_GEN.fetch_add(1, Ordering::AcqRel);
    cache_map().clear();
}

// ---- stable façade operations -------------------------------------------

/// Load the offline exact-code index. Failure just disables the native path.
pub fn open_index(path: &str) -> bool {
    crate::query::Index::open(path)
}

/// Load the optional prefix-completion table.
pub fn open_prefix(path: &str) -> bool {
    crate::query::PrefixTable::open(path)
}

/// v6.6.683: hot reload of the offline index. On success every cached
/// candidate list is invalidated so the very next keystroke assembles from
/// the NEW image (the state snapshot itself is unchanged and stays synced).
pub fn reload_index(path: &str) -> bool {
    if !crate::query::Index::reload(path) {
        return false;
    }
    invalidate_cache();
    true
}

/// v6.6.683: hot reload of the optional prefix table. A load failure keeps
/// the previous table; cached candidates are only dropped on success.
pub fn reload_prefix(path: &str) -> bool {
    if !crate::query::PrefixTable::reload(path) {
        return false;
    }
    invalidate_cache();
    true
}

/// Exact + prefix rows as OWNED `(text, code)` pairs; `None` = caller falls
/// back to SQL. The bridge never sees `query::Row` or the `Index` handle.
pub fn base(code: &str) -> Option<Vec<(String, String)>> {
    let idx = crate::query::get()?;
    let rows = crate::pipeline::base_rows(&idx, code, 120, 24, 36)?;
    Some(rows.into_iter()
        .map(|(text, row_code)| (text.to_owned(), row_code.to_owned()))
        .collect())
}

/// Disable the full-pipeline fast path. Idempotent.
pub fn disable_state() {
    STATE_READY.store(false, Ordering::Release);
    invalidate_cache();
}

/// Refresh the user-state snapshot. Invalidate FIRST so a failed parse can
/// never leave stale results. `false` = fast path stays disabled.
pub fn set_user_state(blob: &[u8]) -> bool {
    STATE_READY.store(false, Ordering::Release);
    invalidate_cache();
    let st = match crate::state::parse_blob(blob) {
        Some(s) => s,
        None => return false,
    };
    let mut guard = match state_slot().write() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    *guard = st;
    drop(guard);
    STATE_READY.store(true, Ordering::Release);
    true
}

/// true only when a valid snapshot AND the prefix table are present.
pub fn candidates_ready() -> bool {
    STATE_READY.load(Ordering::Acquire) && crate::query::get_prefix().is_some()
}

/// Full candidate list as ONE encoded UTF-8 buffer (the wire format is a
/// stable façade contract). `None` = caller MUST fall back to SQL/base.
/// A cached hit returns the same `Arc` with no re-encoding.

/// v6.6.899: `DictEngine.candidates` common/extended filter.
/// Flat transport: returns `[kept0..keptN, "\x01", tail0..]`? Simpler: return
/// kept and tail as two int arrays through a single flat i32 list with a
/// leading kept-count: `[keptCount, kept..., tail...]`.
pub fn filter_common_flat(
    texts: &[String],
    user_added: &[bool],
    deleted: &[String],
    force_common: &[String],
    force_ext: &[String],
    common_set: &[String],
    common_only: bool,
    show_extended: bool,
) -> Vec<i32> {
    let (kept, tail) = crate::pipeline::filter_common(
        texts, user_added, deleted, force_common, force_ext, common_set,
        common_only, show_extended,
    );
    let mut out: Vec<i32> = Vec::with_capacity(1 + kept.len() + tail.len());
    out.push(kept.len() as i32);
    out.extend(kept.into_iter().map(|i| i as i32));
    out.extend(tail.into_iter().map(|i| i as i32));
    out
}

/// v6.6.899: `DictEngine.sinkLearnedWords` stable partition (indices only).
/// Returns `[index...]` when a reorder is required, empty = keep order.
pub fn sink_learned_order(texts: &[String], user_added: &[bool], learned: &[String])
    -> Vec<i32>
{
    match crate::pipeline::sink_learned(texts, user_added, learned) {
        Some(order) => order.into_iter().map(|i| i as i32).collect(),
        None => Vec::new(),
    }
}

pub fn candidates(code: &str, common_only: bool, show_extended: bool)
        -> Option<Arc<Vec<u8>>> {
    let idx = crate::query::get()?;
    let flags = (common_only as u8) | ((show_extended as u8) << 1);
    let gen = STATE_GEN.load(Ordering::Acquire);
    // v4.0.74: the key is `(gen, flags, code_hash)` -- all `Copy` -- so a hit
    // costs one FNV pass over a 1-6 byte code and ZERO allocations. The exact
    // code is byte-compared inside the cache, so a hash collision is a miss,
    // never a wrong candidate list.
    if let Some(hit) = { cache_map().get(gen, flags, code) } {
        return Some(hit);
    }

    // Rows borrow from `idx` ('static) and the state guard, so encode INSIDE
    // this scope; only the owned, Arc-wrapped buffer escapes the façade.
    let buf: Vec<u8> = {
        let slot = USER_STATE.get()?;
        let guard = match slot.read() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        let rows = crate::pipeline::assemble(
            &idx, code, common_only, show_extended, &*guard)?;
        crate::encode_cands(&rows)
    };
    // v4.0.72: close the TOCTOU window. invalidate_cache() bumps the
    // generation and clears the map; if that happened between our read of
    // `gen` and this insert, the old-generation key would survive the clear.
    // Holding the cache mutex across the generation re-check makes the
    // subsequent clear() observe and remove this entry.
    let mut cache = cache_map();
    if STATE_GEN.load(Ordering::Acquire) != gen {
        return Some(Arc::new(buf));   // valid result, but never cached
    }
    Some(cache.insert(gen, flags, code, buf))
}

/// Exact-code texts as OWNED strings, capped by `limit` (<0 = 0).
pub fn exact(code: &str, limit: i32) -> Vec<String> {
    let idx = match crate::query::get() {
        Some(i) => i,
        None => return Vec::new(),
    };
    let cap = if limit < 0 { 0 } else { limit as usize };
    idx.exact(code.as_bytes(), cap)
        .into_iter()
        .map(|s| s.to_owned())
        .collect()
}

// ---- v4.0.141: pure-logic façade operations -----------------------------
// Migrated from Java CalcEngine / AmountCandidates. These are the ONLY new
// entry points the JNI bridge may call; they take/return owned platform-
// neutral values and never touch the candidate index or user state, so a
// panic here cannot corrupt the IME hot path.

/// Evaluate a full expression; None = parse/arithmetic error (caller commits
/// a literal "="). Mirrors Java `CalcEngine.evaluate`.
pub fn calc_eval(expr: &str) -> Option<String> {
    crate::calc::evaluate(expr)
}

/// Scan the editor tail and evaluate; None = nothing to calculate.
/// Returns the owned (expression, formatted value) pair.
pub fn calc_tail(before: &str) -> Option<(String, String)> {
    crate::calc::evaluate_tail(before).map(|r| (r.expr, r.value))
}

/// v6.6.907: degree-mode-aware tail evaluation (Java `CalcEngine.evaluateTail`).
/// Scientific tails route to the f64 engine; plain ones to fixed-point.
pub fn calc_tail_deg(before: &str, deg: bool) -> Option<(String, String)> {
    crate::calc::evaluate_tail_deg(before, deg).map(|r| (r.expr, r.value))
}

/// v4.0.668: scientific expression (parentheses / ^ / ! / trig / log / √ /
/// π / e). `deg` selects degree mode for trig. None = parse/domain error.
pub fn sci_eval(expr: &str, deg: bool) -> Option<String> {
    crate::sci::evaluate_sci(expr, deg)
}

/// v6.6.907: `SciEngine.needsSci` — does the expression need the scientific
/// engine (any ^ ! ( ) √ π or ASCII letter)?
pub fn sci_needs(expr: &str) -> bool {
    crate::sci::needs_sci(&expr.chars().collect::<Vec<_>>())
}

/// v6.6.907: `SciEngine.isSciExprChar` — characters that may belong to a
/// scientific expression during tail scanning.
pub fn sci_is_expr_char(c: char) -> bool {
    crate::sci::is_sci_expr_char(c)
}

/// Digit string -> candidate list (upper / upper+元整 / lower / original).
pub fn amount_candidates(digits: &str) -> Vec<String> {
    crate::amount::candidates(Some(digits))
}

/// Digit string -> one Chinese amount spelling. upper picks 壹/拾 vs 一/十.
pub fn amount_to_chinese(digits: &str, upper: bool) -> Option<String> {
    crate::amount::to_chinese(Some(digits), upper)
}

/// v4.0.666: Traditional -> Simplified fallback, from Java `SimpConverter`.
/// Always returns an owned value; unchanged text comes back byte-identical.
pub fn simp_convert(text: &str) -> String {
    crate::simp::convert(text)
}

// ---- v4.1.2: shared Rust policy (AiPolicy + SentenceCore) ---------------
// Pure-logic rules shared with the desktop engine. The JNI bridge talks to
// these wrappers only, so the Java layer (`PolicyNative`) can keep thin
// fallback-only implementations without any Android dependency in the rules.

pub fn ai_context_tail(text: &str) -> String {
    crate::ai_policy::context_tail(text)
}

pub fn ai_has_symbol_boundary(text: &str) -> bool {
    crate::ai_policy::has_symbol_boundary(text)
}

pub fn ai_user_prompt(preedit: &str, first: &str, context: &str) -> String {
    crate::ai_policy::user_prompt(preedit, first, context)
}

pub fn ai_signature(preedit: &str, first: &str, context: &str) -> String {
    crate::ai_policy::signature(preedit, first, context)
}

pub fn sentence_hint_segments(text: &str) -> Vec<String> {
    crate::sentence_hint::commit_segments(text)
}

pub fn sentence_hint_prefix(text: &str) -> String {
    crate::sentence_hint::lookup_prefix(text)
}

pub fn sentence_hint_best_suffix(entries: &[String], prefix: &str, max_len: usize) -> String {
    crate::sentence_hint::best_suffix(entries, prefix, max_len).unwrap_or_default()
}

pub fn sentence_hint_strip(line: &str, candidate: &str) -> String {
    crate::sentence_hint::strip_leading(line, candidate).unwrap_or_default()
}

/// v6.6.899: dynamic sentence bank (was `SentenceHintBank.java`).
pub fn sentence_bank_observe(text: &str) {
    crate::sentence_hint::bank_observe(text)
}

pub fn sentence_bank_suggest(prefix: &str) -> Option<String> {
    Some(crate::sentence_hint::bank_suggest(prefix))
}

pub fn sentence_bank_clear() {
    crate::sentence_hint::bank_clear()
}

pub fn sentence_bank_size() -> i32 {
    crate::sentence_hint::bank_size()
}

pub fn ai_scene_label(input_type: i32) -> String {
    crate::ai_policy::scene_label(input_type).to_string()
}

pub fn ai_user_prompt_rich(
    preedit: &str,
    first: &str,
    context: &str,
    top_candidates: &str,
    date: &str,
    weekday: &str,
    hour: i32,
    scene: &str,
) -> String {
    crate::ai_policy::user_prompt_rich(
        preedit, first, context, top_candidates, date, weekday, hour, scene,
    )
}

pub fn ai_signature_rich(
    preedit: &str,
    first: &str,
    context: &str,
    meta_key: &str,
) -> String {
    crate::ai_policy::signature_rich(preedit, first, context, meta_key)
}

pub fn ai_parse_completions_rich(
    raw: &str,
    context: &str,
    first: &str,
    top_candidates: &str,
    date: &str,
    weekday: &str,
) -> Vec<String> {
    crate::ai_policy::parse_completions_rich(
        raw, context, first, top_candidates, date, weekday,
    )
}

pub fn ai_sanitize(raw: &str) -> Option<String> {
    crate::ai_policy::sanitize(raw)
}

pub fn ai_dedupe_completion(text: &str, context: &str, first: &str) -> Option<String> {
    crate::ai_policy::dedupe_completion(text, context, first)
}

pub fn ai_collapse_repeats(text: &str) -> String {
    crate::ai_policy::collapse_repeats(text)
}

pub fn ai_parse_completions(raw: &str, context: &str, first: &str) -> Vec<String> {
    crate::ai_policy::parse_completions(raw, context, first)
}

pub fn ai_voice_user_prompt(text: &str) -> String {
    crate::ai_policy::voice_user_prompt(text)
}

pub fn ai_sanitize_voice(raw: &str, original: &str) -> Option<String> {
    crate::ai_policy::sanitize_voice_correction(raw, original)
}

pub fn ai_preserves_anchors(original: &str, corrected: &str) -> bool {
    crate::ai_policy::preserves_anchors(original, corrected)
}

/// Parse + install the wubi_sentence.bin table in the native global slot.
pub fn sentence_load(data: &[u8]) -> bool {
    crate::sentence::load(data)
}

pub fn sentence_decode(code: &str) -> Option<String> {
    crate::sentence::decode_loaded(code)
}

pub fn sentence_size() -> usize {
    crate::sentence::loaded_size()
}

// ---- v4.1.6: pinyin flat-index engine (PinyinEngine) ---------------------

/// Parse + install the PYIDX01 blob (handed over once by Java; on success
/// Java drops its own byte[]/offset table and forwards queries here).
pub fn pinyin_load(data: Vec<u8>) -> bool {
    crate::pinyin::load(data)
}

/// Query candidates (text, pinyin, comment) from the installed index.
pub fn pinyin_query(input: &str, scheme: &str) -> Option<Vec<crate::pinyin::PinyinCand>> {
    crate::pinyin::query_loaded(input, scheme)
}

/// Flattened `[text, pinyin, comment, ...]` for JNI transport.
pub fn pinyin_query_flat(input: &str, scheme: &str) -> Vec<String> {
    match crate::pinyin::query_loaded(input, scheme) {
        Some(rows) => {
            let mut out = Vec::with_capacity(rows.len() * 3);
            for c in rows {
                out.push(c.text);
                out.push(c.pinyin);
                out.push(c.comment);
            }
            out
        }
        None => Vec::new(),
    }
}

// ---- v4.1.8: pure-text P1 remainder (Symbols / StickyNotes) --------------

/// Rime symbol preset parser -> flat `[key, count, sym..., ...]` rows.
/// `None` (the JNI fallback) means the call did not produce a usable result.
pub fn symbols_parse_flat(text: &str) -> Option<Vec<String>> {
    Some(crate::symbols::parse_symbols_flat(text))
}

/// v6.6.899: merge two flat symbol tables (was `Symbols.merge` in Java).
pub fn symbols_merge_flat(dst: &[String], add: &[String]) -> Option<Vec<String>> {
    let out = crate::symbols::merge_flat(dst, add);
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

/// v6.6.899: `StickyNotes.order` (slot id list normalisation).
pub fn sticky_slot_order(raw: &[i32]) -> Vec<i32> {
    crate::sticky::slot_order(raw)
}

/// v6.6.899: `StickyNotes.add` target slot.
pub fn sticky_add_target(order: &[i32], slots: &[String]) -> i32 {
    crate::sticky::add_target(order, slots)
}

/// v6.6.899: `StickyNotes.touch` reorder.
pub fn sticky_touch_order(order: &[i32], slot: i32, pin_new: bool) -> Vec<i32> {
    crate::sticky::touch_order(order, slot, pin_new)
}

/// StickyNotes.sanitize on the UTF-16 view (ISO controls / surrogates / 4096).
pub fn sticky_sanitize(input: &str) -> Option<String> {
    Some(crate::sticky::sanitize(input))
}

// ---- v4.1.9: English prefix dictionary (EnglishEngine) -------------------

/// Parse + install the raw rime/eng.dict.txt asset; returns the word count.
pub fn english_load(raw: Vec<u8>) -> usize {
    crate::english::load(raw)
}

/// Prefix candidates from the installed table (empty when none is loaded).
pub fn english_query_flat(prefix: &str, limit: usize) -> Vec<String> {
    crate::english::query_loaded(prefix, limit).unwrap_or_default()
}

// ---- v4.1.10: ClipVault plaintext codec (serialize/deserialize) ----------

/// Serialise both lists into the version-1 big-endian payload.
pub fn clipvault_encode(recent: &[String], pinned: &[String]) -> Option<Vec<u8>> {
    Some(crate::clipvault::encode(recent, pinned))
}

/// Strict version-1 decode -> flat `[nRecent, items..., nPinned, items...]`.
pub fn clipvault_decode_flat(plain: &[u8]) -> Option<Vec<String>> {
    let (recent, pinned) = crate::clipvault::decode(plain)?;
    let mut out = Vec::with_capacity(recent.len() + pinned.len() + 2);
    out.push(recent.len().to_string());
    out.extend(recent);
    out.push(pinned.len().to_string());
    out.extend(pinned);
    Some(out)
}

// ---- v4.1.11: WubiSplit report / WubiEncoder / DrawQuality --------------

/// WubiSplit.describe report from the flat JNI row table.
pub fn wubi_describe(
    word: &str,
    row_flat: &[String],
    actual_codes: &[String],
    auto_code: &str,
) -> Option<String> {
    Some(crate::wubisplit::describe_flat(word, row_flat, actual_codes, auto_code))
}

/// WubiEncoder.encode from the first/second/third/last full codes.
pub fn wubi_encode(codes: &[String]) -> Option<String> {
    Some(crate::wubiencoder::encode(codes))
}

/// v6.6.910: `WubiEncoder.diagnose` — reason text when encoding fails.
/// `codes` is one entry per char (`""` = missing full code).
pub fn wubi_diagnose(word: &str, codes: &[String]) -> String {
    let chars: Vec<char> = word.chars().collect();
    let opts: Vec<Option<String>> = codes
        .iter()
        .map(|c| if c.is_empty() { None } else { Some(c.clone()) })
        .collect();
    crate::wubiencoder::diagnose(&chars, &opts)
}

/// DrawQuality controller: feed one draw duration (ns) -> new level.
pub fn draw_quality_note(nanos: i64) -> i32 {
    crate::drawquality::note(nanos)
}

/// Current draw-quality EMA in ms (-1 = no sample yet).
pub fn draw_quality_ema() -> f32 {
    crate::drawquality::ema()
}

/// Reset the draw-quality controller state.
pub fn draw_quality_reset() {
    crate::drawquality::reset()
}

// ---- v4.1.12: Rime schema / header text parser (RimeSchema) --------------

/// Flat header transport: `[name, bodyStart, sawEnd, nCols, cols..., nImp, imps...]`.
pub fn rime_header_flat(text: &str) -> Option<Vec<String>> {
    Some(crate::rimeschema::header_flat(text))
}

/// translator/dictionary names from a `.schema.yaml` text.
pub fn rime_schema_dicts(text: &str) -> Option<Vec<String>> {
    Some(crate::rimeschema::schema_dictionaries(text))
}

/// `schema_id:` scalar from a `.schema.yaml` text.
pub fn rime_schema_id(text: &str) -> Option<String> {
    Some(crate::rimeschema::schema_id(text))
}

// ---- v4.1.13: DictManager import / DictLookup names / SpeedMeter ---------

/// DictManager.importYaml parsing -> flat `[text, code, weight, ...]`.
pub fn dict_import_flat(text: &str) -> Option<Vec<String>> {
    Some(crate::dictimport::parse_import_flat(text))
}

pub fn dict_split_names(raw: &str) -> Option<Vec<String>> {
    Some(crate::dictnames::split_names(raw))
}

pub fn dict_join_names(names: &[String]) -> Option<String> {
    Some(crate::dictnames::join_names(names))
}

pub fn dict_order_names(all: &[String], order: &[String]) -> Option<Vec<String>> {
    Some(crate::dictnames::order_names(all, order))
}

pub fn dict_set_disabled(cur: &[String], name: &str, disabled: bool) -> Option<Vec<String>> {
    Some(crate::dictnames::set_disabled(cur, name, disabled))
}

pub fn dict_move(names: &[String], name: &str, delta: i32) -> Option<Vec<String>> {
    crate::dictnames::move_name(names, name, delta)
}

/// v6.6.908: `DictLookup.decodeFreewb` — Freewb Dict 2.0 BLOB decoding.
pub fn decode_freewb(data: &[u8]) -> String {
    crate::dictnames::decode_freewb(data)
}

/// v6.6.910: `DictLookup.looksLikeWordColumn` — column-name heuristic.
pub fn dict_looks_like_word_column(col: &str) -> bool {
    crate::dictnames::looks_like_word_column(col)
}

pub fn speed_note(n: i32, now: i64) -> bool {
    crate::speed::note(n, now);
    true
}

pub fn speed_reset() {
    crate::speed::reset()
}

pub fn speed_idle_for(now: i64) -> i64 {
    crate::speed::idle_for(now)
}

pub fn speed_brief(now: i64) -> Option<String> {
    Some(crate::speed::brief_both(now))
}

pub fn speed_detail(now: i64) -> Option<String> {
    Some(crate::speed::detail(now))
}

/// v4.1.14: NativeIndexRebuilder images from a packed row table:
/// `[u32 BE indexLen][CYIMEIDX][CYIMEPFX]`.
pub fn index_build(pack: &[u8]) -> Option<Vec<u8>> {
    crate::nativeindex::build_images(pack)
}

/// v4.1.14: exact() reader used by NativeIndexRebuilder.verify().
pub fn index_exact(blob: &[u8], code: &str, limit: usize) -> Option<Vec<String>> {
    crate::nativeindex::exact(blob, code, limit)
}

/// v4.1.14: SwipeConfig pure gesture helpers.
pub fn swipe_group_of(key: &str, page: i32) -> Option<i32> {
    Some(crate::swipe::group_of(key, page))
}

pub fn swipe_defaults(group: i32, key: &str) -> Option<Vec<String>> {
    Some(crate::swipe::defaults(group, key).to_vec())
}

pub fn swipe_short_name(action: &str, dir: i32, _key: &str, pages: bool) -> Option<String> {
    Some(crate::swipe::short_name(action, dir, pages))
}

pub fn swipe_group_name(group: i32) -> Option<String> {
    Some(crate::swipe::group_name(group))
}

/// v6.6.899: `SwipeConfig.actionsFor` override resolution.
/// `overrides` is a flat `[slot, value, ...]` table.
pub fn swipe_resolve_actions(
    builtin: &[String],
    group: i32,
    key: &str,
    per_key: bool,
    overrides: &[String],
) -> Option<Vec<String>> {
    let mut pairs: Vec<(String, String)> = Vec::new();
    let mut i = 0usize;
    while i + 1 < overrides.len() {
        pairs.push((overrides[i].clone(), overrides[i + 1].clone()));
        i += 2;
    }
    Some(crate::swipe::resolve_actions(builtin, group, key, per_key, &pairs).to_vec())
}

/// v6.6.910: `SwipeConfig.allKeys` — unique glyph keys across all pages.
pub fn swipe_all_keys(pages: i32, expanded: bool) -> Vec<String> {
    crate::swipe::all_keys(pages, expanded)
}

/// v4.1.15: WubiInputMethod pure text helpers.
pub fn ascii_punct(s: &str) -> Option<String> {
    crate::textutil::ascii_punct(s).map(|v| v.to_string())
}

pub fn long_press_action(label: &str) -> Option<String> {
    crate::textutil::long_press_action(label).map(|v| v.to_string())
}

pub fn note_preview(value: &str) -> Option<String> {
    Some(crate::textutil::note_preview(value))
}

pub fn count_chars(s: &str) -> Option<i32> {
    Some(crate::textutil::count_chars(s))
}

/// v4.1.15: "/xx" symbol guide table + candidate matching.
pub fn symbols_set_flat(flat: &[String]) -> bool {
    crate::symbolcand::load_flat(flat)
}

pub fn symbols_candidates_flat(code: &str) -> Option<Vec<String>> {
    crate::symbolcand::candidates_flat(code)
}

/// v6.6.899: clipboard shape filter (`WubiInputMethod.looksSensitiveClip`).
pub fn looks_sensitive_clip(s: &str) -> bool {
    crate::textutil::looks_sensitive_clip(s)
}

/// v6.6.899: `ImportGuard.bounded` status truncation.
pub fn bounded_status(msg: &str, max: i32) -> Option<String> {
    Some(crate::textutil::bounded_status(msg, max))
}

/// v6.6.899: clipboard SHA-1 hex digest (`WubiInputMethod.clipDigest`).
pub fn clip_digest(s: &str) -> Option<String> {
    Some(crate::textutil::clip_digest(s))
}

/// v6.6.899: floating-card layout signature (`FollowCardMetrics.signature`).
pub fn follow_card_signature(
    content_sig: i64,
    width_cap_px: i32,
    height_cap_px: i32,
    style_gen: i32,
    chips_max_h: i32,
) -> i64 {
    crate::textutil::follow_card_signature(
        content_sig,
        width_cap_px,
        height_cap_px,
        style_gen,
        chips_max_h,
    )
}

/// v4.1.16: DictEngine state blob encoder (same format as state::parse_blob).
pub fn state_encode(common: &str, deleted: &[String], force_common: &[String],
                    force_ext: &[String], adds: &[String], perm: &[String],
                    learned: &[String], pos: &[String]) -> Option<Vec<u8>> {
    crate::stateblob::encode(&crate::stateblob::StateBlobInput {
        common,
        deleted,
        force_common,
        force_ext,
        adds,
        perm,
        learned,
        pos,
    })
}

/// v4.1.17: SchemaStore registry.json items as flat 5-string rows.
pub fn registry_items_flat(text: &str) -> Option<Vec<String>> {
    crate::registry::parse_items_flat(text)
}

/// v4.1.18: GlyphFit pure float helpers.
pub fn glyph_fit_size(ascent: f32, descent: f32, avail_dp: i32, wanted_sp: f32) -> Option<f32> {
    Some(crate::glyphfit::fitted_text_size(ascent, descent, avail_dp, wanted_sp))
}

pub fn glyph_fit_baseline(centre_y: f32, ascent: f32, descent: f32) -> Option<f32> {
    Some(crate::glyphfit::centred_baseline(centre_y, ascent, descent))
}

/// v4.1.20: KeySkin colour maths (pure floats / ARGB ints).
/// v6.6.913: `KeySkin.gradientColorAt` fixed-slot memo lookup (10 slots,
/// reset on theme/level change; off-grid computed directly).
pub fn keyskin_gradient_color(theme: i32, level: i32, position: f32) -> i32 {
    static SLOTS: std::sync::OnceLock<std::sync::Mutex<crate::keyskin::GradientSlots>> =
        std::sync::OnceLock::new();
    let m = SLOTS.get_or_init(|| std::sync::Mutex::new(crate::keyskin::GradientSlots::new()));
    let mut g = m.lock().unwrap_or_else(|e| e.into_inner());
    g.color(theme, level, position)
}

/// v6.6.915: `FlexCandidateView.applyCell` badge style — [bg, fg, sizeSp].
pub fn cand_badge_style(state: i32) -> Vec<i32> {
    let (bg, fg, size) = crate::renderutil::badge_style(state);
    vec![bg, fg, size]
}

/// v6.6.915: `FlexCandidateView.applyCell` glow — [color, radiusDp].
pub fn cand_glow(highlighted: bool) -> Vec<i32> {
    let (c, r) = crate::renderutil::cand_glow(highlighted);
    vec![c, r]
}

/// v6.6.915: `KeySkin.skeuoStack` face colours — [top, bottom].
pub fn skuo_face_pair(base: i32, face_factor: f32, function: bool) -> Vec<i32> {
    let (t, b) = crate::renderutil::skuo_face_pair(base, face_factor, function);
    vec![t, b]
}

/// v6.6.915: `KeySkin.skeuoStack` layer insets — 5 ints.
pub fn skuo_stack_insets(e: i32) -> Vec<i32> {
    crate::renderutil::skuo_stack_insets(e).to_vec()
}

/// v6.6.915: `KeySkin.skeuoStack` layer colours — [shadow, light, stroke, sheen].
pub fn skuo_stack_colors(shadow_a: i32, light_a: i32, base: i32,
                         face_factor: f32, function: bool) -> Vec<i32> {
    let (a, b, c, d) = crate::renderutil::skuo_stack_colors(
        shadow_a, light_a, base, face_factor, function);
    vec![a, b, c, d]
}

pub fn keyskin_key_glyph(theme: i32, position: f32, level: i32) -> Option<i32> {
    Some(crate::keyskin::key_glyph_color(theme, position, level))
}

pub fn keyskin_candidate_glyph(theme: i32, position: f32, level: i32) -> Option<i32> {
    Some(crate::keyskin::candidate_glyph_color(theme, position, level))
}

pub fn keyskin_gradient_ramp(theme: i32, position: f32, level: i32) -> Option<Vec<i32>> {
    Some(crate::keyskin::gradient_ramp(theme, position, level).to_vec())
}

pub fn keyskin_manipulate(color: i32, factor: f32) -> Option<i32> {
    Some(crate::keyskin::manipulate(color, factor))
}

pub fn keyskin_blend(color_a: i32, color_b: i32, k: f32) -> Option<i32> {
    Some(crate::keyskin::blend(color_a, color_b, k))
}

/// v6.6.899: `KeySkin.skeuoBaseColor` cold-metal base colour.
pub fn keyskin_skeuo_base_color(level: i32, gradient_enabled: bool, position: f32,
                                function: bool) -> Option<i32> {
    Some(crate::keyskin::skeuo_base_color(level, gradient_enabled, position, function))
}

/// v4.1.21: scattered remaining pure helpers.
pub fn visual_width(s: &str) -> Option<f32> {
    Some(crate::uipure::visual_width(s))
}

pub fn badge_num(n: i32) -> Option<String> {
    Some(crate::uipure::badge_num(n))
}

pub fn column_ratio(index: i32, count: i32) -> Option<f32> {
    Some(crate::uipure::column_ratio(index, count))
}

pub fn mix64(h: i64, v: i64) -> Option<i64> {
    Some(crate::uipure::mix64(h, v))
}

pub fn hash_of(s: &str) -> Option<i64> {
    Some(crate::uipure::hash_of(s))
}

pub fn prefix_upper(code: &str) -> Option<String> {
    Some(crate::uipure::prefix_upper(code))
}

pub fn result_code_hash(code: &str) -> Option<i32> {
    Some(crate::uipure::result_code_hash(code))
}

/// v6.6.666: keyboard page grids + ASR text normalisation.
pub fn keylayout_rows(page: i32, expanded: bool) -> Option<Vec<Vec<String>>> {
    Some(
        crate::keylayout::rows_for_page(page, expanded)
            .iter()
            .map(|r| r.iter().map(|s| (*s).to_string()).collect())
            .collect(),
    )
}

/// v6.6.899: keycap label for a raw key id.
pub fn display_label(k: &str, chinese_mode: bool, page: i32, sci_deg: bool) -> Option<String> {
    Some(crate::keylayout::display_label(k, chinese_mode, page, sci_deg))
}

pub fn keylayout_page_name(page: i32) -> Option<String> {
    Some(crate::keylayout::page_name(page).to_string())
}

pub fn normalize_asr_text(text: &str) -> Option<String> {
    Some(crate::asrtext::normalize_asr_text(text))
}

/// v4.1.22: render-side pure maths.
pub fn ball_pixels(n: i32) -> Option<Vec<i32>> {
    Some(crate::renderutil::ball_pixels(n))
}

pub fn shadow_pixels(n: i32) -> Option<Vec<i32>> {
    Some(crate::renderutil::shadow_pixels(n))
}

pub fn pua_spans(text: &str) -> Option<Vec<i32>> {
    Some(crate::renderutil::pua_spans(text))
}

pub fn size_cache_key(
    s: &str,
    tf_id: i32,
    base_bits: i32,
    sd_bits: i32,
    max_text_w: i32,
) -> Option<i64> {
    Some(crate::renderutil::size_cache_key(s, tf_id, base_bits, sd_bits, max_text_w))
}

/// v6.6.667 (P2): CandidateStyle pure numeric helpers.
pub fn candidate_display_scale(w_dp: i32, sw_dp: i32) -> f32 {
    crate::candstyle::display_scale(w_dp, sw_dp)
}

pub fn candidate_text_size(raw: i32, scale: f32) -> f32 {
    crate::candstyle::text_size_sp(raw, scale)
}

pub fn candidate_font_index(v: i32) -> i32 {
    crate::candstyle::font_index(v)
}

pub fn candidate_group_size(v: i32) -> i32 {
    crate::candstyle::group_size(v)
}

pub fn candidate_columns(v: i32) -> i32 {
    crate::candstyle::columns(v)
}

pub fn candidate_rows(v: i32) -> i32 {
    crate::candstyle::rows(v)
}

pub fn candidate_custom_stamp(last_modified: i64, length: i64) -> i64 {
    crate::candstyle::custom_stamp(last_modified, length)
}

/// v6.6.670 (P1-2/P1-3): local N-gram next-word prediction.
pub fn predict_learn(prev: &str, next: &str, now_ms: i64) -> bool {
    crate::predict::learn(prev, next, now_ms.max(0) as u64)
}

pub fn predict_query(context: &str, now_ms: i64, limit: i32) -> Vec<String> {
    crate::predict::query(context, now_ms.max(0) as u64, limit.max(1) as usize)
}

pub fn predict_export() -> String {
    crate::predict::export()
}

pub fn predict_import(data: &str) -> bool {
    crate::predict::import(data)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disable_is_idempotent_and_disables() {
        disable_state();
        disable_state();
        assert!(!STATE_READY.load(Ordering::Acquire));
    }

    #[test]
    fn helpers_are_safe_without_loaded_index() {
        // A fresh process has no index loaded: every entry must fail soft.
        let _ = base("ui");
        let _ = candidates("ui", true, false);
        let _ = exact("ui", 10);
        let _ = candidates_ready();
    }

    /// v4.0.58 实机验证收尾：facade 路径 vs v4.0.55 bridge 原语路径逐字节等价。
    ///
    /// 核心算法文件（pipeline/query/state/cache/gb2312_l1）与 encode_cands 均与
    /// 还原点 v4.0.55 逐字节一致；本测试证明 facade 接线没有改变候选结果。
    #[test]
    fn facade_matches_bridge_primitive_path() {
        use std::path::PathBuf;
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("assets");
        let idx_path = root.join("wubi_index.bin");
        let pfx_path = root.join("wubi_prefix.bin");
        assert!(idx_path.is_file(), "missing index: {:?}", idx_path);
        assert!(pfx_path.is_file(), "missing prefix: {:?}", pfx_path);

        assert!(crate::query::Index::open(idx_path.to_str().unwrap()), "open index");
        assert!(crate::query::PrefixTable::open(pfx_path.to_str().unwrap()), "open prefix");

        // 用 check_tiers 同款 GB2312 字表构造 state blob（C 记录，\u{1} 分隔）。
        let common_path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("fixtures").join("common.txt");
        let common_text = std::fs::read_to_string(&common_path)
            .expect("read fixtures/common.txt");
        let joined = common_text.lines()
            .flat_map(|line| line.chars())
            .filter(|c| !c.is_whitespace())
            .map(|c| c.to_string())
            .collect::<Vec<_>>()
            .join("\u{1}");
        let blob = format!("C\t{}\n", joined).into_bytes();

        // facade 自己解析并持有 state（v4.0.58 路径）。
        assert!(set_user_state(&blob), "facade set_user_state");
        // 原语路径独立解析一份内容相同的快照（v4.0.55 bridge 路径）。
        let st = crate::state::parse_blob(&blob).expect("parse blob");
        let idx = crate::query::get().expect("global index");

        // golden 24 码 ∪ check_tiers 代表码，覆盖单字/词组/长短码/补全。
        const CODES: &[&str] = &[
            "a", "aa", "ab", "b", "c", "d", "dd", "ddd", "dddd", "e", "f",
            "g", "gg", "ggg", "gggg", "h", "i", "j", "k", "l", "m", "n", "o",
            "p", "q", "r", "rt", "s", "t", "u", "v", "w", "x", "y", "yu", "z",
            "zz", "ni", "wo", "ta", "de", "shi", "zhong", "guo", "qdr", "utq",
            "khlg", "gghg", "aaaa", "ad", "ag", "ai", "an", "aw", "bb", "ee",
            "ff", "hh", "ii", "jj", "kk", "ll", "mm", "nn", "oo", "pp", "qq",
            "rr", "ss", "tt", "uu", "vv", "ww", "xx", "yy", "ui",
        ];
        let flag_sets: [(bool, bool); 4] = [
            (false, false), (true, false), (false, true), (true, true),
        ];
        let mut checked = 0usize;
        let mut both_none = 0usize;

        for &code in CODES {
            for &(common_only, show_extended) in &flag_sets {
                // v4.0.55 bridge: assemble + encode_cands.
                let prim = crate::pipeline::assemble(&idx, code, common_only, show_extended, &st)
                    .map(|rows| crate::encode_cands(&rows));
                // v4.0.58 facade.
                let fac = candidates(code, common_only, show_extended)
                    .map(|a: Arc<Vec<u8>>| (*a).clone());
                match (prim, fac) {
                    (Some(p), Some(f)) => {
                        assert_eq!(p, f, "候选 buffer 不一致: code={} flags=({},{})",
                                   code, common_only, show_extended);
                        checked += 1;
                    }
                    (None, None) => both_none += 1,
                    (p, f) => panic!("路径行为不一致: code={} flags=({},{}) prim={} fac={}",
                                     code, common_only, show_extended,
                                     p.is_some(), f.is_some()),
                }
            }
        }

        // 缓存二次命中仍返回同一 buffer（确认加入门面后缓存不污染结果）。
        for &code in &CODES[..10] {
            let a = candidates(code, false, false).unwrap();
            let b = candidates(code, false, false).unwrap();
            assert_eq!(*a, *b, "缓存命中结果不一致: code={}", code);
        }

        println!("[parity] facade==原语: {} 组逐字节一致, {} 组双方 None, 缓存命中一致",
                 checked, both_none);
        assert!(checked > 200, "覆盖不足: 只有 {} 组有效候选", checked);
    }

    /// v4.0.102: same-process A/B for exact_rows cap 120 vs 72, on the REAL
    /// built-in index. Measures (a) decoded-row count (proxy for JNI String
    /// allocations) and (b) warm scan time, forward+reverse to cancel drift.
    /// The first 12 rows MUST be identical so the golden gate and the visible
    /// first page are unchanged; only the paging depth shrinks.
    #[test]
    fn exact_cap_ab_120_vs_72() {
        use std::path::PathBuf;
        use std::time::Instant;
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("assets");
        let idx_path = root.join("wubi_index.bin");
        assert!(idx_path.is_file(), "missing index: {:?}", idx_path);
        assert!(crate::query::Index::open(idx_path.to_str().unwrap()), "open index");
        let idx = crate::query::get().expect("global index");

        // Representative codes: 1-4 letter, common + rare + full codes.
        const CODES: &[&str] = &[
            "a", "aa", "ab", "b", "d", "dd", "ddd", "dddd", "g", "gg",
            "ggg", "gggg", "r", "rt", "yu", "ni", "wo", "qdr", "utq", "khlg",
            "gghg", "aaaa", "z", "zz", "ui", "gh", "q", "w", "e",
        ];

        // (1) Correctness: first 12 texts are byte-identical for 120 vs 72.
        let mut max_visible = 0usize;
        for &code in CODES {
            let a = idx.exact_rows(code.as_bytes(), 120);
            let b = idx.exact_rows(code.as_bytes(), 72);
            let n = b.len().min(12);
            for i in 0..n {
                assert_eq!(a[i].text, b[i].text,
                           "first-12 mismatch: code={} i={}", code, i);
            }
            max_visible = max_visible.max(a.len());
        }

        // (2) Row-count delta: how many decoded Strings a keystroke saves.
        let mut rows120 = 0usize;
        let mut rows72 = 0usize;
        for &code in CODES {
            rows120 += idx.exact_rows(code.as_bytes(), 120).len();
            rows72 += idx.exact_rows(code.as_bytes(), 72).len();
        }
        println!("[exact-cap] {} codes: rows 120cap={} 72cap={} saved={} ({:.1}%)",
                 CODES.len(), rows120, rows72, rows120 - rows72,
                 if rows120 > 0 { (rows120 - rows72) as f64 * 100.0 / rows120 as f64 } else { 0.0 });
        println!("[exact-cap] max exact rows over sample codes = {}", max_visible);

        // (3) Warm scan timing, forward + reverse rounds (ns per code-scan).
        let rounds = 4000usize;
        let mut t120 = 0u128;
        let mut t72 = 0u128;
        for rev in 0..2 {
            let order: Vec<usize> = if rev == 0 {
                (0..CODES.len()).collect()
            } else {
                (0..CODES.len()).rev().collect()
            };
            // warm-up
            for &i in &order {
                let _ = idx.exact_rows(CODES[i].as_bytes(), 120);
                let _ = idx.exact_rows(CODES[i].as_bytes(), 72);
            }
            let t0 = Instant::now();
            for _ in 0..rounds {
                for &i in &order { let _ = idx.exact_rows(CODES[i].as_bytes(), 120); }
            }
            t120 += t0.elapsed().as_nanos();
            let t0 = Instant::now();
            for _ in 0..rounds {
                for &i in &order { let _ = idx.exact_rows(CODES[i].as_bytes(), 72); }
            }
            t72 += t0.elapsed().as_nanos();
        }
        let per120 = t120 as f64 / (rounds as f64 * 2.0 * CODES.len() as f64);
        let per72 = t72 as f64 / (rounds as f64 * 2.0 * CODES.len() as f64);
        println!("[exact-cap] warm scan ns/code: 120cap={:.1} 72cap={:.1} delta={:.1}ns",
                 per120, per72, per120 - per72);
        // v4.0.102 verdict: the cap is NEVER reached in practice (max exact
        // rows over these representative codes is 11). Do NOT assert a drop:
        // real data (227k codes) shows only 1 code exceeds 72 candidates, so
        // lowering 120->72 saves ~0 rows for virtually every keystroke. Kept
        // as a measurement tool + first-12 equality proof, not a perf win.
    }
}

/// v6.6.899 (batch 4): legacy caret-following strip height.
pub fn follow_auto_headroom_needed(
    screen_h_px: i32,
    keyboard_h_px: i32,
    cursor_screen_y: f32,
    card_budget_px: i32,
    gap_px: i32,
    min_px: i32,
    max_px: i32,
) -> i32 {
    crate::followlayout::auto_headroom_needed(
        screen_h_px, keyboard_h_px, cursor_screen_y, card_budget_px, gap_px, min_px, max_px,
    )
}

/// v6.6.899 (batch 4): floating-card geometry + candidate grid + fit factor.
pub fn follow_far_field_editor(
    cursor_valid: bool,
    screen_h_px: i32,
    keyboard_h_px: i32,
    editor_bottom: f32,
    cursor_screen_y: f32,
    dp36: i32,
    dp180: i32,
) -> bool {
    crate::followlayout::far_field_editor(
        cursor_valid, screen_h_px, keyboard_h_px, editor_bottom, cursor_screen_y, dp36, dp180,
    )
}

pub fn follow_far_field_reach_pct(v: i32) -> i32 {
    crate::followlayout::far_field_reach_pct(v)
}

pub fn follow_far_field_ceiling(physical_cap: i32, screen_h_px: i32, reach_pct: i32) -> i32 {
    crate::followlayout::far_field_ceiling(physical_cap, screen_h_px, reach_pct)
}

pub fn follow_far_field_target(
    screen_h_px: i32,
    keyboard_h_px: i32,
    editor_bottom: f32,
    cursor_valid: bool,
    cursor_screen_y: f32,
    dp36: i32,
    field_gap_px: i32,
    ceiling: i32,
    fixed_px: i32,
) -> i32 {
    crate::followlayout::far_field_target(
        screen_h_px, keyboard_h_px, editor_bottom, cursor_valid, cursor_screen_y, dp36,
        field_gap_px, ceiling, fixed_px,
    )
}

pub fn follow_far_field_auto(
    screen_h_px: i32,
    keyboard_h_px: i32,
    editor_bottom: f32,
    no_cursor_field_px: i32,
    field_gap_px: i32,
    fixed_px: i32,
    physical_cap: i32,
) -> i32 {
    crate::followlayout::far_field_auto(
        screen_h_px, keyboard_h_px, editor_bottom, no_cursor_field_px, field_gap_px, fixed_px,
        physical_cap,
    )
}

pub fn follow_physical_cap(
    screen_h_px: i32,
    screen_h_live: i32,
    keyboard_h_px: i32,
    dp24: i32,
    compact: bool,
    dp72: i32,
    fixed_px: i32,
) -> i32 {
    crate::followlayout::physical_headroom_cap(
        screen_h_px, screen_h_live, keyboard_h_px, dp24, compact, dp72, fixed_px,
    )
}

/// v6.6.913: `WubiInputMethod.fixedHeadroomPx` — preset capped at 60%, 80dp floor.
pub fn follow_fixed_headroom(preset_dp: i32, screen_h_live: i32, dp80: i32) -> i32 {
    crate::followlayout::fixed_headroom_px(preset_dp, screen_h_live, dp80)
}

/// v6.6.913: `WubiInputMethod.panelHeadroomPx` — strip == panel + raise, capped.
pub fn follow_panel_headroom(panel_h: i32, raise_px: i32, physical_cap_px: i32, dp16: i32) -> i32 {
    crate::followlayout::panel_headroom_px(panel_h, raise_px, physical_cap_px, dp16)
}

pub fn follow_compact_display(screen_h_px: i32, keyboard_h_px: i32, dp700: i32) -> bool {
    crate::followlayout::compact_display(screen_h_px, keyboard_h_px, dp700)
}

pub fn follow_card_alpha(top: f32, safe_top: f32, h: f32, kb_top: f32) -> i32 {
    crate::followlayout::card_alpha_for_edge(top, safe_top, h, kb_top)
}

/// v6.6.899: `FlexCandidateView.fitTextSize` stage 1 — size multiplier for a
/// visual width. Single call kept for the cache-miss path.
/// v6.6.913: `FlexCandidateView.vpadDp` — folded display scale, 12dp floor.
pub fn cand_cell_vpad_dp(base_vpad_dp: i32, display_scale: f32) -> i32 {
    crate::candlayout::cell_vpad_dp(base_vpad_dp, display_scale)
}

/// v6.6.913: `FlexCandidateView.lineHeightDp` — max(sizeSp*1.4 floor, measured).
pub fn cand_line_height_dp(size_sp: f32, measured_dp: i32) -> i32 {
    crate::candlayout::line_height_dp(size_sp, measured_dp)
}

/// v6.6.913: `FlexCandidateView.rowHeightDp` — one candidate row's height.
pub fn cand_row_height_dp(line_dp: i32, vpad_dp: i32, margin_dp: i32, dp24: i32) -> i32 {
    crate::candlayout::row_height_dp(line_dp, vpad_dp, margin_dp, dp24)
}

pub fn cand_fit_factor(vw: f32) -> f32 {
    crate::candlayout::fit_factor(vw)
}

/// v6.6.899 (batch 6): per-candidate chip specs for ONE `render()` pass.
///
/// Returns a flat UTF-8 buffer so the whole candidate strip costs one JNI
/// call instead of `2 * n` badge calls:
///   `[u32 count][for each i: u8 dim, u16 text_len, text bytes]`
pub fn cand_chip_batch(slots: &[i32], texts: &[String]) -> Vec<u8> {
    let n = slots.len().min(texts.len());
    let mut out: Vec<u8> = Vec::with_capacity(4 + n * 8);
    out.extend_from_slice(&(n as u32).to_le_bytes());
    for i in 0..n {
        let (label, dim) = crate::candlayout::badge_text(slots[i]);
        let bytes = label.as_deref().unwrap_or("");
        out.push(if dim { 1 } else { 0 });
        out.extend_from_slice(&(bytes.len() as u16).to_le_bytes());
        out.extend_from_slice(bytes.as_bytes());
    }
    out
}

/// `FlexCandidateView.onMeasure` flow-wrap plan: `[x0, y0, x1, y1, ...,
/// usedW, usedH]` (one flat i32 array, no per-cell allocation in Java).
#[allow(clippy::too_many_arguments)]
pub fn cand_flow_grid(
    cells: &[i32],
    padding_left: i32,
    padding_top: i32,
    padding_right: i32,
    padding_bottom: i32,
    width: i32,
    max_columns: i32,
    top_tight: bool,
    min_content_height: i32,
) -> Vec<i32> {
    let boxes: Vec<crate::candlayout::CellBox> = cells
        .chunks_exact(6)
        .map(|c| crate::candlayout::CellBox {
            w: c[0],
            h: c[1],
            left_margin: c[2],
            right_margin: c[3],
            top_margin: c[4],
            bottom_margin: c[5],
        })
        .collect();
    let g = crate::candlayout::flow_grid(
        &boxes, padding_left, padding_top, padding_right, padding_bottom, width, max_columns,
        top_tight, min_content_height,
    );
    let mut out = Vec::with_capacity(g.x.len() * 2 + 2);
    for i in 0..g.x.len() {
        out.push(g.x[i]);
        out.push(g.y[i]);
    }
    out.push(g.used_w);
    out.push(g.used_h);
    out
}

/// v6.6.899 (batch 5): remaining UI/editor pure decisions (uiutil.rs).
pub fn ui_is_private_editor(info_present: bool, ime_options: i32, input_type: i32) -> bool {
    crate::uiutil::is_private_editor(info_present, ime_options, input_type)
}

pub fn ui_compute_split(mode: i32, screen_w_dp: i32, smallest_w_dp: i32, live_w_dp: i32) -> bool {
    crate::uiutil::compute_split(mode, screen_w_dp, smallest_w_dp, live_w_dp)
}

pub fn ui_split_gap_px(split_mode: bool, live_w_px: i32, dp70: i32, dp240: i32) -> i32 {
    crate::uiutil::split_gap_px(split_mode, live_w_px, dp70, dp240)
}

pub fn ui_auto_height_cap_dp(screen_h_dp: i32, min_kb_dp: i32) -> i32 {
    crate::uiutil::auto_height_cap_dp(screen_h_dp, min_kb_dp)
}

pub fn ui_saved_height_dp(
    has_pref: bool, pref_dp: i32, screen_h_dp: i32, smallest_w_dp: i32,
    min_kb_dp: i32, default_kb_dp: i32, cap_dp: i32,
) -> i32 {
    crate::uiutil::saved_height_dp(
        has_pref, pref_dp, screen_h_dp, smallest_w_dp, min_kb_dp, default_kb_dp, cap_dp,
    )
}

pub fn ui_glyph_text_size(
    height_dp: i32, rows: i32, scale_pct: i32, folded: bool, letter_page: bool,
    w_dp: i32, cols: i32,
) -> f32 {
    crate::uiutil::glyph_text_size(height_dp, rows, scale_pct, folded, letter_page, w_dp, cols)
}

#[allow(clippy::too_many_arguments)]
pub fn ui_label_text_size(
    len: i32, glyph: f32, folded: bool, page: i32, w_dp: i32, cols: i32,
    height_dp: i32, rows: i32,
) -> f32 {
    crate::uiutil::label_text_size(len, glyph, folded, page, w_dp, cols, height_dp, rows)
}

#[allow(clippy::too_many_arguments)]
pub fn ui_panel_restore(
    parent_w: i32, parent_h: i32, w: i32, x: i32, y: i32, h: i32,
    dp220: i32, dp16: i32, dp4: i32, dp60: i32, dp150: i32, dp620: i32,
) -> Vec<i32> {
    let (w, x, y, h) = crate::uiutil::panel_restore(
        parent_w, parent_h, w, x, y, h, dp220, dp16, dp4, dp60, dp150, dp620,
    );
    vec![w, x, y, h]
}

pub fn ui_panel_drag_x(start_left: i32, dx: i32, panel_w: i32, parent_w: i32) -> i32 {
    crate::uiutil::panel_drag_x(start_left, dx, panel_w, parent_w)
}

pub fn ui_panel_drag_y(start_top: i32, dy: i32, parent_h: i32, dp60: i32) -> i32 {
    crate::uiutil::panel_drag_y(start_top, dy, parent_h, dp60)
}

pub fn ui_panel_resize_w(start_w: i32, dx: i32, left: i32, parent_w: i32, dp220: i32) -> i32 {
    crate::uiutil::panel_resize_w(start_w, dx, left, parent_w, dp220)
}

pub fn ui_panel_resize_h(start_h: i32, dy: i32, dp180: i32, dp620: i32) -> i32 {
    crate::uiutil::panel_resize_h(start_h, dy, dp180, dp620)
}

pub fn ui_del_swipe_recognized(dx: f32, dy: f32, dp40: i32) -> bool {
    crate::uiutil::del_swipe_recognized(dx, dy, dp40)
}

/// v6.6.911: candidate highlight wrap-around + page re-anchor
/// (`WubiInputMethod.moveCandidateCursor`).
/// v6.6.912: `FollowCardMetrics.matches` — digest + geometry equality.
pub fn follow_card_matches(a_sig: i64, a_w: i32, a_h: i32, a_chips: i32,
                           sig: i64, width_cap: i32, height_cap: i32, chips: i32) -> bool {
    crate::textutil::follow_card_matches(a_sig, a_w, a_h, a_chips,
                                         sig, width_cap, height_cap, chips)
}

/// v6.6.912: `SkinSnapshot.sameAs` — 14-field immutable snapshot equality.
pub fn skin_snapshot_same(a: &[i32], b: &[i32]) -> bool {
    crate::uiutil::skin_snapshot_same(a, b)
}

pub fn ui_cand_cursor_move(highlighted: i32, group_start: i32, n: i32,
                           visible_group: i32, delta: i32) -> (i32, i32) {
    crate::uiutil::cand_cursor_move(highlighted, group_start, n, visible_group, delta)
}

/// v6.6.911: candidate whole-group paging clamp (`WubiInputMethod.pageCandidates`).
pub fn ui_cand_page_start(group_start: i32, n: i32, visible_group: i32,
                          delta: i32) -> i32 {
    crate::uiutil::cand_page_start(group_start, n, visible_group, delta)
}

pub fn ui_clock_format_time(hour24: i32, minute: i32, is_24h: bool) -> String {
    crate::uiutil::clock_format_time(hour24, minute, is_24h)
}

pub fn ui_clock_next_minute_delay(now_ms: i64) -> i64 {
    crate::uiutil::clock_next_minute_delay(now_ms)
}

pub fn ui_auto_debounce(
    edit_seq: i64, rebuilt_seq: i64, now_ms: i64, first_pending_at: i64,
    debounce_ms: i64, max_coalesce_ms: i64,
) -> bool {
    crate::uiutil::auto_debounce(
        edit_seq, rebuilt_seq, now_ms, first_pending_at, debounce_ms, max_coalesce_ms,
    )
}

pub fn ui_job_admit(pending: i32, max_pending: i32) -> bool {
    crate::uiutil::job_admit(pending, max_pending)
}

pub fn ui_clip_accept(text_len: i32, min_len: i32, max_len: i32) -> i32 {
    match crate::uiutil::clip_accept(text_len, min_len, max_len) {
        Some(v) => v,
        None => -1,
    }
}

pub fn ui_clip_evict_count(len_before: i32, capacity: i32) -> i32 {
    crate::uiutil::clip_evict_count(len_before, capacity)
}

/// `MinimalClock.onTap`: `[taps, last_tap_at, fired]` (flat, no tuples).
pub fn ui_clock_tap(taps: i32, last_tap_at: i64, up_ms: i64, hold_ms: i64,
                    max_hold_ms: i64, gap_ms: i64) -> Vec<i64> {
    let (fired, t, last) = crate::uiutil::clock_tap(
        taps, last_tap_at, up_ms, hold_ms, max_hold_ms, gap_ms,
    );
    vec![t as i64, last, if fired { 1 } else { 0 }]
}

pub fn ui_rime_code_like(s: &str) -> bool {
    crate::uiutil::rime_code_like(s)
}

pub fn ui_rime_has_non_ascii(s: &str) -> bool {
    crate::uiutil::rime_has_non_ascii(s)
}

/// v6.6.902: load `字\t带调拼音` (returns loaded char count).
pub fn zhuyin_load(raw: &str) -> usize {
    crate::zhuyin::load(raw)
}

/// v6.6.902: batch pinyin annotations for `\` guided 以形查音 candidates.
pub fn zhuyin_annotate(words: &[String]) -> Vec<String> {
    crate::zhuyin::annotate(words)
}
