//! v6.6.907: shared Java-semantics helpers used across Rust modules.
//!
//! Before this module, `java_trim` was copy-pasted into `ai_policy.rs`,
//! `english.rs` and `symbols.rs`, `java_lines` into `english.rs` and
//! `symbols.rs`, and `is_cjk` into `ai_policy.rs` and `sentence_hint.rs`.
//! Centralising them here keeps the Java-equivalence contracts (which are
//! load-bearing for bit-identical behaviour) in one reviewed place.
//!
//! These are pure std helpers with no Android / JNI dependency.

/// Java `String.trim()`: strips chars with code <= U+0020 from both ends.
/// Deliberately narrower than Rust's `str::trim` (which strips all Unicode
/// whitespace and would also drop U+00A0 / U+3000).
#[inline]
pub fn java_trim(s: &str) -> &str {
    s.trim_matches(|c: char| (c as u32) <= 0x20)
}

/// `BufferedReader.readLine()` splitting: `\n`, `\r` or `\r\n` produce line
/// breaks and a final unterminated line is kept. Mirrors Java readLine on
/// text already in memory.
pub fn java_lines(text: &str) -> Vec<&str> {
    let b = text.as_bytes();
    let mut out: Vec<&str> = Vec::new();
    let mut start = 0usize;
    let mut i = 0usize;
    while i < b.len() {
        match b[i] {
            b'\n' => {
                out.push(&text[start..i]);
                i += 1;
                start = i;
            }
            b'\r' => {
                out.push(&text[start..i]);
                i += 1;
                if i < b.len() && b[i] == b'\n' {
                    i += 1;
                }
                start = i;
            }
            _ => i += 1,
        }
    }
    if start < b.len() {
        out.push(&text[start..]);
    }
    out
}

/// CJK Unified Ideographs range used across the codebase (`char` form).
#[inline]
pub fn is_cjk(c: char) -> bool {
    ('\u{4e00}'..='\u{9fff}').contains(&c)
}

/// CJK Unified Ideographs range in UTF-16 unit space (`asrtext` works on
/// `u16` units to match Java `charAt`).
#[inline]
pub fn is_cjk_u16(c: u16) -> bool {
    (0x4e00..=0x9fff).contains(&c)
}

/// `is_cjk(c) || c.is_alphanumeric()` — the shared "content char" predicate.
#[inline]
pub fn is_content(c: char) -> bool {
    is_cjk(c) || c.is_alphanumeric()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn java_trim_strips_only_control_and_space() {
        assert_eq!(java_trim("  abc \t\n"), "abc");
        assert_eq!(java_trim("\u{3000}abc"), "\u{3000}abc");
        assert_eq!(java_trim(""), "");
    }

    #[test]
    fn java_lines_matches_buffered_reader() {
        assert_eq!(java_lines("a\nb\r\nc\rd"), vec!["a", "b", "c", "d"]);
        assert_eq!(java_lines("a\n"), vec!["a"]);
        assert_eq!(java_lines(""), Vec::<&str>::new());
    }

    #[test]
    fn is_cjk_matches_unified_ideographs() {
        assert!(is_cjk('中'));
        assert!(!is_cjk('a'));
        assert!(is_cjk_u16(0x4e00));
        assert!(!is_cjk_u16(0x9fff + 1));
    }
}
