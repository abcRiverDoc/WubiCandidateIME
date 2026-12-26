//! Serialization of the Java `DictEngine.UserState` snapshot across JNI.
//!
//! The blob is UTF-8 text, one record per line, fields separated by TAB:
//!
//! ```text
//! C\t<common chars joined by \u{1}>     GB2312 set (one record)
//! D\t<text>                            deleted
//! F\t<text>                            forceCommon
//! E\t<text>                            forceExt
//! A\t<text>\t<code>                    adds (weight DESC)
//! P\t<text>\t<code>                    permanent words (weight DESC)
//! L\t<code>\t<text>                    learned (weight DESC, <=30 per code)
//! R\t<code>\t<text>\t<pos>             explicit position records
//! ```
//!
//! Backslash / TAB / newline inside user text are escaped as `\\`, `\t`,
//! `\n`, so arbitrary user-created phrases round-trip safely. An unknown
//! record makes the whole parse fail, which deliberately disables the native
//! fast path instead of serving candidates from a partially understood state.
//!
//! This module is platform-independent on purpose: `verify_state_bridge.rs`
//! exercises exactly the same parser that the Android JNI bridge uses.

use crate::pipeline::UserState;

/// Separator inside the `C` record; cannot collide with escaped user text.
pub const SEP: char = '\u{1}';

pub fn escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 8);
    for ch in s.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '\t' => out.push_str("\\t"),
            '\n' => out.push_str("\\n"),
            _ => out.push(ch),
        }
    }
    out
}

pub fn unescape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut it = s.chars();
    while let Some(ch) = it.next() {
        if ch != '\\' {
            out.push(ch);
            continue;
        }
        match it.next() {
            Some('t') => out.push('\t'),
            Some('n') => out.push('\n'),
            Some('\\') => out.push('\\'),
            Some(other) => {
                out.push('\\');
                out.push(other);
            }
            None => out.push('\\'),
        }
    }
    out
}

/// `None` means: do NOT use the native pipeline this session.
///
/// v6.6.674 (weasel-rs self-stabilization): every record must carry exactly
/// its declared field count and non-empty values. A truncated / half-written
/// blob is rejected as a whole instead of installing rows with empty text or
/// code (fail-closed, same policy as unknown record kinds).
pub fn parse_blob(bytes: &[u8]) -> Option<UserState> {
    let text = std::str::from_utf8(bytes).ok()?;
    let mut st = UserState::default();
    let mut saw_common = false;
    for line in text.split('\n') {
        if line.is_empty() {
            continue;
        }
        let mut f = line.split('\t');
        let kind = f.next().unwrap_or("");
        let a = f.next();
        let b = f.next();
        let c = f.next();
        let extra = f.next();
        match kind {
            "C" => {
                let a = nonempty(a)?;
                if b.is_some() || c.is_some() || extra.is_some() {
                    return None;
                }
                let blob = unescape(a);
                for ch in blob.split(SEP) {
                    if !ch.is_empty() {
                        st.common.insert(ch.to_string());
                    }
                }
                saw_common = true;
            }
            "D" | "F" | "E" => {
                let a = nonempty(a)?;
                if b.is_some() || c.is_some() || extra.is_some() {
                    return None;
                }
                let v = unescape(a);
                match kind {
                    "D" => {
                        st.deleted.insert(v);
                    }
                    "F" => {
                        st.force_common.insert(v);
                    }
                    _ => {
                        st.force_ext.insert(v);
                    }
                }
            }
            "A" | "P" => {
                let a = nonempty(a)?;
                let b = nonempty(b)?;
                if c.is_some() || extra.is_some() {
                    return None;
                }
                let row = (unescape(a), unescape(b));
                if kind == "A" {
                    st.adds.push(row);
                } else {
                    st.perm.push(row);
                }
            }
            "L" => {
                let a = nonempty(a)?;
                let b = nonempty(b)?;
                if c.is_some() || extra.is_some() {
                    return None;
                }
                st.learned
                    .entry(unescape(a))
                    .or_insert_with(Vec::new)
                    .push(unescape(b));
            }
            "R" => {
                let a = nonempty(a)?;
                let b = nonempty(b)?;
                let c = nonempty(c)?;
                if extra.is_some() {
                    return None;
                }
                let pos: i32 = c.parse().ok()?;
                st.pos.push((unescape(a), unescape(b), pos));
            }
            _ => return None,
        }
    }
    // Without the GB2312 set, single-character filtering would erase almost
    // every candidate. A truncated / failed split.db load is equally dangerous.
    // Refuse to enable the fast path in either case.
    if !saw_common || st.common.len() < 1000 {
        return None;
    }
    Some(st)
}

