//! v6.6.666: keyboard page grids + page names, moved out of `KeyLayouts.java`.
//!
//! The Java class keeps only the public key-id constants (`DEL`, `SHIFT`,
//! `@sci`, ...) and the bottom-strip constants that callers reference by name;
//! every grid and page label is defined here and fetched through JNI.
//! `rows_for_page(page, expanded)` mirrors Java `rowsForPage` exactly:
//!   0 letters, 1 number (expanded swaps "," for `@sci`), 2 symbols,
//!   3 more, 4 sci (7 columns x 5 rows), 5 eq (8 columns x 5 rows),
//!   anything else -> letters.

const LETTERS: &[&[&str]] = &[
    &["q", "w", "e", "r", "t", "y", "u", "i", "o", "p"],
    &["a", "s", "d", "f", "g", "h", "j", "k", "l"],
    &["@shift", "z", "x", "c", "v", "b", "n", "m", "@del"],
];

const NUMBER: &[&[&str]] = &[
    &["1", "2", "3", "+", "-"],
    &["4", "5", "6", "×", "÷"],
    &["7", "8", "9", "%", "="],
    &["0", ".", ",", "@del", "@next", "@home"],
];

const NUMBER_EXPANDED: &[&[&str]] = &[
    &["1", "2", "3", "+", "-"],
    &["4", "5", "6", "×", "÷"],
    &["7", "8", "9", "%", "="],
    &["0", ".", "@sci", "@del", "@next", "@home"],
];

const SCI: &[&[&str]] = &[
    &["@fn:abs(", "(", ")", "^", "%", "!", "@deg", "@del"],
    &[
        "@fn:sin(", "@fn:cos(", "@fn:tan(", "@fn:√(", "@fn:ln(", "@fn:log(",
        "@fn:π", "@calcclear",
    ],
    &["+", "-", "×", "÷", "7", "8", "9", "x"],
    &[".", "/", "e", "=", "4", "5", "6", "y"],
    &["@home", "@sci", "@eq", "0", "1", "2", "3", "z"],
];

const EQ: &[&[&str]] = &[
    &["7", "8", "9", "x", "y", "z", "a", "b"],
    &["4", "5", "6", "c", "n", "t", "·", "Δ"],
    &["1", "2", "3", "+", "-", "×", "÷", "="],
    &["0", ".", "²", "≠", "≈", "≤", "≥", "±"],
    &["@home", "@sci", "³", "°", "∠", "√", "∝", "@del"],
];

const SYMBOLS: &[&[&str]] = &[
    &["，", "。", "？", "！", "、"],
    &["；", "：", "“", "”", "…"],
    &["《", "》", "（", "）", "—"],
    &["·", "￥", "％", "@del", "@next", "@home"],
];

const MORE: &[&[&str]] = &[
    &["@", "#", "$", "&", "*"],
    &["_", "\\", "/", "|", "~"],
    &["^", "[", "]", "{", "}"],
    &["<", ">", "°", "℃", "@next", "@home"],
];

/// `KeyLayouts.rowsForPage(page, expanded)`: grid rows for the page.
pub fn rows_for_page(page: i32, expanded: bool) -> &'static [&'static [&'static str]] {
    match page {
        1 => {
            if expanded {
                NUMBER_EXPANDED
            } else {
                NUMBER
            }
        }
        2 => SYMBOLS,
        3 => MORE,
        4 => SCI,
        5 => EQ,
        _ => LETTERS,
    }
}

/// `KeyLayouts.pageName(page)`: status-strip label for the page.
pub fn page_name(page: i32) -> &'static str {
    match page {
        1 => "数字",
        2 => "符号",
        3 => "更多",
        4 => "科学计算",
        5 => "方程符号",
        _ => "字母",
    }
}

