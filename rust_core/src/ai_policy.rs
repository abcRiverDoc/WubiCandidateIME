//! v4.1.2 (Rust 化 P1): pure-Rust AI policy shared with the desktop engine.
//!
//! Faithful port of the Android `AiPolicy.java` rules (which themselves
//! mirror the PC `ai_complete.rs` completion prompt / whitelist / parser) and
//! of the voice-correction guardrails. Zero Android, network or filesystem
//! dependency: this module compiles and is unit-tested on the host with std
//! only, and the JNI bridge exposes it to `PolicyNative` so the Java layer is
//! a thin fallback-only wrapper.
//!
//! Java semantics kept on purpose:
//!   * `java_trim` strips only chars <= U+0020 (like `String.trim()`),
//!   * quote stripping matches `AiPolicy.isQuote`,
//!   * `context_tail` drops everything up to the last non-content char and
//!     keeps the trailing CONTEXT_MAX_CHARS chars,
//!   * `collapse_repeats` merges immediately repeated phrases of >= 3 chars,
//!   * `preserves_anchors` keeps numbers / times / percentages / ASCII terms.

pub const MAX_CANDIDATES: usize = 3;
pub const MAX_CHARS: usize = 16;
pub const CONTEXT_MAX_CHARS: usize = 24;

const REJECT_WORDS: [&str; 6] = ["错误", "应为", "输入", "作为AI", "抱歉", "解释"];

#[inline]
fn is_cjk(c: char) -> bool {
    ('\u{4e00}'..='\u{9fff}').contains(&c)
}

/// Java `String.trim()`: removes leading/trailing chars with code <= U+0020
/// only (NOT the wider Unicode whitespace that Rust's `str::trim` strips).
#[inline]
fn java_trim(s: &str) -> &str {
    s.trim_matches(|c: char| (c as u32) <= 0x20)
}

#[inline]
fn is_context_char(c: char) -> bool {
    is_cjk(c) || c.is_alphanumeric()
}

#[inline]
fn is_kept_punct(c: char) -> bool {
    matches!(c, '，' | '。' | '！' | '？' | '、' | '；')
}

#[inline]
fn is_quote(c: char) -> bool {
    matches!(
        c,
        '"' | '\'' | '“' | '”' | '《' | '》' | '「' | '」'
    )
}

/// True when text contains punctuation/whitespace/symbols (a round boundary).
pub fn has_symbol_boundary(text: &str) -> bool {
    text.chars().any(|c| !is_context_char(c))
}

/// Current-round context tail. Everything up to and including the last
/// punctuation/symbol/whitespace is dropped; only the last
/// [`CONTEXT_MAX_CHARS`] content characters (CJK / letters / digits) are kept.
pub fn context_tail(text: &str) -> String {
    let chars: Vec<char> = text.chars().collect();
    if chars.is_empty() {
        return String::new();
    }
    let mut boundary: Option<usize> = None;
    for (i, &c) in chars.iter().enumerate() {
        if !is_context_char(c) {
            boundary = Some(i + 1);
        }
    }
    let mut start = boundary.unwrap_or(0);
    if start > chars.len() {
        start = chars.len();
    }
    let slice = &chars[start..];
    let tail = if slice.len() > CONTEXT_MAX_CHARS {
        &slice[slice.len() - CONTEXT_MAX_CHARS..]
    } else {
        slice
    };
    let s: String = tail.iter().collect();
    java_trim(&s).to_string()
}

/// Completion prompt with the current round's already-committed context
/// ("前文"). Empty context keeps the original two-line prompt unchanged.
pub fn user_prompt(preedit: &str, first_candidate: &str, context: &str) -> String {
    let ctx = context_tail(context);
    let mut sb = String::new();
    if !ctx.is_empty() {
        sb.push_str("前文：");
        sb.push_str(&ctx);
        sb.push('\n');
    }
    sb.push_str("用户输入编码：");
    sb.push_str(preedit);
    sb.push_str("\n当前候选：");
    sb.push_str(first_candidate);
    sb.push_str("\n请续写自然中文（给出3条不同续写）：");
    sb
}

/// Stable context key used for caching / single-flight / highlight safety.
pub fn signature(preedit: &str, first_candidate: &str, context: &str) -> String {
    let ctx = context_tail(context);
    let base = format!("{}|{}", preedit, first_candidate);
    if ctx.is_empty() {
        base
    } else {
        format!("{}|{}", ctx, base)
    }
}

// ---------------------------------------------------------------------------
// v6.6.893: context-enriched completion policy.
// Borrowed from TinyRime / chinese-ime-lm / rime-llm-rerank / LeanType:
//   * pass time/date, scene and Top-K candidates as *constraints*, not as new
//     generative text, so the model stays consistent with the user's context;
//   * include those signals in the cache signature so a stale result from a
//     different day / hour / input field is never reused;
//   * reject hallucinated dates/weekdays and echoes of any Top-K candidate
//     during parsing (stable "rather abstain than corrupt" policy).
// All existing 3-arg functions stay byte-identical for golden vectors.
// ---------------------------------------------------------------------------

