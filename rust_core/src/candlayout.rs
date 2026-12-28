//! v6.6.899 (Rust-only batch 4): floating candidate-grid geometry, the
//! candidate number badge table, and the auto text-size factor, moved out of
//! `FlexCandidateView`.
//!
//! All three are pure arithmetic over values the view already has (measured
//! child sizes, slot index, visual width). No Android types are touched, and
//! every function reproduces the Java evaluation order exactly.

/// v4.0.17/v4.0.21: the measured-size loop runs at most this many passes.
pub const FIT_MAX_ITER: usize = 3;
/// v4.0.21: absolute floor for a fitted candidate text size (sp).
pub const FIT_ABS_FLOOR: f32 = 13.0;
/// v4.0.21: relative floor = base * this.
pub const FIT_REL_FLOOR: f32 = 0.62;

/// `FlexCandidateView.badgeText`: the key that picks candidate `slot`
/// (0-based). Returns `(text, dim)`; `text` is `None` for slot 0 (the space
/// key picks the first candidate and shows no badge).
pub fn badge_text(slot: i32) -> (Option<String>, bool) {
    match slot {
        0 => (None, false),
        1 => (Some("，".to_string()), false),
        2 => (Some("。".to_string()), false),
        3 => (Some("/".to_string()), false),
        4..=8 => (Some((slot + 1).to_string()), false),
        9 => (Some("0".to_string()), false),
        s if s >= 10 => (Some((s + 1).to_string()), true),
        _ => (None, false),
    }
}

/// `FlexCandidateView.fitTextSize` stage 1: the initial size multiplier for a
/// candidate whose visual width is `vw`.
pub fn fit_factor(vw: f32) -> f32 {
    if vw <= 1.2 {
        1.06
    } else if vw <= 2.4 {
        1.0
    } else if vw <= 4.5 {
        0.90
    } else if vw <= 6.5 {
        0.80
    } else {
        0.68
    }
}

/// `FlexCandidateView.fitTextSize` stage 3: one adjustment step of the
/// measure-and-shrink loop.
///
/// * `size`        — current text size (sp);
/// * `sd`          — scaled density (px per sp);
/// * `max_text_w`  — available width in px;
/// * `measured_px` — `Paint.measureText` at `size * sd`;
/// * `floor`       — absolute floor (sp), computed by the caller.
///
/// Guarantees progress even when the measurement is stale or zero: if the
/// measured width still exceeds the cap after `FIT_MAX_ITER` passes the last
/// value is kept, and the result never drops below `floor`.
pub fn fit_next_size(size: f32, floor: f32, max_text_w: i32, measured_px: f32) -> f32 {
    let nw = size * max_text_w as f32 / measured_px.max(1.0);
    nw.max(floor)
}

/// Result of running the whole fit loop given a closure that measures a text
/// size (px per sp = `sd`).
pub fn fit_text_size<M: FnMut(f32) -> f32>(
    base: f32,
    vw: f32,
    sd: f32,
    max_text_w: i32,
    mut measure: M,
) -> f32 {
    let mut size = base * fit_factor(vw);
    let floor = FIT_ABS_FLOOR.max(base * FIT_REL_FLOOR);
    for _ in 0..FIT_MAX_ITER {
        let mw = measure(size * sd);
        if mw <= max_text_w as f32 {
            break;
        }
        size = fit_next_size(size, floor, max_text_w, mw);
    }
    floor.max(size)
}

/// One child of the grid, as measured by the ViewGroup.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CellBox {
    pub w: i32,
    pub h: i32,
    pub left_margin: i32,
    pub right_margin: i32,
    pub top_margin: i32,
    pub bottom_margin: i32,
}

/// Flow-wrap grid result: the position of every cell and the content size.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GridResult {
    pub x: Vec<i32>,
    pub y: Vec<i32>,
    pub used_w: i32,
    pub used_h: i32,
}

