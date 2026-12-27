//! v6.6.902 (Android port of desktop 0.17.106 `\` guided 以形查音):
//! tone-marked pinyin annotation for candidates produced by a wubi code.
//!
//! Data source: `assets/rime/zhuyin_pinyin.txt`, a compact `字\t带调拼音`
//! table generated from the desktop `wb_spelling.dict.yaml` (first reading
//! of a multi-pronunciation char, e.g. `中 -> zhōng`, `好 -> hǎo`).
//!
//! Phrase pinyin joins per-character readings with `'` (`zhōng'guó`) and
//! returns an empty string when any character has no reading, matching the
//! desktop `rime-next/src/zhuyin.rs::phrase_pinyin`. The table is loaded
//! once on the IME warm-up worker and queried in a single batched JNI call
//! per candidate refresh (no per-character JNI).

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

pub struct ZhuyinIndex {
    char_pinyin: HashMap<char, Box<str>>,
}

fn slot() -> &'static Mutex<Option<ZhuyinIndex>> {
    static IDX: OnceLock<Mutex<Option<ZhuyinIndex>>> = OnceLock::new();
    IDX.get_or_init(|| Mutex::new(None))
}

/// A tone-marked pinyin syllable plus optional `'`/`-` syllable separator.
/// Rejects charset tags like `GBK` and PUA/radical noise from wb_spelling.
fn is_pinyin(s: &str) -> bool {
    const TONED: &str = "āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜüńňǹḿâêîôûăĕĭŏŭ";
    !s.is_empty()
        && s.chars().all(|c| {
            c.is_ascii_lowercase()
                || c == '\''
                || c == '-'
                || TONED.contains(c)
        })
        && s.chars().any(|c| c.is_ascii_lowercase() || TONED.contains(c))
}

/// Load `字\t带调拼音` lines. Returns the number of loaded characters.
/// A failed parse leaves the previous slot untouched.
pub fn load(raw: &str) -> usize {
    let mut map: HashMap<char, Box<str>> = HashMap::with_capacity(100_000);
    for line in raw.lines() {
        let line = line.trim_end_matches(['\r', '\n']);
        let Some((ch, py)) = line.split_once('\t') else { continue };
        let chars: Vec<char> = ch.chars().collect();
        if chars.len() != 1 {
            continue;
        }
        // v6.6.903: wb_spelling.dict.yaml has 3-column radical rows whose
        // 3rd field is the charset tag ("GBK"), not a reading. Reject non-
        // pinyin junk so annotations never show "GBK" for rare characters.
        let py = py.split('_').next().unwrap_or("").trim();
        if py.is_empty() || !is_pinyin(py) {
            continue;
        }
        map.insert(chars[0], py.into());
    }
    if map.is_empty() {
        return 0;
    }
    let n = map.len();
    let mut guard = match slot().lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(),
    };
    *guard = Some(ZhuyinIndex { char_pinyin: map });
    n
}

/// Tone-marked pinyin of one word/phrase, `''`-joined; empty if unknown.
pub fn phrase_pinyin(word: &str) -> String {
    let guard = match slot().lock() {
        Ok(g) => g,
        Err(_) => return String::new(),
    };
    let Some(idx) = guard.as_ref() else {
        return String::new();
    };
    let mut parts: Vec<&str> = Vec::new();
    for ch in word.chars() {
        match idx.char_pinyin.get(&ch) {
            Some(py) => parts.push(py),
            None => return String::new(),
        }
    }
    parts.join("'")
}

/// Batch annotation: one JNI call per candidate refresh.
pub fn annotate(words: &[String]) -> Vec<String> {
    words.iter().map(|w| phrase_pinyin(w)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn load_phrase_and_batch() {
        assert_eq!(load("中\tzhōng\n国\tguó\n好\thǎo_hào\n⺀\tGBK\n"), 3);
        assert_eq!(phrase_pinyin("中"), "zhōng");
        assert_eq!(phrase_pinyin("中国"), "zhōng'guó");
        assert_eq!(phrase_pinyin("你好"), "");
        let w = vec!["中".to_string(), "中国".to_string(), "不存在".to_string()];
        assert_eq!(annotate(&w), vec!["zhōng", "zhōng'guó", ""]);
        assert_eq!(load(""), 0);
        // A failed reload leaves the slot intact.
        assert_eq!(phrase_pinyin("中国"), "zhōng'guó");
    }
}