/// Android `EditorInfo` bit masks / constants used to classify the input field.
pub const TYPE_MASK_CLASS: i32 = 0x000F;
pub const TYPE_MASK_VARIATION: i32 = 0x0FF0;
pub const TYPE_TEXT_FLAG_NO_SUGGESTIONS: i32 = 0x00080000;
pub const TYPE_CLASS_TEXT: i32 = 1;
pub const TYPE_CLASS_NUMBER: i32 = 2;
pub const TYPE_CLASS_PHONE: i32 = 3;
pub const TYPE_CLASS_DATETIME: i32 = 4;

/// Stable scene label for a raw `EditorInfo.inputType`. Never reads Android.
pub fn scene_label(input_type: i32) -> &'static str {
    let cls = input_type & TYPE_MASK_CLASS;
    let var = input_type & TYPE_MASK_VARIATION;
    match cls {
        TYPE_CLASS_NUMBER => "数字框",
        TYPE_CLASS_PHONE => "电话框",
        TYPE_CLASS_DATETIME => "日期时间框",
        TYPE_CLASS_TEXT => {
            if var == 0x80 || var == 0x90 || var == 0xE0 {
                "密码框"
            } else if var == 0xD0 || var == 0x20 {
                "邮箱框"
            } else if var == 0xC0 || var == 0x10 {
                "网址框"
            } else if var == 0x40 {
                "搜索框"
            } else if (input_type & TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0 {
                "无联想输入框"
            } else {
                "普通文本"
            }
        }
        _ => "普通文本",
    }
}

/// Scene-specific instruction appended to the prompt (short enough to fit the
/// 2B local model's context without pushing out the user's actual text).
pub fn scene_instruction(scene: &str) -> &'static str {
    match scene {
        "搜索框" => "搜索框：优先简短关键词或短语，不要寒暄和完整句。",
        "邮箱框" | "网址框" => "地址框：不要续写中文整句。",
        "数字框" | "电话框" | "日期时间框" => "数字/时间框：只给数字或时间格式，不要中文整句。",
        "无联想输入框" => "该输入框不希望联想：只给最简短的续写。",
        _ => "",
    }
}

/// True when the user's text or preedit refers to dates, weekdays, times or
/// schedule words — only then is the current date/time injected verbatim.
pub fn is_time_sensitive(text: &str) -> bool {
    const KEYS: [&str; 24] = [
        "今天", "明天", "后天", "昨天", "前天", "本周", "下周", "上周",
        "星期", "周", "上午", "下午", "晚上", "中午", "凌晨", "几点",
        "时间", "日期", "生日", "节日", "放假", "会议", "提醒", "约",
    ];
    if KEYS.iter().any(|k| text.contains(k)) {
        return true;
    }
    // Bare dates like 12月26日, 2026-12-26 or 12/26 also ask for
    // chronological awareness.
    let chars: Vec<char> = text.chars().collect();
    for i in 0..chars.len() {
        if !chars[i].is_ascii_digit() {
            continue;
        }
        let mut j = i;
        while j < chars.len() && chars[j].is_ascii_digit() {
            j += 1;
        }
        let n = j - i;
        if j >= chars.len() {
            break;
        }
        if chars[j] == '月' && (n == 1 || n == 2) {
            return true;
        }
        if (chars[j] == '-' || chars[j] == '/')
            && (n == 4 || n == 1 || n == 2)
            && j + 1 < chars.len()
            && chars[j + 1].is_ascii_digit()
        {
            return true;
        }
    }
    false
}

/// Coarse time-of-day bucket (stable across minutes so the cache does not
/// thrash on every keystroke).
pub fn time_bucket(hour: i32) -> &'static str {
    let h = ((hour % 24) + 24) % 24;
    if h < 6 {
        "凌晨"
    } else if h < 12 {
        "上午"
    } else if h < 14 {
        "中午"
    } else if h < 18 {
        "下午"
    } else {
        "晚上"
    }
}

