//! v4.1.17 (Rust 化): `SchemaStore` registry JSON reader (`registry.json`).
//!
//! A strict minimal JSON parser tailored to the file written by
//! `SchemaStore.writeItems` (org.json `toString(2)`):
//!
//! ```json
//! {"version": 1, "items": [{"id": "...", "name": "...", "db": "...",
//!                           "builtin": true, "ts": 0}, ...]}
//! ```
//!
//! * unknown keys (top level or per item) are parsed and skipped;
//! * item fields must have the expected JSON type: `id`/`name`/`db` strings,
//!   `builtin` boolean, `ts` integer; missing fields take org.json defaults
//!   (`id=""`, `name=id`, `db=""`, `builtin=false`, `ts=0`);
//! * object/array nesting is bounded (depth 64) to make parser stack use
//!   predictable on any input.
//!
//! Anything malformed, mistyped, missing the `items` array, or containing an
//! unpaired surrogate returns `None`, and `SchemaStore.list` keeps its frozen
//! org.json reader for that file. Output flat rows: `[id, name, db, "1"/"0",
//! ts, ...]`, five strings per item in file order.

struct Parser<'a> {
    b: &'a [u8],
    i: usize,
}

const MAX_DEPTH: usize = 64;

impl<'a> Parser<'a> {
    fn peek(&self) -> Option<u8> {
        self.b.get(self.i).copied()
    }

    fn skip_ws(&mut self) {
        while let Some(c) = self.peek() {
            match c {
                b' ' | b'\t' | b'\n' | b'\r' => self.i += 1,
                _ => break,
            }
        }
    }

    fn expect(&mut self, c: u8) -> Option<()> {
        if self.peek() == Some(c) {
            self.i += 1;
            Some(())
        } else {
            None
        }
    }

    fn hex4(&mut self) -> Option<u16> {
        if self.i + 4 > self.b.len() {
            return None;
        }
        let mut v: u16 = 0;
        for k in 0..4 {
            let c = self.b[self.i + k];
            let d = match c {
                b'0'..=b'9' => (c - b'0') as u16,
                b'a'..=b'f' => (c - b'a' + 10) as u16,
                b'A'..=b'F' => (c - b'A' + 10) as u16,
                _ => return None,
            };
            v = (v << 4) | d;
        }
        self.i += 4;
        Some(v)
    }

    /// Parse a JSON string (the cursor must sit on the opening quote).
    fn parse_string(&mut self) -> Option<String> {
        self.expect(b'"')?;
        let mut out: Vec<u8> = Vec::new();
        loop {
            let c = self.peek()?;
            self.i += 1;
            match c {
                b'"' => break,
                b'\\' => {
                    let e = self.peek()?;
                    self.i += 1;
                    match e {
                        b'"' => out.push(b'"'),
                        b'\\' => out.push(b'\\'),
                        b'/' => out.push(b'/'),
                        b'b' => out.push(0x08),
                        b'f' => out.push(0x0C),
                        b'n' => out.push(b'\n'),
                        b'r' => out.push(b'\r'),
                        b't' => out.push(b'\t'),
                        b'u' => {
                            let u = self.hex4()?;
                            let scalar: u32 = if (0xD800..=0xDBFF).contains(&u) {
                                // High surrogate: must be followed by \uXXXX low.
                                if self.peek() != Some(b'\\') {
                                    return None;
                                }
                                self.i += 1;
                                if self.peek() != Some(b'u') {
                                    return None;
                                }
                                self.i += 1;
                                let lo = self.hex4()?;
                                if !(0xDC00..=0xDFFF).contains(&lo) {
                                    return None;
                                }
                                0x10000 + (((u as u32) - 0xD800) << 10)
                                    + ((lo as u32) - 0xDC00)
                            } else if (0xDC00..=0xDFFF).contains(&u) {
                                return None; // unpaired low surrogate
                            } else {
                                u as u32
                            };
                            let ch = char::from_u32(scalar)?;
                            let mut buf = [0u8; 4];
                            out.extend_from_slice(ch.encode_utf8(&mut buf).as_bytes());
                        }
                        _ => return None,
                    }
                }
                0x00..=0x1F => return None, // raw control char is invalid JSON
                _ => out.push(c),
            }
        }
        String::from_utf8(out).ok()
    }

