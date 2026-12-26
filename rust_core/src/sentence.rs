//! v4.1.2 (Rust 化 P1): pure-Rust 五笔98整句 decoder.
//!
//! Faithful port of the Java `SentenceCore` (WBS1 binary table + DP):
//!
//! Each character's Wubi98 code is used as a two-letter "syllable" (the part
//! before the comma in the reference wubi98s dictionary, e.g. `kh,k0 lg,yi` ->
//! `kh` + `lg`). The input string is split into fixed 2-letter pairs and a
//! small dynamic program picks the highest-scoring sequence of words that
//! covers the whole input:
//!
//!   single char: log(weight + 1) * 0.4
//!   word (2+):   log(weight + 1) + 5.0 * (chars - 1)
//!
//! The dictionary is parsed from the ASSET bytes handed over by Java
//! (`SentenceCore.load(InputStream)`) and kept in a process-wide slot, so the
//! Java side releases its own HashMap and only forwards `decode(code)`.
//! Zero Android / filesystem dependency: the host test can parse the real
//! `assets/wubi_sentence.bin` from disk.

use std::collections::HashMap;
use std::sync::{Mutex, MutexGuard, OnceLock};

pub const MIN_CODE_LEN: usize = 4;
pub const MAX_WORD_CHARS: usize = 8;
pub const CHAR_SCALE: f64 = 0.4;
pub const WORD_BONUS: f64 = 5.0;

#[derive(Debug, Clone)]
pub struct Word {
    pub text: String,
    pub weight: i32,
}

#[derive(Debug, Default)]
pub struct Dictionary {
    map: HashMap<String, Word>,
}

fn read_u8(data: &[u8], p: &mut usize) -> Result<u8, String> {
    if *p >= data.len() {
        return Err("truncated sentence asset".to_string());
    }
    let b = data[*p];
    *p += 1;
    Ok(b)
}

fn read_i32_le(data: &[u8], p: &mut usize) -> Result<i32, String> {
    if *p + 4 > data.len() {
        return Err("truncated sentence asset".to_string());
    }
    let v = u32::from_le_bytes([
        data[*p],
        data[*p + 1],
        data[*p + 2],
        data[*p + 3],
    ]);
    *p += 4;
    Ok(v as i32)
}

fn read_slice<'a>(data: &'a [u8], p: &mut usize, n: usize) -> Result<&'a [u8], String> {
    if *p + n > data.len() {
        return Err("truncated sentence asset".to_string());
    }
    let s = &data[*p..*p + n];
    *p += n;
    Ok(s)
}

impl Dictionary {
    /// Parse the WBS1 table. Same validation as the Java loader: magic
    /// `WBS1`, version 1, count in 0..=2_000_000; duplicate keys overwrite.
    pub fn parse(data: &[u8]) -> Result<Dictionary, String> {
        if data.len() < 4 || &data[0..4] != b"WBS1" {
            return Err("bad sentence asset magic".to_string());
        }
        let mut p = 4usize;
        let version = read_i32_le(data, &mut p)?;
        if version != 1 {
            return Err(format!("bad sentence asset version {}", version));
        }
        let count = read_i32_le(data, &mut p)?;
        if count < 0 || count > 2_000_000 {
            return Err("bad sentence asset count".to_string());
        }
        let mut map: HashMap<String, Word> = HashMap::with_capacity(count as usize);
        for _ in 0..count {
            let kl = read_u8(data, &mut p)? as usize;
            let kb = read_slice(data, &mut p, kl)?;
            // Java: new String(kb, US_ASCII) -> non-ASCII bytes become U+FFFD.
            let mut key = String::with_capacity(kl);
            for &b in kb {
                key.push(if b < 0x80 { b as char } else { '\u{FFFD}' });
            }
            let tl = read_u8(data, &mut p)? as usize;
            let tb = read_slice(data, &mut p, tl)?;
            // Java: new String(tb, UTF_8) replaces malformed sequences.
            let text = String::from_utf8_lossy(tb).into_owned();
            let weight = read_i32_le(data, &mut p)?;
            map.insert(key, Word { text, weight });
        }
        Ok(Dictionary { map })
    }

    pub fn size(&self) -> usize {
        self.map.len()
    }

    /// Returns the best whole-sentence text for the raw 2-letter-per-char
    /// code, or None. Uses the wall clock for bigram decay.
    pub fn decode(&self, code: &str) -> Option<String> {
        self.decode_at(code, crate::predict::now_ms())
    }

