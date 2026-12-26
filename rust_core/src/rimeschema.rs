//! v4.1.12 (Rust 化): Rime / Weasel schema & dict-header text parsing.
//!
//! Mirrors `RimeSchema.java` unit-for-unit:
//!   * `read_lines` matches `BufferedReader.readLine()` (BOM stripped on the
//!     first line, trailing `\r` stripped) for `\n`, `\r` or `\r\n` endings;
//!   * `trim` is Java `String.trim()` (chars <= U+0020);
//!   * `strip_comment` ignores `#` inside single/double quotes;
//!   * `normalize_item` unwraps `{schema: x}`, a leading `schema:` key,
//!     trailing commas / `}`, and outer quotes;
//!   * `parse_yaml_list` handles `key: [a, b]`, `key: value` and `key:`
//!     followed by `- item` lines (limited to the header before `...`);
//!   * `parse_header` / `schema_dictionaries` / `schema_id` reproduce the
//!     public Java entry points.
//!
//! File IO (java.io.File / SQLite) stays in Java: the caller reads the UTF-8
//! text and hands it over through JNI.

#[derive(Debug, Clone, PartialEq)]
pub struct RimeHeader {
    pub name: String,
    pub columns: Vec<String>,
    pub import_tables: Vec<String>,
    pub body_start: usize,
    pub saw_end_marker: bool,
}

impl Default for RimeHeader {
    fn default() -> Self {
        RimeHeader {
            name: String::new(),
            columns: Vec::new(),
            import_tables: Vec::new(),
            body_start: 0,
            saw_end_marker: false,
        }
    }
}

/// Java `String.trim()`: strips every char <= U+0020 from both ends.
#[inline]
fn trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

/// `BufferedReader.readLine()` line list with the Java BOM/CR normalisation.
fn read_lines(text: &str) -> Vec<String> {
    let b = text.as_bytes();
    let mut out: Vec<String> = Vec::new();
    let mut start = 0usize;
    let mut i = 0usize;
    let mut first = true;
    while i < b.len() {
        let mut cut = false;
        match b[i] {
            b'\n' => {
                i += 1;
                cut = true;
            }
            b'\r' => {
                i += 1;
                if i < b.len() && b[i] == b'\n' {
                    i += 1;
                }
                cut = true;
            }
            _ => i += 1,
        }
        if cut {
            push_line(&text[start..i - line_end_len(b, i)], &mut out, &mut first);
            start = i;
        }
    }
    if start < b.len() {
        push_line(&text[start..], &mut out, &mut first);
    }
    out
}

#[inline]
fn line_end_len(b: &[u8], i: usize) -> usize {
    // `i` is the position right after the terminator: \n, \r or \r\n.
    if i >= 1 && b[i - 1] == b'\n' {
        if i >= 2 && b[i - 2] == b'\r' {
            2
        } else {
            1
        }
    } else {
        1
    }
}

fn push_line(line: &str, out: &mut Vec<String>, first: &mut bool) {
    let mut s = line;
    if *first {
        *first = false;
        if let Some(rest) = s.strip_prefix('\u{FEFF}') {
            s = rest;
        }
    }
    if let Some(rest) = s.strip_suffix('\r') {
        s = rest;
    }
    out.push(s.to_string());
}

/// Removes an unquoted `#` comment tail (single/double quotes are respected).
fn strip_comment(s: &str) -> &str {
    let mut quote: char = '\0';
    for (i, c) in s.char_indices() {
        if quote != '\0' {
            if c == quote {
                quote = '\0';
            }
        } else if c == '"' || c == '\'' {
            quote = c;
        } else if c == '#' {
            return &s[..i];
        }
    }
    s
}

/// Trims and drops one layer of matching outer quotes, then trims again.
fn strip_quotes(s: &str) -> String {
    let t = trim(s);
    if t.len() >= 2 {
        let b = t.as_bytes();
        let c = b[0];
        if (c == b'"' || c == b'\'') && b[b.len() - 1] == c {
            return trim(&t[1..t.len() - 1]).to_string();
        }
    }
    t.to_string()
}

