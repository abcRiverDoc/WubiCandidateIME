//! v4.1.10 (Rust 化): ClipVault plaintext byte format (serialize/deserialize).
//!
//! Mirrors `ClipVault.java` exactly — AES-GCM + Keystore stay in Java, only
//! the `DataOutputStream` payload moves here:
//!
//! ```text
//! i32 version (= 1)
//! recent list: i32 n (<= 20), then n × [ i32 byteLen, UTF-8 bytes ]
//! pinned list: i32 n (<= 40), then n × [ i32 byteLen, UTF-8 bytes ]
//! ```
//!
//! All integers are big-endian (`DataOutputStream`). Each entry is capped at
//! 400 UTF-16 units BEFORE UTF-8 encoding (`String.substring(0, 400)` then
//! `getBytes("UTF-8")`), so a surrogate pair cut in half encodes as `'?'`
//! (0x3F) — exactly what Java's UTF-8 encoder does for a dangling surrogate.
//! A null element is written as the empty string.
//!
//! `decode` is strict: version must be 1, every count/length bound must hold
//! and the declared bytes must be fully present. Anything else returns `None`
//! so the Java wrapper falls back to its frozen `DataInputStream` code (which
//! reproduces the legacy early-return / EOF-exception behaviour). Trailing
//! bytes after the two lists are ignored, like the Java reader.

pub const MAX_ENTRIES: usize = 20;
pub const MAX_ENTRY_CHARS: usize = 400;
pub const MAX_PINNED: usize = 40;
/// Java guard: `if (len < 0 || len > MAX_ENTRY_CHARS * 4) return;`
pub const MAX_ENTRY_BYTES: usize = MAX_ENTRY_CHARS * 4;

pub const FORMAT_VERSION: i32 = 1;

fn write_i32(out: &mut Vec<u8>, v: i32) {
    out.extend_from_slice(&v.to_be_bytes());
}

/// Java `String.getBytes("UTF-8")` on the first `cap` UTF-16 units.
fn utf16_capped_utf8(s: &str, cap: usize) -> Vec<u8> {
    let units: Vec<u16> = s.encode_utf16().collect();
    let end = units.len().min(cap);
    let mut out: Vec<u8> = Vec::new();
    let mut i = 0usize;
    while i < end {
        let u = units[i];
        if (0xD800..=0xDBFF).contains(&u)
            && i + 1 < end
            && (0xDC00..=0xDFFF).contains(&units[i + 1])
        {
            let cp = 0x1_0000u32
                + (((u as u32) - 0xD800) << 10)
                + ((units[i + 1] as u32) - 0xDC00);
            if let Some(ch) = char::from_u32(cp) {
                let mut buf = [0u8; 4];
                out.extend_from_slice(ch.encode_utf8(&mut buf).as_bytes());
            } else {
                out.push(b'?');
            }
            i += 2;
            continue;
        }
        if (0xD800..=0xDFFF).contains(&u) {
            // Dangling surrogate: Java's UTF-8 encoder substitutes '?'.
            out.push(b'?');
        } else if let Some(ch) = char::from_u32(u as u32) {
            let mut buf = [0u8; 4];
            out.extend_from_slice(ch.encode_utf8(&mut buf).as_bytes());
        }
        i += 1;
    }
    out
}

fn write_list(out: &mut Vec<u8>, src: &[String], cap: usize) {
    let n = src.len().min(cap);
    write_i32(out, n as i32);
    for s in src.iter().take(n) {
        let bytes = utf16_capped_utf8(s, MAX_ENTRY_CHARS);
        write_i32(out, bytes.len() as i32);
        out.extend_from_slice(&bytes);
    }
}

/// Serialise both lists (Java `serialize`): version + recent + pinned.
pub fn encode(recent: &[String], pinned: &[String]) -> Vec<u8> {
    let mut out: Vec<u8> = Vec::new();
    write_i32(&mut out, FORMAT_VERSION);
    write_list(&mut out, recent, MAX_ENTRIES);
    write_list(&mut out, pinned, MAX_PINNED);
    out
}

struct Cursor<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> Cursor<'a> {
    fn i32(&mut self) -> Option<i32> {
        if self.pos + 4 > self.data.len() {
            return None;
        }
        let mut b = [0u8; 4];
        b.copy_from_slice(&self.data[self.pos..self.pos + 4]);
        self.pos += 4;
        Some(i32::from_be_bytes(b))
    }

    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.pos.checked_add(n)?;
        if end > self.data.len() {
            return None;
        }
        let s = &self.data[self.pos..end];
        self.pos = end;
        Some(s)
    }
}

fn read_list(cur: &mut Cursor, cap: usize) -> Option<Vec<String>> {
    let n = cur.i32()?;
    if n < 0 || (n as usize) > cap {
        return None;
    }
    let n = n as usize;
    let mut out: Vec<String> = Vec::with_capacity(n);
    for _ in 0..n {
        let len = cur.i32()?;
        if len < 0 || (len as usize) > MAX_ENTRY_BYTES {
            return None;
        }
        let b = cur.take(len as usize)?;
        // Java `new String(b, "UTF-8")`: malformed sequences become U+FFFD.
        out.push(String::from_utf8_lossy(b).into_owned());
    }
    Some(out)
}

