//! v4.1.13 (Rust 化): `DictManager.importYaml` batch-import text parsing.
//!
//! Mirrors `DictManager.java` unit-for-unit:
//!   * `read_lines` = `BufferedReader.readLine()` + first-line BOM strip;
//!   * header scan: first `...` stops the header (`body_start = i + 1`),
//!     any `columns:` line fills the column list via `parseColumns`
//!     (`[text, code]` flow form, `key: value`, or `- item` lines);
//!   * body lines: skip empty/`#`, split by tab (keep empties) or by ASCII
//!     whitespace runs, need >= 2 fields; declared columns select text/code/
//!     weight, undeclared guesses `code text` when field 0 is code-like and
//!     field 1 has non-ASCII, else `text code`;
//!   * text/code trimmed, code lowercased, empty pairs skipped, weight parse
//!     failure -> 0.
//!
//! The SQLite `permanentAdd` calls stay in Java; the JNI flat form is
//! `[text, code, weight, text, code, weight, ...]`.

fn trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

/// `BufferedReader.readLine()` + first-line BOM strip (no extra CR strip).
fn read_lines(text: &str) -> Vec<String> {
    let bytes = text.as_bytes();
    let mut out: Vec<String> = Vec::new();
    let mut start = 0usize;
    let mut i = 0usize;
    let mut first = true;
    while i < bytes.len() {
        let c = bytes[i];
        if c == b'\n' || c == b'\r' {
            let mut line = &text[start..i];
            if first {
                first = false;
                if let Some(rest) = line.strip_prefix('\u{FEFF}') {
                    line = rest;
                }
            }
            out.push(line.to_string());
            if c == b'\r' && i + 1 < bytes.len() && bytes[i + 1] == b'\n' {
                i += 1;
            }
            i += 1;
            start = i;
        } else {
            i += 1;
        }
    }
    if start < bytes.len() {
        let mut line = &text[start..];
        if first {
            if let Some(rest) = line.strip_prefix('\u{FEFF}') {
                line = rest;
            }
        }
        out.push(line.to_string());
    }
    out
}

fn is_code_like(s: &str) -> bool {
    if s.is_empty() {
        return false;
    }
    s.chars().all(|c| c.is_ascii_alphanumeric())
}

fn has_non_ascii(s: &str) -> bool {
    s.chars().any(|c| (c as u32) > 127)
}

/// Java: tab present -> `split("\t", -1)`; else `trim(line).split("\s+")`.
fn split_fields(line: &str) -> Vec<String> {
    if line.contains('\t') {
        line.split('\t').map(|s| s.to_string()).collect()
    } else {
        trim(line)
            .split([' ', '\t', '\n', '\u{0B}', '\u{0C}', '\r'])
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .collect()
    }
}

/// `columns: [text, code]` or `columns:` followed by `- text` lines.
fn parse_columns(lines: &[String], start: usize) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let raw = lines.get(start).map(|s| s.as_str()).unwrap_or("");
    let val = trim(raw.get("columns:".len()..).unwrap_or(""));
    if val.starts_with('[') {
        let inner = match val.find(']') {
            Some(rb) => &val[1..rb],
            None => val.strip_prefix('[').unwrap_or(val),
        };
        for p in inner.split(',') {
            let mut s = trim(p);
            if s.len() >= 2 && s.as_bytes()[0] == b'"' && s.as_bytes()[s.len() - 1] == b'"' {
                s = &s[1..s.len() - 1];
            }
            if !s.is_empty() {
                out.push(s.to_string());
            }
        }
        return out;
    }
    if !val.is_empty() {
        out.push(val.to_string());
        return out;
    }
    for line in lines.iter().skip(start + 1) {
        let t = trim(line);
        if let Some(rest) = t.strip_prefix('-') {
            out.push(trim(rest).to_string());
        } else if !t.is_empty() && !t.starts_with('#') {
            break;
        }
    }
    out
}

pub struct ImportEntry {
    pub text: String,
    pub code: String,
    pub weight: i32,
}

pub fn parse_import(text: &str) -> Vec<ImportEntry> {
    let lines = read_lines(text);
    let mut body_start = 0usize;
    let mut columns: Vec<String> = Vec::new();
    for (i, line) in lines.iter().enumerate() {
        let t = trim(line);
        if t == "..." {
            body_start = i + 1;
            break;
        }
        if t.starts_with("columns:") {
            columns = parse_columns(&lines, i);
        }
    }
    let text_col = columns.iter().position(|c| c == "text").map(|i| i as i32).unwrap_or(-1);
    let code_col = columns.iter().position(|c| c == "code").map(|i| i as i32).unwrap_or(-1);
    let weight_col = columns.iter().position(|c| c == "weight").map(|i| i as i32).unwrap_or(-1);
    let declared = !columns.is_empty();
    let mut out: Vec<ImportEntry> = Vec::new();
    for line in lines.iter().skip(body_start) {
        let t = trim(line);
        if t.is_empty() || t.starts_with('#') {
            continue;
        }
        let p = split_fields(t);
        if p.len() < 2 {
            continue;
        }
        let mut tc = text_col;
        let mut cc = code_col;
        let wc = weight_col;
        if !declared {
            if is_code_like(&p[0]) && has_non_ascii(&p[1]) {
                tc = 1;
                cc = 0;
            } else {
                tc = 0;
                cc = 1;
            }
        }
        if tc < 0 || tc as usize >= p.len() {
            tc = 0;
        }
        if cc < 0 || cc as usize >= p.len() {
            cc = 1;
        }
        let text_v = trim(&p[tc as usize]);
        let code_v = trim(&p[cc as usize]).to_lowercase();
        if text_v.is_empty() || code_v.is_empty() {
            continue;
        }
        let mut weight: i32 = 0;
        if wc >= 0 && (wc as usize) < p.len() {
            if let Ok(w) = trim(&p[wc as usize]).parse::<i32>() {
                weight = w;
            }
        }
        out.push(ImportEntry {
            text: text_v.to_string(),
            code: code_v,
            weight,
        });
    }
    out
}

