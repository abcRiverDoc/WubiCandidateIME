//! v4.1.14 (Rust 化): on-device native index rebuild image builders.
//!
//! Mirrors `NativeIndexRebuilder.java` (`buildIndex` / `buildPrefix` /
//! `exact`) byte-for-byte:
//!   * CYIMEIDX: 32B header (magic, version=1, count, poolOff, recSize=24)
//!     + count * 24B records (code[8] zero padded, u32 pool offset,
//!     u16 text len, u16 zero, u32 weight, u32 ord) + UTF-8 text pool;
//!   * CYIMEPFX: 32B header (magic, version=1, entry count, entrySize=108,
//!     12 zero bytes) + sorted 108B entries (prefix[8], u16 picked,
//!     u16 zero, 24 u32 slot indexes / 0xFFFFFFFF).
//!
//! Rows arrive from Java as one big-endian byte pack:
//!   i32 count, then per row: i32 codeLen, code bytes (ASCII), i32 textLen,
//!   text UTF-8 bytes, i64 weight, i64 ord.
//! SQLite queries and file IO stay in Java.

pub struct IndexRow<'a> {
    pub text: &'a str,
    pub code: &'a str,
    pub weight: i64,
    pub ord: i64,
}

const MAGIC: &[u8; 8] = b"CYIMEIDX";
const PFX_MAGIC: &[u8; 8] = b"CYIMEPFX";
const VERSION: u32 = 1;
const RECORD_SIZE: usize = 24;
const HEADER_SIZE: usize = 32;
const PFX_ENTRY_SIZE: usize = 108;
const PFX_MAX_ROWS: usize = 24;
const PFX_UNUSED: u32 = 0xFFFF_FFFF;

fn put_u16(b: &mut [u8], o: usize, v: u16) {
    b[o] = v as u8;
    b[o + 1] = (v >> 8) as u8;
}

fn put_u32(b: &mut [u8], o: usize, v: u32) {
    b[o] = v as u8;
    b[o + 1] = (v >> 8) as u8;
    b[o + 2] = (v >> 16) as u8;
    b[o + 3] = (v >> 24) as u8;
}

fn u16_at(b: &[u8], o: usize) -> u16 {
    (b[o] as u16) | ((b[o + 1] as u16) << 8)
}

fn u32_at(b: &[u8], o: usize) -> u32 {
    (b[o] as u32)
        | ((b[o + 1] as u32) << 8)
        | ((b[o + 2] as u32) << 16)
        | ((b[o + 3] as u32) << 24)
}

/// Java `String.getBytes(US-ASCII)`: non-ASCII chars become `?`.
fn java_ascii(s: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(s.len());
    for c in s.chars() {
        if c.is_ascii() {
            out.push(c as u8);
        } else {
            out.push(b'?');
        }
    }
    out
}

fn be_i32(pack: &[u8], pos: &mut usize) -> Option<i32> {
    let end = (*pos).checked_add(4)?;
    if end > pack.len() {
        return None;
    }
    let v = i32::from_be_bytes([pack[*pos], pack[*pos + 1], pack[*pos + 2], pack[*pos + 3]]);
    *pos = end;
    Some(v)
}

fn be_i64(pack: &[u8], pos: &mut usize) -> Option<i64> {
    let end = (*pos).checked_add(8)?;
    if end > pack.len() {
        return None;
    }
    let mut v = [0u8; 8];
    v.copy_from_slice(&pack[*pos..end]);
    *pos = end;
    Some(i64::from_be_bytes(v))
}

