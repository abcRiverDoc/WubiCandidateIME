//! v4.1.14 (Rust 化): `SwipeConfig` pure gesture-table helpers.
//!
//! Mirrors `SwipeConfig.java` unit-for-unit (SharedPreferences / org.json
//! storage stays in Java):
//!   * `group_of(key, page)`  — which key group a glyph key belongs to;
//!   * `defaults(group, key)` — the built-in four-direction action array;
//!   * `short_name(action, dir, pages)` — legend label used on the key;
//!   * `group_name(group)`    — settings group label.
//!
//! `@default` / stored overrides still resolve in Java `actionsFor`.

pub const G_UNIFORM: i32 = 0;
pub const G_LETTER_TOP: i32 = 1;
pub const G_LETTER_MID: i32 = 2;
pub const G_LETTER_BOT: i32 = 3;
pub const G_NUMBER: i32 = 4;
pub const G_SYMBOL: i32 = 5;
pub const G_MORE: i32 = 6;
pub const GROUP_COUNT: i32 = 7;

const DIR_LEFT: i32 = 2;

const PAGE_LETTERS: i32 = 0;
const PAGE_NUMBER: i32 = 1;
const PAGE_SYMBOLS: i32 = 2;
const PAGE_MORE: i32 = 3;

const TOP_ROW: &str = "qwertyuiop";
const MID_ROW: &str = "asdfghjkl";
const BOT_ROW: &str = "zxcvbnm";
const TOP_CHARS: [&str; 10] = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "0"];
const MID_CHARS: [&str; 9] = ["@", "#", "$", "%", "&", "*", "(", ")", "_"];
const BOT_CHARS: [&str; 7] = ["，", "。", "？", "！", "、", "；", "："];
const DIGITS: &str = "1234567890";
const DIGIT_CHARS: [&str; 10] = ["!", "@", "#", "$", "%", "^", "&", "*", "(", ")"];

/// Java `String.length() == 1` is one UTF-16 code unit.
fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

/// Java `row.indexOf(key)`: empty key -> 0, non-single-char key -> -1.
fn row_index_of(row: &str, key: &str) -> i32 {
    if key.is_empty() {
        return 0;
    }
    if utf16_len(key) != 1 {
        return -1;
    }
    match row.find(key) {
        Some(i) => i as i32,
        None => -1,
    }
}

/// Which row/page a glyph key belongs to (`SwipeConfig.groupOf`).
pub fn group_of(key: &str, page: i32) -> i32 {
    if utf16_len(key) != 1 {
        return G_UNIFORM;
    }
    if page == PAGE_LETTERS {
        if TOP_ROW.contains(key) {
            return G_LETTER_TOP;
        }
        if MID_ROW.contains(key) {
            return G_LETTER_MID;
        }
        if BOT_ROW.contains(key) {
            return G_LETTER_BOT;
        }
        return G_UNIFORM;
    }
    if page == PAGE_NUMBER {
        return G_NUMBER;
    }
    if page == PAGE_SYMBOLS {
        return G_SYMBOL;
    }
    if page == PAGE_MORE {
        return G_MORE;
    }
    G_UNIFORM
}

fn char_of(row: &str, chars: &[&str], key: &str) -> String {
    let i = row_index_of(row, key);
    if i >= 0 && (i as usize) < chars.len() {
        format!("char:{}", chars[i as usize])
    } else {
        "sym".to_string()
    }
}

/// Built-in four actions for a key before any user override.
pub fn defaults(group: i32, key: &str) -> [String; 4] {
    let mut a = [
        "sym".to_string(),
        "hide".to_string(),
        "lr".to_string(),
        "lr".to_string(),
    ];
    match group {
        G_LETTER_TOP => a[0] = char_of(TOP_ROW, &TOP_CHARS, key),
        G_LETTER_MID => a[0] = char_of(MID_ROW, &MID_CHARS, key),
        G_LETTER_BOT => a[0] = char_of(BOT_ROW, &BOT_CHARS, key),
        G_NUMBER => {
            let i = row_index_of(DIGITS, key);
            a[0] = if i >= 0 {
                format!("char:{}", DIGIT_CHARS[i as usize])
            } else {
                "home".to_string()
            };
            a[1] = "home".to_string();
        }
        G_SYMBOL | G_MORE => a[0] = "home".to_string(),
        _ => {}
    }
    a
}

/// Short label used in the on-key four-direction legend.
pub fn short_name(action: &str, dir: i32, pages: bool) -> String {
    if let Some(s) = action.strip_prefix("char:") {
        return s.chars().take(6).collect();
    }
    match action {
        "none" => "无",
        "hide" => "收起",
        "home" => "主键盘",
        "sym" => "符号页",
        "lr" => {
            if pages {
                if dir == DIR_LEFT { "上一组" } else { "下一组" }
            } else if dir == DIR_LEFT {
                "光标左"
            } else {
                "光标右"
            }
        }
        "cursorL" => "光标左",
        "cursorR" => "光标右",
        "prev" => "上一组",
        "next" => "下一组",
        "space" => "空格",
        "enter" => "回车",
        "del" => "删除",
        "shift" | "upper" => "大写",
        "mode" => "中英",
        "pinyin" => "拼音",
        "ext" => "扩集",
        "settings" => "设置",
        "clear" => "清空",
        _ => "无",
    }
    .to_string()
}