/// Context-enriched prompt. Empty `meta` keeps the exact legacy prompt.
/// Order: time/scene constraints -> Top-K candidate disambiguation -> 前文
/// -> 编码/当前候选 -> 续写要求. `date`, `weekday`, `hour` are supplied by
/// the caller (Java `Calendar`), so this module stays pure and deterministic.
pub fn user_prompt_rich(
    preedit: &str,
    first_candidate: &str,
    context: &str,
    top_candidates: &str,
    date: &str,
    weekday: &str,
    hour: i32,
    scene: &str,
) -> String {
    let ctx = context_tail(context);
    let mut sb = String::new();
    let time_relevant = is_time_sensitive(preedit)
        || is_time_sensitive(first_candidate)
        || is_time_sensitive(&ctx)
        || ctx.is_empty();
    if !date.is_empty() && time_relevant {
        sb.push_str("当前日期：");
        sb.push_str(date);
        if !weekday.is_empty() {
            sb.push(' ');
            sb.push_str(weekday);
        }
        sb.push_str("，时段：");
        sb.push_str(time_bucket(hour));
        sb.push('\n');
    }
    let instr = scene_instruction(scene);
    if !instr.is_empty() {
        sb.push_str("场景：");
        sb.push_str(scene);
        sb.push('。');
        sb.push_str(instr);
        sb.push('\n');
    }
    // Top-K candidates tell the model which words the user is choosing between
    // (wubi often has homophones); only list alternatives, capped at 3.
    let mut alts: Vec<&str> = Vec::new();
    for t in top_candidates.split('\u{001f}') {
        let t = java_trim(t);
        if t.is_empty() || t == first_candidate || alts.contains(&t) {
            continue;
        }
        alts.push(t);
        if alts.len() >= 3 {
            break;
        }
    }
    if !alts.is_empty() {
        sb.push_str("其他候选：");
        sb.push_str(&alts.join("、"));
        sb.push('\n');
    }
    if !ctx.is_empty() {
        sb.push_str("前文：");
        sb.push_str(&ctx);
        sb.push('\n');
    }
    sb.push_str("用户输入编码：");
    sb.push_str(preedit);
    sb.push_str("\n当前候选：");
    sb.push_str(first_candidate);
    sb.push_str("\n请续写自然中文（给出3条不同续写）：");
    sb
}

/// Cache signature that also carries the context envelope (day / hour bucket /
/// scene / Top-K). `meta_key` is passed verbatim by the Java caller so the
/// Rust policy stays free of Android and clock dependencies.
pub fn signature_rich(
    preedit: &str,
    first_candidate: &str,
    context: &str,
    meta_key: &str,
) -> String {
    let base = signature(preedit, first_candidate, context);
    if meta_key.is_empty() {
        base
    } else {
        format!("{}|{}", base, meta_key)
    }
}

/// Detect an explicit full date ("YYYY年M月D日", "YYYY-MM-DD", "YYYY/MM/DD")
/// that differs from today's `date` and was not already mentioned in 前文.
fn parse_date_token(token: &str) -> Option<(u32, u32, u32)> {
    let parts: Vec<&str>;
    if token.contains('年') && token.contains('月') {
        parts = token.split(|c| c == '年' || c == '月' || c == '日').collect();
    } else if token.contains('-') || token.contains('/') {
        let sep = if token.contains('-') { '-' } else { '/' };
        parts = token.split(sep).collect();
    } else {
        return None;
    }
    if parts.len() < 3 {
        return None;
    }
    let y = parts[0].parse::<u32>().ok()?;
    let m = parts[1].parse::<u32>().ok()?;
    let d = parts[2].chars().take_while(|c| c.is_ascii_digit()).collect::<String>().parse::<u32>().ok()?;
    if y >= 1900 && y <= 2100 && (1..=12).contains(&m) && (1..=31).contains(&d) {
        Some((y, m, d))
    } else {
        None
    }
}

fn has_foreign_date(text: &str, date: &str, context: &str) -> bool {
    let today = match parse_date_token(date) {
        Some(k) => k,
        None => return false,
    };
    let chars: Vec<char> = text.chars().collect();
    for i in 0..chars.len().saturating_sub(9) {
        if !chars[i..i + 4].iter().all(|c| c.is_ascii_digit()) {
            continue;
        }
        let sep = chars.get(i + 4).copied().unwrap_or(' ');
        let token;
        if sep == '年' {
            let tail: String = chars[i + 4..]
                .iter()
                .copied()
                .take_while(|&c| c.is_ascii_digit() || c == '年' || c == '月' || c == '日')
                .collect();
            token = format!("{}{}", chars[i..i + 4].iter().collect::<String>(), tail);
        } else if sep == '-' || sep == '/' {
            let tail: String = chars[i + 4..].iter().copied().take(6).collect();
            if tail.chars().nth(2) != Some(sep) {
                continue;
            }
            token = format!("{}{}", chars[i..i + 4].iter().collect::<String>(), tail);
        } else {
            continue;
        }
        let key = match parse_date_token(&token) {
            Some(k) => k,
            None => continue,
        };
        let in_ctx = context.contains(&token)
            || context
                .split(|c: char| !(c.is_ascii_digit() || c == '-' || c == '/' || c == '年' || c == '月' || c == '日'))
                .filter_map(parse_date_token)
                .any(|c| c == key);
        if key != today && !in_ctx {
            return true;
        }
    }
    false
}

