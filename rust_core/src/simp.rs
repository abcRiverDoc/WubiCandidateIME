//! v4.0.666: Traditional -> Simplified fallback, migrated from Java
//! `SimpConverter` (§6.110). Pure logic, zero Android dependencies.
//!
//! The conversion table is a static, authoritative asset compiled into the
//! library at build time via `include_str!`. It has no user-replaceable
//! entry point (unlike the eight built-in dictionaries), so compiling it in
//! cannot drift from the Java copy bundled in the same APK. This removes the
//! §6.107 "medium risk" objection (JNI byte[] table transfer) entirely: the
//! Rust path needs only `System.loadLibrary()`, no Context, no open()/warm().
//!
//! Behaviour is byte-for-byte identical to Java `SimpConverter.convert`:
//! longest match wins, so phrase rules such as 乾坤 -> 乾坤 survive the
//! single-character 乾 -> 干 rule. The Java algorithm is frozen as a fallback
//! and must never be edited away (project rule: functionality never depends
//! on native code).

use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;

/// The exact authoritative table shipped in assets/rime/t2s_map.txt.
const T2S_TABLE: &str = include_str!("../../assets/rime/t2s_map.txt");

struct Table {
    map: HashMap<String, String>,
    heads: HashSet<char>,
    max_len: usize,
}

static TABLE: OnceLock<Option<Table>> = OnceLock::new();

fn table() -> Option<&'static Table> {
    TABLE.get_or_init(|| {
        let mut map = HashMap::with_capacity(4096);
        let mut heads = HashSet::with_capacity(4096);
        let mut max_len = 0usize;
        for line in T2S_TABLE.lines() {
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let tab = match line.find('\t') {
                Some(t) if t > 0 => t,
                _ => continue,
            };
            let k = &line[..tab];
            let v = line[tab + 1..].trim();
            if k.is_empty() || v.is_empty() || k == v {
                continue;
            }
            heads.insert(k.chars().next().unwrap());
            max_len = max_len.max(k.chars().count());
            map.insert(k.to_string(), v.to_string());
        }
        if map.is_empty() { None } else { Some(Table { map, heads, max_len }) }
    })
    .as_ref()
}

/// Mirror of Java `SimpConverter.convert`. Returns the input unchanged when
/// nothing needs converting (so identity is preserved for already-simplified
/// text), matching the Java "returns the original instance" contract.
pub fn convert(s: &str) -> String {
    let t = match table() {
        Some(t) => t,
        None => return s.to_string(),
    };
    if s.is_empty() || t.max_len == 0 {
        return s.to_string();
    }
    let chars: Vec<char> = s.chars().collect();
    // Cheap gate: skip if no character is a possible key head.
    if !chars.iter().any(|c| t.heads.contains(c)) {
        return s.to_string();
    }

    let mut out = String::with_capacity(s.len());
    let mut i = 0usize;
    let n = chars.len();
    while i < n {
        let mut rep: Option<&str> = None;
        let mut take = 1usize;
        let hi = t.max_len.min(n - i);
        // Java scans UTF-16 code units; all keys here are BMP CJK, so Rust
        // scalar chars are equivalent. Longest match wins.
        for len in (1..=hi).rev() {
            let sub: String = chars[i..i + len].iter().collect();
            if let Some(r) = t.map.get(&sub) {
                rep = Some(r.as_str());
                take = len;
                break;
            }
        }
        match rep {
            Some(r) => {
                out.push_str(r);
                i += take;
            }
            None => {
                out.push(chars[i]);
                i += 1;
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn table_loaded() {
        let t = table().expect("t2s table must parse");
        assert!(t.map.len() > 3000, "expected ~3500 entries, got {}", t.map.len());
        assert!(t.max_len >= 8, "longest phrase key should be >= 8 chars");
    }

    #[test]
    fn golden_single_chars() {
        assert_eq!(convert("愛"), "爱");
        assert_eq!(convert("書"), "书");
        assert_eq!(convert("體"), "体");
        assert_eq!(v("我愛你"), "我爱你");
    }

    #[test]
    fn golden_phrases_longest_match_wins() {
        // 乾 alone would map to 干, but the phrase rule must win.
        assert_eq!(convert("乾坤一擲"), "乾坤一掷");
        assert_eq!(convert("扭轉乾坤"), "扭转乾坤");
        assert_eq!(convert("乾乾淨淨"), "干干净净");
        assert_eq!(convert("錢鍾書"), "钱锺书");
    }

    #[test]
    fn golden_mixed_and_identity() {
        // Simplified / ASCII / empty text must pass through unchanged.
        assert_eq!(convert(""), "");
        assert_eq!(convert("hello 123"), "hello 123");
        assert_eq!(convert("已经是最简"), "已经是最简");
        // Mixed: traditional inside plain text, with the phrase rule.
        assert_eq!(convert("我愛讀書"), "我爱读书");
    }

    #[test]
    fn idempotent() {
        let once = convert("書中自有千鍾粟");
        assert_eq!(convert(&once), once, "conversion must be idempotent");
    }

    // helper returning String for readable assertions
    fn v(s: &str) -> String {
        convert(s)
    }
}
