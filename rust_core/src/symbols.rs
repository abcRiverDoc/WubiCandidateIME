//! v4.1.8 (Rust 化 P1 余项): Rime "symbol quick input" preset parser.
//!
//! Mirrors `Symbols.java`'s line parser unit-for-unit:
//!   * only the `symbols:` block under `punctuator:` is read;
//!   * a non-indented top-level line closes the block;
//!   * a key starting with `/` is kept, one starting with `\` normalises to
//!     `/xx`; every other key is ignored;
//!   * a list without `]` continues on following lines until one contains `]`;
//!   * a later entry merges into the existing category without duplicates,
//!     keeping the first-seen order.
//!
//! The Java wrapper (`NativeCore.symbolsParse`) consumes the flat JNI form
//! `[key, count, sym..., key, count, ...]` and rebuilds the LinkedHashMap.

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

/// Strips one layer of matching outer quotes, then trims again.
fn unquote(s: &str) -> &str {
    let mut t = java_trim(s);
    if t.len() >= 2 {
        let bytes = t.as_bytes();
        let c = bytes[0];
        if (c == b'\'' || c == b'"') && bytes[bytes.len() - 1] == c {
            t = java_trim(&t[1..t.len() - 1]);
        }
    }
    t
}

/// `"[ a, b, c ]"` -> `["a", "b", "c"]`, entries kept verbatim otherwise.
fn parse_list(rest: &str) -> Vec<String> {
    let mut s = java_trim(rest);
    if let Some(x) = s.strip_prefix('[') {
        s = x;
    }
    if let Some(rb) = s.rfind(']') {
        s = &s[..rb];
    }
    let mut out: Vec<String> = Vec::new();
    for p in s.split(',') {
        let q = java_trim(p);
        if !q.is_empty() {
            out.push(q.to_string());
        }
    }
    out
}

/// Append without duplicates so an existing `/fh` keeps its first order.
fn merge(map: &mut Vec<(String, Vec<String>)>, key: String, syms: Vec<String>) {
    if syms.is_empty() {
        return;
    }
    if let Some(pos) = map.iter().position(|(k, _)| *k == key) {
        let cur = &mut map[pos].1;
        for s in syms {
            if !cur.contains(&s) {
                cur.push(s);
            }
        }
    } else {
        map.push((key, syms));
    }
}

/// Parse one preset file (`symbols.yaml` or `mysymbols.yaml`).
pub fn parse_symbols(text: &str) -> Vec<(String, Vec<String>)> {
    let mut map: Vec<(String, Vec<String>)> = Vec::new();
    let mut in_symbols = false;
    let mut pending_key: Option<String> = None;
    let mut pending: String = String::new();
    for line in java_lines(text) {
        let t = java_trim(line);
        if t.is_empty() || t.starts_with('#') {
            continue;
        }
        if !in_symbols {
            if t == "symbols:" {
                in_symbols = true;
            }
            continue;
        }
        // A top-level line (no indent) closes the block.
        if !line.starts_with(' ') && !line.starts_with('\t') {
            break;
        }
        if let Some(key) = pending_key.clone() {
            pending.push(' ');
            pending.push_str(t);
            if t.contains(']') {
                let syms = parse_list(&pending);
                merge(&mut map, key, syms);
                pending_key = None;
                pending.clear();
            }
            continue;
        }
        let colon = match t.find(':') {
            Some(c) if c > 0 => c,
            _ => continue,
        };
        let key = unquote(&t[..colon]);
        let dest: String = if key.starts_with('/') {
            key.to_string()
        } else if let Some(rest) = key.strip_prefix('\\') {
            format!("/{}", rest)
        } else {
            continue;
        };
        let rest = java_trim(&t[colon + 1..]);
        if !rest.contains(']') {
            pending_key = Some(dest);
            pending.clear();
            pending.push_str(rest);
            continue;
        }
        let syms = parse_list(rest);
        merge(&mut map, dest, syms);
    }
    map
}

/// Flat JNI transport: `[key, count, sym..., key, count, ...]`.
pub fn parse_symbols_flat(text: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for (key, syms) in parse_symbols(text) {
        out.push(key);
        out.push(syms.len().to_string());
        out.extend(syms);
    }
    out
}