    /// v6.6.670: deterministic variant with an explicit clock so tests and
    /// callers control bigram decay exactly.
    pub fn decode_at(&self, code: &str, now_ms: u64) -> Option<String> {
        // v6.6.672: most keystrokes are already ASCII — fold case into a
        // stack buffer instead of allocating a fresh String on every decode.
        let mut stack = [0u8; 64];
        let lower: std::borrow::Cow<'_, str> = if code.len() <= stack.len() && code.is_ascii() {
            for (i, &c) in code.as_bytes().iter().enumerate() {
                stack[i] = c.to_ascii_lowercase();
            }
            std::borrow::Cow::Borrowed(
                std::str::from_utf8(&stack[..code.len()]).unwrap_or(""),
            )
        } else {
            std::borrow::Cow::Owned(code.to_lowercase())
        };
        let s = lower.as_ref();
        let b = s.as_bytes();
        if b.len() < MIN_CODE_LEN || (b.len() & 1) != 0 {
            return None;
        }
        if !b.iter().all(|c| c.is_ascii_lowercase()) {
            return None;
        }
        // v6.6.671: acquire the predictor lock once per decode instead of
        // once per DP transition (see predict::with_predictor).
        crate::predict::with_predictor(|pd| {
            let n = b.len() / 2;
            let mut score = vec![f64::NEG_INFINITY; n + 1];
            let mut prev = vec![0usize; n + 1];
            let mut pick: Vec<Option<&Word>> = vec![None; n + 1];
            score[0] = 0.0;
            for i in 0..n {
                if score[i].is_infinite() {
                    continue;
                }
                let max_j = n.min(i + MAX_WORD_CHARS);
                for j in (i + 1)..=max_j {
                    let w = match self.map.get(&s[i * 2..j * 2]) {
                        Some(w) => w,
                        None => continue,
                    };
                    let chars = j - i;
                    let mut add = if chars == 1 {
                        ((w.weight as f64) + 1.0).ln() * CHAR_SCALE
                    } else {
                        ((w.weight as f64) + 1.0).ln() + WORD_BONUS * ((chars - 1) as f64)
                    };
                    // v6.6.670 (P1-3): bigram transition bonus from the local
                    // predictor (seed + personal habits). Zero for unseen pairs,
                    // so a fresh install decodes exactly as before.
                    if let Some(pw) = pick[i].as_ref() {
                        add += crate::predict::transition_bonus_in(pd, &pw.text, &w.text, now_ms);
                    }
                    let v = score[i] + add;
                    if v > score[j] {
                        score[j] = v;
                        prev[j] = i;
                        pick[j] = Some(w);
                    }
                }
            }
            if score[n].is_infinite() {
                return None;
            }
            let mut parts: Vec<&str> = Vec::new();
            let mut at = n;
            while at > 0 {
                let w = pick[at]?;
                parts.push(&w.text);
                at = prev[at];
            }
            parts.reverse();
            Some(parts.concat())
        })
    }
}

// ---- process-wide slot used by the JNI façade ---------------------------
static SENTENCE: OnceLock<Mutex<Option<Dictionary>>> = OnceLock::new();

fn slot() -> MutexGuard<'static, Option<Dictionary>> {
    let m = SENTENCE.get_or_init(|| Mutex::new(None));
    match m.lock() {
        Ok(g) => g,
        // A poisoned mutex must never wedge the IME input loop.
        Err(e) => e.into_inner(),
    }
}

/// Parse and install the table as the process-wide sentence dictionary.
/// Failure keeps any previously loaded table untouched and returns false.
pub fn load(data: &[u8]) -> bool {
    match Dictionary::parse(data) {
        Ok(dict) => {
            *slot() = Some(dict);
            true
        }
        Err(_) => false,
    }
}

/// Decode using the installed table; None when not loaded or no path covers
/// the whole code.
pub fn decode_loaded(code: &str) -> Option<String> {
    let guard = slot();
    guard.as_ref()?.decode(code)
}

