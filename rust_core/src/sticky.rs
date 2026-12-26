//! v4.1.8 (Rust 化 P1 余项): `StickyNotes.sanitize` — UTF-16 unit walk.
//!
//! Java semantics kept unit-for-unit on the UTF-16 view:
//!   * `'\n'` and `'\t'` survive (notes are multi-line);
//!   * every other ISO control (<= U+001F, U+007F..=U+009F) is dropped;
//!   * a valid surrogate pair is kept, a lone surrogate is dropped;
//!   * the result is capped at 4096 UTF-16 units (`StickyNotes.LIMIT`).
//!
//! A Rust `&str` cannot carry lone surrogates, so the lone-surrogate branches
//! only matter for parity with the Java fallback. If truncation cuts a
//! surrogate pair in half, the dangling high surrogate becomes U+FFFD here
//! (Java keeps the raw unit); both render as one replacement glyph.

/// Mirror of `StickyNotes.LIMIT` (4096-char Foxy limit).
pub const STICKY_LIMIT: usize = 4096;

#[inline]
fn is_iso_control(c: u16) -> bool {
    c <= 0x1F || (0x7F..=0x9F).contains(&c)
}

#[inline]
fn is_high_surrogate(c: u16) -> bool {
    (0xD800..=0xDBFF).contains(&c)
}

#[inline]
fn is_low_surrogate(c: u16) -> bool {
    (0xDC00..=0xDFFF).contains(&c)
}

/// Sanitise note text exactly like `StickyNotes.sanitize` (binary safe).
pub fn sanitize(input: &str) -> String {
    let units: Vec<u16> = input.encode_utf16().collect();
    let mut out: Vec<u16> = Vec::with_capacity(units.len().min(STICKY_LIMIT));
    let mut i = 0usize;
    while i < units.len() {
        let c = units[i];
        if c == b'\n' as u16 || c == b'\t' as u16 {
            out.push(c);
        } else if is_iso_control(c) {
            // dropped
        } else if is_high_surrogate(c) {
            if i + 1 < units.len() && is_low_surrogate(units[i + 1]) {
                out.push(c);
                out.push(units[i + 1]);
                i += 1;
            }
        } else if !is_low_surrogate(c) {
            out.push(c);
        }
        i += 1;
    }
    if out.len() > STICKY_LIMIT {
        out.truncate(STICKY_LIMIT);
    }
    String::from_utf16_lossy(&out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_newline_tab_and_drops_other_controls() {
        assert_eq!(sanitize("a\u{0000}b\u{0001}c"), "abc");
        assert_eq!(sanitize("行1\n行2\t尾"), "行1\n行2\t尾");
        // C0 (except \n \t), DEL, C1 (U+0085 NEL, U+009F APC) are controls.
        assert_eq!(sanitize("\u{000B}\u{000C}\u{007F}\u{0085}\u{009F}"), "");
        // U+00A0 NBSP is NOT an ISO control and must survive.
        assert_eq!(sanitize("x\u{00A0}y"), "x\u{00A0}y");
        assert_eq!(sanitize(""), "");
    }

    #[test]
    fn keeps_surrogate_pairs_and_caps_at_4096_units() {
        // Emoji (surrogate pair) survives intact.
        let e = sanitize("hi😀!");
        assert_eq!(e, "hi😀!");
        assert_eq!(e.encode_utf16().count(), 5);

        // 5000 ASCII -> 4096 units.
        let long: String = "a".repeat(5000);
        let out = sanitize(&long);
        assert_eq!(out.encode_utf16().count(), 4096);
        assert_eq!(out.len(), 4096);

        // 4095 ASCII + emoji: Java substring(0, 4096) keeps the dangling
        // high surrogate; Rust maps it to U+FFFD, still 4096 UTF-16 units.
        let mut edge = "a".repeat(4095);
        edge.push('😀');
        let out = sanitize(&edge);
        assert_eq!(out.encode_utf16().count(), 4096);
        assert!(out.ends_with('\u{FFFD}'));
        assert_eq!(out.chars().filter(|&c| c == 'a').count(), 4095);
    }

    #[test]
    fn java_fallback_parity_vectors() {
        // Vectors mirror the frozen Java loop (iso control / pair / limit).
        let cases: [(&str, &str); 5] = [
            ("\u{0008}abc\u{000C}", "abc"),
            ("tab\there\nline", "tab\there\nline"),
            ("中文🙂测试", "中文🙂测试"),
            ("\u{007E}ok", "\u{007E}ok"),
            ("\u{0090}gone", "gone"),
        ];
        for (inp, want) in cases {
            assert_eq!(sanitize(inp), want, "input={:?}", inp);
        }
    }
}
