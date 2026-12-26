//! v4.1.6 (Rust 化 P1-续): pure-Rust 拼音反查 flat-index engine.
//!
//! Faithful port of `PinyinEngine.java`'s flat sorted index path (`PYIDX01\n`
//! blob produced by tools/build_pinyin_index.py): big-endian header
//! (keyCount, keyBlobLen, entryBlobLen), absolute key-record offsets, key
//! records `u16 keyLen | i32 entryStart | i32 entryCount | key bytes`, entry
//! records `u16 wordLen | u16 pyLen | i32 weight | u8 primary | word | py`.
//!
//! Query rules kept identical to the Java implementation:
//!   * input is squashed (`' '`, `'`, `·`, `’`, `-`, digits removed);
//!   * binary search -> exact key (weight desc, then Java String order),
//!     then prefix keys from the same lower-bound (<= 400 keys, skipping the
//!     exact key), prefix results sorted by shorter pinyin first then weight;
//!   * at most 60 candidates; comments `〔全拼〕`/`〔地球〕` (primary) or
//!     `〔拼音〕` (exact non-primary) and `〔拼音·补〕` (prefix);
//!   * words pass through `crate::simp::convert` (same t2s table as Java).
//!
//! The blob is handed over once by `PinyinEngine.loadIndex(Context, path)`;
//! on success Java drops its 10MB `byte[]`/offset table and forwards queries
//! to the process-wide slot below. Zero Android dependency: host tests parse
//! the real `assets/rime/pinyin_common.idx.bin`.

use std::cmp::Ordering;
use std::sync::{Mutex, MutexGuard, OnceLock};

pub const SCHEME_COMMON: &str = "common";
pub const SCHEME_TERRA: &str = "terra";
const MAGIC: &[u8; 8] = b"PYIDX01\n";
const MAX_CANDIDATES: usize = 60;
const MAX_PREFIX_KEYS: usize = 400;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PinyinCand {
    pub text: String,
    pub pinyin: String,
    pub comment: String,
}

#[derive(Debug)]
pub struct PinyinIndex {
    raw: Vec<u8>,
    key_offsets: Vec<usize>,
    entry_base: usize,
}

#[inline]
fn read_u16_be(b: &[u8], p: usize) -> Option<u16> {
    if p + 2 > b.len() {
        return None;
    }
    Some(u16::from_be_bytes([b[p], b[p + 1]]))
}

#[inline]
fn read_i32_be(b: &[u8], p: usize) -> Option<i32> {
    if p + 4 > b.len() {
        return None;
    }
    Some(i32::from_be_bytes([b[p], b[p + 1], b[p + 2], b[p + 3]]))
}

/// Java `String.compareTo` order (UTF-16 code units), used as the weight tie
/// breaker so equal-weight entries keep exactly the same order as Java.
fn cmp_java_str(a: &str, b: &str) -> Ordering {
    let mut ia = a.encode_utf16();
    let mut ib = b.encode_utf16();
    loop {
        match (ia.next(), ib.next()) {
            (Some(x), Some(y)) => {
                if x != y {
                    return x.cmp(&y);
                }
            }
            (None, None) => return Ordering::Equal,
            (None, Some(_)) => return Ordering::Less,
            (Some(_), None) => return Ordering::Greater,
        }
    }
}

/// Mirror of `PinyinEngine.squashed`: strip spaces, apostrophes, middle dot,
/// right single quote U+2019, hyphen and ASCII tone digits.
pub fn squash(input: &str) -> String {
    input
        .chars()
        .filter(|&c| {
            !matches!(c, ' ' | '\'' | '·' | '\u{2019}' | '-')
                && !c.is_ascii_digit()
        })
        .collect()
}

impl PinyinIndex {
    /// Parse + validate the PYIDX01 blob (same checks as `loadIndex`).
    pub fn parse(raw: Vec<u8>) -> Result<PinyinIndex, String> {
        if raw.len() < 24 {
            return Err("short index".to_string());
        }
        if &raw[0..8] != MAGIC {
            return Err("bad magic".to_string());
        }
        let nk = read_i32_be(&raw, 8).unwrap_or(0);
        let kl = read_i32_be(&raw, 12).unwrap_or(0);
        let el = read_i32_be(&raw, 16).unwrap_or(0);
        if nk <= 0 || kl <= 0 || el < 0 {
            return Err("bad header".to_string());
        }
        let nk_u = nk as usize;
        let kl_u = kl as usize;
        let el_u = el as usize;
        let key_base = 24usize
            .checked_add(4usize.checked_mul(nk_u).ok_or("bad header")?)
            .ok_or("bad header")?;
        let entry_base = key_base.checked_add(kl_u).ok_or("bad header")?;
        let end = entry_base.checked_add(el_u).ok_or("truncated index")?;
        if end > raw.len() {
            return Err("truncated index".to_string());
        }
        let mut offs: Vec<usize> = Vec::with_capacity(nk_u);
        for i in 0..nk_u {
            let o = read_i32_be(&raw, 24 + 4 * i).ok_or("truncated index")?;
            if o < 0 {
                return Err("bad key offset".to_string());
            }
            let ou = o as usize;
            if ou < key_base || ou.checked_add(10).map_or(true, |e| e > entry_base) {
                return Err("bad key offset".to_string());
            }
            offs.push(ou);
        }
        Ok(PinyinIndex {
            raw,
            key_offsets: offs,
            entry_base,
        })
    }