/// Number of entries in the installed table (0 when not loaded).
pub fn loaded_size() -> usize {
    let guard = slot();
    guard.as_ref().map(|d| d.size()).unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn parse_rejects_bad_headers() {
        assert!(Dictionary::parse(b"").is_err());
        assert!(Dictionary::parse(b"XXXX\x01\x00\x00\x00").is_err());
        assert!(Dictionary::parse(b"WBS1\x02\x00\x00\x00").is_err());
        assert!(Dictionary::parse(b"WBS1\x01\x00\x00\x00\x00\x00\x00\x00").is_ok());
        // count with missing body is truncated
        assert!(Dictionary::parse(b"WBS1\x01\x00\x00\x00\x01\x00\x00\x00").is_err());
    }

    #[test]
    fn parse_and_decode_tiny_table() {
        // key "tr" -> 我 (weight 100), "wu" -> 们 (weight 80),
        // "trwu" -> 我们 (weight 500), "kh" -> 中, "lg" -> 国
        let mut data: Vec<u8> = b"WBS1".to_vec();
        data.extend_from_slice(&1i32.to_le_bytes());
        data.extend_from_slice(&5i32.to_le_bytes());
        let entries: [(&str, &str, i32); 5] = [
            ("tr", "我", 100),
            ("wu", "们", 80),
            ("trwu", "我们", 500),
            ("kh", "中", 60),
            ("lg", "国", 60),
        ];
        for (k, v, w) in entries {
            data.push(k.len() as u8);
            data.extend_from_slice(k.as_bytes());
            data.push(v.len() as u8);
            data.extend_from_slice(v.as_bytes());
            data.extend_from_slice(&w.to_le_bytes());
        }
        let d = Dictionary::parse(&data).unwrap();
        assert_eq!(d.size(), 5);
        assert_eq!(d.decode("trwu").as_deref(), Some("我们"));
        assert_eq!(d.decode("TRWU").as_deref(), Some("我们"));
        // "trkh" = 我 + 中 (no 2-char word) -> 我中
        assert_eq!(d.decode("trkh").as_deref(), Some("我中"));
        // "trwukh" = 我们 + 中 (word bonus keeps 我们 whole)
        assert_eq!(d.decode("trwukh").as_deref(), Some("我们中"));
        assert!(d.decode("abc").is_none());
        assert!(d.decode("abcd").is_none());
        assert!(d.decode("1234").is_none());
        assert!(d.decode("tr").is_none()); // shorter than MIN_CODE_LEN
    }

    #[test]
    fn bigram_transition_can_prefer_known_pair() {
        // "xxaabb": path A = 首 + 丙 (2-char word), path B = 首 + 甲 + 乙.
        // Static scores favour B (8.662 vs 7.539). Learning the pair
        // (首 -> 丙) adds the bigram bonus, which flips the DP to A.
        let mut data: Vec<u8> = b"WBS1".to_vec();
        data.extend_from_slice(&1i32.to_le_bytes());
        data.extend_from_slice(&4i32.to_le_bytes());
        let entries: [(&str, &str, i32); 4] = [
            ("xx", "首", 100),
            ("aa", "甲", 5000),
            ("bb", "乙", 5000),
            ("aabb", "丙", 1),
        ];
        for (k, v, w) in entries {
            data.push(k.len() as u8);
            data.extend_from_slice(k.as_bytes());
            data.push(v.len() as u8);
            data.extend_from_slice(v.as_bytes());
            data.extend_from_slice(&w.to_le_bytes());
        }
        let d = Dictionary::parse(&data).unwrap();
        let now = 1_000u64;
        // Path B wins without any learned bigram knowledge.
        assert_eq!(d.decode_at("xxaabb", now).as_deref(), Some("首甲乙"));
        for _ in 0..crate::predict::WEIGHT_CAP {
            assert!(crate::predict::learn("首", "丙", now));
        }
        // The transition bonus now outweighs the static gap -> path A wins.
        assert_eq!(d.decode_at("xxaabb", now).as_deref(), Some("首丙"));
        crate::predict::clear_learned();
        assert_eq!(d.decode_at("xxaabb", now).as_deref(), Some("首甲乙"));
    }

    #[test]
    fn real_asset_matches_java_golden() {
        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("assets")
            .join("wubi_sentence.bin");
        if !path.is_file() {
            // Host verifier without the asset: skip (Android always ships it).
            return;
        }
        let data = std::fs::read(&path).expect("read wubi_sentence.bin");
        let d = Dictionary::parse(&data).expect("parse wubi_sentence.bin");
        assert!(d.size() > 350_000, "dict entries loaded: {}", d.size());
        assert_eq!(d.decode("trjgkhlg").as_deref(), Some("我是中国"));
        assert_eq!(d.decode("trwu").as_deref(), Some("我们"));
        assert_eq!(d.decode("wqvb").as_deref(), Some("你好"));
        assert_eq!(d.decode("trwukhlg").as_deref(), Some("我们中国"));
        assert!(d.decode("abc").is_none());
        assert!(d.decode("1234").is_none());
        // process-wide slot API
        assert!(load(&data));
        assert_eq!(loaded_size(), d.size());
        assert_eq!(decode_loaded("trwu").as_deref(), Some("我们"));
    }

    #[test]
    #[ignore = "run with: cargo test --release --offline --lib bench_sentence_decode -- --ignored --nocapture"]
    fn bench_sentence_decode() {
        use std::time::Instant;
        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("assets")
            .join("wubi_sentence.bin");
        if !path.is_file() {
            return;
        }
        let data = std::fs::read(&path).expect("read wubi_sentence.bin");
        let d = Dictionary::parse(&data).expect("parse wubi_sentence.bin");
        let codes = ["trwu", "trjgkhlg", "trwukhlg", "wqvb", "trwukhlgwqvb"];
        let n = 20_000;
        let t = Instant::now();
        let mut sink = 0usize;
        for i in 0..n {
            sink += d.decode_at(codes[i % codes.len()], 1_700_000_000_000).map_or(0, |s| s.len());
        }
        let us = t.elapsed().as_secs_f64() * 1e6 / n as f64;
        println!("BENCH sentence: decode_at={:.3} us/call, sink={}", us, sink);
    }
}
