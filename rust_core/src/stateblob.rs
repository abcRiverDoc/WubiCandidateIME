//! v4.1.16 (Rust 化): `DictEngine.serializeUserState` — the state blob
//! encoder. Mirrors the Java writer record-for-record; the format is the one
//! `crate::state::parse_blob` reads:
//!
//! ```text
//! C\t<esc(common)>
//! D\t<esc(text)>                         deleted (set)
//! F\t<esc(text)>                         forceCommon (set)
//! E\t<esc(text)>                         forceExtended (set)
//! A\t<esc(text)>\t<esc(code)>            adds (weight DESC)
//! P\t<esc(text)>\t<esc(code)>            permanent words (weight DESC)
//! L\t<esc(code)>\t<esc(text)>            learned (weight DESC, <=30 per code)
//! R\t<esc(code)>\t<esc(text)>\t<pos>     position records (pos ASC)
//! ```
//!
//! Inputs arrive already ordered from Java:
//!   * deleted / force_common / force_ext: string sets (order-insensitive);
//!   * adds / perm: flat `(text, code)` pairs in list order;
//!   * learned: flat `(code, text)` pairs in map-entry + value order;
//!   * pos: flat `(code, text, pos-decimal)` triples in pos ASC order.
//! Odd-length flat arrays return `None` (Java falls back to its writer).

use crate::state::escape;

pub struct StateBlobInput<'a> {
    pub common: &'a str,
    pub deleted: &'a [String],
    pub force_common: &'a [String],
    pub force_ext: &'a [String],
    pub adds: &'a [String],
    pub perm: &'a [String],
    pub learned: &'a [String],
    pub pos: &'a [String],
}

fn line_str(b: &mut String, kind: char, value: &str) {
    b.push(kind);
    b.push('\t');
    b.push_str(&escape(value));
    b.push('\n');
}