/// `{schema: wubi98_ci}` / `schema: wubi98_ci` / `wubi98_ci` -> `wubi98_ci`
fn normalize_item(raw: &str) -> String {
    let mut s: String = trim(strip_comment(raw)).to_string();
    if s.len() >= 2 && s.as_bytes()[0] == b'{' && s.as_bytes()[s.len() - 1] == b'}' {
        s = trim(&s[1..s.len() - 1]).to_string();
    }
    if s.starts_with("schema") {
        let rest = trim(&s["schema".len()..]).to_string();
        if rest.starts_with(':') {
            s = trim(&rest[1..]).to_string();
        }
    }
    while s.ends_with(',') || s.ends_with('}') {
        s = trim(&s[..s.len() - 1]).to_string();
    }
    strip_quotes(&s)
}

/// "key: value" / "key: [a, b]" / "key:" followed by "- a" lines.
fn parse_yaml_list(lines: &[String], key: &str, body_limit: usize) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let limit = if body_limit > 0 && body_limit <= lines.len() {
        body_limit
    } else {
        lines.len()
    };
    for i in 0..limit {
        let t = trim(&lines[i]);
        if !t.starts_with(key) {
            continue;
        }
        let val = trim(strip_comment(&t[key.len()..]));
        if val.starts_with('[') {
            let inner = match val.find(']') {
                Some(rb) => &val[1..rb],
                None => &val[1..],
            };
            for p in inner.split(',') {
                let item = normalize_item(p);
                if !item.is_empty() {
                    out.push(item);
                }
            }
            return out;
        }
        if !val.is_empty() {
            let item = normalize_item(val);
            if !item.is_empty() {
                out.push(item);
            }
            return out;
        }
        for j in (i + 1)..limit {
            let t2 = trim(&lines[j]);
            if t2.is_empty() || t2.starts_with('#') {
                continue;
            }
            if let Some(rest) = t2.strip_prefix('-') {
                let item = normalize_item(rest);
                if !item.is_empty() {
                    out.push(item);
                }
            } else {
                break;
            }
        }
        return out;
    }
    out
}

fn first_scalar(lines: &[String], key: &str, limit: usize) -> String {
    let n = limit.min(lines.len());
    for i in 0..n {
        let t = trim(&lines[i]);
        if t.starts_with(key) {
            return strip_quotes(strip_comment(&t[key.len()..]));
        }
    }
    String::new()
}

/// Parse the header block of a `.dict.yaml` / `.schema.yaml` text.
pub fn parse_header(text: &str) -> RimeHeader {
    let lines = read_lines(text);
    let mut h = RimeHeader::default();
    for (i, line) in lines.iter().enumerate() {
        if trim(line) == "..." {
            h.body_start = i + 1;
            h.saw_end_marker = true;
            break;
        }
    }
    let limit = if h.saw_end_marker { h.body_start } else { lines.len() };
    h.name = first_scalar(&lines, "name:", limit);
    h.columns = parse_yaml_list(&lines, "columns:", limit);
    h.import_tables = parse_yaml_list(&lines, "import_tables:", limit);
    h
}

/// translator/dictionary names from a `.schema.yaml` text.
pub fn schema_dictionaries(text: &str) -> Vec<String> {
    let lines = read_lines(text);
    let mut out: Vec<String> = Vec::new();
    for line in &lines {
        let t = trim(line);
        if !t.starts_with("dictionary:") {
            continue;
        }
        let got = parse_yaml_list(&lines, "dictionary:", 0);
        for n in got {
            let mut clean = strip_quotes(strip_comment(&n));
            if let Some(hash) = clean.find('#') {
                clean = trim(&clean[..hash]).to_string();
            }
            if !clean.is_empty() && !out.contains(&clean) {
                out.push(clean);
            }
        }
        break;
    }
    out
}

/// `schema_id:` scalar from a `.schema.yaml` text.
pub fn schema_id(text: &str) -> String {
    let lines = read_lines(text);
    let n = lines.len();
    first_scalar(&lines, "schema_id:", n)
}