    /// Validate a JSON number token, returning the byte span of the token.
    fn number_span(&mut self) -> Option<(usize, usize)> {
        let start = self.i;
        if self.peek() == Some(b'-') {
            self.i += 1;
        }
        match self.peek()? {
            b'0' => {
                self.i += 1;
            }
            b'1'..=b'9' => {
                self.i += 1;
                while matches!(self.peek(), Some(b'0'..=b'9')) {
                    self.i += 1;
                }
            }
            _ => return None,
        }
        if self.peek() == Some(b'.') {
            self.i += 1;
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return None;
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.i += 1;
            }
        }
        if matches!(self.peek(), Some(b'e') | Some(b'E')) {
            self.i += 1;
            if matches!(self.peek(), Some(b'+') | Some(b'-')) {
                self.i += 1;
            }
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return None;
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.i += 1;
            }
        }
        Some((start, self.i))
    }

    fn parse_literal(&mut self, lit: &[u8]) -> Option<()> {
        if self.b.len() - self.i < lit.len() {
            return None;
        }
        if &self.b[self.i..self.i + lit.len()] != lit {
            return None;
        }
        self.i += lit.len();
        Some(())
    }

    /// Parse and discard any JSON value (objects / arrays bounded by depth).
    fn skip_value(&mut self, depth: usize) -> Option<()> {
        if depth > MAX_DEPTH {
            return None;
        }
        self.skip_ws();
        match self.peek()? {
            b'"' => {
                self.parse_string()?;
                Some(())
            }
            b'{' => {
                self.i += 1;
                self.skip_ws();
                if self.peek() == Some(b'}') {
                    self.i += 1;
                    return Some(());
                }
                loop {
                    self.skip_ws();
                    self.parse_string()?;
                    self.skip_ws();
                    self.expect(b':')?;
                    self.skip_value(depth + 1)?;
                    self.skip_ws();
                    match self.peek()? {
                        b',' => self.i += 1,
                        b'}' => {
                            self.i += 1;
                            return Some(());
                        }
                        _ => return None,
                    }
                }
            }
            b'[' => {
                self.i += 1;
                self.skip_ws();
                if self.peek() == Some(b']') {
                    self.i += 1;
                    return Some(());
                }
                loop {
                    self.skip_value(depth + 1)?;
                    self.skip_ws();
                    match self.peek()? {
                        b',' => self.i += 1,
                        b']' => {
                            self.i += 1;
                            return Some(());
                        }
                        _ => return None,
                    }
                }
            }
            b't' => self.parse_literal(b"true"),
            b'f' => self.parse_literal(b"false"),
            b'n' => self.parse_literal(b"null"),
            b'-' | b'0'..=b'9' => {
                self.number_span()?;
                Some(())
            }
            _ => None,
        }
    }

    /// Parse one `{"id","name","db","builtin","ts"}` item into a flat row.
    fn parse_item(&mut self) -> Option<[String; 5]> {
        let mut id = String::new();
        let mut name: Option<String> = None;
        let mut db = String::new();
        let mut builtin = false;
        let mut ts: i64 = 0;
        self.expect(b'{')?;
        self.skip_ws();
        if self.peek() == Some(b'}') {
            self.i += 1;
        } else {
            loop {
                self.skip_ws();
                let key = self.parse_string()?;
                self.skip_ws();
                self.expect(b':')?;
                self.skip_ws();
                match key.as_str() {
                    "id" => id = self.parse_string()?,
                    "name" => name = Some(self.parse_string()?),
                    "db" => db = self.parse_string()?,
                    "builtin" => {
                        if self.peek() == Some(b't') {
                            self.parse_literal(b"true")?;
                            builtin = true;
                        } else if self.peek() == Some(b'f') {
                            self.parse_literal(b"false")?;
                            builtin = false;
                        } else {
                            return None; // org.json accepts other shapes; fall back
                        }
                    }
                    "ts" => {
                        let (s, e) = self.number_span()?;
                        let tok = std::str::from_utf8(&self.b[s..e]).ok()?;
                        if tok.contains('.') || tok.contains('e') || tok.contains('E') {
                            return None; // fractional / exponent: let org.json decide
                        }
                        ts = tok.parse::<i64>().ok()?;
                    }
                    _ => self.skip_value(2)?,
                }
                self.skip_ws();
                match self.peek()? {
                    b',' => self.i += 1,
                    b'}' => {
                        self.i += 1;
                        break;
                    }
                    _ => return None,
                }
            }
        }
        let name = name.unwrap_or_else(|| id.clone());
        Some([
            id,
            name,
            db,
            if builtin { "1".to_string() } else { "0".to_string() },
            ts.to_string(),
        ])
    }

    fn parse_items_array(&mut self) -> Option<Vec<String>> {
        self.expect(b'[')?;
        let mut flat: Vec<String> = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b']') {
            self.i += 1;
            return Some(flat);
        }
        loop {
            self.skip_ws();
            let row = self.parse_item()?;
            for v in row {
                flat.push(v);
            }
            self.skip_ws();
            match self.peek()? {
                b',' => self.i += 1,
                b']' => {
                    self.i += 1;
                    return Some(flat);
                }
                _ => return None,
            }
        }
    }
}