/// `FlexCandidateView.onMeasure` flow-wrap pass, produced as a layout plan.
/// `width` is the measured width (or the layout width), `max_columns` 0 means
/// unlimited, `top_tight` drops the first row's top margin.
pub fn flow_grid(
    cells: &[CellBox],
    padding_left: i32,
    padding_top: i32,
    padding_right: i32,
    padding_bottom: i32,
    width: i32,
    max_columns: i32,
    top_tight: bool,
    min_content_height: i32,
) -> GridResult {
    let avail = width - padding_left - padding_right;
    let mut x_pos = Vec::with_capacity(cells.len());
    let mut y_pos = Vec::with_capacity(cells.len());
    let mut x = 0i32;
    let mut y = padding_top;
    let mut row_h = 0i32;
    let mut used = 0i32;
    let mut col = 0i32;
    let mut first_row = true;
    for c in cells {
        let cw = c.w + c.left_margin + c.right_margin;
        let full_row = max_columns > 0 && col >= max_columns;
        if x > 0 && (full_row || x + cw > avail) {
            y += row_h;
            row_h = 0;
            x = 0;
            col = 0;
            first_row = false;
        }
        let top_m = if top_tight && first_row { 0 } else { c.top_margin };
        x_pos.push(padding_left + x + c.left_margin);
        y_pos.push(y + top_m);
        let ch = c.h + top_m + c.bottom_margin;
        x += cw;
        col += 1;
        if x > used {
            used = x;
        }
        if ch > row_h {
            row_h = ch;
        }
    }
    y += row_h;
    let desired_w = used + padding_left + padding_right;
    let desired_h = (y + padding_bottom).max(min_content_height);
    GridResult {
        x: x_pos,
        y: y_pos,
        used_w: desired_w,
        used_h: desired_h,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn badge_table_covers_all_slots() {
        assert_eq!(badge_text(0), (None, false));
        assert_eq!(badge_text(1), (Some("，".to_string()), false));
        assert_eq!(badge_text(2), (Some("。".to_string()), false));
        assert_eq!(badge_text(3), (Some("/".to_string()), false));
        assert_eq!(badge_text(4), (Some("5".to_string()), false));
        assert_eq!(badge_text(8), (Some("9".to_string()), false));
        assert_eq!(badge_text(9), (Some("0".to_string()), false));
        assert_eq!(badge_text(10), (Some("11".to_string()), true));
        assert_eq!(badge_text(20), (Some("21".to_string()), true));
        assert_eq!(badge_text(-1), (None, false));
    }

    #[test]
    fn fit_factor_boundaries_match_java() {
        assert_eq!(fit_factor(0.0), 1.06);
        assert_eq!(fit_factor(1.2), 1.06);
        assert_eq!(fit_factor(1.21), 1.0);
        assert_eq!(fit_factor(2.4), 1.0);
        assert_eq!(fit_factor(2.41), 0.90);
        assert_eq!(fit_factor(4.5), 0.90);
        assert_eq!(fit_factor(6.5), 0.80);
        assert_eq!(fit_factor(6.51), 0.68);
        assert_eq!(fit_factor(10.0), 0.68);
    }

    #[test]
    fn fit_text_size_shrinks_to_fit_then_stops() {
        // base 26, vw 1.0 -> factor 1.06 -> size 27.56; measure 1.05x ->
        // 57.88 <= 60 -> break at the initial size
        let r = fit_text_size(26.0, 1.0, 2.0, 60, |s| s * 1.05);
        assert!((r - 27.56).abs() < 1e-4, "r={}", r);
    }

    #[test]
    fn fit_text_size_floor_wins_for_very_long_text() {
        // measure always far too wide -> shrinks to floor = max(13, 26*0.62=16.12)
        let r = fit_text_size(26.0, 8.0, 2.0, 40, |_| 999.0);
        assert!((r - 16.12).abs() < 1e-4, "r={}", r);
    }

    #[test]
    fn fit_next_size_never_divides_by_zero() {
        // measured_px 0 -> max(1.0) guard -> huge value, floored at `floor`
        let v = fit_next_size(20.0, 13.0, 100, 0.0);
        assert!(v >= 13.0);
        // measured 80, cap 40, size 20 -> 10 -> floored to 13
        let v2 = fit_next_size(20.0, 13.0, 40, 80.0);
        assert_eq!(v2, 13.0);
    }

    #[test]
    fn flow_grid_wraps_by_columns_and_width() {
        let cell = |w: i32| CellBox {
            w,
            h: 40,
            left_margin: 2,
            right_margin: 2,
            top_margin: 2,
            bottom_margin: 2,
        };
        // 3 cells of width 100 with margins -> cw 104 each; avail 300 ->
        // cell0 x=0, cell1 x=104, cell2 wraps (x=208, 208+104=312 > 300)
        let cells = vec![cell(100), cell(100), cell(100)];
        let g = flow_grid(&cells, 0, 0, 0, 0, 300, 0, false, 0);
        assert_eq!(g.x, vec![2, 106, 2]);
        assert_eq!(g.y, vec![2, 2, 46]);
        // used_w is the widest single row (2 x 104 = 208), not the sum
        assert_eq!(g.used_w, 208);
        // row 1 starts at y=0 (padding) with height 44 (40 + 2 + 2); the
        // wrap adds rowH to y -> 44, row 2 starts at 44 + top margin 2 = 46,
        // and the final y += rowH gives 44 + 44 = 88
        assert_eq!(g.used_h, 88);
    }

    #[test]
    fn flow_grid_hard_column_cap_and_top_tight() {
        let cell = CellBox {
            w: 20,
            h: 30,
            left_margin: 1,
            right_margin: 1,
            top_margin: 5,
            bottom_margin: 1,
        };
        let cells = vec![cell, cell, cell];
        // max_columns 2 forces the 3rd onto the next row (x resets)
        let g = flow_grid(&cells, 0, 0, 0, 0, 1000, 2, true, 200);
        assert_eq!(g.x, vec![1, 23, 1]);
        // first row top margin dropped by top_tight; 2nd row y = 0 + rowH(31)
        // + its own top margin 5 = 36
        assert_eq!(g.y, vec![0, 0, 36]);
        // min_content_height floors the used height
        assert_eq!(g.used_h, 200);
    }

    #[test]
    fn flow_grid_padding_applied() {
        let cell = CellBox {
            w: 10,
            h: 10,
            left_margin: 0,
            right_margin: 0,
            top_margin: 0,
            bottom_margin: 0,
        };
        let g = flow_grid(&[cell], 4, 6, 4, 8, 100, 0, false, 0);
        assert_eq!(g.x, vec![4]);
        assert_eq!(g.y, vec![6]);
        assert_eq!(g.used_w, 18);
        assert_eq!(g.used_h, 24);
    }
}

/// v6.6.913: `FlexCandidateView.vpadDp` — cell vertical padding (dp) scaled
/// by the folded display factor, floored at 12dp.
pub fn cell_vpad_dp(base_vpad_dp: i32, display_scale: f32) -> i32 {
    let scaled = (base_vpad_dp as f32 * display_scale).round() as i32;
    scaled.max(12)
}

/// v6.6.913: `FlexCandidateView.lineHeightDp` — text line height (dp) from
/// the resolved font size, `roundDown(sizeSp * 1.4)`, lifted by measured
/// font metrics when the custom typeface is taller.
pub fn line_height_dp(size_sp: f32, measured_dp: i32) -> i32 {
    let fallback = (size_sp * 1.4f32) as i32;
    fallback.max(measured_dp)
}

/// v6.6.913: `FlexCandidateView.rowHeightDp` — total height of one candidate
/// row (dp): line + vpad*2 + margin*2 + 4 spare, with a 24dp floor.
pub fn row_height_dp(line_dp: i32, vpad_dp: i32, margin_dp: i32, dp24: i32) -> i32 {
    let h = line_dp + vpad_dp * 2 + margin_dp * 2 + 4;
    h.max(dp24)
}

#[cfg(test)]
mod geometry_tests {
    use super::*;

    #[test]
    fn candidate_row_geometry() {
        assert_eq!(cell_vpad_dp(18, 1.0), 18);
        assert_eq!(cell_vpad_dp(18, 0.72), 13);
        assert_eq!(cell_vpad_dp(14, 0.5), 12, "12dp floor");
        assert_eq!(line_height_dp(28.0, 0), 39);
        assert_eq!(line_height_dp(28.0, 52), 52, "measured metrics win");
        assert_eq!(line_height_dp(16.0, 10), 22);
        assert_eq!(row_height_dp(39, 18, 4, 24), 39 + 36 + 8 + 4);
        assert_eq!(row_height_dp(0, 0, 0, 24), 24, "24dp floor");
        assert_eq!(row_height_dp(5, 1, 1, 24), 24);
    }
}
