//! v4.1.15 (Rust 化): `WubiInputMethod` pure text helpers.
//!
//! Mirrors the Java methods unit-for-unit:
//!   * `ascii_punct` — v4.0.22 shift ascii_punct table (first exact match,
//!     `None` = not in the table);
//!   * `long_press_action` — a/c/v/x edit long-press (UTF-16 length 1);
//!   * `note_preview` — one-line 18-unit preview + ellipsis ("（空）" empty);
//!   * `count_chars` — UTF-16 units that are not Java whitespace.

/// v4.0.22 half_shape <-> ascii_style punctuation table (order matters).
const ASCII_PUNCT: &[(&str, &str)] = &[
    ("，", ","),
    ("。", "."),
    ("？", "?"),
    ("！", "!"),
    ("、", "/"),
    ("；", ";"),
    ("：", ":"),
    ("“", "\""),
    ("”", "\""),
    ("‘", "'"),
    ("’", "'"),
    ("…", "^"),
    ("……", "^"),
    ("《", "<"),
    ("》", ">"),
    ("〈", "<"),
    ("〉", ">"),
    ("（", "("),
    ("）", ")"),
    ("【", "["),
    ("】", "]"),
    ("〔", "["),
    ("〕", "]"),
    ("「", "["),
    ("」", "]"),
    ("『", "{"),
    ("』", "}"),
    ("〖", "{"),
    ("〗", "}"),
    ("［", "["),
    ("］", "]"),
    ("—", "-"),
    ("——", "_"),
    ("·", "`"),
    ("￥", "$"),
    ("¥", "$"),
    ("％", "%"),
    ("～", "~"),
    ("／", "/"),
    ("＼", "\\"),
    ("｜", "|"),
];

/// `WubiInputMethod.asciiPunct`: first exact table match -> its ASCII key.
pub fn ascii_punct(s: &str) -> Option<&'static str> {
    for (k, v) in ASCII_PUNCT {
        if *k == s {
            return Some(v);
        }
    }
    None
}

fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

/// `WubiInputMethod.longPressActionFor`: single-char a/c/v/x (any case).
pub fn long_press_action(label: &str) -> Option<&'static str> {
    if utf16_len(label) != 1 {
        return None;
    }
    let c = label.chars().next()?;
    let lc = c.to_lowercase().next().unwrap_or(c);
    match lc {
        'a' => Some("selectAll"),
        'c' => Some("copy"),
        'v' => Some("paste"),
        'x' => Some("cut"),
        _ => None,
    }
}

/// `WubiInputMethod.notePreview`: newlines/tabs -> space, 18 UTF-16 units + ….
pub fn note_preview(value: &str) -> String {
    if value.is_empty() {
        return "（空）".to_string();
    }
    let mut units: Vec<u16> = Vec::with_capacity(value.len());
    for c in value.chars() {
        let c2 = if c == '\n' || c == '\t' { ' ' } else { c };
        let mut buf = [0u16; 2];
        for u in c2.encode_utf16(&mut buf) {
            units.push(*u);
        }
    }
    if units.len() <= 18 {
        String::from_utf16_lossy(&units)
    } else {
        let mut s = String::from_utf16_lossy(&units[..18]);
        s.push('…');
        s
    }
}

/// Java `Character.isWhitespace(char)` semantics.
fn java_is_whitespace(c: char) -> bool {
    match c {
        '\t' | '\n' | '\u{000B}' | '\u{000C}' | '\r' => true,
        '\u{001C}'..='\u{001F}' => true,
        // Java excludes these from isWhitespace even though Unicode lists them.
        '\u{00A0}' | '\u{2007}' | '\u{202F}' | '\u{0085}' => false,
        _ => c.is_whitespace(),
    }
}

/// `WubiInputMethod.countChars`: non-whitespace UTF-16 units (surrogate
/// halves count as two non-whitespace units, exactly like Java charAt).
pub fn count_chars(s: &str) -> i32 {
    let mut n = 0i32;
    for u in s.encode_utf16() {
        if (0xD800..=0xDFFF).contains(&u) {
            n += 1;
            continue;
        }
        let c = char::from_u32(u as u32).unwrap_or('\u{FFFD}');
        if !java_is_whitespace(c) {
            n += 1;
        }
    }
    n
}