/// Parse the Java row pack (big-endian) into borrowed rows.
pub fn parse_pack(pack: &[u8]) -> Option<Vec<IndexRow<'_>>> {
    let mut pos = 0usize;
    let n = be_i32(pack, &mut pos)?;
    if n < 0 {
        return None;
    }
    let n = n as usize;
    // Smallest possible row: 4 + 0 + 4 + 0 + 8 + 8 = 24 bytes.
    if n > pack.len() / 24 {
        return None;
    }
    let mut rows: Vec<IndexRow> = Vec::with_capacity(n);
    for _ in 0..n {
        let cl = be_i32(pack, &mut pos)?;
        if cl < 0 {
            return None;
        }
        let cl = cl as usize;
        let cend = pos.checked_add(cl)?;
        if cend > pack.len() {
            return None;
        }
        let code = std::str::from_utf8(&pack[pos..cend]).ok()?;
        pos = cend;
        let tl = be_i32(pack, &mut pos)?;
        if tl < 0 {
            return None;
        }
        let tl = tl as usize;
        let tend = pos.checked_add(tl)?;
        if tend > pack.len() {
            return None;
        }
        let text = std::str::from_utf8(&pack[pos..tend]).ok()?;
        pos = tend;
        let weight = be_i64(pack, &mut pos)?;
        let ord = be_i64(pack, &mut pos)?;
        rows.push(IndexRow { text, code, weight, ord });
    }
    if pos != pack.len() {
        return None;
    }
    Some(rows)
}

/// Build the CYIMEIDX image: 32B header + 24B records + string pool.
pub fn build_index(rows: &[IndexRow]) -> Option<Vec<u8>> {
    let count = rows.len();
    let mut recs = vec![0u8; count.checked_mul(RECORD_SIZE)?];
    let mut pool: Vec<u8> = Vec::new();
    for (i, r) in rows.iter().enumerate() {
        let code = java_ascii(r.code);
        if code.len() > 8 {
            return None;
        }
        let text = r.text.as_bytes();
        if text.len() > 0xFFFF {
            return None;
        }
        let off = i * RECORD_SIZE;
        recs[off..off + code.len()].copy_from_slice(&code);
        put_u32(&mut recs, off + 8, pool.len() as u32);
        put_u16(&mut recs, off + 12, text.len() as u16);
        put_u32(&mut recs, off + 16, r.weight as u32);
        put_u32(&mut recs, off + 20, r.ord as u32);
        pool.extend_from_slice(text);
    }
    let pool_off = HEADER_SIZE + recs.len();
    let mut out = vec![0u8; pool_off + pool.len()];
    out[..8].copy_from_slice(MAGIC);
    put_u32(&mut out, 8, VERSION);
    put_u32(&mut out, 12, count as u32);
    put_u32(&mut out, 16, pool_off as u32);
    put_u32(&mut out, 20, RECORD_SIZE as u32);
    out[HEADER_SIZE..pool_off].copy_from_slice(&recs);
    out[pool_off..].copy_from_slice(&pool);
    Some(out)
}

/// Build the CYIMEPFX image: 32B header + 108B entries sorted by prefix.
pub fn build_prefix(rows: &[IndexRow]) -> Vec<u8> {
    use std::collections::BTreeMap;
    struct Hit {
        len: usize,
        weight: i64,
        ord: i64,
        idx: usize,
    }
    // Java: code.length() > 0 && code.length() <= 8 && isLowerAscii(code).
    let mut buckets: BTreeMap<Vec<u8>, Vec<Hit>> = BTreeMap::new();
    for (idx, r) in rows.iter().enumerate() {
        let code = r.code.as_bytes();
        if !code.is_empty()
            && code.len() <= 8
            && code.iter().all(|b| (b'a'..=b'z').contains(b))
        {
            for n in 1..code.len() {
                buckets.entry(code[..n].to_vec()).or_default().push(Hit {
                    len: code.len(),
                    weight: r.weight,
                    ord: r.ord,
                    idx,
                });
            }
        }
    }
    let mut out = vec![0u8; HEADER_SIZE];
    out[..8].copy_from_slice(PFX_MAGIC);
    put_u32(&mut out, 8, VERSION);
    put_u32(&mut out, 12, buckets.len() as u32);
    put_u32(&mut out, 16, PFX_ENTRY_SIZE as u32);
    for (p, mut list) in buckets {
        // Java comparator on {code.length(), -weight, ord} ascending; Java's
        // sort is stable, so equal keys keep insertion (row) order.
        list.sort_by(|a, b| {
            a.len.cmp(&b.len)
                .then_with(|| b.weight.cmp(&a.weight))
                .then_with(|| a.ord.cmp(&b.ord))
                .then_with(|| a.idx.cmp(&b.idx))
        });
        let picked = list.len().min(PFX_MAX_ROWS);
        let mut entry = [0u8; PFX_ENTRY_SIZE];
        let plen = p.len().min(8);
        entry[..plen].copy_from_slice(&p[..plen]);
        put_u16(&mut entry, 8, picked as u16);
        for i in 0..PFX_MAX_ROWS {
            let v = if i < picked {
                list[i].idx as u32
            } else {
                PFX_UNUSED
            };
            put_u32(&mut entry, 12 + i * 4, v);
        }
        out.extend_from_slice(&entry);
    }
    out
}