/// Flat JNI transport: `[text, code, weight, ...]`.
pub fn parse_import_flat(text: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for e in parse_import(text) {
        out.push(e.text);
        out.push(e.code);
        out.push(e.weight.to_string());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pairs(text: &str) -> Vec<(String, String, i32)> {
        parse_import(text)
            .into_iter()
            .map(|e| (e.text, e.code, e.weight))
            .collect()
    }

    #[test]
    fn declared_columns_block_form() {
        let yaml = concat!(
            "# exported\n",
            "columns:\n",
            "  - text\n",
            "  - code\n",
            "  - weight\n",
            "...\n",
            "我们\ttrwu\t100\n",
            "你好\twqvb\t50\n",
            "# comment\n",
            "\n",
            "单个\ta\n",
            "缺码\t\t5\n",
            "只有一列\n",
        );
        let got = pairs(yaml);
        assert_eq!(
            got,
            vec![
                ("我们".to_string(), "trwu".to_string(), 100),
                ("你好".to_string(), "wqvb".to_string(), 50),
                ("单个".to_string(), "a".to_string(), 0),
            ]
        );
    }

    #[test]
    fn flow_columns_and_lowercase_and_bad_weight() {
        let yaml = concat!(
            "columns: [\"text\", code, weight]\n",
            "...\n",
            "中文\tTRWU\t7\n",
            "词语\tABCD\tnotanumber\n",
        );
        let got = pairs(yaml);
        assert_eq!(
            got,
            vec![
                ("中文".to_string(), "trwu".to_string(), 7),
                ("词语".to_string(), "abcd".to_string(), 0),
            ]
        );
    }

    #[test]
    fn undeclared_columns_guess_both_orders() {
        // code-first: field 0 ascii code-like, field 1 non-ascii -> text=1 code=0
        let code_first = "...\nTRWU\t我们\t100\n";
        assert_eq!(pairs(code_first), vec![("我们".to_string(), "trwu".to_string(), 0)]);
        // text-first: default text=0 code=1, weight stays 0 (not declared)
        let text_first = "...\n我们\tTRWU\t100\n";
        assert_eq!(pairs(text_first), vec![("我们".to_string(), "trwu".to_string(), 0)]);
        // spaces instead of tabs
        let spaced = "...\n我们 trwu\n";
        assert_eq!(pairs(spaced), vec![("我们".to_string(), "trwu".to_string(), 0)]);
    }

    #[test]
    fn bom_first_line_and_flat_transport() {
        let yaml = "\u{FEFF}columns: [text, code]\n...\n我们\ttrwu\n";
        assert_eq!(pairs(yaml), vec![("我们".to_string(), "trwu".to_string(), 0)]);
        assert_eq!(
            parse_import_flat(yaml),
            vec!["我们", "trwu", "0"]
        );
        // Empty input -> no entries.
        assert!(pairs("").is_empty());
        // No "..." marker: body starts at line 0 (same as the Java loop).
        assert_eq!(
            pairs("我们\ttrwu\n"),
            vec![("我们".to_string(), "trwu".to_string(), 0)]
        );
    }

    #[test]
    fn parse_import_survives_truncated_and_garbled_yaml() {
        let yaml = concat!(
            "columns:\n  - text\n  - code\n  - weight\n",
            "...\n",
            "我们\ttrwu\t100\n",
            "你好\twqvb\t50\n",
        );
        assert_eq!(pairs(yaml).len(), 2);
        let body_start = yaml.find("...\n").map(|i| i + 4).unwrap_or(0);
        // Every char-boundary truncation (interrupted import / partial read)
        // must be panic-free and only ever yield non-empty text+code rows,
        // never more rows than the complete body once the header is passed.
        for (idx, _) in yaml
            .char_indices()
            .chain(std::iter::once((yaml.len(), ' ')))
        {
            if !yaml.is_char_boundary(idx) {
                continue;
            }
            let got = parse_import(&yaml[..idx]);
            if idx >= body_start {
                assert!(got.len() <= 2, "prefix at {idx} grew rows: {}", got.len());
            }
            for e in &got {
                assert!(!e.text.is_empty() && !e.code.is_empty(),
                        "empty entry at {idx}");
            }
        }
        // Garbled bodies (NULs, replacement chars, lone separators, huge
        // weights) are skipped per line without panicking.
        let bad = "\u{0}\u{fffd}\t\t\t\n我们\ttrwu\t999999999999999999999\n只有文本\n\t\n正常\tABCD\t7\n";
        let got = pairs(bad);
        assert!(got.iter().all(|(t, c, _)| !t.is_empty() && !c.is_empty()));
        assert_eq!(got.len(), 2);
        // Undeclared columns keep weight 0 by design (same as text-first guess).
        assert_eq!(got[1], ("正常".to_string(), "abcd".to_string(), 0));
    }
}