/// Strict decode of a version-1 payload; `None` = let the Java fallback run.
pub fn decode(plain: &[u8]) -> Option<(Vec<String>, Vec<String>)> {
    let mut cur = Cursor { data: plain, pos: 0 };
    if cur.i32()? != FORMAT_VERSION {
        return None;
    }
    let recent = read_list(&mut cur, MAX_ENTRIES)?;
    let pinned = read_list(&mut cur, MAX_PINNED)?;
    Some((recent, pinned))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(b: &[u8]) -> String {
        let mut s = String::new();
        for x in b {
            s.push_str(&format!("{:02x}", x));
        }
        s
    }

    fn v(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn golden_bytes_and_roundtrip() {
        let recent = v(&["a", "bc"]);
        let pinned = v(&["中文"]);
        let enc = encode(&recent, &pinned);
        // version | recent n=2 | "a" | "bc" | pinned n=1 | "中文"
        assert_eq!(
            hex(&enc),
            "000000010000000200000001610000000262630000000100000006e4b8ade69687"
        );
        assert_eq!(decode(&enc), Some((recent, pinned)));

        // Empty lists: version + 0 + 0.
        let empty = encode(&[], &[]);
        assert_eq!(hex(&empty), "000000010000000000000000");
        assert_eq!(decode(&empty), Some((Vec::new(), Vec::new())));

        // Trailing bytes after both lists are ignored (like the Java reader).
        let mut extra = enc.clone();
        extra.push(0xFF);
        assert_eq!(decode(&extra).unwrap().0, v(&["a", "bc"]));
    }

    #[test]
    fn caps_and_truncation() {
        // 25 recent -> only 20 written; 45 pinned -> only 40 written.
        let recent: Vec<String> = (0..25).map(|i| format!("r{}", i)).collect();
        let pinned: Vec<String> = (0..45).map(|i| format!("p{}", i)).collect();
        let (dr, dp) = decode(&encode(&recent, &pinned)).unwrap();
        assert_eq!(dr.len(), 20);
        assert_eq!(dr[0], "r0");
        assert_eq!(dr[19], "r19");
        assert_eq!(dp.len(), 40);
        assert_eq!(dp[39], "p39");

        // 500 ASCII chars -> capped to 400 UTF-16 units.
        let long = "x".repeat(500);
        let (r, _) = decode(&encode(std::slice::from_ref(&long), &[])).unwrap();
        assert_eq!(r[0].len(), 400);
        assert_eq!(r[0], "x".repeat(400));

        // 500 CJK chars -> 400 chars = 1200 UTF-8 bytes (<= 1600).
        let cjk = "中".repeat(500);
        let (r, _) = decode(&encode(&[cjk], &[])).unwrap();
        assert_eq!(r[0].chars().count(), 400);
    }

    #[test]
    fn surrogate_boundary_matches_java_bytes() {
        // 398 ASCII + emoji (2 units) = 400 units -> emoji survives.
        let mut fits = "a".repeat(398);
        fits.push('😀');
        let (r, _) = decode(&encode(&[fits.clone()], &[])).unwrap();
        assert_eq!(r[0], fits);

        // 399 ASCII + emoji = 401 units -> cut at 400 leaves a dangling high
        // surrogate, which Java's UTF-8 encoder writes as '?'.
        let mut cut = "a".repeat(399);
        cut.push('😀');
        let enc = encode(&[cut], &[]);
        // Layout: 4 version + 4 recent count + 4 len + 400 bytes ("a"*399 + "?")
        // + 4 pinned count.
        assert_eq!(enc.len(), 4 + 4 + 4 + 400 + 4);
        assert_eq!(enc[enc.len() - 5], b'?');
        let (r, _) = decode(&enc).unwrap();
        assert_eq!(r[0].chars().count(), 400);
        assert!(r[0].ends_with('?'));
    }

    #[test]
    fn malformed_payloads_are_rejected() {
        assert!(decode(&[]).is_none());
        assert!(decode(b"\x00\x00\x00").is_none());

        let good = encode(&v(&["x"]), &v(&["y"]));

        // Wrong format version -> Java fallback decides (no-op in Java).
        let mut v2 = good.clone();
        v2[3] = 2;
        assert!(decode(&v2).is_none());

        // Truncated payload.
        assert!(decode(&good[..good.len() - 1]).is_none());

        // recent count 21 > MAX_ENTRIES.
        let mut too_many = Vec::new();
        write_i32(&mut too_many, 1);
        write_i32(&mut too_many, 21);
        assert!(decode(&too_many).is_none());

        // Entry length 1601 > MAX_ENTRY_CHARS * 4.
        let mut too_long = Vec::new();
        write_i32(&mut too_long, 1);
        write_i32(&mut too_long, 1);
        write_i32(&mut too_long, 1601);
        assert!(decode(&too_long).is_none());

        // Negative entry length.
        let mut neg = Vec::new();
        write_i32(&mut neg, 1);
        write_i32(&mut neg, 1);
        write_i32(&mut neg, -5);
        assert!(decode(&neg).is_none());

        // Invalid UTF-8 inside an otherwise valid entry -> U+FFFD (lossy).
        let mut bad_utf8 = Vec::new();
        write_i32(&mut bad_utf8, 1);
        write_i32(&mut bad_utf8, 1);
        write_i32(&mut bad_utf8, 2);
        bad_utf8.extend_from_slice(&[0xFF, 0x41]);
        write_i32(&mut bad_utf8, 0);
        let (r, p) = decode(&bad_utf8).unwrap();
        assert_eq!(r.len(), 1);
        assert!(r[0].ends_with('A'));
        assert!(r[0].starts_with('\u{FFFD}'));
        assert!(p.is_empty());
    }
}