fn contains_foreign_weekday(text: &str, weekday: &str, context: &str) -> bool {
    if weekday.is_empty() {
        return false;
    }
    for c in ['一', '二', '三', '四', '五', '六', '日', '天'] {
        let label = format!("星期{}", c);
        let short = format!("周{}", c);
        let canonical = if c == '天' { "星期日" } else { label.as_str() };
        for token in [label.as_str(), short.as_str()] {
            if text.contains(token)
                && !weekday.contains(canonical)
                && !context.contains(token)
            {
                return true;
            }
        }
    }
    false
}

/// Context-aware parse on top of `parse_completions`: additionally drops
/// echoes of any Top-K candidate and hallucinated weekdays / explicit dates
/// that contradict the supplied date or were never mentioned in 前文.
pub fn parse_completions_rich(
    raw: &str,
    context: &str,
    first_candidate: &str,
    top_candidates: &str,
    date: &str,
    weekday: &str,
) -> Vec<String> {
    if top_candidates.is_empty() && date.is_empty() {
        return parse_completions(raw, context, first_candidate);
    }
    // Filter BEFORE the final cap so a bad first line never crowds out a good
    // 4th line (TinyRime's "abstain rather than corrupt" stability rule).
    let base = parse_completions_inner(raw, context, first_candidate,
                                       MAX_CANDIDATES * 3);
    let ctx = context_tail(context);
    let mut out: Vec<String> = Vec::new();
    for line in base {
        if !top_candidates.is_empty() {
            let echo = top_candidates
                .split('\u{001f}')
                .any(|t| !java_trim(t).is_empty() && line == java_trim(t));
            if echo {
                continue;
            }
        }
        if contains_foreign_weekday(&line, weekday, &ctx) {
            continue;
        }
        if !date.is_empty() && has_foreign_date(&line, date, &ctx) {
            continue;
        }
        if !out.contains(&line) {
            out.push(line);
        }
        if out.len() >= MAX_CANDIDATES {
            break;
        }
    }
    out
}

pub fn voice_user_prompt(text: &str) -> String {
    format!("识别结果：{}\n请输出修正后的文本：", text)
}

/// Whitelist filter; returns None when the line looks like teacher talk or noise.
pub fn sanitize(raw: &str) -> Option<String> {
    let mut s: String = java_trim(raw)
        .chars()
        .filter(|&c| c != '\r' && c != '\n')
        .collect();
    for bad in REJECT_WORDS {
        if s.contains(bad) {
            return None;
        }
    }
    // strip matching outer quotes (possibly several layers)
    loop {
        let mut changed = false;
        if let Some(first) = s.chars().next() {
            if is_quote(first) {
                let n = first.len_utf8();
                s = s[n..].to_string();
                changed = true;
            }
        }
        if let Some(last) = s.chars().last() {
            if is_quote(last) {
                let n = s.len() - last.len_utf8();
                s.truncate(n);
                changed = true;
            }
        }
        if !changed || s.is_empty() {
            break;
        }
    }
    let mut out = String::new();
    let mut cjk = 0usize;
    let mut chars = 0usize;
    for c in s.chars() {
        if !(c.is_alphanumeric() || is_kept_punct(c)) {
            continue;
        }
        if is_cjk(c) {
            cjk += 1;
        }
        out.push(c);
        chars += 1;
        if chars >= MAX_CHARS {
            break;
        }
    }
    if out.is_empty() || cjk < 2 {
        None
    } else {
        Some(out)
    }
}

/// Removes text the model echoed from the already-committed round context.
/// The completion is committed as the whole candidate for this input, so it
/// may start with the current candidate (not on screen yet) but must not
/// repeat 前文. Returns None when nothing new remains.
pub fn dedupe_completion(
    text: &str,
    context: &str,
    first_candidate: &str,
) -> Option<String> {
    let trimmed = java_trim(text);
    if trimmed.is_empty() {
        return None;
    }
    let ctx = context_tail(context);
    let mut t: Vec<char> = trimmed.chars().collect();
    let ctx_chars: Vec<char> = ctx.chars().collect();
    if !ctx_chars.is_empty() {
        if t == ctx_chars {
            return None;
        }
        if t.len() > ctx_chars.len() && t.starts_with(&ctx_chars) {
            // Model echoed the whole previous text: keep only the new part.
            let rest: String = t[ctx_chars.len()..].iter().collect();
            t = java_trim(&rest).chars().collect();
        } else {
            // Model repeated the tail of the previous text (>= 2 chars);
            // single-char overlaps are kept so words like 国家队 after 中国
            // are never chopped.
            let max = ctx_chars.len().min(t.len());
            for n in (2..=max).rev() {
                if ctx_chars.ends_with(&t[..n]) {
                    let rest: String = t[n..].iter().collect();
                    t = java_trim(&rest).chars().collect();
                    break;
                }
            }
        }
    }
    if t.is_empty() {
        return None;
    }
    let out: String = t.iter().collect();
    if out == first_candidate {
        return None;
    }
    Some(out)
}

