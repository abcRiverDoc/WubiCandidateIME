//! v4.1.21: remaining scattered pure helpers, Rust-only.
//!
//! Seven small functions that used to sit privately in three Android
//! classes. None of them touches Android APIs, so they move here unchanged
//! (bit-for-bit, float and 64-bit overflow semantics included):
//!
//!   * `visual_width`      — `FlexCandidateView.visualWidth` (青简 visual width:
//!                          CJK 1.0, digits 0.55, Latin 0.60, CJK punctuation 0,
//!                          everything else 0.55, walked over UTF-16 units);
//!   * `badge_num`         — `FlexCandidateView.badgeNum` (decimal badge);
//!   * `column_ratio`      — `WubiInputMethod.columnRatio` (0..1 row column pos);
//!   * `mix64`             — `WubiInputMethod.mix64` (64-bit splitmix-style mix);
//!   * `hash_of`           — `WubiInputMethod.hashOf` (31*h + UTF-16 unit);
//!   * `prefix_upper`      — `DictEngine.prefixUpper` (SQLite range bound,
//!                          "gg" -> "gh", "ggz" -> "gh", "zz" -> "zz{");
//!   * `result_code_hash`  — `DictEngine.resultCodeHash` (FNV-1a over UTF-16).

// v6.6.922: lib-test-only lint noise (test helper shapes + one hex literal).
#![allow(clippy::needless_range_loop, clippy::type_complexity,
          clippy::unusual_byte_groupings)]

/// `FlexCandidateView.visualWidth`: per-character visual width.
pub fn visual_width(s: &str) -> f32 {
    let mut w: f32 = 0.0;
    for c in s.encode_utf16() {
        if (0x4E00..=0x9FFF).contains(&c) {
            w += 1.0; // CJK ideographs
        } else if (0x30..=0x39).contains(&c) {
            w += 0.55; // digits
        } else if (0x41..=0x5A).contains(&c) || (0x61..=0x7A).contains(&c) {
            w += 0.60; // Latin letters
        } else if (0x3000..=0x303F).contains(&c) {
            // CJK punctuation takes no width
        } else {
            w += 0.55; // everything else counts as half width
        }
    }
    w
}

/// `FlexCandidateView.badgeNum`: the cached table only held "0".."15", which
/// is exactly `String.valueOf(n)`; the Rust formatter is the single source.
pub fn badge_num(n: i32) -> String {
    n.to_string()
}

/// `WubiInputMethod.columnRatio`: 0 (left) .. 1 (right) inside a row.
pub fn column_ratio(index: i32, count: i32) -> f32 {
    if count <= 1 {
        0.5
    } else {
        index as f32 / (count - 1) as f32
    }
}

/// `WubiInputMethod.mix64`: 64-bit mix (splitmix idea), Java long wrap-around.
pub fn mix64(h: i64, v: i64) -> i64 {
    let shifted = h.wrapping_shl(6);
    let ushift = ((h as u64) >> 2) as i64;
    let sum = v
        .wrapping_add(0x9E37_79B9_7F4A_7C15u64 as i64)
        .wrapping_add(shifted)
        .wrapping_add(ushift);
    h ^ sum
}

/// `WubiInputMethod.hashOf`: 31*h + UTF-16 unit, 64-bit wrap-around.
pub fn hash_of(s: &str) -> i64 {
    let mut h: i64 = 1_125_899_906_842_597;
    for c in s.encode_utf16() {
        h = 31i64.wrapping_mul(h).wrapping_add(c as i64);
    }
    h
}

/// `DictEngine.prefixUpper`: exclusive upper bound for a prefix range scan.
pub fn prefix_upper(code: &str) -> String {
    let mut units: Vec<u16> = code.encode_utf16().collect();
    let mut i = units.len();
    while i > 0 {
        i -= 1;
        if units[i] != b'z' as u16 {
            units[i] = units[i].wrapping_add(1);
            return String::from_utf16_lossy(&units[..=i]);
        }
    }
    let mut out = String::with_capacity(code.len() + 1);
    out.push_str(code);
    out.push('{');
    out
}