fn nonempty(opt: Option<&str>) -> Option<&str> {
    match opt {
        Some(s) if !s.is_empty() => Some(s),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn valid_blob() -> Vec<u8> {
        let common = (0u32..1200)
            .map(|i| char::from_u32(0x4E00 + i).unwrap().to_string())
            .collect::<Vec<_>>()
            .join("\u{1}");
        format!(
            "C\t{}\nD\t删\nF\t常\nE\t扩\nA\t我们\ttrwu\nP\t词\tabcd\nL\ttrwu\t我们\nR\ttrwu\t我们\t2\n",
            common
        )
        .into_bytes()
    }

    #[test]
    fn parse_blob_rejects_truncated_or_malformed_records() {
        let blob = valid_blob();
        let text = std::str::from_utf8(&blob).unwrap();
        let full = parse_blob(&blob).expect("valid blob parses");
        assert_eq!(full.adds.len(), 1);
        assert_eq!(full.perm.len(), 1);
        assert_eq!(full.pos, vec![("trwu".to_string(), "我们".to_string(), 2)]);

        // Every char-boundary truncation either fails closed (None) or yields
        // a coherent state: never an entry with empty text/code, and a partial
        // record can never be installed silently.
        let mut checked = 0usize;
        for (idx, _) in text
            .char_indices()
            .chain(std::iter::once((text.len(), ' ')))
        {
            if !text.is_char_boundary(idx) {
                continue;
            }
            checked += 1;
            if let Some(st) = parse_blob(&blob[..idx]) {
                for (t, c) in st.adds.iter().chain(st.perm.iter()) {
                    assert!(!t.is_empty() && !c.is_empty(), "empty row at {idx}");
                }
                for (code, texts) in &st.learned {
                    assert!(!code.is_empty(), "empty learned code at {idx}");
                    assert!(texts.iter().all(|t| !t.is_empty()), "empty learned text at {idx}");
                }
                for (c, t, _) in &st.pos {
                    assert!(!c.is_empty() && !t.is_empty(), "empty pos row at {idx}");
                }
            }
        }
        assert!(checked > 100, "truncation sweep actually ran");

        // Specific malformed tails must be rejected outright.
        let cases: [&[u8]; 7] = [
            "A\t我\t".as_bytes(),                 // truncated code field
            "A\t我们\t\ttrwu\n".as_bytes(),       // empty text field
            "A\ttrwu\n".as_bytes(),               // missing code field
            "A\t我们\ttrwu\textra\n".as_bytes(),  // extra field
            "R\tc\tt\tnot-a-number\n".as_bytes(), // non-numeric position
            "R\tc\tt\n".as_bytes(),               // missing position field
            "Z\tunknown\n".as_bytes(),            // unknown record kind
        ];
        for tail in cases {
            let mut bad = blob.clone();
            bad.extend_from_slice(tail);
            assert!(
                parse_blob(&bad).is_none(),
                "malformed tail must fail closed: {:?}",
                String::from_utf8_lossy(tail)
            );
        }
        // Invalid UTF-8 is rejected without panicking.
        assert!(parse_blob(&[0xff, 0xfe, 0x00, b'C']).is_none());
    }
}