/// Flat JNI transport of `parse_header`:
/// `[name, bodyStart, sawEndMarker("1"/"0"), nColumns, cols..., nImport, imports...]`.
pub fn header_flat(text: &str) -> Vec<String> {
    let h = parse_header(text);
    let mut out: Vec<String> = Vec::new();
    out.push(h.name);
    out.push(h.body_start.to_string());
    out.push(if h.saw_end_marker { "1" } else { "0" }.to_string());
    out.push(h.columns.len().to_string());
    out.extend(h.columns);
    out.push(h.import_tables.len().to_string());
    out.extend(h.import_tables);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn yaml_helpers_mirror_java() {
        assert_eq!(strip_comment("abc # x"), "abc ");
        assert_eq!(strip_comment("'#a' b # c"), "'#a' b ");
        assert_eq!(strip_comment("no comment"), "no comment");
        assert_eq!(strip_quotes(" 'abc' "), "abc");
        assert_eq!(strip_quotes("\"abc\""), "abc");
        assert_eq!(strip_quotes("abc"), "abc");
        assert_eq!(normalize_item("{schema: wubi98_ci}"), "wubi98_ci");
        assert_eq!(normalize_item("schema: wubi98_ci"), "wubi98_ci");
        assert_eq!(normalize_item("  wubi98_ci,  "), "wubi98_ci");
        assert_eq!(normalize_item("'wubi98_ci'"), "wubi98_ci");
        assert_eq!(normalize_item("wubi98_ci }"), "wubi98_ci");
        assert_eq!(normalize_item(""), "");
    }

    #[test]
    fn header_block_list_and_flow_forms() {
        let dict = concat!(
            "# Rime dictionary\n",
            "---\n",
            "name: wubi98_test\n",
            "version: \"1.0\"\n",
            "columns:\n",
            "  - text\n",
            "  - code\n",
            "  - weight\n",
            "  - stem\n",
            "import_tables:\n",
            "  - base\n",
            "  - ext\n",
            "...\n",
            "code\ttext\tweight\tstem\n",
            "a\t工\t100\ta\n",
        );
        let h = parse_header(dict);
        assert_eq!(h.name, "wubi98_test");
        assert_eq!(h.columns, vec!["text", "code", "weight", "stem"]);
        assert_eq!(h.import_tables, vec!["base", "ext"]);
        assert!(h.saw_end_marker);
        assert_eq!(h.body_start, 13);
        assert_eq!(dict.lines().nth(13), Some("code\ttext\tweight\tstem"));

        // Flow form + BOM + CRLF (readLine normalisation).
        let flow = "\u{FEFF}name: x\r\ncolumns: [text, code, weight]\r\nimport_tables: [a, b]\r\n...\r\nbody";
        let h = parse_header(flow);
        assert_eq!(h.name, "x");
        assert_eq!(h.columns, vec!["text", "code", "weight"]);
        assert_eq!(h.import_tables, vec!["a", "b"]);
        assert!(h.saw_end_marker);
        assert_eq!(h.body_start, 4);

        // Schema files have no "..." marker: scan the whole text.
        let schema = "name: s\ncolumns:\n  - text\n  - code\n";
        let h = parse_header(schema);
        assert_eq!(h.name, "s");
        assert_eq!(h.columns, vec!["text", "code"]);
        assert!(h.import_tables.is_empty());
        assert!(!h.saw_end_marker);
        assert_eq!(h.body_start, 0);

        // Empty / garbage text.
        let h = parse_header("");
        assert_eq!(h.name, "");
        assert!(h.columns.is_empty());
        assert!(!h.saw_end_marker);
    }

    #[test]
    fn schema_dictionaries_and_schema_id() {
        let schema = concat!(
            "schema_id: wubi98_ci\n",
            "name: 五笔98词库\n",
            "translator:\n",
            "  dictionary: wubi98_ci  # main\n",
            "  prism: wubi98_ci\n",
        );
        assert_eq!(schema_dictionaries(schema), vec!["wubi98_ci"]);
        assert_eq!(schema_id(schema), "wubi98_ci");

        // Inline flow list, dedupe in first-seen order.
        let flow = "schema_id: 'abc'\ntranslator:\n  dictionary: [wubi98_ci, wubi98s, wubi98_ci]\n";
        assert_eq!(
            schema_dictionaries(flow),
            vec!["wubi98_ci", "wubi98s"]
        );
        assert_eq!(schema_id(flow), "abc");

        // Missing sections -> empty results.
        assert!(schema_dictionaries("name: x\n").is_empty());
        assert_eq!(schema_id("name: x\n"), "");
    }

    #[test]
    fn flat_transport_layout() {
        let text = "name: w\ncolumns: [text, code]\nimport_tables:\n  - base\n...\n";
        let flat = header_flat(text);
        assert_eq!(flat[0], "w");
        assert_eq!(flat[1], "5"); // body starts right after the "..." line (index 4)
        assert_eq!(flat[2], "1");
        assert_eq!(flat[3], "2");
        assert_eq!(&flat[4..6], &["text".to_string(), "code".to_string()]);
        assert_eq!(flat[6], "1");
        assert_eq!(flat[7], "base");
        assert_eq!(flat.len(), 8);
    }
}
