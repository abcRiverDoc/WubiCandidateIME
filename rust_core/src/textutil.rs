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
}