    pub fn key_count(&self) -> usize {
        self.key_offsets.len()
    }

    fn key_len_at(&self, ko: usize) -> Option<usize> {
        read_u16_be(&self.raw, ko).map(|v| v as usize)
    }

    fn key_cmp(&self, q: &[u8], ko: usize) -> Option<Ordering> {
        let len = self.key_len_at(ko)?;
        let n = q.len().min(len);
        let kb = self.raw.get(ko + 10..ko + 10 + n)?;
        for i in 0..n {
            let a = q[i];
            let b = kb[i];
            if a != b {
                return Some(a.cmp(&b));
            }
        }
        Some(q.len().cmp(&len))
    }

    fn lower_bound(&self, q: &[u8]) -> Option<usize> {
        let mut lo = 0usize;
        let mut hi = self.key_offsets.len();
        while lo < hi {
            let mid = (lo + hi) / 2;
            if self.key_cmp(q, self.key_offsets[mid])? == Ordering::Greater {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        Some(lo)
    }

    fn key_starts_with(&self, ko: usize, q: &[u8]) -> Option<bool> {
        let len = self.key_len_at(ko)?;
        if len < q.len() {
            return Some(false);
        }
        let kb = self.raw.get(ko + 10..ko + 10 + q.len())?;
        Some(kb == q)
    }

    fn decode_entries(&self, ko: usize) -> Option<Vec<(String, String, i32, bool)>> {
        let eoff = read_i32_be(&self.raw, ko + 2)?;
        let ecnt = read_i32_be(&self.raw, ko + 6)?;
        if eoff < 0 || ecnt < 0 {
            return None;
        }
        let mut p = self.entry_base.checked_add(eoff as usize)?;
        if p > self.raw.len() {
            return None;
        }
        let mut out: Vec<(String, String, i32, bool)> =
            Vec::with_capacity(ecnt as usize);
        for _ in 0..ecnt as usize {
            let wl = read_u16_be(&self.raw, p)? as usize;
            let pl = read_u16_be(&self.raw, p + 2)? as usize;
            let weight = read_i32_be(&self.raw, p + 4)?;
            let primary = *self.raw.get(p + 8)? != 0;
            p = p.checked_add(9)?;
            let wb = self.raw.get(p..p.checked_add(wl)?)?;
            p += wl;
            let pb = self.raw.get(p..p.checked_add(pl)?)?;
            p += pl;
            let word = String::from_utf8_lossy(wb).into_owned();
            let py = String::from_utf8_lossy(pb).into_owned();
            out.push((crate::simp::convert(&word), py, weight, primary));
        }
        Some(out)
    }

    /// Query candidates for a (possibly space-separated) pinyin prefix.
    pub fn query(&self, input: &str, scheme: &str) -> Option<Vec<PinyinCand>> {
        let n = squash(input);
        if n.is_empty() {
            return Some(Vec::new());
        }
        let q = n.as_bytes();
        let mut out: Vec<PinyinCand> = Vec::new();
        let lb = self.lower_bound(q)?;
        let mut has_exact = false;
        if lb < self.key_offsets.len() {
            let ko = self.key_offsets[lb];
            if self.key_cmp(q, ko)? == Ordering::Equal {
                let mut words = self.decode_entries(ko)?;
                words.sort_by(|a, b| {
                    if a.2 != b.2 {
                        b.2.cmp(&a.2)
                    } else {
                        cmp_java_str(&a.0, &b.0)
                    }
                });
                add_all(&mut out, &words, true, scheme);
                has_exact = true;
            }
        }
        if out.len() < MAX_CANDIDATES {
            let mut prefix: Vec<(String, String, i32, bool)> = Vec::new();
            let mut keys = 0usize;
            let mut i = lb;
            while i < self.key_offsets.len() && keys < MAX_PREFIX_KEYS {
                let ko = self.key_offsets[i];
                if !self.key_starts_with(ko, q)? {
                    break;
                }
                if has_exact && i == lb {
                    i += 1;
                    continue;
                }
                prefix.extend(self.decode_entries(ko)?);
                keys += 1;
                i += 1;
            }
            prefix.sort_by(|a, b| {
                // pinyin is ASCII, so byte length == Java String.length().
                let c = a.1.len().cmp(&b.1.len());
                if c != Ordering::Equal {
                    c
                } else {
                    b.2.cmp(&a.2)
                }
            });
            add_all(&mut out, &prefix, false, scheme);
        }
        if out.len() > MAX_CANDIDATES {
            out.truncate(MAX_CANDIDATES);
        }
        Some(out)
    }
}

fn add_all(
    out: &mut Vec<PinyinCand>,
    words: &[(String, String, i32, bool)],
    exact: bool,
    scheme: &str,
) {
    let primary_tag = if scheme == SCHEME_TERRA {
        "〔地球〕"
    } else {
        "〔全拼〕"
    };
    for (text, py, _weight, primary) in words {
        let comment = if exact {
            if *primary {
                primary_tag
            } else {
                "〔拼音〕"
            }
        } else {
            "〔拼音·补〕"
        };
        out.push(PinyinCand {
            text: text.clone(),
            pinyin: py.clone(),
            comment: comment.to_string(),
        });
        if out.len() >= MAX_CANDIDATES {
            break;
        }
    }
}

// ---- process-wide slot used by the JNI façade ---------------------------
static PINYIN: OnceLock<Mutex<Option<PinyinIndex>>> = OnceLock::new();

fn slot() -> MutexGuard<'static, Option<PinyinIndex>> {
    let m = PINYIN.get_or_init(|| Mutex::new(None));
    match m.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    }
}