/// Collapse an immediately repeated phrase of 3+ chars, e.g.
/// 明天上午明天上午放假吧 -> 明天上午放假吧. Short reduplications / ABAB forms
/// (谢谢, 研究研究) stay untouched because the minimum phrase is 3 chars.
pub fn collapse_repeats(text: &str) -> String {
    let mut chars: Vec<char> = text.chars().collect();
    if chars.len() < 6 {
        return text.to_string();
    }
    let mut guard = 0usize;
    let mut changed = true;
    while changed && guard < 8 {
        guard += 1;
        changed = false;
        let n = chars.len();
        'outer: for len in (3..=(n / 2)).rev() {
            if n < 2 * len {
                continue;
            }
            for i in 0..=(n - 2 * len) {
                if chars[i..i + len] == chars[i + len..i + 2 * len] {
                    chars.drain(i + len..i + 2 * len);
                    changed = true;
                    break 'outer;
                }
            }
        }
    }
    chars.into_iter().collect()
}

/// Parses up to 3 distinct valid lines (supports `1. ` / `- ` prefixes),
/// dropping candidates that repeat the already-committed 前文 or equal the
/// current candidate.
pub fn parse_completions(raw: &str, context: &str, first_candidate: &str) -> Vec<String> {
    parse_completions_inner(raw, context, first_candidate, MAX_CANDIDATES)
}

fn parse_completions_inner(
    raw: &str,
    context: &str,
    first_candidate: &str,
    limit: usize,
) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let ctx = context_tail(context);
    let ctx_len = ctx.chars().count();
    let first = first_candidate;
    for line in raw.split('\n') {
        let mut l: &str = java_trim(line);
        if l.is_empty() {
            continue;
        }
        let bytes = l.as_bytes();
        let mut digits_end = 0usize;
        while digits_end < bytes.len() && bytes[digits_end].is_ascii_digit() {
            digits_end += 1;
        }
        if digits_end > 0 && digits_end < bytes.len() {
            let rest = &l[digits_end..];
            let sep = rest.chars().next().unwrap();
            if matches!(sep, '.' | '、' | ')' | '）' | ':' | '：') {
                l = java_trim(&rest[sep.len_utf8()..]);
            }
        } else if l.starts_with("- ") || l.starts_with("• ") {
            l = java_trim(&l[2..]);
        }
        if let Some(text) = sanitize(l) {
            if let Some(text) = dedupe_completion(&text, &ctx, first) {
                // Anything still embedding the whole previous round text is a
                // stutter; drop it rather than committing a duplicate.
                if ctx_len >= 2 && text.contains(ctx.as_str()) {
                    continue;
                }
                if !out.iter().any(|t| t == &text) {
                    out.push(text);
                }
                if out.len() >= limit {
                    break;
                }
            }
        }
    }
    out
}

/// Find the ASCII anchor tokens of `[A-Za-z0-9]+(?:[.:/\-+%][A-Za-z0-9]+)*`
/// without a regex dependency (byte scan is safe: anchors are pure ASCII and
/// never start/end inside a multi-byte UTF-8 sequence).
fn anchor_tokens(s: &str) -> Vec<&str> {
    let b = s.as_bytes();
    let mut out = Vec::new();
    let mut i = 0usize;
    while i < b.len() {
        if b[i].is_ascii_alphanumeric() {
            let start = i;
            while i < b.len() && b[i].is_ascii_alphanumeric() {
                i += 1;
            }
            loop {
                if i + 1 < b.len()
                    && matches!(b[i], b'.' | b':' | b'/' | b'-' | b'+' | b'%')
                    && b[i + 1].is_ascii_alphanumeric()
                {
                    i += 1;
                    while i < b.len() && b[i].is_ascii_alphanumeric() {
                        i += 1;
                    }
                } else {
                    break;
                }
            }
            out.push(&s[start..i]);
        } else {
            i += 1;
        }
    }
    out
}

/// Numbers, times, amounts and ASCII terms found in the raw recognition text
/// must survive the correction (Latin compared without case). Returns false
/// when any anchor is missing so the caller can fall back to the raw ASR text
/// instead of losing a time or amount.
pub fn preserves_anchors(original: &str, corrected: &str) -> bool {
    if original.is_empty() {
        return true;
    }
    let lower = corrected.to_lowercase();
    for t in anchor_tokens(original) {
        let tb = t.as_bytes();
        if tb.len() == 1 && tb[0].is_ascii_alphabetic() {
            continue;
        }
        if !corrected.contains(t) && !lower.contains(t.to_ascii_lowercase().as_str()) {
            return false;
        }
    }
    true
}

