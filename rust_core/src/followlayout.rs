//! v6.6.899 (Rust-only batch 4): floating-candidate geometry, moved out of
//! `WubiInputMethod`.
//!
//! Pure integer/float arithmetic only — no Android APIs. The Java host keeps
//! the view plumbing (`setTranslationX/Y`, visibility, SharedPreferences) and
//! calls these functions for every decision that used to be inline:
//!
//!   * `far_field_editor`      — `WubiInputMethod.farFieldEditor`;
//!   * `far_field_reach_pct`   — `WubiInputMethod.farFieldReachPct`;
//!   * `far_field_ceiling`     — `WubiInputMethod.farFieldHeadroomCeiling`;
//!   * `far_field_target`      — `WubiInputMethod.farFieldTargetHeadroomPx`;
//!   * `far_field_auto`        — `WubiInputMethod.farFieldAutoHeadroomPx`;
//!   * `physical_headroom_cap` — `WubiInputMethod.physicalHeadroomCapPx`;
//!   * `card_alpha_for_edge`  — card opacity while the IME window sits at the
//!                              very top of the display (v4.0.53 safe-area).
//!
//! All arithmetic follows the Java `int`/`float` evaluation order so the
//! results are bit-identical to the previous inline code.

/// Maximum transparency alpha the card may take when the window top reaches
/// the display top (status-bar area is never covered).
pub const CARD_MAX_ALPHA: i32 = 0xFF;

/// `WubiInputMethod.farFieldEditor`: is the caret so high above the keyboard
/// that the strip must not chase it (WeChat's top search box)?
pub fn far_field_editor(
    cursor_valid: bool,
    screen_h_px: i32,
    keyboard_h_px: i32,
    editor_bottom: f32,
    cursor_screen_y: f32,
    dp36: i32,
    dp180: i32,
) -> bool {
    if !cursor_valid {
        return false;
    }
    if screen_h_px <= 0 || keyboard_h_px <= 0 {
        return false;
    }
    let bottom = if !editor_bottom.is_nan() {
        editor_bottom
    } else if cursor_valid {
        cursor_screen_y + dp36 as f32
    } else {
        f32::NAN
    };
    if bottom.is_nan() {
        return false;
    }
    let keyboard_top = screen_h_px - keyboard_h_px;
    (keyboard_top as f32 - bottom) > dp180 as f32
}

/// `WubiInputMethod.farFieldReachPct`: 0 = near keyboard, 1 = balanced,
/// 2 = near the field.
pub fn far_field_reach_pct(v: i32) -> i32 {
    if v == 0 {
        35
    } else if v == 2 {
        55
    } else {
        45
    }
}

/// `WubiInputMethod.farFieldHeadroomCeiling`: strip ceiling while a
/// top-of-screen field is active, capped by the physical room above the
/// keyboard.
pub fn far_field_ceiling(physical_cap: i32, screen_h_px: i32, reach_pct: i32) -> i32 {
    let safe = if screen_h_px > 0 {
        screen_h_px * reach_pct / 100
    } else {
        physical_cap
    };
    physical_cap.min(safe)
}

/// `WubiInputMethod.farFieldTargetHeadroomPx`: strip height that puts the
/// card's top just below the field.
#[allow(clippy::too_many_arguments)]
pub fn far_field_target(
    screen_h_px: i32,
    keyboard_h_px: i32,
    editor_bottom: f32,
    cursor_valid: bool,
    cursor_screen_y: f32,
    dp36: i32,
    field_gap_px: i32,
    ceiling: i32,
    fixed_px: i32,
) -> i32 {
    let keyboard_top = screen_h_px - keyboard_h_px;
    let bottom = if !editor_bottom.is_nan() {
        editor_bottom
    } else if cursor_valid {
        cursor_screen_y + dp36 as f32
    } else {
        keyboard_top as f32
    };
    let want = (keyboard_top as f32 - bottom - field_gap_px as f32) as i32;
    let want = if want > ceiling { ceiling } else { want };
    let floor = fixed_px.min(ceiling);
    let want = if want < floor { floor } else { want };
    want.max(0)
}

