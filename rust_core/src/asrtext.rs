//! v6.6.666: `OfflineVoice.normalizeAsrText` moved to Rust (Rust-only).
//!
//! The offline ASR model's HomophoneReplacer separates ASCII letters with a
//! space when it converts Chinese runs to pinyin, turning "香港wtt总决赛" into
//! "香港 w t t 总决赛". This drops only those artificial spaces: between
//! single ASCII-letter tokens and at CJK/ASCII-letter boundaries; real spaces
//! inside multi-letter English phrases are kept. The result is Java
//! `String.trim()`-trimmed (chars <= U+0020 at both ends).
//!
//! Ported over UTF-16 units (Java charAt semantics) so surrogates and every
//! boundary case stay bit-identical to the original Java code.

#[inline]
fn is_ascii_letter(c: u16) -> bool {
    (b'a' as u16..=b'z' as u16).contains(&c) || (b'A' as u16..=b'Z' as u16).contains(&c)
}

#[inline]
fn is_cjk(c: u16) -> bool {
    (0x4e00..=0x9fff).contains(&c)
}

/// Java `singleLetterBefore(StringBuilder s)`: last char is an ASCII letter
/// and the char before it is either not a letter or a space.
fn single_letter_before(s: &[u16]) -> bool {
    let n = s.len();
    if n < 2 || !is_ascii_letter(s[n - 1]) {
        return false;
    }
    if !is_ascii_letter(s[n - 2]) {
        return true;
    }
    s[n - 2] == b' ' as u16
}

/// Java `singleLetterAfter(String text, int start)`: the char at `start` is an
/// ASCII letter and the next char (if any) is not another ASCII letter.
fn single_letter_after(text: &[u16], start: usize) -> bool {
    if start >= text.len() || !is_ascii_letter(text[start]) {
        return false;
    }
    start + 1 >= text.len()
        || text[start + 1] == b' ' as u16
        || !is_ascii_letter(text[start + 1])
}

/// `OfflineVoice.normalizeAsrText`: clean artificial spaces from ASR output.
pub fn normalize_asr_text(text: &str) -> String {
    let units: Vec<u16> = text.encode_utf16().collect();
    if units.is_empty() {
        return String::new();
    }
    let mut out: Vec<u16> = Vec::with_capacity(units.len() + 8);
    for i in 0..units.len() {
        let c = units[i];
        if c != b' ' as u16 || out.is_empty() || i + 1 >= units.len() {
            out.push(c);
            continue;
        }
        let prev = out[out.len() - 1];
        let next = units[i + 1];
        let letter_before = is_ascii_letter(prev);
        let letter_after = is_ascii_letter(next);
        if letter_before
            && letter_after
            && (single_letter_before(&out) || single_letter_after(&units, i + 1))
        {
            continue;
        }
        if letter_before && is_cjk(next) {
            continue;
        }
        if is_cjk(prev) && letter_after {
            continue;
        }
        out.push(c);
    }
    // Java String.trim(): strip leading/trailing chars <= U+0020.
    let mut start = 0usize;
    let mut end = out.len();
    while start < end && out[start] <= 0x20 {
        start += 1;
    }
    while end > start && out[end - 1] <= 0x20 {
        end -= 1;
    }
    String::from_utf16_lossy(&out[start..end])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn asr_normalization_golden_cases_from_java() {
        assert_eq!(normalize_asr_text(""), "");
        assert_eq!(normalize_asr_text("  "), "");
        assert_eq!(normalize_asr_text("abc"), "abc");
        assert_eq!(normalize_asr_text("hello world"), "hello world");
        assert_eq!(normalize_asr_text("hello  world"), "hello  world");
        assert_eq!(normalize_asr_text("a b c"), "abc");
        assert_eq!(normalize_asr_text("a b"), "ab");
        assert_eq!(normalize_asr_text("ab c"), "abc");
        assert_eq!(normalize_asr_text("香港 w t t 总决赛"), "香港wtt总决赛");
        assert_eq!(normalize_asr_text("香港 wtt 总决赛"), "香港wtt总决赛");
        assert_eq!(normalize_asr_text("香港wtt总决赛"), "香港wtt总决赛");
        assert_eq!(normalize_asr_text("中文 English 混合"), "中文English混合");
        assert_eq!(normalize_asr_text("a中"), "a中");
        assert_eq!(normalize_asr_text("中a"), "中a");
        assert_eq!(normalize_asr_text("中 a 文"), "中a文");
        assert_eq!(normalize_asr_text(" w t t "), "wtt");
        assert_eq!(normalize_asr_text("wtt 总决赛 x"), "wtt总决赛x");
        assert_eq!(normalize_asr_text("a b cd e f"), "ab cdef");
        assert_eq!(normalize_asr_text("ab  cd"), "ab  cd");
        assert_eq!(normalize_asr_text("  前面 后面  "), "前面 后面");
        assert_eq!(normalize_asr_text("hello, world!"), "hello, world!");
        assert_eq!(normalize_asr_text("中文 a b c 123"), "中文abc 123");
        assert_eq!(normalize_asr_text("x y z 中 国"), "xyz中 国");
        assert_eq!(normalize_asr_text("a  中  b"), "a  中  b");
    }
}