/// `exact()` reader: lower-bound binary search + row walk. `None` means the
/// blob header is malformed (Java then keeps its frozen reader). Mirrors Java
/// `exact(blob, code, limit, count, poolOff, recSize)`.
pub fn exact(blob: &[u8], code: &str, limit: usize) -> Option<Vec<String>> {
    if blob.len() < HEADER_SIZE {
        return None;
    }
    if &blob[0..8] != MAGIC {
        return None;
    }
    if u32_at(blob, 8) != VERSION {
        return None;
    }
    let count = u32_at(blob, 12) as usize;
    let pool_off = u32_at(blob, 16) as usize;
    let rec_size = u32_at(blob, 20) as usize;
    if rec_size != RECORD_SIZE {
        return None;
    }
    if pool_off > blob.len() {
        return None;
    }
    let expect = HEADER_SIZE.checked_add(count.checked_mul(rec_size)?)?;
    if expect != pool_off {
        return None;
    }
    let target = java_ascii(code);
    let key = |i: usize| -> &[u8] {
        let o = HEADER_SIZE + i * rec_size;
        let mut end = 0usize;
        while end < 8 && blob[o + end] != 0 {
            end += 1;
        }
        &blob[o..o + end]
    };
    let mut lo = 0usize;
    let mut hi = count;
    while lo < hi {
        let mid = (lo + hi) / 2;
        if key(mid) < target.as_slice() {
            lo = mid + 1;
        } else {
            hi = mid;
        }
    }
    let mut out: Vec<String> = Vec::new();
    let mut i = lo;
    while i < count && out.len() < limit {
        if key(i) != target.as_slice() {
            break;
        }
        let o = HEADER_SIZE + i * rec_size;
        let off = u32_at(blob, o + 8) as usize;
        let len = u16_at(blob, o + 12) as usize;
        let from = match pool_off.checked_add(off) {
            Some(v) => v,
            None => break,
        };
        if from.checked_add(len).map_or(true, |e| e > blob.len()) {
            break;
        }
        out.push(String::from_utf8_lossy(&blob[from..from + len]).to_string());
        i += 1;
    }
    Some(out)
}