/// `WubiInputMethod.farFieldAutoHeadroomPx`: self-adjusting strip for a
/// top-of-screen field. The ONLY ceiling is the physical room above the
/// keyboard; no reach-percent tier.
#[allow(clippy::too_many_arguments)]
pub fn far_field_auto(
    screen_h_px: i32,
    keyboard_h_px: i32,
    editor_bottom: f32,
    no_cursor_field_px: i32,
    field_gap_px: i32,
    fixed_px: i32,
    physical_cap: i32,
) -> i32 {
    let keyboard_top = screen_h_px - keyboard_h_px;
    let bottom = if !editor_bottom.is_nan() {
        editor_bottom
    } else {
        (keyboard_top - no_cursor_field_px) as f32
    };
    let mut want = (keyboard_top as f32 - bottom - field_gap_px as f32) as i32;
    if want < fixed_px {
        want = fixed_px;
    }
    if want > physical_cap {
        want = physical_cap;
    }
    want.max(0)
}

/// `WubiInputMethod.physicalHeadroomCapPx`: real vertical space left above
/// the keyboard on the current display.
#[allow(clippy::too_many_arguments)]
pub fn physical_headroom_cap(
    screen_h_px: i32,
    screen_h_live: i32,
    keyboard_h_px: i32,
    dp24: i32,
    compact: bool,
    dp72: i32,
    fixed_px: i32,
) -> i32 {
    let sh = if screen_h_px > 0 { screen_h_px } else { screen_h_live };
    if sh <= 0 {
        return fixed_px;
    }
    let mut by_window = if keyboard_h_px > 0 {
        (sh - keyboard_h_px).max(0)
    } else {
        sh * 3 / 5
    };
    by_window = (by_window - dp24).max(0);
    let by_ratio = if compact {
        sh * 55 / 100
    } else {
        by_window
    };
    let cap = by_ratio.min(by_window).max(0);
    // Java `Math.min(dp(72), byRatio)`: byRatio is never negative here
    // (sh*55/100 > 0), so the floor never exceeds the cap.
    let floor = dp72.min(by_ratio).max(0);
    cap.max(floor)
}

/// v6.6.913: `WubiInputMethod.fixedHeadroomPx` — the user preset (px) capped
/// at 60% of the live screen height, with an 80dp floor.
pub fn fixed_headroom_px(preset_dp: i32, screen_h_live: i32, dp80: i32) -> i32 {
    let cap = screen_h_live * 3 / 5;
    let mut v = preset_dp;
    if v > cap {
        v = cap;
    }
    v.max(dp80)
}

/// v6.6.913: `WubiInputMethod.panelHeadroomPx` — the strip must equal the
/// visible panel height (plus a raise when the lookup panel is open), capped
/// by the physical headroom and floored at 16dp.
pub fn panel_headroom_px(
    panel_h: i32,
    raise_px: i32,
    physical_cap_px: i32,
    dp16: i32,
) -> i32 {
    let mut want = panel_h.max(0) + raise_px.max(0);
    if want > physical_cap_px {
        want = physical_cap_px;
    }
    want.max(dp16)
}

/// `WubiInputMethod.updateAutoHeadroom` legacy (caret-following) strip:
/// the headroom needed to place the card's bottom just above the caret,
/// clamped to `[min, max]`.
pub fn auto_headroom_needed(
    screen_h_px: i32,
    keyboard_h_px: i32,
    cursor_screen_y: f32,
    card_budget_px: i32,
    gap_px: i32,
    min_px: i32,
    max_px: i32,
) -> i32 {
    let keyboard_top = screen_h_px - keyboard_h_px;
    let mut needed = (keyboard_top - cursor_screen_y as i32) + card_budget_px + gap_px;
    if needed < min_px {
        needed = min_px;
    }
    if needed > max_px {
        needed = max_px;
    }
    needed
}

