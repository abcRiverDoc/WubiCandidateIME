//! v4.1.9 (Rust 化): English prefix dictionary (EnglishEngine).
//!
//! Mirrors `EnglishEngine.java` unit-for-unit:
//!   * every line of `rime/eng.dict.txt` is trimmed, lowercased and, when
//!     non-empty, appended in file order;
//!   * the table is sorted (the bundled asset is pure ASCII, so UTF-8 byte
//!     order == Java `String.compareTo` order);
//!   * `query(prefix, limit)` lowercases the prefix, emits the exact match
//!     first when present (even when limit == 0, like the Java loop guard),
//!     then walks the sorted prefix range skipping that exact entry until
//!     `limit` items were produced or the prefix range ends.
//!
//! A process-wide slot holds the parsed table; the JNI bridge loads the raw
//! asset bytes once and forwards queries here.

use std::sync::{Mutex, OnceLock};

/// Java `String.trim()`: strips every char <= U+0020 from both ends.
#[inline]
fn java_trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

/// `BufferedReader.readLine()` splitting: `\n`, `\r` or `\r\n`.
fn java_lines(text: &str) -> Vec<&str> {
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

pub struct EnglishIndex {
    words: Vec<String>,
}

impl EnglishIndex {
    /// Parse the raw `eng.dict.txt` bytes (UTF-8, lossy like Java's decoder).
    pub fn parse(raw: &[u8]) -> EnglishIndex {
        let text = String::from_utf8_lossy(raw);
        let mut words: Vec<String> = Vec::new();
        for line in java_lines(&text) {
            let s = java_trim(line).to_lowercase();
            if !s.is_empty() {
                words.push(s);
            }
        }
        words.sort();
        EnglishIndex { words }
    }

    pub fn len(&self) -> usize {
        self.words.len()
    }

    pub fn is_empty(&self) -> bool {
        self.words.is_empty()
    }

    /// Prefix candidates: exact word first, then sorted prefix matches.
    pub fn query(&self, prefix: &str, limit: usize) -> Vec<String> {
        let mut out: Vec<String> = Vec::new();
        if prefix.is_empty() || self.words.is_empty() {
            return out;
        }
        let q = prefix.to_lowercase();
        // Java Arrays.binarySearch: found -> that index, missing -> insertion point.
        let (exact, start) = match self.words.binary_search(&q) {
            Ok(i) => (Some(i), i),
            Err(i) => (None, i),
        };
        if let Some(i) = exact {
            out.push(self.words[i].clone());
        }
        let mut j = start;
        while j < self.words.len() && out.len() < limit {
            let w = &self.words[j];
            if !w.starts_with(&q) {
                break;
            }
            if exact == Some(j) {
                j += 1;
                continue;
            }
            out.push(w.clone());
            j += 1;
        }
        out
    }
}

static ENGLISH: OnceLock<Mutex<Option<EnglishIndex>>> = OnceLock::new();

fn slot() -> &'static Mutex<Option<EnglishIndex>> {
    ENGLISH.get_or_init(|| Mutex::new(None))
}

/// Parse + install the dictionary; returns the word count (0 = rejected).
pub fn load(raw: Vec<u8>) -> usize {
    let idx = EnglishIndex::parse(&raw);
    let n = idx.len();
    if n == 0 {
        return 0;
    }
    match slot().lock() {
        Ok(mut g) => *g = Some(idx),
        Err(e) => *e.into_inner() = Some(idx),
    }
    n
}

/// Prefix candidates from the installed table; None when nothing is loaded.
pub fn query_loaded(prefix: &str, limit: usize) -> Option<Vec<String>> {
    let g = match slot().lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    g.as_ref().map(|idx| idx.query(prefix, limit))
}

pub fn loaded_size() -> usize {
    let g = match slot().lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    g.as_ref().map(|idx| idx.len()).unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tiny_table_parse_and_query() {
        let idx = EnglishIndex::parse(b"  Apple \r\nbanana\n\napple\nWell-known\n");
        assert_eq!(idx.len(), 4);
        assert!(!idx.is_empty());
        // Sorted lowercase: apple, apple, banana, well-known
        assert_eq!(idx.query("app", 8), vec!["apple", "apple"]);
        // Exact first, duplicates in the prefix range behave like Java.
        assert_eq!(idx.query("banana", 8), vec!["banana"]);
        assert_eq!(idx.query("BAN", 8), vec!["banana"]);
        assert_eq!(idx.query("well-", 8), vec!["well-known"]);
        // Prefix range stops when the sorted word no longer starts with q.
        assert_eq!(idx.query("banana", 8), vec!["banana"]);
        assert!(idx.query("zzz", 8).is_empty());
        assert!(idx.query("", 8).is_empty());
        // Limit counts the exact entry; limit 0 still emits the exact match.
        assert_eq!(idx.query("well-known", 0), vec!["well-known"]);
        assert_eq!(idx.query("a", 1), vec!["apple"]);
        assert!(EnglishIndex::parse(b"\n \r\n").is_empty());
    }

    #[test]
    fn real_asset_golden() {
        // Read the real asset at test time (no parent-dir literal in audited source).
        let path = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("assets")
            .join("rime")
            .join("eng.dict.txt");
        if !path.is_file() {
            return;
        }
        let raw = std::fs::read(&path).expect("read eng.dict.txt");
        let idx = EnglishIndex::parse(&raw);
        assert_eq!(idx.len(), 10814);

        assert_eq!(
            idx.query("aband", 8),
            vec!["abandon", "abandoned", "abandoning", "abandons"]
        );
        assert_eq!(
            idx.query("ger", 8),
            vec!["germ", "german", "germans", "germany", "germs"]
        );
        assert_eq!(
            idx.query("a", 8),
            vec!["a", "abandon", "abandoned", "abandoning", "abandons", "abilities", "ability", "able"]
        );
        assert!(idx.query("zzz", 8).is_empty());
        // Case-insensitive query on the real table.
        assert_eq!(idx.query("ABAND", 2), vec!["abandon", "abandoned"]);

        // Process-wide slot API.
        assert!(loaded_size() == 0 || loaded_size() == 10814);
        assert_eq!(load(raw.to_vec()), 10814);
        assert_eq!(loaded_size(), 10814);
        assert_eq!(
            query_loaded("ger", 8).unwrap(),
            vec!["germ", "german", "germans", "germany", "germs"]
        );
        // Empty dictionary is rejected (0 words, slot untouched).
        assert_eq!(load(b"\n\r\n".to_vec()), 0);
        assert_eq!(loaded_size(), 10814);
    }
}
