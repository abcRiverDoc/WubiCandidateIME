//! v4.0.141 — digit-string -> Chinese amount candidates, migrated from Java
//! `AmountCandidates` (pure logic, zero Android dependency).
//!
//! The mapping is deliberately "un-smart": 100000 reads 一十万, 10 reads 十.
//! These spellings are already-committed text, so they are locked by the
//! golden vectors in check_amount_candidates.py / tools/verify_rust_logic.rs.
//! Byte-for-byte identical to the Java class; do not "fix" the spellings.

const NUM_UPPER: [char; 10] = ['零', '壹', '贰', '叁', '肆', '伍', '陆', '柒', '捌', '玖'];
const NUM_LOWER: [char; 10] = ['零', '一', '二', '三', '四', '五', '六', '七', '八', '九'];
const UNIT_UPPER: [&str; 13] = [
    "", "拾", "佰", "仟", "万", "拾", "佰", "仟", "亿", "拾", "佰", "仟", "万",
];
const UNIT_LOWER: [&str; 13] = [
    "", "十", "百", "千", "万", "十", "百", "千", "亿", "十", "百", "千", "万",
];

/// Null / empty / non-digit / more than 12 significant digits -> None.
pub fn to_chinese(digits: Option<&str>, upper: bool) -> Option<String> {
    let digits = digits?;
    if digits.is_empty() {
        return None;
    }
    let b = digits.as_bytes();
    if !b.iter().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let n = b.len();
    let mut st = 0usize;
    while st < n && b[st] == b'0' {
        st += 1;
    }
    if st == n {
        return Some("零".to_string());
    }
    let s = &b[st..];
    let len = s.len();
    if len > 12 {
        return None;
    }
    let num = if upper { &NUM_UPPER } else { &NUM_LOWER };
    let unit = if upper { &UNIT_UPPER } else { &UNIT_LOWER };
    let mut out = String::with_capacity(len * 6);
    let mut zero_pending = false;
    for (i, &byte) in s.iter().enumerate() {
        let d = (byte - b'0') as usize;
        let pos = len - 1 - i;
        if d == 0 {
            zero_pending = true;
            // 万 / 亿 positions keep their section unit even when zero.
            if pos == 4 || pos == 8 {
                out.push_str(unit[pos]);
                zero_pending = false;
            }
            continue;
        }
        if zero_pending && !out.is_empty() {
            out.push(num[0]);
        }
        zero_pending = false;
        // Spoken lower-case drops the leading 一 of 一十.
        if !upper && d == 1 && pos == 1 && out.is_empty() {
            out.push_str(unit[pos]);
            continue;
        }
        out.push(num[d]);
        out.push_str(unit[pos]);
    }
    Some(out)
}

/// Candidate order: upper / upper+元整 / lower / original.
pub fn candidates(digits: Option<&str>) -> Vec<String> {
    let mut out = Vec::with_capacity(4);
    let digits = match digits {
        Some(d) if !d.is_empty() => d,
        _ => return out,
    };
    if let Some(up) = to_chinese(Some(digits), true) {
        out.push(up.clone());
        out.push(format!("{}元整", up));
    }
    if let Some(lo) = to_chinese(Some(digits), false) {
        out.push(lo);
    }
    out.push(digits.to_string());
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v(a: &[&str]) -> Vec<String> {
        a.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn golden_candidates() {
        assert_eq!(candidates(Some("1234")), v(&["壹仟贰佰叁拾肆", "壹仟贰佰叁拾肆元整", "一千二百三十四", "1234"]));
        assert_eq!(candidates(Some("10")), v(&["壹拾", "壹拾元整", "十", "10"]));
        assert_eq!(candidates(Some("0")), v(&["零", "零元整", "零", "0"]));
        assert_eq!(candidates(Some("000")), v(&["零", "零元整", "零", "000"]));
        assert_eq!(candidates(Some("105")), v(&["壹佰零伍", "壹佰零伍元整", "一百零五", "105"]));
        assert_eq!(candidates(Some("10000")), v(&["壹万", "壹万元整", "一万", "10000"]));
        assert_eq!(candidates(Some("100000")), v(&["壹拾万", "壹拾万元整", "一十万", "100000"]));
        assert_eq!(candidates(Some("123456789012")), v(&[
            "壹仟贰佰叁拾肆亿伍仟陆佰柒拾捌万玖仟零壹拾贰",
            "壹仟贰佰叁拾肆亿伍仟陆佰柒拾捌万玖仟零壹拾贰元整",
            "一千二百三十四亿五千六百七十八万九千零一十二",
            "123456789012",
        ]));
        assert_eq!(candidates(Some("1234567890123")), v(&["1234567890123"]));
        assert_eq!(candidates(Some("")), v(&[]));
        assert_eq!(candidates(Some("12a")), v(&["12a"]));
    }
}