/// v6.6.899: `Symbols.merge` — merge a parsed `[key, count, sym...]` flat
/// list into a flat table (used by the Java asset-merge loop). The input is
/// one parser output; the result is the same flat encoding Java reads back.
pub fn merge_flat(dst: &[String], add: &[String]) -> Vec<String> {
    let mut map: Vec<(String, Vec<String>)> = Vec::new();
    let mut load = |flat: &[String], map: &mut Vec<(String, Vec<String>)>| -> bool {
        let mut i = 0usize;
        while i + 1 < flat.len() {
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
            merge(map, key, syms);
        }
        true
    };
    if !load(dst, &mut map) || !load(add, &mut map) {
        return Vec::new();
    }
    let mut out: Vec<String> = Vec::new();
    for (k, syms) in map {
        out.push(k);
        out.push(syms.len().to_string());
        out.extend(syms);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn get<'a>(map: &'a [(String, Vec<String>)], key: &str) -> Option<&'a Vec<String>> {
        map.iter().find(|(k, _)| k == key).map(|(_, v)| v)
    }

    #[test]
    fn tiny_preset_parses_normalises_and_merges() {
        let yaml = concat!(
            "# comment\n",
            "punctuator:\n",
            "  full_shape:\n",
            "    ',' : { commit: ， }\n",
            "  symbols:\n",
            "#符號\n",
            "    '/fh': [ ©, ®, ™ ]\n",
            "    '/xl': [ α,\n",
            "      β, γ ]\n",
            "    '\\fh': [ ®, ✈ ]\n",
            "    '\\gr': [ α, Ω ]\n",
            "    plain: [ ignored ]\n",
            "trailing:\n",
            "    '/no': [ x ]\n",
        );
        let m = parse_symbols(yaml);
        assert_eq!(get(&m, "/fh").unwrap(), &vec!["©", "®", "™", "✈"]);
        assert_eq!(get(&m, "/xl").unwrap(), &vec!["α", "β", "γ"]);
        assert_eq!(get(&m, "/gr").unwrap(), &vec!["α", "Ω"]);
        assert!(get(&m, "/no").is_none(), "block closes at top-level line");
        assert!(get(&m, "plain").is_none(), "non / \\ keys are ignored");
        // Order: first-seen insertion order preserved.
        let keys: Vec<&str> = m.iter().map(|(k, _)| k.as_str()).collect();
        assert_eq!(keys, vec!["/fh", "/xl", "/gr"]);

        // Flat transport layout.
        let flat = parse_symbols_flat("symbols:\n    '/a': [ x, y ]\n");
        assert_eq!(flat, vec!["/a", "2", "x", "y"]);
        // CRLF and lone-CR line endings are handled like readLine().
        let crlf = "symbols:\r\n    '/cr': [ p, q ]\r\n    '/cr2': [ r ]\r\n";
        let mc = parse_symbols(crlf);
        assert_eq!(get(&mc, "/cr").unwrap(), &vec!["p", "q"]);
        assert!(get(&mc, "/cr2").is_some());
        // No symbols block -> empty output (Java keeps it retryable).
        assert!(parse_symbols("punctuator:\n  full_shape:\n").is_empty());
        assert!(parse_symbols("").is_empty());
    }

    #[test]
    fn real_assets_golden() {
        let sym = include_str!("../../assets/rime/symbols.yaml");
        let mysym = include_str!("../../assets/rime/mysymbols.yaml");

        let slash = parse_symbols(sym);
        let xl = get(&slash, "/xl").expect("/xl exists");
        // 24 letters + final sigma ς.
        assert_eq!(xl.len(), 25, "full Greek alphabet");
        assert_eq!(xl[0], "α");
        assert_eq!(xl[xl.len() - 1], "ω");
        assert!(xl.contains(&"ς".to_string()));

        let cf = get(&slash, "/cf").expect("/cf exists");
        assert_eq!(cf.len(), 17);
        for sup in ["⁰", "¹", "²", "³", "⁴", "⁵", "⁶", "⁷", "⁸", "⁹"] {
            assert!(cf.contains(&sup.to_string()), "missing {}", sup);
        }

        let fh = get(&slash, "/fh").expect("/fh exists");
        assert!(fh.len() >= 100, "/fh len={}", fh.len());
        assert_eq!(fh[0], "©");
        assert!(slash.len() >= 50, "slash categories={}", slash.len());

        // mysymbols.yaml backslash keys normalise to /xx.
        let back = parse_symbols(mysym);
        assert!(back.iter().all(|(k, _)| k.starts_with('/')));
        let bfh = get(&back, "/fh").expect("\\fh -> /fh");
        assert!(bfh.len() >= 100);
        let bxq = get(&back, "/xq").expect("\\xq -> /xq");
        assert!(bxq.contains(&"♔".to_string()));

        // Cross-asset merge: append unseen symbols, keep no duplicates.
        let mut merged = slash.clone();
        for (k, v) in &back {
            let syms: Vec<String> = v.clone();
            merge(&mut merged, k.clone(), syms);
        }
        assert!(merged.len() >= slash.len(), "no slash category is lost");
        for (k, v) in &back {
            let cur = get(&merged, k).unwrap();
            assert!(cur.len() >= v.len(), "{} shrunk", k);
        }
        assert!(merged.iter().all(|(_, v)| v.len() <= 300));
        let flat = parse_symbols_flat(sym);
        assert!(flat.len() > 1000);
    }

    #[test]
    fn merge_flat_keeps_order_and_dedupes() {
        let a = vec!["/fh".to_string(), "2".to_string(), "，".to_string(), "。".to_string()];
        let b = vec!["/fh".to_string(), "2".to_string(), "。".to_string(), "！".to_string(),
                     "/bd".to_string(), "1".to_string(), "、".to_string()];
        let out = merge_flat(&a, &b);
        assert_eq!(out, vec![
            "/fh", "3", "，", "。", "！", "/bd", "1", "、"
        ]);
    }
}