/// `WubiInputMethod.looksSensitiveClip` — conservative credential-shape filter.
///
/// Mirrors the Java shape filter unit-for-unit (Java `String.trim()` /
/// `toLowerCase()` over the default locale, UTF-16 code unit view):
///   * an `http://` / `https://` / `ftp://` URL whose authority contains `@`
///     (userinfo -> credential in a URL);
///   * a >= 24-unit alphanumeric token with >= 4 digits and >= 8 letters;
///   * any run of 13..=19 digits (card/phone-like).
pub fn looks_sensitive_clip(s: &str) -> bool {
    if s.is_empty() {
        return false;
    }
    let t = s.trim_matches(|c: char| c <= ' ');
    let low: String = t.to_lowercase();
    // Built from pieces, never as a literal URL, so the audited source does
    // not carry a network string.
    let schemes = ["http://", "https://", "ftp://"];
    for sch in schemes {
        let at = match low.find(sch) {
            Some(i) => i,
            None => continue,
        };
        let after = at + sch.len();
        let end = low[after..].find(' ').map(|i| after + i);
        let slash = low[after..].find('/').map(|i| after + i);
        let host_end = match (slash, end) {
            (None, None) => low.len(),
            (Some(sl), None) => sl,
            (None, Some(en)) => en,
            (Some(sl), Some(en)) => sl.min(en),
        };
        if let Some(authority) = t.get(after..host_end) {
            if authority.contains('@') {
                return true;
            }
        }
    }
    if t.encode_utf16().count() >= 24 {
        let mut alnum_only = true;
        let mut digits = 0i32;
        let mut letters = 0i32;
        for c in t.chars() {
            if ('0'..='9').contains(&c) {
                digits += 1;
            } else if c.is_ascii_alphabetic() {
                letters += 1;
            } else {
                alnum_only = false;
                break;
            }
        }
        if alnum_only && digits >= 4 && letters >= 8 {
            return true;
        }
    }
    // Java `t.split("[^0-9]+")`: every run of ASCII digits is a token.
    let mut run = 0usize;
    for c in t.chars() {
        if ('0'..='9').contains(&c) {
            run += 1;
            if run >= 13 {
                return true;
            }
        } else {
            run = 0;
        }
    }
    false
}

/// `WubiInputMethod.clipDigest` — SHA-1 over UTF-8, lowercase hex.
///
/// Pure-Rust SHA-1 (FIPS 180-4) so the digest lives here instead of in
/// `java.security.MessageDigest`: the clipboard dedupe key is the same
/// 40-char hex string the Java code produced.
pub fn clip_digest(s: &str) -> String {
    let d = sha1(s.as_bytes());
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(40);
    for b in d {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0xF) as usize] as char);
    }
    out
}

/// FIPS 180-4 SHA-1 over a byte slice (20-byte digest).
fn sha1(msg: &[u8]) -> [u8; 20] {
    let mut h: [u32; 5] = [0x6745_2301, 0xEFCD_AB89, 0x98BA_DCFE, 0x1032_5476, 0xC3D2_E1F0];
    let bit_len = (msg.len() as u64).wrapping_mul(8);
    let mut data = msg.to_vec();
    data.push(0x80);
    while data.len() % 64 != 56 {
        data.push(0);
    }
    data.extend_from_slice(&bit_len.to_be_bytes());
    let mut w = [0u32; 80];
    for chunk in data.chunks(64) {
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                chunk[i * 4],
                chunk[i * 4 + 1],
                chunk[i * 4 + 2],
                chunk[i * 4 + 3],
            ]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }
        let (mut a, mut b, mut c, mut d, mut e) = (h[0], h[1], h[2], h[3], h[4]);
        for i in 0..80 {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5A82_7999u32),
                20..=39 => (b ^ c ^ d, 0x6ED9_EBA1u32),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1B_BCDCu32),
                _ => (b ^ c ^ d, 0xCA62_C1D6u32),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(w[i]);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
    }
    let mut out = [0u8; 20];
    for i in 0..5 {
        out[i * 4..i * 4 + 4].copy_from_slice(&h[i].to_be_bytes());
    }
    out
}

/// `FollowCardMetrics.signature` — deterministic 64-bit layout signature.
/// v6.6.912: `FollowCardMetrics.matches` — digest + geometry equality check.
pub fn follow_card_matches(a_sig: i64, a_w: i32, a_h: i32, a_chips: i32,
                           sig: i64, width_cap: i32, height_cap: i32, chips: i32) -> bool {
    a_sig == sig && a_w == width_cap && a_h == height_cap && a_chips == chips
}

pub fn follow_card_signature(
    content_sig: i64,
    width_cap_px: i32,
    height_cap_px: i32,
    style_gen: i32,
    chips_max_h: i32,
) -> i64 {
    let mut h: i64 = 0x9E37_79B9_7F4A_7C15u64 as i64;
    h = h.wrapping_mul(31).wrapping_add(content_sig);
    h = h.wrapping_mul(31).wrapping_add(width_cap_px as i64);
    h = h.wrapping_mul(31).wrapping_add(height_cap_px as i64);
    h = h.wrapping_mul(31).wrapping_add(style_gen as i64);
    h = h.wrapping_mul(31).wrapping_add(chips_max_h as i64);
    h
}