/// Settings group label.
pub fn group_name(group: i32) -> String {
    match group {
        G_UNIFORM => "统一（所有键一样）",
        G_LETTER_TOP => "字母第 1 行 q~p",
        G_LETTER_MID => "字母第 2 行 a~l",
        G_LETTER_BOT => "字母第 3 行 z~m",
        G_NUMBER => "数字 / 符号页数字键",
        G_SYMBOL => "中文符号页",
        G_MORE => "更多符号页",
        _ => "其它",
    }
    .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn group_of_matches_pages_and_rows() {
        assert_eq!(group_of("q", 0), G_LETTER_TOP);
        assert_eq!(group_of("a", 0), G_LETTER_MID);
        assert_eq!(group_of("z", 0), G_LETTER_BOT);
        assert_eq!(group_of("1", 0), G_UNIFORM);
        assert_eq!(group_of("1", 1), G_NUMBER);
        assert_eq!(group_of("q", 2), G_SYMBOL);
        assert_eq!(group_of("q", 3), G_MORE);
        assert_eq!(group_of("q", 4), G_UNIFORM);
        assert_eq!(group_of("ab", 0), G_UNIFORM);
        assert_eq!(group_of("", 0), G_UNIFORM);
    }

    #[test]
    fn defaults_cover_every_group() {
        assert_eq!(defaults(G_UNIFORM, "q"), ["sym", "hide", "lr", "lr"]);
        assert_eq!(defaults(G_LETTER_TOP, "q"), ["char:1", "hide", "lr", "lr"]);
        assert_eq!(defaults(G_LETTER_TOP, "p"), ["char:0", "hide", "lr", "lr"]);
        assert_eq!(defaults(G_LETTER_MID, "a"), ["char:@", "hide", "lr", "lr"]);
        assert_eq!(defaults(G_LETTER_BOT, "z"), ["char:，", "hide", "lr", "lr"]);
        assert_eq!(defaults(G_LETTER_BOT, "c"), ["char:？", "hide", "lr", "lr"]);
        assert_eq!(defaults(G_NUMBER, "1"), ["char:!", "home", "lr", "lr"]);
        assert_eq!(defaults(G_NUMBER, "0"), ["char:)", "home", "lr", "lr"]);
        assert_eq!(defaults(G_NUMBER, "x"), ["home", "home", "lr", "lr"]);
        assert_eq!(defaults(G_SYMBOL, "q"), ["home", "hide", "lr", "lr"]);
        assert_eq!(defaults(G_MORE, "q"), ["home", "hide", "lr", "lr"]);
        // Unknown key on a letter row falls back to "sym".
        assert_eq!(defaults(G_LETTER_TOP, "1"), ["sym", "hide", "lr", "lr"]);
    }

    #[test]
    fn short_name_handles_chars_lr_and_actions() {
        assert_eq!(short_name("char:abcdefg", 0, false), "abcdef");
        assert_eq!(short_name("char:1", 0, false), "1");
        assert_eq!(short_name("lr", 2, true), "上一组");
        assert_eq!(short_name("lr", 3, true), "下一组");
        assert_eq!(short_name("lr", 2, false), "光标左");
        assert_eq!(short_name("lr", 3, false), "光标右");
        assert_eq!(short_name("none", 0, false), "无");
        assert_eq!(short_name("hide", 0, false), "收起");
        assert_eq!(short_name("home", 0, false), "主键盘");
        assert_eq!(short_name("sym", 0, false), "符号页");
        assert_eq!(short_name("cursorL", 0, false), "光标左");
        assert_eq!(short_name("cursorR", 0, false), "光标右");
        assert_eq!(short_name("upper", 0, false), "大写");
        assert_eq!(short_name("shift", 0, false), "大写");
        assert_eq!(short_name("mode", 0, false), "中英");
        assert_eq!(short_name("pinyin", 0, false), "拼音");
        assert_eq!(short_name("ext", 0, false), "扩集");
        assert_eq!(short_name("settings", 0, false), "设置");
        assert_eq!(short_name("clear", 0, false), "清空");
        assert_eq!(short_name("bogus", 0, false), "无");
        assert_eq!(short_name("", 0, false), "无");
    }

    #[test]
    fn group_names_match_settings_labels() {
        assert_eq!(group_name(G_UNIFORM), "统一（所有键一样）");
        assert_eq!(group_name(G_LETTER_TOP), "字母第 1 行 q~p");
        assert_eq!(group_name(G_LETTER_MID), "字母第 2 行 a~l");
        assert_eq!(group_name(G_LETTER_BOT), "字母第 3 行 z~m");
        assert_eq!(group_name(G_NUMBER), "数字 / 符号页数字键");
        assert_eq!(group_name(G_SYMBOL), "中文符号页");
        assert_eq!(group_name(G_MORE), "更多符号页");
        assert_eq!(group_name(99), "其它");
    }
}
