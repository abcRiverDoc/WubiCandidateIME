//! v4.1.11 (Rust 化): `WubiSplit.describe()` report assembly.
//!
//! Mirrors `WubiSplit.java` character for character:
//!   * empty word -> the fixed "nothing to split" line;
//!   * one code point -> `X = <root>(<letter>) + …  〔取码 xx〕  pinyin\n`
//!     (root glyphs are walked by code point, each paired with the matching
//!     fullcode letter; empty root list falls back to `d · h · f · d`);
//!   * two or more code points -> 整词编码 / 取码字根 / 取码规则 lines using the
//!     A/B/C rule (2 chars AaAbBaBb, 3 chars AaBaCaCb, 4+ AaBaCaZa with the
//!     middle characters skipped), optional 不取码 / 自动编码 suffix;
//!   * always ends with `码表编码  …` (or `无记录`).
//!
//! The SQLite lookups stay in Java: the caller pre-fetches one row per code
//! point and hands them over via the flat JNI form (4 strings per char:
//! present "1"/"0", fullcode, pinyin, roots; null fields already normalised
//! to "").

// v6.6.922: lib-test-only lint noise (test helper shapes + one hex literal).
#![allow(clippy::needless_range_loop, clippy::type_complexity,
          clippy::unusual_byte_groupings)]

pub struct SplitRow {
    pub fullcode: String,
    pub pinyin: String,
    pub roots: String,
}

fn take_code(code: &str) -> String {
    if code.is_empty() {
        return "—".to_string();
    }
    if code.chars().count() > 2 {
        code.chars().take(2).collect()
    } else {
        code.to_string()
    }
}

fn letters(code: &str) -> String {
    if code.is_empty() {
        return "—".to_string();
    }
    let mut out = String::new();
    for (i, ch) in code.chars().enumerate() {
        if i > 0 {
            out.push_str(" · ");
        }
        out.push(ch);
    }
    out
}

fn pretty_pinyin(p: &str) -> String {
    p.replace('_', "/")
}

/// Assemble the full decomposition report.
pub fn describe(
    word: &str,
    rows: &[Option<SplitRow>],
    actual_codes: &[String],
    auto_code: &str,
) -> String {
    if word.is_empty() {
        return "（没有可拆分的词条）".to_string();
    }
    let chars: Vec<char> = word.chars().collect();
    let n = chars.len();
    let mut sb = String::new();

    if n == 1 {
        let ch = chars[0];
        match rows.first().and_then(|r| r.as_ref()) {
            None => {
                sb.push(ch);
                sb.push_str("  〔拆字表无此字〕\n");
            }
            Some(r) => {
                let full = &r.fullcode;
                let roots = &r.roots;
                let mut expr = String::new();
                for (ri, glyph) in roots.chars().enumerate() {
                    if !expr.is_empty() {
                        expr.push_str(" + ");
                    }
                    expr.push(glyph);
                    expr.push('(');
                    let letter = full.chars().nth(ri).unwrap_or('?');
                    expr.push(letter);
                    expr.push(')');
                }
                let shown = if expr.is_empty() { letters(full) } else { expr };
                sb.push(ch);
                sb.push_str(" = ");
                sb.push_str(&shown);
                sb.push_str("  〔取码 ");
                sb.push_str(&take_code(full));
                sb.push_str("〕  ");
                sb.push_str(&pretty_pinyin(&r.pinyin));
                sb.push('\n');
            }
        }
    }

    if n > 1 {
        let rule = if n == 2 {
            "AaAbBaBb"
        } else if n == 3 {
            "AaBaCaCb"
        } else {
            "AaBaCaZa"
        };
        let mut made = String::new();
        let mut roots = String::new();
        let mut skipped = String::new();
        for (i, &ch) in chars.iter().enumerate() {
            let r = rows.get(i).and_then(|x| x.as_ref());
            let full: &str = match r {
                Some(x) => x.fullcode.as_str(),
                None => "",
            };
            if full.is_empty() {
                continue;
            }
            let take_len: usize = if n == 2 {
                2
            } else if n == 3 {
                if i == 2 {
                    2
                } else {
                    1
                }
            } else if i < 3 || i == n - 1 {
                1
            } else {
                0
            };
            if take_len == 0 {
                if !skipped.is_empty() {
                    skipped.push('/');
                }
                skipped.push(ch);
                continue;
            }
            let take: String = full.chars().take(take_len).collect();
            made.push_str(&take);
            if !roots.is_empty() {
                roots.push_str("   ");
            }
            roots.push(ch);
            roots.push(' ');
            roots.push_str(&take);
            if let Some(rr) = r {
                if !rr.roots.is_empty() {
                    roots.push('（');
                    roots.push_str(&rr.roots);
                    roots.push('）');
                }
            }
        }
        sb.push_str("整词编码  ");
        sb.push_str(if made.is_empty() { "—" } else { made.as_str() });
        sb.push('\n');
        sb.push_str("取码字根  ");
        sb.push_str(if roots.is_empty() { "—" } else { roots.as_str() });
        sb.push('\n');
        sb.push_str("取码规则  ");
        sb.push_str(&n.to_string());
        sb.push_str(" 字词 ");
        sb.push_str(rule);
        if !skipped.is_empty() {
            sb.push('，');
            sb.push_str(&skipped);
            sb.push_str(" 不取码");
        }
        if !auto_code.is_empty() {
            sb.push_str("　·　自动编码 ");
            sb.push_str(auto_code);
        }
        sb.push('\n');
    }

    sb.push_str("码表编码  ");
    if actual_codes.is_empty() {
        sb.push_str("无记录");
    } else {
        for (i, c) in actual_codes.iter().enumerate() {
            if i > 0 {
                sb.push_str(" / ");
            }
            sb.push_str(c);
        }
    }
    sb
}