/// `DictEngine.resultCodeHash`: FNV-1a over UTF-16 units, 32-bit wrap-around.
pub fn result_code_hash(code: &str) -> i32 {
    let mut h: i32 = 0x811c_9dc5u32 as i32;
    for c in code.encode_utf16() {
        h ^= c as i32;
        h = h.wrapping_mul(0x0100_0193);
    }
    h
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn visual_width_golden_bits_from_java() {
        assert_eq!(visual_width("").to_bits(), 0x0);
        assert_eq!(visual_width("中").to_bits(), 0x3F800000);
        assert_eq!(visual_width("中国").to_bits(), 0x40000000);
        assert_eq!(visual_width("abc").to_bits(), 0x3FE66667);
        assert_eq!(visual_width("汉字abc123").to_bits(), 0x40AE6667);
        assert_eq!(visual_width("，。").to_bits(), 0x3F0CCCCD);
        assert_eq!(visual_width("é").to_bits(), 0x3F0CCCCD);
        assert_eq!(visual_width("ab cd").to_bits(), 0x403CCCCC);
        assert_eq!(visual_width("12345").to_bits(), 0x40300000);
        assert_eq!(visual_width("A中3，").to_bits(), 0x402CCCCD);
        // supplementary code point = two UTF-16 units, both counted as 0.55
        assert_eq!(visual_width("\u{20000}").to_bits(), 0x3F8CCCCD);
    }

    #[test]
    fn badge_num_matches_string_value_of() {
        assert_eq!(badge_num(-1), "-1");
        assert_eq!(badge_num(0), "0");
        assert_eq!(badge_num(5), "5");
        assert_eq!(badge_num(9), "9");
        assert_eq!(badge_num(10), "10");
        assert_eq!(badge_num(15), "15");
        assert_eq!(badge_num(16), "16");
        assert_eq!(badge_num(100), "100");
    }

    #[test]
    fn column_ratio_golden_bits_from_java() {
        assert_eq!(column_ratio(0, 0).to_bits(), 0x3F000000);
        assert_eq!(column_ratio(0, 1).to_bits(), 0x3F000000);
        assert_eq!(column_ratio(1, 1).to_bits(), 0x3F000000);
        assert_eq!(column_ratio(0, 2).to_bits(), 0x0);
        assert_eq!(column_ratio(1, 2).to_bits(), 0x3F800000);
        assert_eq!(column_ratio(0, 3).to_bits(), 0x0);
        assert_eq!(column_ratio(1, 3).to_bits(), 0x3F000000);
        assert_eq!(column_ratio(2, 3).to_bits(), 0x3F800000);
        assert_eq!(column_ratio(2, 5).to_bits(), 0x3F000000);
        assert_eq!(column_ratio(4, 5).to_bits(), 0x3F800000);
        assert_eq!(column_ratio(-1, 0).to_bits(), 0x3F000000);
        assert_eq!(column_ratio(5, 3).to_bits(), 0x40200000);
    }

    #[test]
    fn mix64_golden_vectors_from_java() {
        assert_eq!(mix64(0, 0) as u64, 0x9E37_79B9_7F4A_7C15);
        assert_eq!(mix64(1, 2) as u64, 0x9E37_79B9_7F4A_7C56);
        assert_eq!(mix64(1_125_899_906_842_597, 5) as u64, 0x9F3B_8646_80B5_8AB6);
        assert_eq!(mix64(-1, -1) as u64, 0x21C8_8646_80B5_842C);
        assert_eq!(
            mix64(0x1234_5678_9ABC_DEF, 0x9E37_79B9_7F4A_7C15u64 as i64) as u64,
            0x84AA_5BC8_C258_AA8A
        );
        assert_eq!(
            mix64(i64::MIN, 0x11) as u64,
            0x3E37_79B9_7F4A_7C26
        );
        let chain = mix64(hash_of("en:"), hash_of("abc"));
        assert_eq!(chain as u64, 0xD269_8646_8378_E8B1);
    }

    #[test]
    fn hash_of_golden_vectors_from_java() {
        assert_eq!(hash_of("") as u64, 0x3FFFFFFFFFFE5);
        assert_eq!(hash_of("a") as u64, 0x7BFFFFFFFFFD1C);
        assert_eq!(hash_of("abc") as u64, 0xD17BFFFFFFF5325D);
        assert_eq!(hash_of("en:") as u64, 0xD17BFFFFFFF542AC);
        assert_eq!(hash_of("五笔") as u64, 0xF040000000999A5);
        assert_eq!(hash_of("WubiInputMethod") as u64, 0x28EE_BBEE_B5AE_69C1);
        assert_eq!(hash_of("\u{20000}") as u64, 0xF040000001AA665);
        assert_eq!(hash_of("中a1") as u64, 0xD17C000001193CD8);
    }

    #[test]
    fn prefix_upper_golden_strings_from_java() {
        assert_eq!(prefix_upper(""), "{");
        assert_eq!(prefix_upper("a"), "b");
        assert_eq!(prefix_upper("gg"), "gh");
        assert_eq!(prefix_upper("ggz"), "gh");
        assert_eq!(prefix_upper("zz"), "zz{");
        assert_eq!(prefix_upper("zzz"), "zzz{");
        assert_eq!(prefix_upper("abc"), "abd");
        assert_eq!(prefix_upper("abz"), "ac");
        assert_eq!(prefix_upper("azz"), "b");
        assert_eq!(prefix_upper("z"), "z{");
        assert_eq!(prefix_upper("a9"), "a:"); // char + 1, not letter-aware
        assert_eq!(prefix_upper("zaz"), "zb");
        assert_eq!(prefix_upper("中文"), "中斈"); // U+6587 + 1 = U+6588
    }

    #[test]
    fn result_code_hash_golden_vectors_from_java() {
        assert_eq!(result_code_hash("") as u32, 0x811C_9DC5);
        assert_eq!(result_code_hash("a") as u32, 0xE40C_292C);
        assert_eq!(result_code_hash("gg") as u32, 0x3A20_6AB3);
        assert_eq!(result_code_hash("wubi") as u32, 0xFC1C_1138);
        assert_eq!(result_code_hash("中国") as u32, 0x56E2_761F);
        assert_eq!(result_code_hash("abcdef") as u32, 0xFF47_8A2A);
    }
}