/// Cleans a voice-correction reply. Returns None when the reply looks like an
/// explanation, is empty, or is implausibly longer than the raw ASR text
/// (so callers can fall back to the original recognition text).
pub fn sanitize_voice_correction(raw: &str, original: &str) -> Option<String> {
    let mut s: String = match raw.rfind("</think>") {
        Some(pos) => raw[pos + "</think>".len()..].to_string(),
        None => raw.to_string(),
    };
    s = s.replace("<think>", "").replace("</think>", "");
    s = java_trim(&s).to_string();
    if s.is_empty() {
        return None;
    }
    let mut lines = String::new();
    for line in s.split('\n') {
        let mut l: String = java_trim(line).to_string();
        if l.is_empty() {
            continue;
        }
        if l.starts_with("修正后") || l.starts_with("修正：") || l.starts_with("修正:") {
            let idx = l.find('：').or_else(|| l.find(':'));
            if let Some(idx) = idx {
                let skip = l[idx..].chars().next().map(|c| c.len_utf8()).unwrap_or(0);
                l = java_trim(&l[idx + skip..]).to_string();
            }
        }
        if l.is_empty() {
            continue;
        }
        if !lines.is_empty() {
            lines.push(' ');
        }
        lines.push_str(&l);
    }
    s = java_trim(&lines).to_string();
    if s.is_empty() {
        return None;
    }
    let lower = s.to_lowercase();
    if lower.contains("作为ai")
        || s.contains("抱歉")
        || s.contains("无法修正")
        || s.contains("识别结果：")
        || s.contains("请输出修正")
    {
        return None;
    }
    // strip outer quotes / backticks (possibly several layers)
    loop {
        let mut changed = false;
        if let Some(first) = s.chars().next() {
            if is_quote(first) || first == '`' {
                let n = first.len_utf8();
                s = java_trim(&s[n..]).to_string();
                changed = true;
            }
        }
        if let Some(last) = s.chars().last() {
            if is_quote(last) || last == '`' {
                let n = s.len() - last.len_utf8();
                s = java_trim(&s[..n]).to_string();
                changed = true;
            }
        }
        if !changed || s.is_empty() {
            break;
        }
    }
    let s_len = s.encode_utf16().count();
    if s.is_empty() || s_len > 200 {
        return None;
    }
    let orig_len = original.encode_utf16().count();
    if orig_len > 0 && s_len > orig_len * 2 + 12 && s_len > 60 {
        return None;
    }
    // collapse adjacent repeated phrases (e.g. 明天上午明天上午) that ASR or
    // the small model leaves behind.
    s = collapse_repeats(&s);
    // never lose numbers / times / ASCII terms from the raw ASR text;
    // otherwise fall back.
    if !preserves_anchors(original, &s) {
        return None;
    }
    let has_content = s.chars().any(|c| c.is_alphanumeric() || is_cjk(c));
    if has_content {
        Some(s)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn eq(got: Option<String>, want: Option<&str>, label: &str) {
        assert_eq!(got.as_deref(), want, "{}", label);
    }

    #[test]
    fn parse_completions_basic() {
        let v = parse_completions(
            "1. 明天见\n2. 明天再说吧\n- 明天见\n3. 后天见\n4. 多余的一条",
            "",
            "",
        );
        assert_eq!(v, vec!["明天见", "明天再说吧", "后天见"]);
        assert!(parse_completions("", "", "").is_empty());
        assert!(parse_completions("这是错误的输入，应为测试", "", "").is_empty());
        assert_eq!(parse_completions("1. ok\n2. hi\n3. 好的", "", ""), vec!["好的"]);
    }

    #[test]
    fn sanitize_vectors() {
        eq(sanitize("“明天见”"), Some("明天见"), "quotes stripped");
        eq(
            sanitize("提扫额是错误的输入，应为调整色温"),
            None,
            "teacher finding rejected",
        );
        eq(
            sanitize("这个问题我还得再确认一下"),
            Some("这个问题我还得再确认一下"),
            "plain Chinese kept",
        );
        // ascii/space whitelist: spaces dropped, alnum + CJK kept (cjk>=2 gate)
        eq(sanitize("hello world, 你好"), Some("helloworld你好"), "ascii whitelist");
        eq(sanitize("   "), None, "blank rejected");
        eq(sanitize("一"), None, "single CJK rejected");
    }

    #[test]
    fn prompt_and_signature_vectors() {
        assert_eq!(signature("trjg", "我是", ""), "trjg|我是");
        assert_eq!(
            user_prompt("trjg", "我是", ""),
            "用户输入编码：trjg\n当前候选：我是\n请续写自然中文（给出3条不同续写）："
        );
        assert_eq!(
            user_prompt("trjg", "我是", "我们中国"),
            "前文：我们中国\n用户输入编码：trjg\n当前候选：我是\n请续写自然中文（给出3条不同续写）："
        );
        assert_eq!(
            user_prompt("trjg", "我是", "我们中国，"),
            "用户输入编码：trjg\n当前候选：我是\n请续写自然中文（给出3条不同续写）："
        );
        assert_eq!(signature("trjg", "我是", "我们中国"), "我们中国|trjg|我是");
        assert_eq!(signature("trjg", "我是", "我们中国，"), "trjg|我是");
    }

    #[test]
    fn context_vectors() {
        assert_eq!(context_tail("我们中国"), "我们中国");
        assert_eq!(context_tail("我们中国，人民"), "人民");
        assert_eq!(context_tail("我们中国。"), "");
        assert_eq!(context_tail("，你好 世界"), "世界");
        assert_eq!(context_tail("line1\nline2"), "line2");
        assert_eq!(context_tail(""), "");
        let long: String = std::iter::repeat('字').take(40).collect();
        assert_eq!(context_tail(&long).chars().count(), CONTEXT_MAX_CHARS);
        assert!(!has_symbol_boundary("你好"));
        assert!(!has_symbol_boundary("abc123"));
        assert!(has_symbol_boundary("你好，"));
        assert!(has_symbol_boundary(","));
        assert!(has_symbol_boundary(" "));
        assert!(has_symbol_boundary("a\nb"));
    }

    #[test]
    fn dedupe_vectors() {
        eq(
            dedupe_completion("我们中国我是中国人", "我们中国", "我是"),
            Some("我是中国人"),
            "strips echoed full context",
        );
        eq(
            dedupe_completion("我们中国人", "我们中国", "我是"),
            Some("人"),
            "strips echoed context prefix",
        );
        eq(
            dedupe_completion("中国万岁", "我们中国", "人民"),
            Some("万岁"),
            "strips overlapped context tail",
        );
        eq(
            dedupe_completion("我们中国", "我们中国", "我是"),
            None,
            "pure context repeat dropped",
        );
        eq(
            dedupe_completion("我是", "我们中国", "我是"),
            None,
            "same as current candidate dropped",
        );
        eq(
            dedupe_completion("国家队很强", "我们中国", "国家队"),
            Some("国家队很强"),
            "single-char overlap is not stripped",
        );
        eq(
            dedupe_completion("我是中国人", "我们中国", "我是"),
            Some("我是中国人"),
            "normal completion untouched",
        );
        let dedup = parse_completions(
            "我们中国我是中国人\n我是中国人\n我说我们中国好",
            "我们中国",
            "我是",
        );
        assert_eq!(dedup, vec!["我是中国人"]);
        assert_eq!(
            parse_completions("我是中国\n我是中华\n我是家园", "我们中国", "我是").len(),
            3
        );
        assert_eq!(
            parse_completions("我是中国", "我们中国，", "我是").len(),
            1
        );
        assert_eq!(
            parse_completions("我是中国\n我们中国", "我们中国", "我是").len(),
            1
        );
    }

    #[test]
    fn collapse_repeats_vectors() {
        assert_eq!(collapse_repeats("研究研究"), "研究研究");
        assert_eq!(collapse_repeats("谢谢"), "谢谢");
        assert_eq!(collapse_repeats("明天上午明天上午放假吧"), "明天上午放假吧");
        assert_eq!(
            collapse_repeats("明天上午明天上午明天上午放假吧"),
            "明天上午放假吧"
        );
    }

    #[test]
    fn rich_context_vectors() {
        assert_eq!(scene_label(1), "普通文本");
        assert_eq!(scene_label(1 | 0x40), "搜索框");
        assert_eq!(scene_label(1 | 0x20), "邮箱框");
        assert_eq!(scene_label(2), "数字框");
        assert_eq!(scene_label(4), "日期时间框");
        assert_eq!(scene_label(1 | 0x80), "密码框");
        assert_eq!(time_bucket(3), "凌晨");
        assert_eq!(time_bucket(9), "上午");
        assert_eq!(time_bucket(13), "中午");
        assert_eq!(time_bucket(16), "下午");
        assert_eq!(time_bucket(21), "晚上");
        assert!(is_time_sensitive("明天下午"));
        assert!(is_time_sensitive("12月26日"));
        assert!(!is_time_sensitive("我们中国"));
        let p = user_prompt_rich("trjg", "我是", "明天", "我是\u{001f}我是谁",
                                 "2026-12-26", "星期六", 9, "普通文本");
        assert!(p.contains("当前日期：2026-12-26 星期六，时段：上午"));
        assert!(p.contains("其他候选：我是谁"));
        assert!(p.contains("前文：明天"));
        assert!(p.contains("当前候选：我是"));
        let p2 = user_prompt_rich("trjg", "我是", "我们中国", "",
                                  "2026-12-26", "星期六", 9, "搜索框");
        assert!(p2.contains("场景：搜索框"));
        assert!(!p2.contains("当前日期")); // not time-sensitive
        assert_eq!(signature_rich("trjg", "我是", "", ""), "trjg|我是");
        assert_eq!(signature_rich("trjg", "我是", "", "2026-12-26|上午|搜索框"),
                   "trjg|我是|2026-12-26|上午|搜索框");
    }

    #[test]
    fn rich_parse_rejects_echo_and_hallucinated_date() {
        let raw = "我是谁\n我是明天星期天去\n我是2027年1月1日放假\n我是今天下午开会";
        let got = parse_completions_rich(raw, "我们中国", "我是",
                                         "我是\u{001f}我是谁",
                                         "2026-12-26", "星期六");
        assert!(got.contains(&"我是今天下午开会".to_string()), "{:?}", got);
        assert!(!got.contains(&"我是谁".to_string())); // Top-K echo
        assert!(!got.iter().any(|s| s.contains("星期天"))); // weekday mismatch
        assert!(!got.iter().any(|s| s.contains("2027年1月1日"))); // foreign date
        // Same-day Chinese date format is accepted.
        let ok = parse_completions_rich("我是2026年12月26日放假", "", "我是",
                                        "", "2026-12-26", "星期六");
        assert_eq!(ok, vec!["我是2026年12月26日放假"]);
    }

    #[test]
    fn anchor_vectors() {
        assert!(preserves_anchors("明天8:30开会", "明天8:30开会，请准时"));
        assert!(!preserves_anchors("明天8:30开会", "明天8点30分开会"));
        assert!(preserves_anchors("打开WiFi连上5G", "打开WiFi连上5G，速度很快"));
        assert!(!preserves_anchors("打开WiFi连上5G", "打开无线网"));
        assert!(preserves_anchors("用3.5%的浓度", "用3.5%的浓度就行"));
        assert!(!preserves_anchors("用3.5%的浓度", "用百分之三点五的浓度"));
        assert!(preserves_anchors("明天上午放假", "明天上午放假吧"));
        assert!(preserves_anchors("", "任意"));
        // case-insensitive ASCII anchor compare
        assert!(preserves_anchors("打开WiFi", "打开wifi，速度很快"));
        // Regex semantics: `+`/`%` only extend an anchor when followed by
        // alnum, so "C++" yields the single-letter anchor "C" (skipped) and
        // "100%" yields the anchor "100".
        assert!(preserves_anchors("用C++和100%", "用C和100%，很好"));
        assert!(!preserves_anchors("版本v1.2.3发布", "版本v1发布"));
        assert!(preserves_anchors("版本v1.2.3发布", "版本v1.2.3已发布"));
    }

    #[test]
    fn voice_sanitize_vectors() {
        assert_eq!(
            voice_user_prompt("今天天汽不错"),
            "识别结果：今天天汽不错\n请输出修正后的文本："
        );
        eq(
            sanitize_voice_correction("</think>\n\n今天天气不错。", "今天天汽不错"),
            Some("今天天气不错。"),
            "think block stripped",
        );
        eq(
            sanitize_voice_correction("“今天天气不错。”", "今天天汽不错"),
            Some("今天天气不错。"),
            "quotes stripped",
        );
        eq(
            sanitize_voice_correction("修正后：今天天气不错。", "今天天汽不错"),
            Some("今天天气不错。"),
            "prefix stripped",
        );
        eq(
            sanitize_voice_correction(
                "修正后的文本：今天天气不错，我们去公园吧。",
                "今天天汽不错我们去公园吧",
            ),
            Some("今天天气不错，我们去公园吧。"),
            "normal correction kept",
        );
        eq(
            sanitize_voice_correction("修正后：我们明天见。\n", "我们明天见"),
            Some("我们明天见。"),
            "trailing newline handled",
        );
        eq(
            sanitize_voice_correction("抱歉，我无法修正这段文本", "今天天汽不错"),
            None,
            "apology rejected",
        );
        eq(
            sanitize_voice_correction("识别结果：今天天汽不错\n请输出修正后的文本：", "今天天汽不错"),
            None,
            "prompt echo rejected",
        );
        eq(sanitize_voice_correction("   ", "今天天汽不错"), None, "empty rejected");
        eq(sanitize_voice_correction("……，。", "今天天汽不错"), None, "punct only rejected");
        let long: String = std::iter::repeat('字').take(220).collect();
        eq(sanitize_voice_correction(&long, "你好"), None, ">200 chars rejected");
        let bloated: String = std::iter::repeat('好').take(80).collect();
        eq(sanitize_voice_correction(&bloated, "你好"), None, "bloated rejected");
        eq(
            sanitize_voice_correction("明天上午明天上午放假吧", "明天上午放假吧"),
            Some("明天上午放假吧"),
            "adjacent repeat collapsed",
        );
        eq(
            sanitize_voice_correction("明天8点30分开会", "明天8:30开会"),
            None,
            "falls back when time anchor lost",
        );
    }
}