/// `WubiInputMethod.compactDisplay`: short cover display, or one where the
/// keyboard eats most of the height.
pub fn compact_display(screen_h_px: i32, keyboard_h_px: i32, dp700: i32) -> bool {
    if screen_h_px < dp700 {
        return true;
    }
    keyboard_h_px > 0 && keyboard_h_px * 100 > screen_h_px * 55
}

/// v4.0.53 safe area: when the transparency strip reaches the display top,
/// clamp the card below the status bar and fade it so it never paints under
/// the clock / notch. Returns the alpha to apply (0..255).
///
/// `top` is the card top in window coordinates, `safe_top` the status-bar
/// height in window coordinates, `h` the card height and `kb_top` the
/// keyboard top. A card that cannot fit below the safe-top keeps full alpha
/// (it is already clamped by the caller's maxTy).
pub fn card_alpha_for_edge(top: f32, safe_top: f32, h: f32, kb_top: f32) -> i32 {
    if safe_top <= 0.0 {
        return CARD_MAX_ALPHA;
    }
    let _ = kb_top;
    let floor = safe_top;
    if top < floor && h > 0.0 {
        // Overlap with the status bar: fade proportionally to how much of
        // the card sits above the safe top.
        let overlap = (floor - top) / h;
        let alpha = (CARD_MAX_ALPHA as f32 * (1.0 - overlap * 2.0)).max(0.0);
        alpha as i32
    } else {
        CARD_MAX_ALPHA
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn far_field_detection_matches_java() {
        // screen 2200, keyboard 900 -> kbTop 1300; bottom 400 -> 900px gap
        assert!(far_field_editor(true, 2200, 900, 400.0, 500.0, 90, 450));
        // bottom 1000 -> 300px gap, below the 180dp (450px) threshold
        assert!(!far_field_editor(true, 2200, 900, 1000.0, 1000.0, 90, 450));
        // no cursor -> never far field
        assert!(!far_field_editor(false, 2200, 900, 400.0, 500.0, 90, 450));
        // NaN editor bottom falls back to cursor + 36dp
        assert!(far_field_editor(true, 2200, 900, f32::NAN, 300.0, 90, 450));
        // zero screen/keyboard -> false
        assert!(!far_field_editor(true, 0, 900, 400.0, 500.0, 90, 450));
        assert!(!far_field_editor(true, 2200, 0, 400.0, 500.0, 90, 450));
    }

    #[test]
    fn reach_pct_table() {
        assert_eq!(far_field_reach_pct(0), 35);
        assert_eq!(far_field_reach_pct(1), 45);
        assert_eq!(far_field_reach_pct(2), 55);
        assert_eq!(far_field_reach_pct(7), 45);
    }

    #[test]
    fn ceiling_takes_min_of_physical_and_ratio() {
        // 2200 * 45% = 990; physical cap 1200 -> 990
        assert_eq!(far_field_ceiling(1200, 2200, 45), 990);
        // physical cap smaller -> wins
        assert_eq!(far_field_ceiling(400, 2200, 45), 400);
        // no screen height -> physical cap
        assert_eq!(far_field_ceiling(400, 0, 45), 400);
    }

    #[test]
    fn target_respects_floor_and_ceiling() {
        // keyboardTop 1300, bottom 400, gap 30 -> 870, ceiling 990 -> 870
        assert_eq!(
            far_field_target(2200, 900, 400.0, true, 500.0, 90, 30, 990, 480),
            870
        );
        // huge room is capped by the ceiling
        assert_eq!(
            far_field_target(2200, 900, 100.0, true, 200.0, 90, 30, 700, 480),
            700
        );
        // negative room falls back to the floor (fixed strip)
        assert_eq!(
            far_field_target(2200, 900, 1250.0, true, 500.0, 90, 30, 990, 480),
            480
        );
    }

    #[test]
    fn auto_strip_uses_editor_rect_and_physical_cap() {
        // keyboardTop 1300, bottom 400, gap 30 -> 870 within [480, 1200]
        assert_eq!(
            far_field_auto(2200, 900, 400.0, 144, 30, 480, 1200),
            870
        );
        // NaN bottom -> estimated field (noCursorFieldPx 144):
        // 1300 - (1300-144) - 30 = 114 -> below the fixed floor -> 480
        assert_eq!(
            far_field_auto(2200, 900, f32::NAN, 144, 30, 480, 1200),
            480
        );
        // room above the floor is clamped by physical cap
        assert_eq!(
            far_field_auto(2200, 900, 100.0, 144, 30, 480, 700),
            700
        );
    }

    #[test]
    fn physical_cap_and_compact_display() {
        // normal display: keyboard 900, screen 2200, dp24 72 -> 2200-900-72=1228,
        // byRatio == byWindow -> 1228; floor min(216,1228)
        assert_eq!(physical_headroom_cap(2200, 2200, 900, 72, false, 216, 480), 1228);
        // compact: byRatio 2200*55/100=1210 -> min(1210,1228)=1210
        assert_eq!(physical_headroom_cap(2200, 2200, 900, 72, true, 216, 480), 1210);
        // no screen height -> fixed
        assert_eq!(physical_headroom_cap(0, 0, 900, 72, false, 216, 480), 480);
        // keyboard taller than screen -> byWindow 0, byRatio still 55% of
        // the display, floor = min(dp72, byRatio) = 216 (a one-row minimum
        // survives a stale keyboard measurement right after a fold)
        assert_eq!(physical_headroom_cap(800, 800, 900, 72, true, 216, 480), 216);
        // compact display rule
        assert!(compact_display(600, 0, 700));
        assert!(compact_display(1000, 600, 700));
        assert!(!compact_display(1000, 400, 700));
    }

    #[test]
    fn auto_headroom_needed_clamps_to_bounds() {
        // keyboardTop 1300, cursor at 900 -> 400 + budget 152 + gap 8 = 560
        assert_eq!(auto_headroom_needed(2200, 900, 900.0, 152, 8, 480, 1200), 560);
        // huge room is capped by max
        assert_eq!(auto_headroom_needed(2200, 900, 100.0, 152, 8, 480, 700), 700);
        // negative room falls back to min
        assert_eq!(auto_headroom_needed(2200, 900, 1400.0, 152, 8, 480, 1200), 480);
        // zero max collapses to min... and then max wins
        assert_eq!(auto_headroom_needed(2200, 900, 900.0, 152, 8, 480, 300), 300);
    }

    #[test]
    fn edge_alpha_full_inside_safe_area() {
        assert_eq!(card_alpha_for_edge(300.0, 100.0, 400.0, 1300.0), 255);
        // half the card above the safe top -> 255*(1-1)=0
        assert_eq!(card_alpha_for_edge(0.0, 200.0, 400.0, 1300.0), 0);
        // quarter above -> 255*(1-0.5)=127
        assert_eq!(card_alpha_for_edge(100.0, 200.0, 400.0, 1300.0), 127);
        // no status bar -> full alpha
        assert_eq!(card_alpha_for_edge(0.0, 0.0, 400.0, 1300.0), 255);
        // zero height card -> full alpha
        assert_eq!(card_alpha_for_edge(0.0, 200.0, 0.0, 1300.0), 255);
    }
}

#[cfg(test)]
mod panel_headroom_tests {
    use super::*;

    #[test]
    fn fixed_and_panel_headroom() {
        assert_eq!(fixed_headroom_px(320, 1000, 80), 320);
        assert_eq!(fixed_headroom_px(900, 1000, 80), 600, "60% cap");
        assert_eq!(fixed_headroom_px(10, 1000, 80), 80, "80dp floor");
        assert_eq!(panel_headroom_px(300, 0, 900, 16), 300);
        assert_eq!(panel_headroom_px(300, 32, 900, 16), 332, "lookup raise");
        assert_eq!(panel_headroom_px(1000, 0, 900, 16), 900, "physical cap");
        assert_eq!(panel_headroom_px(0, 0, 900, 16), 16, "16dp floor");
        assert_eq!(panel_headroom_px(-5, 0, 900, 16), 16);
    }
}