/// v6.6.899: `WubiInputMethod.displayLabel` — the key label shown on the
/// keycap for a raw key id (`@del`, `@pick4`, `@fn:sin(`, ...).
///
/// `chinese_mode` / `page` / `sci_deg` are the only host state the Java
/// method read; passing them in keeps the mapping pure.
pub fn display_label(k: &str, chinese_mode: bool, page: i32, sci_deg: bool) -> String {
    if let Some(rest) = k.strip_prefix("@pick") {
        return rest.to_string();
    }
    match k {
        "@del" => return "删除".to_string(),
        "@space" => return "空格 · 加词".to_string(),
        "@enter" => return "回车 · 反查".to_string(),
        "@mode" => return if chinese_mode { "中" } else { "英" }.to_string(),
        "@settings" => return "设置".to_string(),
        "@next" => return "切换".to_string(),
        "@sym" => return "符号".to_string(),
        "@num" => return "123".to_string(),
        "@more" => return "更多".to_string(),
        "@abc" => return "abc".to_string(),
        "@home" => return "主键盘".to_string(),
        "@sci" => {
            return if page == 4 { "123" } else { "科学" }.to_string();
        }
        "@eq" => {
            return if page == 5 { "科学" } else { "方程" }.to_string();
        }
        "@deg" => return if sci_deg { "DEG" } else { "RAD" }.to_string(),
        "@calcclear" => return "C".to_string(),
        "@shift" => return "⇧".to_string(),
        "@slash" => return "/".to_string(),
        "@backslash" => return "\\".to_string(),
        _ => {}
    }
    if let Some(rest) = k.strip_prefix("@fn:") {
        return rest.to_string();
    }
    k.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn dump(rows: &[&[&str]]) -> String {
        rows.iter()
            .map(|r| r.join(","))
            .collect::<Vec<String>>()
            .join("|")
    }

    #[test]
    fn layouts_match_java_golden() {
        assert_eq!(
            dump(rows_for_page(0, false)),
            "q,w,e,r,t,y,u,i,o,p|a,s,d,f,g,h,j,k,l|@shift,z,x,c,v,b,n,m,@del"
        );
        assert_eq!(dump(rows_for_page(0, true)), dump(rows_for_page(0, false)));
        assert_eq!(
            dump(rows_for_page(1, false)),
            "1,2,3,+,-|4,5,6,×,÷|7,8,9,%,=|0,.,,,@del,@next,@home"
        );
        assert_eq!(
            dump(rows_for_page(1, true)),
            "1,2,3,+,-|4,5,6,×,÷|7,8,9,%,=|0,.,@sci,@del,@next,@home"
        );
        assert_eq!(
            dump(rows_for_page(2, false)),
            "，,。,？,！,、|；,：,“,”,…|《,》,（,）,—|·,￥,％,@del,@next,@home"
        );
        assert_eq!(
            dump(rows_for_page(3, false)),
            "@,#,$,&,*|_,\\,/,|,~|^,[,],{,}|<,>,°,℃,@next,@home"
        );
        assert_eq!(
            dump(rows_for_page(4, false)),
            "@fn:abs(,(,),^,%,!,@deg,@del|@fn:sin(,@fn:cos(,@fn:tan(,@fn:√(,@fn:ln(,@fn:log(,@fn:π,@calcclear|+,-,×,÷,7,8,9,x|.,/,e,=,4,5,6,y|@home,@sci,@eq,0,1,2,3,z"
        );
        assert_eq!(dump(rows_for_page(4, true)), dump(rows_for_page(4, false)));
        assert_eq!(
            dump(rows_for_page(5, false)),
            "7,8,9,x,y,z,a,b|4,5,6,c,n,t,·,Δ|1,2,3,+,-,×,÷,=|0,.,²,≠,≈,≤,≥,±|@home,@sci,³,°,∠,√,∝,@del"
        );
        assert_eq!(dump(rows_for_page(5, true)), dump(rows_for_page(5, false)));
        assert_eq!(dump(rows_for_page(6, false)), dump(rows_for_page(0, false)));
        assert_eq!(dump(rows_for_page(-1, false)), dump(rows_for_page(0, false)));
    }

    #[test]
    fn page_names_match_java_golden() {
        assert_eq!(page_name(0), "字母");
        assert_eq!(page_name(1), "数字");
        assert_eq!(page_name(2), "符号");
        assert_eq!(page_name(3), "更多");
        assert_eq!(page_name(4), "科学计算");
        assert_eq!(page_name(5), "方程符号");
        assert_eq!(page_name(6), "字母");
    }

    #[test]
    fn display_label_golden_from_java() {
        assert_eq!(display_label("@pick4", true, 0, true), "4");
        assert_eq!(display_label("@del", true, 0, true), "删除");
        assert_eq!(display_label("@space", true, 0, true), "空格 · 加词");
        assert_eq!(display_label("@enter", true, 0, true), "回车 · 反查");
        assert_eq!(display_label("@mode", true, 0, true), "中");
        assert_eq!(display_label("@mode", false, 0, true), "英");
        assert_eq!(display_label("@settings", true, 0, true), "设置");
        assert_eq!(display_label("@next", true, 0, true), "切换");
        assert_eq!(display_label("@sym", true, 0, true), "符号");
        assert_eq!(display_label("@num", true, 0, true), "123");
        assert_eq!(display_label("@more", true, 0, true), "更多");
        assert_eq!(display_label("@abc", true, 0, true), "abc");
        assert_eq!(display_label("@home", true, 0, true), "主键盘");
        assert_eq!(display_label("@sci", true, 4, true), "123");
        assert_eq!(display_label("@sci", true, 1, true), "科学");
        assert_eq!(display_label("@eq", true, 5, true), "科学");
        assert_eq!(display_label("@eq", true, 4, true), "方程");
        assert_eq!(display_label("@deg", true, 0, true), "DEG");
        assert_eq!(display_label("@deg", true, 0, false), "RAD");
        assert_eq!(display_label("@calcclear", true, 0, true), "C");
        assert_eq!(display_label("@fn:sin(", true, 4, true), "sin(");
        assert_eq!(display_label("@shift", true, 0, true), "⇧");
        assert_eq!(display_label("@slash", true, 0, true), "/");
        assert_eq!(display_label("@backslash", true, 0, true), "\\");
        assert_eq!(display_label("q", true, 0, true), "q");
    }
}