/// Parse + install the common pinyin index. Failure keeps the previous index.
pub fn load(data: Vec<u8>) -> bool {
    match PinyinIndex::parse(data) {
        Ok(idx) => {
            *slot() = Some(idx);
            true
        }
        Err(_) => false,
    }
}

/// Query the installed index; None when nothing is loaded / blob corrupt.
pub fn query_loaded(input: &str, scheme: &str) -> Option<Vec<PinyinCand>> {
    let guard = slot();
    guard.as_ref()?.query(input, scheme)
}

/// Number of keys in the installed index (0 when not loaded).
pub fn loaded_keys() -> usize {
    let guard = slot();
    guard.as_ref().map(|d| d.key_count()).unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn parse_rejects_bad_headers() {
        assert!(PinyinIndex::parse(Vec::new()).is_err());
        assert!(PinyinIndex::parse(vec![0u8; 32]).is_err());
        let mut bad = b"XXXXXXX\n".to_vec();
        bad.resize(32, 0);
        assert!(PinyinIndex::parse(bad).is_err());
        // short index (< 24 bytes) even with valid magic
        assert!(PinyinIndex::parse(b"PYIDX01\n".to_vec()).is_err());
    }

    fn build_tiny_index() -> Vec<u8> {
        // keys: "ni" -> 你(100), 拟(90) ; "nihao" -> 你好(50) ; "nihaoma" -> 你好吗(40)
        let keys: Vec<(&str, Vec<(&str, &str, i32, bool)>)> = vec![
            ("ni", vec![("你", "ni", 100, true), ("拟", "ni", 90, true)]),
            ("nihao", vec![("你好", "nihao", 50, true)]),
            ("nihaoma", vec![("你好吗", "nihaoma", 40, false)]),
        ];
        let mut entry_blob: Vec<u8> = Vec::new();
        let mut key_records: Vec<(Vec<u8>, i32, i32)> = Vec::new();
        for (k, words) in &keys {
            let start = entry_blob.len() as i32;
            for (w, p, wt, pr) in words {
                let wb = w.as_bytes();
                let pb = p.as_bytes();
                entry_blob.extend_from_slice(&(wb.len() as u16).to_be_bytes());
                entry_blob.extend_from_slice(&(pb.len() as u16).to_be_bytes());
                entry_blob.extend_from_slice(&wt.to_be_bytes());
                entry_blob.push(if *pr { 1 } else { 0 });
                entry_blob.extend_from_slice(wb);
                entry_blob.extend_from_slice(pb);
            }
            key_records.push((k.as_bytes().to_vec(), start, words.len() as i32));
        }
        let nk = key_records.len();
        let key_blob_len: usize = key_records.iter().map(|r| 10 + r.0.len()).sum();
        let header_len = 24 + 4 * nk;
        let mut out: Vec<u8> = Vec::new();
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&(nk as i32).to_be_bytes());
        out.extend_from_slice(&(key_blob_len as i32).to_be_bytes());
        out.extend_from_slice(&(entry_blob.len() as i32).to_be_bytes());
        out.extend_from_slice(&0i32.to_be_bytes());
        let mut off = header_len;
        for r in &key_records {
            out.extend_from_slice(&(off as i32).to_be_bytes());
            off += 10 + r.0.len();
        }
        for (k, start, cnt) in &key_records {
            out.extend_from_slice(&(k.len() as u16).to_be_bytes());
            out.extend_from_slice(&start.to_be_bytes());
            out.extend_from_slice(&cnt.to_be_bytes());
            out.extend_from_slice(k);
        }
        out.extend_from_slice(&entry_blob);
        out
    }

    #[test]
    fn tiny_index_exact_prefix_and_tags() {
        let d = PinyinIndex::parse(build_tiny_index()).unwrap();
        assert_eq!(d.key_count(), 3);
        let v = d.query("ni", "common").unwrap();
        let got: Vec<(&str, &str, &str)> = v
            .iter()
            .map(|c| (c.text.as_str(), c.pinyin.as_str(), c.comment.as_str()))
            .collect();
        assert_eq!(
            got,
            vec![
                ("你", "ni", "〔全拼〕"),
                ("拟", "ni", "〔全拼〕"),
                ("你好", "nihao", "〔拼音·补〕"),
                ("你好吗", "nihaoma", "〔拼音·补〕"),
            ]
        );
        // Terra scheme changes the primary exact tag.
        let vt = d.query("ni", "terra").unwrap();
        assert_eq!(vt[0].comment, "〔地球〕");
        // Squashing: spaces / digits / apostrophes are ignored.
        assert_eq!(d.query(" ni 3", "common").unwrap(), v);
        // Non-primary exact entry gets the plain tag.
        let vn = d.query("nihaoma", "common").unwrap();
        assert_eq!(vn[0].text, "你好吗");
        assert_eq!(vn[0].comment, "〔拼音〕");
        assert!(d.query("", "common").unwrap().is_empty());
        assert!(d.query("xyz", "common").unwrap().is_empty());
    }

    #[test]
    fn real_common_index_query_golden() {
        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("assets")
            .join("rime")
            .join("pinyin_common.idx.bin");
        if !path.is_file() {
            return;
        }
        let data = std::fs::read(&path).expect("read pinyin_common.idx.bin");
        let d = PinyinIndex::parse(data).expect("parse pinyin_common.idx.bin");
        assert!(d.key_count() > 50_000, "keys={}", d.key_count());

        let v = d.query("nihao", "common").unwrap();
        assert_eq!(v[0].text, "你好");
        assert_eq!(v[0].comment, "〔全拼〕");
        assert_eq!(v[1].text, "拟好");
        assert_eq!(v[2].text, "你号码");
        assert_eq!(v[2].comment, "〔拼音·补〕");
        assert_eq!(v.len(), 16);

        let v = d.query("diannao", "common").unwrap();
        assert_eq!(v[0].text, "电脑");
        assert_eq!(v.len(), 60);

        let v = d.query("ba", "common").unwrap();
        let top: Vec<&str> = v.iter().take(4).map(|c| c.text.as_str()).collect();
        assert_eq!(top, vec!["吧", "把", "八", "爸"]);
        assert_eq!(v.len(), 60);

        // "yige" and "yi ge" normalize to the same query.
        let a = d.query("yige", "common").unwrap();
        let b = d.query("yi ge", "common").unwrap();
        assert_eq!(a, b);
        assert_eq!(a[0].text, "一个");

        let v = d.query("xian", "common").unwrap();
        let top5: Vec<&str> = v.iter().take(5).map(|c| c.text.as_str()).collect();
        assert_eq!(top5, vec!["先", "线", "县", "现", "西安"]);

        assert!(d.query("zg", "common").unwrap().is_empty());
        // Terra tag rendering on the same index.
        let vt = d.query("nihao", "terra").unwrap();
        assert_eq!(vt[0].comment, "〔地球〕");

        // Process-wide slot API.
        assert!(load(std::fs::read(&path).unwrap()));
        assert_eq!(loaded_keys(), d.key_count());
        assert_eq!(
            query_loaded("nihao", "common").unwrap()[0].text,
            "你好"
        );
    }
}
