//! v4.1.11 (Rust 化): Wubi98 phrase encoding rule (`WubiEncoder.encode`).
//!
//! Ported from weasel `CandidateOps.cpp MakeWubiCode()`:
//!   * 1 char : full code, first 4 letters
//!   * 2 chars: A[0..1] + B[0..1]           (both need >= 2 letters)
//!   * 3 chars: A[0] + B[0] + C[0..1]       (C needs >= 2 letters)
//!   * 4+     : A[0] + B[0] + C[0] + LAST[0]
//!
//! `codes` holds the full codes the rule needs (SQLite lookups stay in Java):
//!   len 1 -> [char0]
//!   len 2 -> [char0, char1]
//!   len 3 -> [char0, char1, char2]
//!   len 4 -> [char0, char1, char2, lastChar]
//! An empty string means "no full code for that character" (Java `null`).

/// v6.6.910: Java `WubiEncoder.diagnose` — human-readable reason when
/// encoding fails. `codes` is one entry per character (`None`/empty = the
/// character has no full code in the table).
pub fn diagnose(chars: &[char], codes: &[Option<String>]) -> String {
    if chars.is_empty() {
        return "词条为空".to_string();
    }
    if let Some(i) = codes.iter().position(|c| c.as_deref().map_or(true, |s| s.is_empty())) {
        return format!(
            "第 {} 个字「{}」在单字码表里没有全码，请手动填编码",
            i + 1,
            chars[i]
        );
    }
    "构词码不足（需要至少两码的单字）".to_string()
}

pub fn encode(codes: &[String]) -> String {
    let n = codes.len();
    if n == 0 {
        return String::new();
    }
    let a = codes[0].as_str();
    if n == 1 {
        if a.is_empty() {
            return String::new();
        }
        return a.chars().take(4).collect();
    }
    let b = codes[1].as_str();
    if n == 2 {
        if a.chars().count() < 2 || b.chars().count() < 2 {
            return String::new();
        }
        let mut out: String = a.chars().take(2).collect();
        out.extend(b.chars().take(2));
        return out;
    }
    let c = codes[2].as_str();
    if n == 3 {
        if a.is_empty() || b.is_empty() || c.chars().count() < 2 {
            return String::new();
        }
        let mut out = String::new();
        out.push(a.chars().next().unwrap());
        out.push(b.chars().next().unwrap());
        out.extend(c.chars().take(2));
        return out;
    }
    let z = codes.last().unwrap().as_str();
    if a.is_empty() || b.is_empty() || c.is_empty() || z.is_empty() {
        return String::new();
    }
    let mut out = String::new();
    out.push(a.chars().next().unwrap());
    out.push(b.chars().next().unwrap());
    out.push(c.chars().next().unwrap());
    out.push(z.chars().next().unwrap());
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn diagnose_reports_empty_missing_and_short() {
        assert_eq!(diagnose(&[], &[]), "词条为空");
        let chars = vec!['中', '国'];
        assert_eq!(
            diagnose(&chars, &[Some("khk".to_string()), None]),
            "第 2 个字「国」在单字码表里没有全码，请手动填编码"
        );
        assert_eq!(
            diagnose(&chars, &[Some("khk".to_string()), Some("lgyi".to_string())]),
            "构词码不足（需要至少两码的单字）"
        );
    }

    #[test]
    fn single_char_takes_first_four_letters() {
        assert_eq!(encode(&v(&["trnt"])), "trnt");
        assert_eq!(encode(&v(&["abcdef"])), "abcd");
        assert_eq!(encode(&v(&["t"])), "t");
        assert_eq!(encode(&v(&[""])), "");
        assert_eq!(encode(&[]), "");
    }

    #[test]
    fn two_chars_take_two_letters_each() {
        assert_eq!(encode(&v(&["trnt", "wuny"])), "trwu");
        // Any full code shorter than 2 letters fails the whole word.
        assert_eq!(encode(&v(&["t", "wuny"])), "");
        assert_eq!(encode(&v(&["trnt", "w"])), "");
        assert_eq!(encode(&v(&["", "wuny"])), "");
        assert_eq!(encode(&v(&["trnt", ""])), "");
    }

    #[test]
    fn three_chars_rule() {
        // A[0] + B[0] + C[0..1]
        assert_eq!(encode(&v(&["trnt", "wuny", "khlg"])), "twkh");
        // C needs >= 2 letters; A/B need to exist.
        assert_eq!(encode(&v(&["trnt", "wuny", "k"])), "");
        assert_eq!(encode(&v(&["", "wuny", "khlg"])), "");
        assert_eq!(encode(&v(&["trnt", "", "khlg"])), "");
        assert_eq!(encode(&v(&["trnt", "wuny", ""])), "");
    }

    #[test]
    fn four_plus_chars_take_first_letter_of_first_three_and_last() {
        // 我们中国 -> t(r) + w(u) + k(h) + l(g)
        assert_eq!(encode(&v(&["trnt", "wuny", "khlg", "lgyi"])), "twkl");
        // Single-letter codes still contribute their first letter.
        assert_eq!(encode(&v(&["a", "b", "c", "d"])), "abcd");
        // Any empty slot (missing character) -> "".
        assert_eq!(encode(&v(&["trnt", "wuny", "khlg", ""])), "");
        assert_eq!(encode(&v(&["", "wuny", "khlg", "lgyi"])), "");
        assert_eq!(encode(&v(&["trnt", "wuny", "", "lgyi"])), "");
    }

    #[test]
    fn ascii_rule_mirrors_java_substrings() {
        // Java substring(0,2) on "a" would throw only for impossible non-null
        // short codes; the rule rejects short/empty inputs cleanly.
        assert_eq!(encode(&v(&["ab", "cd"])), "abcd");
        assert_eq!(encode(&v(&["ab", "cd", "efg"])), "acef");
        assert_eq!(encode(&v(&["ab", "cd", "ef", "gh"])), "aceg");
    }
}