pub fn encode(inp: &StateBlobInput) -> Option<Vec<u8>> {
    if inp.adds.len() % 2 != 0 || inp.perm.len() % 2 != 0
        || inp.learned.len() % 2 != 0 || inp.pos.len() % 3 != 0
    {
        return None;
    }
    let mut b = String::with_capacity(24576);
    b.push('C');
    b.push('\t');
    b.push_str(&escape(inp.common));
    b.push('\n');
    for t in inp.deleted {
        line_str(&mut b, 'D', t);
    }
    for t in inp.force_common {
        line_str(&mut b, 'F', t);
    }
    for t in inp.force_ext {
        line_str(&mut b, 'E', t);
    }
    for i in 0..inp.adds.len() / 2 {
        b.push('A');
        b.push('\t');
        b.push_str(&escape(&inp.adds[i * 2]));
        b.push('\t');
        b.push_str(&escape(&inp.adds[i * 2 + 1]));
        b.push('\n');
    }
    for i in 0..inp.perm.len() / 2 {
        b.push('P');
        b.push('\t');
        b.push_str(&escape(&inp.perm[i * 2]));
        b.push('\t');
        b.push_str(&escape(&inp.perm[i * 2 + 1]));
        b.push('\n');
    }
    for i in 0..inp.learned.len() / 2 {
        b.push('L');
        b.push('\t');
        b.push_str(&escape(&inp.learned[i * 2]));
        b.push('\t');
        b.push_str(&escape(&inp.learned[i * 2 + 1]));
        b.push('\n');
    }
    for i in 0..inp.pos.len() / 3 {
        b.push('R');
        b.push('\t');
        b.push_str(&escape(&inp.pos[i * 3]));
        b.push('\t');
        b.push_str(&escape(&inp.pos[i * 3 + 1]));
        b.push('\t');
        b.push_str(&inp.pos[i * 3 + 2]);
        b.push('\n');
    }
    Some(b.into_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sv(v: &[&str]) -> Vec<String> {
        v.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn golden_record_order_and_layout() {
        let inp = StateBlobInput {
            common: "abc",
            deleted: &sv(&["bad"]),
            force_common: &sv(&["good"]),
            force_ext: &sv(&["ext"]),
            adds: &sv(&["我们", "trwu"]),
            perm: &sv(&["perm", "abcd"]),
            learned: &sv(&["code", "learnt"]),
            pos: &sv(&["code", "text", "3"]),
        };
        let bytes = encode(&inp).expect("encode");
        let text = String::from_utf8(bytes).unwrap();
        assert_eq!(
            text,
            "C\tabc\nD\tbad\nF\tgood\nE\text\nA\t我们\ttrwu\nP\tperm\tabcd\nL\tcode\tlearnt\nR\tcode\ttext\t3\n"
        );
    }

    #[test]
    fn escaping_roundtrips_backslash_tab_newline() {
        let inp = StateBlobInput {
            common: "x",
            deleted: &sv(&["a\tb\nc\\d"]),
            force_common: &[],
            force_ext: &[],
            adds: &[],
            perm: &[],
            learned: &[],
            pos: &[],
        };
        let text = String::from_utf8(encode(&inp).unwrap()).unwrap();
        assert_eq!(text, "C\tx\nD\ta\\tb\\nc\\\\d\n");
        assert_eq!(crate::state::unescape("a\\tb\\nc\\\\d"), "a\tb\nc\\d");
    }

    #[test]
    fn odd_flat_arrays_are_rejected() {
        let mk = |adds: &[&str], perm: &[&str], learned: &[&str], pos: &[&str]| {
            let (a, p, l, q) = (sv(adds), sv(perm), sv(learned), sv(pos));
            let inp = StateBlobInput {
                common: "x",
                deleted: &[],
                force_common: &[],
                force_ext: &[],
                adds: &a,
                perm: &p,
                learned: &l,
                pos: &q,
            };
            encode(&inp).is_none()
        };
        assert!(mk(&["only"], &[], &[], &[]));
        assert!(mk(&[], &["only"], &[], &[]));
        assert!(mk(&[], &[], &["only"], &[]));
        assert!(mk(&[], &[], &[], &["c", "t"]));
        assert!(!mk(&["t", "c"], &["t", "c"], &["c", "t"], &["c", "t", "1"]));
    }

    #[test]
    fn empty_state_is_just_the_common_record() {
        let inp = StateBlobInput {
            common: "",
            deleted: &[],
            force_common: &[],
            force_ext: &[],
            adds: &[],
            perm: &[],
            learned: &[],
            pos: &[],
        };
        assert_eq!(encode(&inp).unwrap(), b"C\t\n".to_vec());
    }

    #[test]
    fn roundtrips_through_state_parse_blob() {
        // parse_blob refuses fewer than 1000 common chars (safety floor).
        let chars: Vec<String> = (0u32..1200)
            .map(|i| char::from_u32(0x4E00 + i).unwrap().to_string())
            .collect();
        let common = chars.join("\u{1}");
        let inp = StateBlobInput {
            common: &common,
            deleted: &sv(&["删\t除"]),
            force_common: &sv(&["常"]),
            force_ext: &sv(&["扩"]),
            adds: &sv(&["我们", "trwu", "你们", "wqvb"]),
            perm: &sv(&["词", "abcd"]),
            learned: &sv(&["trwu", "我们", "trwu", "我"]),
            pos: &sv(&["trwu", "我们", "2"]),
        };
        let bytes = encode(&inp).expect("encode");
        let st = crate::state::parse_blob(&bytes).expect("parse_blob accepts");
        assert_eq!(st.common.len(), 1200);
        assert!(st.deleted.contains("删\t除"));
        assert!(st.force_common.contains("常"));
        assert!(st.force_ext.contains("扩"));
        assert_eq!(st.adds, vec![("我们".to_string(), "trwu".to_string()),
                                 ("你们".to_string(), "wqvb".to_string())]);
        assert_eq!(st.perm, vec![("词".to_string(), "abcd".to_string())]);
        assert_eq!(st.learned.get("trwu").map(|v| v.as_slice()),
                   Some(&["我们".to_string(), "我".to_string()][..]));
        assert_eq!(st.pos, vec![("trwu".to_string(), "我们".to_string(), 2)]);
    }
}
