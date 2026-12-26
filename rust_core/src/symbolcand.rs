//! v4.1.15 (Rust 化): `WubiInputMethod.symbolCandidates` — the "/xx" symbol
//! quick-input guide.
//!
//! Mirrors the Java loop over the merged `Symbols` table (insertion-ordered):
//!   * `tail = code.substring(1)` (the leading `/` stripped);
//!   * empty tail: the three literal glyphs `\`, `／`, `＼` (empty code) plus
//!     every category key (code = key, comment `符号`);
//!   * exact `/xx` category: its symbols in order (code = `/xx`, no comment);
//!   * otherwise every category key starting with `/` + tail (code = key,
//!     comment `符号`).
//!
//! The ordered table is pushed once by `Symbols.load` from Java in the same
//! flat form as `symbolsParse` (`[key, count, sym..., ...]`); an unloaded or
//! failed slot returns `None` so Java keeps its own map loop.

use std::sync::{Mutex, OnceLock};

pub struct SymbolCand {
    pub text: String,
    pub code: String,
    /// Empty string = Java `null` comment.
    pub comment: String,
}

pub struct SymbolTable {
    pub entries: Vec<(String, Vec<String>)>,
}

static TABLE: OnceLock<Mutex<Option<SymbolTable>>> = OnceLock::new();

fn slot() -> &'static Mutex<Option<SymbolTable>> {
    TABLE.get_or_init(|| Mutex::new(None))
}

/// Load the merged ordered table from flat `[key, count, syms...]` rows.
pub fn load_flat(flat: &[String]) -> bool {
    let mut entries: Vec<(String, Vec<String>)> = Vec::new();
    let mut i = 0usize;
    while i < flat.len() {
        if i + 1 >= flat.len() {
            return false;
        }
        let key = flat[i].clone();
        let n: usize = match flat[i + 1].parse() {
            Ok(v) => v,
            Err(_) => return false,
        };
        i += 2;
        if n > flat.len() - i {
            return false;
        }
        let syms: Vec<String> = flat[i..i + n].to_vec();
        i += n;
        entries.push((key, syms));
    }
    if entries.is_empty() {
        return false;
    }
    let mut guard = match slot().lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(),
    };
    *guard = Some(SymbolTable { entries });
    true
}

fn candidates_in(t: &SymbolTable, code: &str) -> Vec<SymbolCand> {
    let mut out: Vec<SymbolCand> = Vec::new();
    // Java: String tail = code.substring(1);
    let tail: String = code.chars().skip(1).collect();
    if tail.is_empty() {
        out.push(SymbolCand {
            text: "\\".to_string(),
            code: String::new(),
            comment: String::new(),
        });
        out.push(SymbolCand {
            text: "／".to_string(),
            code: String::new(),
            comment: String::new(),
        });
        out.push(SymbolCand {
            text: "＼".to_string(),
            code: String::new(),
            comment: String::new(),
        });
        for (k, _) in &t.entries {
            out.push(SymbolCand {
                text: k.clone(),
                code: k.clone(),
                comment: "符号".to_string(),
            });
        }
        return out;
    }
    let exact = format!("/{}", tail);
    if let Some((_, syms)) = t.entries.iter().find(|(k, _)| *k == exact) {
        for s in syms {
            out.push(SymbolCand {
                text: s.clone(),
                code: exact.clone(),
                comment: String::new(),
            });
        }
        return out;
    }
    for (k, _) in &t.entries {
        if k.starts_with(&exact) {
            out.push(SymbolCand {
                text: k.clone(),
                code: k.clone(),
                comment: "符号".to_string(),
            });
        }
    }
    out
}

/// Flat triples `[text, code, comment, ...]` from the loaded slot. `None` when
/// no table is loaded (Java falls back to its own `symbols` map).
pub fn candidates_flat(code: &str) -> Option<Vec<String>> {
    let guard = match slot().lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(),
    };
    let t = (*guard).as_ref()?;
    let cands = candidates_in(t, code);
    let mut out: Vec<String> = Vec::with_capacity(cands.len() * 3);
    for c in cands {
        out.push(c.text);
        out.push(c.code);
        out.push(c.comment);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn table() -> SymbolTable {
        SymbolTable {
            entries: vec![
                ("/xl".to_string(), vec!["α".to_string(), "β".to_string()]),
                ("/xh".to_string(), vec!["♠".to_string()]),
                ("/fh".to_string(), vec!["※".to_string()]),
            ],
        }
    }

    #[test]
    fn local_table_exact_prefix_and_unknown() {
        let t = table();
        let exact = candidates_in(&t, "/xl");
        assert_eq!(exact.len(), 2);
        assert_eq!(exact[0].text, "α");
        assert_eq!(exact[0].code, "/xl");
        assert_eq!(exact[0].comment, "");

        let prefix = candidates_in(&t, "/x");
        assert_eq!(prefix.len(), 2);
        assert_eq!(prefix[0].text, "/xl");
        assert_eq!(prefix[0].comment, "符号");
        assert_eq!(prefix[1].text, "/xh");

        assert!(candidates_in(&t, "/zzz").is_empty());
    }

    #[test]
    fn local_table_empty_tail_lists_literals_then_keys() {
        let t = table();
        let all = candidates_in(&t, "/");
        assert_eq!(all.len(), 3 + 3);
        assert_eq!(all[0].text, "\\");
        assert_eq!(all[0].code, "");
        assert_eq!(all[0].comment, "");
        assert_eq!(all[1].text, "／");
        assert_eq!(all[2].text, "＼");
        assert_eq!(all[3].text, "/xl");
        assert_eq!(all[3].code, "/xl");
        assert_eq!(all[3].comment, "符号");
        assert_eq!(all[5].text, "/fh");
    }

    #[test]
    fn load_flat_rejects_bad_shapes() {
        assert!(!load_flat(&[]));
        assert!(!load_flat(&["/xl".to_string()]));
        assert!(!load_flat(&["/xl".to_string(), "x".to_string()]));
        assert!(!load_flat(&["/xl".to_string(), "2".to_string(), "α".to_string()]));
    }

    #[test]
    fn slot_load_then_query_flat_triples() {
        let flat: Vec<String> = vec!["/xl", "2", "α", "β", "/fh", "1", "※"]
            .into_iter()
            .map(|s| s.to_string())
            .collect();
        assert!(load_flat(&flat));
        let rows = candidates_flat("/fh").expect("slot loaded");
        assert_eq!(rows, vec!["※", "/fh", ""]);
        let head = candidates_flat("/").expect("slot loaded");
        assert_eq!(head.len(), (3 + 2) * 3);
        assert_eq!(&head[0..3], &["\\", "", ""]);
        assert_eq!(&head[9..12], &["/xl", "/xl", "符号"]);
        assert_eq!(&head[12..15], &["/fh", "/fh", "符号"]);
        let pref = candidates_flat("/x").expect("slot loaded");
        assert_eq!(pref, vec!["/xl", "/xl", "符号"]);
        assert!(candidates_flat("/none").expect("slot loaded").is_empty());
    }
}