/// One JNI call: `[u32 BE indexLen][CYIMEIDX][CYIMEPFX]`.
pub fn build_images(pack: &[u8]) -> Option<Vec<u8>> {
    let rows = parse_pack(pack)?;
    let idx = build_index(&rows)?;
    let pfx = build_prefix(&rows);
    let mut out = Vec::with_capacity(4 + idx.len() + pfx.len());
    out.extend_from_slice(&(idx.len() as u32).to_be_bytes());
    out.extend_from_slice(&idx);
    out.extend_from_slice(&pfx);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pack(rows: &[(&str, &str, i64, i64)]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&(rows.len() as i32).to_be_bytes());
        for (text, code, weight, ord) in rows {
            let cb = code.as_bytes();
            let tb = text.as_bytes();
            out.extend_from_slice(&(cb.len() as i32).to_be_bytes());
            out.extend_from_slice(cb);
            out.extend_from_slice(&(tb.len() as i32).to_be_bytes());
            out.extend_from_slice(tb);
            out.extend_from_slice(&weight.to_be_bytes());
            out.extend_from_slice(&ord.to_be_bytes());
        }
        out
    }

    fn slot(blob: &[u8], entry: usize, i: usize) -> u32 {
        u32_at(blob, HEADER_SIZE + entry * PFX_ENTRY_SIZE + 12 + i * 4)
    }

    #[test]
    fn index_golden_header_and_exact() {
        let p = pack(&[("我们", "trwu", 10, 1), ("你们", "wqvb", 5, 2)]);
        let rows = parse_pack(&p).expect("pack parses");
        assert_eq!(rows.len(), 2);
        let idx = build_index(&rows).expect("index builds");
        // 32 header + 2*24 records + 12 pool bytes (two 6-byte UTF-8 texts)
        assert_eq!(idx.len(), 92);
        assert_eq!(&idx[0..8], b"CYIMEIDX");
        assert_eq!(u32_at(&idx, 8), 1);
        assert_eq!(u32_at(&idx, 12), 2);
        assert_eq!(u32_at(&idx, 16), 80);
        assert_eq!(u32_at(&idx, 20), 24);
        // row 0: code "trwu" + zero pad, poolOff 0, textLen 6, weight 10, ord 1
        assert_eq!(&idx[32..40], b"trwu\0\0\0\0");
        assert_eq!(u32_at(&idx, 40), 0);
        assert_eq!(u16_at(&idx, 44), 6);
        assert_eq!(u32_at(&idx, 48), 10);
        assert_eq!(u32_at(&idx, 52), 1);
        // row 1: code "wqvb", poolOff 6
        assert_eq!(&idx[56..64], b"wqvb\0\0\0\0");
        assert_eq!(u32_at(&idx, 64), 6);
        assert_eq!(u16_at(&idx, 68), 6);
        assert_eq!(u32_at(&idx, 72), 5);
        assert_eq!(u32_at(&idx, 76), 2);
        assert_eq!(&idx[80..], "我们你们".as_bytes());

        assert_eq!(exact(&idx, "trwu", 120).unwrap(), vec!["我们"]);
        assert_eq!(exact(&idx, "wqvb", 120).unwrap(), vec!["你们"]);
        assert!(exact(&idx, "trw", 120).unwrap().is_empty());
        assert!(exact(&idx, "TRWU", 120).unwrap().is_empty());
        assert!(exact(&idx, "", 120).unwrap().is_empty());
        assert!(exact(&idx, "trwu", 0).unwrap().is_empty());
    }

    #[test]
    fn index_rejects_overlong_code_and_bad_blob() {
        let long_code = "abcdefghi";
        let p = pack(&[("x", long_code, 0, 0)]);
        let rows = parse_pack(&p).unwrap();
        assert!(build_index(&rows).is_none(), "code > 8 bytes rejected");

        // Short / wrong-magic / bad header blobs return None (Java fallback).
        let p = pack(&[("a", "a", 0, 0)]);
        let idx = build_index(&parse_pack(&p).unwrap()).unwrap();
        assert!(exact(&idx[..31], "a", 10).is_none());
        let mut bad = idx.clone();
        bad[0] = b'X';
        assert!(exact(&bad, "a", 10).is_none());
        let mut bad = idx.clone();
        bad[8] = 2; // version
        assert!(exact(&bad, "a", 10).is_none());
        let mut bad = idx;
        bad[20] = 25; // recSize
        assert!(exact(&bad, "a", 10).is_none());
    }

    #[test]
    fn exact_walks_equal_keys_until_limit() {
        let p = pack(&[("a", "ab", 9, 1), ("b", "ab", 8, 2), ("c", "ab", 7, 3)]);
        let rows = parse_pack(&p).unwrap();
        let idx = build_index(&rows).unwrap();
        assert_eq!(exact(&idx, "ab", 10).unwrap(), vec!["a", "b", "c"]);
        assert_eq!(exact(&idx, "ab", 2).unwrap(), vec!["a", "b"]);
    }

    #[test]
    fn prefix_golden_and_slots() {
        let p = pack(&[("我们", "trwu", 10, 1), ("你们", "wqvb", 5, 2)]);
        let rows = parse_pack(&p).unwrap();
        let pfx = build_prefix(&rows);
        // 6 prefixes: t, tr, trw, w, wq, wqv
        assert_eq!(pfx.len(), 32 + 6 * 108);
        assert_eq!(&pfx[0..8], b"CYIMEPFX");
        assert_eq!(u32_at(&pfx, 8), 1);
        assert_eq!(u32_at(&pfx, 12), 6);
        assert_eq!(u32_at(&pfx, 16), 108);
        // entry 0 = "t" -> row 0; entry 3 = "w" -> row 1
        assert_eq!(&pfx[32..40], b"t\0\0\0\0\0\0\0");
        assert_eq!(u16_at(&pfx, 32 + 8), 1);
        assert_eq!(slot(&pfx, 0, 0), 0);
        assert_eq!(slot(&pfx, 0, 1), PFX_UNUSED);
        assert_eq!(&pfx[32 + 3 * 108..32 + 3 * 108 + 8], b"w\0\0\0\0\0\0\0");
        assert_eq!(slot(&pfx, 3, 0), 1);
        assert_eq!(slot(&pfx, 3, 23), PFX_UNUSED);
    }

    #[test]
    fn prefix_order_len_then_weight_then_ord() {
        let p = pack(&[
            ("x", "abcd", 5, 1),
            ("y", "abc", 9, 2),
            ("z", "abc", 9, 3),
        ]);
        let rows = parse_pack(&p).unwrap();
        let pfx = build_prefix(&rows);
        // Sorted prefixes: a, ab, abc. Entry 0 ("a") gets all 3 rows:
        // len 3 first (y idx1, z idx2, same weight 9 -> ord asc), then len 4 x idx0.
        assert_eq!(&pfx[32..40], b"a\0\0\0\0\0\0\0");
        assert_eq!(u16_at(&pfx, 32 + 8), 3);
        assert_eq!(slot(&pfx, 0, 0), 1);
        assert_eq!(slot(&pfx, 0, 1), 2);
        assert_eq!(slot(&pfx, 0, 2), 0);
        assert_eq!(slot(&pfx, 0, 3), PFX_UNUSED);
    }

    #[test]
    fn prefix_skips_non_lowercase_codes() {
        let p = pack(&[
            ("a", "AB", 1, 1),
            ("b", "a1", 1, 2),
            ("c", "", 1, 3),
            ("d", "abcdefghi", 1, 4),
            ("e", "ab", 1, 5),
        ]);
        let rows = parse_pack(&p).unwrap();
        let pfx = build_prefix(&rows);
        // Only "ab" (idx 4) yields one prefix "a".
        assert_eq!(u32_at(&pfx, 12), 1);
        assert_eq!(pfx.len(), 32 + 108);
        assert_eq!(slot(&pfx, 0, 0), 4);
    }

    #[test]
    fn pack_roundtrip_and_rejects_truncation() {
        let p = pack(&[("中文", "zh", -3, -4)]);
        let rows = parse_pack(&p).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].text, "中文");
        assert_eq!(rows[0].code, "zh");
        assert_eq!(rows[0].weight, -3);
        assert_eq!(rows[0].ord, -4);
        assert!(parse_pack(&p[..p.len() - 1]).is_none());
        let mut extra = p.clone();
        extra.push(0);
        assert!(parse_pack(&extra).is_none());
        assert!(parse_pack(&[]).is_none());
    }

    #[test]
    fn images_split_matches_direct_builders() {
        let p = pack(&[("我们", "trwu", 10, 1), ("你们", "wqvb", 5, 2)]);
        let rows = parse_pack(&p).unwrap();
        let want_idx = build_index(&rows).unwrap();
        let want_pfx = build_prefix(&rows);
        let blob = build_images(&p).unwrap();
        let n = i32::from_be_bytes([blob[0], blob[1], blob[2], blob[3]]) as usize;
        assert_eq!(n, want_idx.len());
        assert_eq!(&blob[4..4 + n], want_idx.as_slice());
        assert_eq!(&blob[4 + n..], want_pfx.as_slice());
    }
}