/// Decode the JNI flat row table (4 strings per code point) into rows.
pub fn parse_row_flat(flat: &[String]) -> Vec<Option<SplitRow>> {
    let mut rows: Vec<Option<SplitRow>> = Vec::new();
    let mut i = 0usize;
    while i + 3 < flat.len() {
        if flat[i] == "1" {
            rows.push(Some(SplitRow {
                fullcode: flat[i + 1].clone(),
                pinyin: flat[i + 2].clone(),
                roots: flat[i + 3].clone(),
            }));
        } else {
            rows.push(None);
        }
        i += 4;
    }
    rows
}

/// Flat-input entry point used by the JNI façade.
pub fn describe_flat(
    word: &str,
    row_flat: &[String],
    actual_codes: &[String],
    auto_code: &str,
) -> String {
    let rows = parse_row_flat(row_flat);
    describe(word, &rows, actual_codes, auto_code)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(full: &str, pinyin: &str, roots: &str) -> Option<SplitRow> {
        Some(SplitRow {
            fullcode: full.to_string(),
            pinyin: pinyin.to_string(),
            roots: roots.to_string(),
        })
    }

    fn codes(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn single_char_golden_line_and_fallbacks() {
        // The exact line locked by gate #33 (在 = 󰁼(d) + 󰂺(h) + 󰂮(f) + 󰀌(d)  〔取码 dh〕  zài)
        let roots = "\u{F007C}\u{F00BA}\u{F00AE}\u{F000C}";
        let r = vec![row("dhfd", "zài", roots)];
        assert_eq!(
            describe("在", &r, &[], ""),
            "在 = \u{F007C}(d) + \u{F00BA}(h) + \u{F00AE}(f) + \u{F000C}(d)  〔取码 dh〕  zài\n码表编码  无记录"
        );

        // Empty roots -> letters(full) "d · h · f · d", underscores in pinyin -> '/'
        let r = vec![row("dhfd", "zai_yin", "")];
        assert_eq!(
            describe("在", &r, &[], ""),
            "在 = d · h · f · d  〔取码 dh〕  zai/yin\n码表编码  无记录"
        );

        // Missing row
        assert_eq!(
            describe("𠀀", &[None], &[], ""),
            "𠀀  〔拆字表无此字〕\n码表编码  无记录"
        );

        // Row present but no fullcode / no roots
        let r = vec![row("", "", "")];
        assert_eq!(describe("x", &r, &[], ""), "x = —  〔取码 —〕  \n码表编码  无记录");

        // Short fullcode (<= 2) and missing fullcode letters become '?'
        let r = vec![row("ab", "a", "𠀀𠀁")];
        assert_eq!(
            describe("x", &r, &[], ""),
            "x = 𠀀(a) + 𠀁(b)  〔取码 ab〕  a\n码表编码  无记录"
        );

        // Empty word
        assert_eq!(describe("", &[], &[], ""), "（没有可拆分的词条）");
    }

    #[test]
    fn multi_char_rules_and_suffixes() {
        // 2 chars: AaAbBaBb -> tr + wu
        let r = vec![row("trnt", "wǒ", "R1"), row("wuny", "men", "R2")];
        let out = describe("我们", &r, &codes(&["trwu"]), "");
        assert_eq!(
            out,
            "整词编码  trwu\n取码字根  我 tr（R1）   们 wu（R2）\n取码规则  2 字词 AaAbBaBb\n码表编码  trwu"
        );

        // 3 chars: AaBaCaCb -> g + f + dd
        let r = vec![row("gg", "", ""), row("ff", "", ""), row("dd", "", "")];
        let out = describe("一二三", &r, &[], "");
        assert_eq!(
            out,
            "整词编码  gfdd\n取码字根  一 g   二 f   三 dd\n取码规则  3 字词 AaBaCaCb\n码表编码  无记录"
        );

        // 4 chars: AaBaCaZa, everyone takes 1
        let r = vec![
            row("g", "", ""),
            row("f", "", ""),
            row("d", "", ""),
            row("s", "", ""),
        ];
        let out = describe("一二三四", &r, &codes(&["a", "b"]), "gfds");
        assert_eq!(
            out,
            "整词编码  gfds\n取码字根  一 g   二 f   三 d   四 s\n取码规则  4 字词 AaBaCaZa　·　自动编码 gfds\n码表编码  a / b"
        );

        // 5 chars: middle char skipped, listed in 不取码
        let r = vec![
            row("g", "", ""),
            row("f", "", ""),
            row("d", "", ""),
            row("x", "", ""),
            row("e", "", ""),
        ];
        let out = describe("一二三四五", &r, &[], "");
        assert_eq!(
            out,
            "整词编码  gfde\n取码字根  一 g   二 f   三 d   五 e\n取码规则  5 字词 AaBaCaZa，四 不取码\n码表编码  无记录"
        );

        // Missing row in a 2-char word: that char contributes nothing
        let r = vec![row("trnt", "wǒ", ""), None];
        let out = describe("我X", &r, &[], "");
        assert_eq!(
            out,
            "整词编码  tr\n取码字根  我 tr\n取码规则  2 字词 AaAbBaBb\n码表编码  无记录"
        );
    }

    #[test]
    fn flat_rows_decode_like_java_transport() {
        let flat = codes(&[
            "1", "dhfd", "zài", "\u{F007C}\u{F00BA}\u{F00AE}\u{F000C}", "0", "", "", "",
        ]);
        let out = describe_flat("在", &flat[..4], &[], "");
        assert_eq!(
            out,
            "在 = \u{F007C}(d) + \u{F00BA}(h) + \u{F00AE}(f) + \u{F000C}(d)  〔取码 dh〕  zài\n码表编码  无记录"
        );
        // 2 code points: first present, second missing
        let flat2 = codes(&["1", "trnt", "wǒ", "", "0", "", "", ""]);
        let out2 = describe_flat("我X", &flat2, &[], "");
        assert!(out2.starts_with("整词编码  tr\n"));
    }
}
