//! v6.6.667 (P2): pure numeric helpers from `CandidateStyle`, Rust-only.
//!
//! Android-dependent parts (DisplayMetrics, SharedPreferences, Typeface) stay
//! in Java; the fold scale, clamping, text-size formula and custom-font cache
//! stamp are pure arithmetic and move here bit-for-bit.

/// Fold cover scale (v6.6.901: 0.72, keeps 28sp * 0.72 = 20.16sp below the
/// 20.4sp CJK clip threshold) and full/unfolded scale.
pub const COVER_SCALE: f32 = 0.72;
pub const FULL_SCALE: f32 = 1.0;

/// `CandidateStyle.displayScale` decision over live width dp and config dp.
pub fn display_scale(w_dp: i32, sw_dp: i32) -> f32 {
    if w_dp > 0 && w_dp < 600 {
        return COVER_SCALE;
    }
    if sw_dp > 0 && sw_dp < 600 {
        return COVER_SCALE;
    }
    FULL_SCALE
}

/// Inclusive integer clamp (Java `v < lo ? lo : (v > hi ? hi : v)`).
pub fn clamp_int(v: i32, lo: i32, hi: i32) -> i32 {
    if v < lo { lo } else if v > hi { hi } else { v }
}

/// `CandidateStyle.textSize`: clamp raw sp to 10..34, multiply by the fold
/// scale, then floor at 14sp.
pub fn text_size_sp(raw: i32, scale: f32) -> f32 {
    let v = clamp_int(raw, 10, 34) as f32;
    (v * scale).max(14.0)
}

/// `CandidateStyle.fontIndex`: out-of-range values fall back to FONT_DEFAULT.
pub fn font_index(v: i32) -> i32 {
    if !(0..=4).contains(&v) { 0 } else { v }
}

/// `CandidateStyle.groupSize` (1..60), `columns` (1..6), `rows` (2..10).
pub fn group_size(v: i32) -> i32 { clamp_int(v, 1, 60) }
pub fn columns(v: i32) -> i32 { clamp_int(v, 1, 6) }
pub fn rows(v: i32) -> i32 { clamp_int(v, 2, 10) }

/// `CandidateStyle.customTypeface` stamp: `(lastModified << 1) ^ length`.
pub fn custom_stamp(last_modified: i64, length: i64) -> i64 {
    last_modified.wrapping_shl(1) ^ length
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn display_scale_cover_and_unfolded() {
        assert_eq!(display_scale(360, 0), 0.72);
        assert_eq!(display_scale(0, 412), 0.72);
        assert_eq!(display_scale(360, 800), 0.72);
        assert_eq!(display_scale(0, 0), 1.0);
        assert_eq!(display_scale(600, 600), 1.0);
        assert_eq!(display_scale(-1, -1), 1.0);
    }

    #[test]
    fn text_size_clamps_and_floor() {
        assert_eq!(text_size_sp(28, 0.72), 20.16);
        assert_eq!(text_size_sp(28, 1.0), 28.0);
        assert_eq!(text_size_sp(9, 1.0), 14.0);
        assert_eq!(text_size_sp(10, 0.72), 14.0);
        assert_eq!(text_size_sp(34, 1.0), 34.0);
        assert!((text_size_sp(99, 0.72) - 24.48).abs() < 1e-4);
    }

    #[test]
    fn font_index_falls_back_to_default() {
        assert_eq!(font_index(-1), 0);
        assert_eq!(font_index(0), 0);
        assert_eq!(font_index(4), 4);
        assert_eq!(font_index(5), 0);
    }

    #[test]
    fn group_column_row_clamps() {
        assert_eq!(group_size(0), 1);
        assert_eq!(group_size(20), 20);
        assert_eq!(group_size(61), 60);
        assert_eq!(columns(-3), 1);
        assert_eq!(columns(3), 3);
        assert_eq!(columns(7), 6);
        assert_eq!(rows(1), 2);
        assert_eq!(rows(6), 6);
        assert_eq!(rows(11), 10);
    }

    #[test]
    fn custom_stamp_matches_java_signed_long() {
        assert_eq!(custom_stamp(0, 1234), 1234);
        assert_eq!(custom_stamp(100, 7), 207);
        assert_eq!(custom_stamp(-1, 0), -2);
    }
}