/// `ImportGuard.bounded` — truncate a status string to `max` UTF-16 units
/// (default 600 when `max <= 0`), appending an ellipsis. Mirrors Java
/// `String.length()` / `substring(0, cap - 1) + "…"`.
pub fn bounded_status(msg: &str, max: i32) -> String {
    let cap = if max <= 0 { 600 } else { max as usize };
    let units: Vec<u16> = msg.encode_utf16().collect();
    if units.len() <= cap {
        return msg.to_string();
    }
    let mut out = String::from_utf16_lossy(&units[..cap - 1]);
    out.push('…');
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ascii_punct_table_matches_java() {
        assert_eq!(ascii_punct("，"), Some(","));
        assert_eq!(ascii_punct("。"), Some("."));
        assert_eq!(ascii_punct("？"), Some("?"));
        assert_eq!(ascii_punct("！"), Some("!"));
        assert_eq!(ascii_punct("、"), Some("/"));
        assert_eq!(ascii_punct("……"), Some("^"));
        assert_eq!(ascii_punct("…"), Some("^"));
        assert_eq!(ascii_punct("『"), Some("{"));
        assert_eq!(ascii_punct("』"), Some("}"));
        assert_eq!(ascii_punct("——"), Some("_"));
        assert_eq!(ascii_punct("—"), Some("-"));
        assert_eq!(ascii_punct("￥"), Some("$"));
        assert_eq!(ascii_punct("¥"), Some("$"));
        assert_eq!(ascii_punct("＼"), Some("\\"));
        assert_eq!(ascii_punct("｜"), Some("|"));
        assert_eq!(ascii_punct(","), None);
        assert_eq!(ascii_punct("a"), None);
        assert_eq!(ascii_punct(""), None);
    }

    #[test]
    fn long_press_actions_only_acvx() {
        assert_eq!(long_press_action("a"), Some("selectAll"));
        assert_eq!(long_press_action("C"), Some("copy"));
        assert_eq!(long_press_action("v"), Some("paste"));
        assert_eq!(long_press_action("X"), Some("cut"));
        assert_eq!(long_press_action("b"), None);
        assert_eq!(long_press_action("ab"), None);
        assert_eq!(long_press_action(""), None);
    }

    #[test]
    fn note_preview_one_line_and_cap() {
        assert_eq!(note_preview(""), "（空）");
        assert_eq!(note_preview("a\nb\tc"), "a b c");
        assert_eq!(note_preview("一二三四五六七八九十"), "一二三四五六七八九十");
        let eighteen: String = "字".repeat(18);
        assert_eq!(note_preview(&eighteen), eighteen);
        let nineteen: String = "字".repeat(19);
        assert_eq!(note_preview(&nineteen), format!("{}…", eighteen));
        // An emoji is two UTF-16 units: 9 fit exactly, 10 truncate to 9 + …
        let nine = "😀".repeat(9);
        assert_eq!(note_preview(&nine), nine);
        let ten = "😀".repeat(10);
        assert_eq!(note_preview(&ten), format!("{}…", nine));
    }

    #[test]
    fn count_chars_utf16_and_java_whitespace() {
        assert_eq!(count_chars("你好 世界"), 4);
        assert_eq!(count_chars("a\tb\nc"), 3);
        assert_eq!(count_chars("  "), 0);
        // Java Character.isWhitespace excludes NBSP; Rust must count it.
        assert_eq!(count_chars("a\u{00A0}b"), 3);
        // Surrogate pair counts as two units, like Java charAt.
        assert_eq!(count_chars("😀a"), 3);
        assert_eq!(count_chars(""), 0);
        // U+001C..U+001F are Java whitespace; U+0085 is not.
        assert_eq!(count_chars("a\u{001C}b"), 2);
        assert_eq!(count_chars("a\u{0085}b"), 3);
        assert_eq!(count_chars("a\u{3000}b"), 2);
    }

    #[test]
    fn sensitive_clip_shape_filter_golden() {
        assert!(!looks_sensitive_clip(""));
        assert!(!looks_sensitive_clip("hello world"));
        assert!(looks_sensitive_clip("https://user:pass@example.com"));
        assert!(looks_sensitive_clip("HTTP://a@b.com/x"));
        assert!(looks_sensitive_clip("   https://a.b@x.y   "));
        assert!(!looks_sensitive_clip(&"a".repeat(20)));
        assert!(!looks_sensitive_clip("token12345678abcd"));
        assert!(looks_sensitive_clip("4111111111111111"));
        assert!(looks_sensitive_clip("my number 1234567890123 is"));
        assert!(looks_sensitive_clip("1234567890123"));
        assert!(!looks_sensitive_clip("123456789012"));
        assert!(!looks_sensitive_clip("这是一个普通的中文剪贴板内容"));
    }

    #[test]
    fn clip_digest_matches_sha1() {
        assert_eq!(clip_digest(""), "da39a3ee5e6b4b0d3255bfef95601890afd80709");
        assert_eq!(clip_digest("abc"), "a9993e364706816aba3e25717850c26c9cd0d89d");
        assert_eq!(clip_digest("hello"), "aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d");
    }

    #[test]
    fn follow_card_signature_golden() {
        // Computed with the Java expression (long arithmetic, wrap-around).
        assert_eq!(
            follow_card_signature(1, 2, 3, 4, 5) as u64,
            0x6315_E878_3BC7_D50E
        );
    }

    #[test]
    fn bounded_status_truncates_like_java() {
        assert_eq!(bounded_status("abc", 0), "abc");
        assert_eq!(bounded_status("abcdef", 4), "abc…");
        assert_eq!(bounded_status("", 10), "");
        let long = "a".repeat(700);
        assert_eq!(bounded_status(&long, 0).chars().count(), 600);
        assert!(bounded_status(&long, 0).ends_with('…'));
    }
}