/// Parse the registry text into flat `[id, name, db, "1"/"0", ts]` rows.
/// `Some(empty)` = a valid empty `items` array; `None` = fall back to Java.
pub fn parse_items_flat(text: &str) -> Option<Vec<String>> {
    let mut p = Parser { b: text.as_bytes(), i: 0 };
    p.skip_ws();
    p.expect(b'{')?;
    let mut items: Option<Vec<String>> = None;
    p.skip_ws();
    if p.peek() == Some(b'}') {
        p.i += 1;
    } else {
        loop {
            p.skip_ws();
            let key = p.parse_string()?;
            p.skip_ws();
            p.expect(b':')?;
            p.skip_ws();
            if key == "items" {
                // Duplicate "items" keys: last one wins, like org.json.
                items = Some(p.parse_items_array()?);
            } else {
                p.skip_value(1)?;
            }
            p.skip_ws();
            match p.peek()? {
                b',' => p.i += 1,
                b'}' => {
                    p.i += 1;
                    break;
                }
                _ => return None,
            }
        }
    }
    p.skip_ws();
    if p.i != p.b.len() {
        return None; // trailing bytes
    }
    items
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pretty_registry_parses_in_order() {
        let text = r#"{
  "version": 1,
  "items": [
    {
      "id": "builtin",
      "name": "内置大猫方案 wubi98_ci",
      "db": "wubi98.db",
      "builtin": true,
      "ts": 0
    },
    {
      "id": "s1700000000000",
      "name": "导入方案 \"测试\" \\ \n 行",
      "db": "schemas/s1700000000000/dict.db",
      "builtin": false,
      "ts": 1700000000000
    }
  ]
}"#;
        let flat = parse_items_flat(text).expect("parses");
        assert_eq!(flat.len(), 10);
        assert_eq!(&flat[0..5], &[
            "builtin", "内置大猫方案 wubi98_ci", "wubi98.db", "1", "0"
        ]);
        assert_eq!(flat[5], "s1700000000000");
        assert_eq!(flat[6], "导入方案 \"测试\" \\ \n 行");
        assert_eq!(flat[7], "schemas/s1700000000000/dict.db");
        assert_eq!(flat[8], "0");
        assert_eq!(flat[9], "1700000000000");
    }

    #[test]
    fn defaults_unknown_fields_and_empty_array() {
        // Missing name -> id; missing db -> ""; unknown keys skipped.
        let text = r#"{"version":1,"extra":{"a":[1,2.5e-3,true,null,"x"]},
            "items":[{"id":"a","db":"a.db","extra":[{"n":1}],"ts":-7}]}"#;
        let flat = parse_items_flat(text).expect("parses");
        assert_eq!(flat, vec!["a", "a", "a.db", "0", "-7"]);

        assert_eq!(parse_items_flat(r#"{"items":[]}"#).unwrap().len(), 0);
        // Duplicate items: last wins.
        let dup = r#"{"items":[{"id":"old","db":"o"}],"items":[{"id":"new","db":"n"}]}"#;
        assert_eq!(parse_items_flat(dup).unwrap(), vec!["new", "new", "n", "0", "0"]);
    }

    #[test]
    fn unicode_escapes_and_surrogates() {
        let text = r#"{"items":[{"id":"x","name":"\u4e2d\u6587 \ud83d\ude00","db":"d"}]}"#;
        let flat = parse_items_flat(text).unwrap();
        assert_eq!(flat[1], "中文 😀");
        // Lone / unpaired surrogates are rejected.
        assert!(parse_items_flat(r#"{"items":[{"id":"\ud83d","db":"d"}]}"#).is_none());
        assert!(parse_items_flat(r#"{"items":[{"id":"\ude00","db":"d"}]}"#).is_none());
        assert!(parse_items_flat(r#"{"items":[{"id":"\ud83dx","db":"d"}]}"#).is_none());
    }

    #[test]
    fn malformed_or_mistyped_input_falls_back() {
        let bad = [
            "",
            "[]",
            "{",
            r#"{"items":[]"#,
            r#"{"items":{}}"#,
            r#"{"items":[[]]}"#,
            r#"{"items":[{"id":1,"db":"d"}]}"#,
            r#"{"items":[{"id":"a","db":2}]}"#,
            r#"{"items":[{"id":"a","name":null,"db":"d"}]}"#,
            r#"{"items":[{"id":"a","db":"d","builtin":"true"}]}"#,
            r#"{"items":[{"id":"a","db":"d","builtin":1}]}"#,
            r#"{"items":[{"id":"a","db":"d","ts":"5"}]}"#,
            r#"{"items":[{"id":"a","db":"d","ts":1.5}]}"#,
            r#"{"items":[{"id":"a","db":"d","ts":1e3}]}"#,
            r#"{"items":[]} trailing"#,
            "{'items':[]}",
            "{\"items\":[{\"id\":\"a\",\"db\":\"d\",},]}",
        ];
        for s in bad {
            assert!(parse_items_flat(s).is_none(), "should reject: {}", s);
        }
        // Missing items key -> None (SchemaStore falls back to readItems()).
        assert!(parse_items_flat(r#"{"version":1}"#).is_none());
    }

    #[test]
    fn raw_utf8_and_depth_limit() {
        let text = "{\"items\":[{\"id\":\"中文\",\"db\":\"词库.db\"}]}";
        let flat = parse_items_flat(text).unwrap();
        assert_eq!(flat[0], "中文");
        assert_eq!(flat[2], "词库.db");
        // Deeply nested unknown value: rejected past the depth cap.
        let deep = format!(
            r#"{{"x":{},"items":[]}}"#,
            "[".repeat(80) + "]".repeat(80).as_str()
        );
        assert!(parse_items_flat(&deep).is_none());
    }
}
