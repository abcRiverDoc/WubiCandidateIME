//! v6.6.899 (Rust-only batch 5): remaining UI/editor pure decisions moved
//! out of `WubiInputMethod`, `FloatingPanel`, `NativeAutoEnable`,
//! `NativeJobQueue` and `RimeSchema`.
//!
//! Pure integer/float arithmetic and a small tap state machine — no Android
//! types. Every function keeps the Java evaluation order so the results are
//! bit-identical to the previous inline code:
//!
//!   * `is_private_editor`          — EditorInfo bit test (password fields /
//!                                    NO_PERSONALIZED_LEARNING);
//!   * `compute_split`              — two-half keyboard on wide displays;
//!   * `split_gap_px`               — thumb gap between the two halves;
//!   * `auto_height_cap_dp`         — screen-aware keyboard height cap;
//!   * `saved_height_dp`            — default keyboard height for the class;
//!   * `folded_glyph_width_cap_sp` / `folded_two_char_cap_sp` /
//!     `letter_glyph_width_cap_sp` / `folded_symbol_cap_sp` — glyph caps;
//!   * `glyph_text_size`            — glyph size from row height + scale;
//!   * `label_text_size`            — typographic scale for key labels;
//!   * `panel_restore` / `panel_drag_x` / `panel_drag_y` / `panel_resize_w`
//!     / `panel_resize_h`           — FloatingPanel geometry;
//!   * `del_swipe_*`                — delete-key swipe/long-press verdicts;
//!   * `clock_format_time`          — MinimalClock string formatting;
//!   * `clock_next_minute_delay`    — MinimalClock tick alignment;
//!   * `clock_tap`                  — MinimalClock triple-tap state machine;
//!   * `auto_debounce`              — NativeAutoEnable quiet-window decision;
//!   * `job_should_drop`            — NativeJobQueue cancellation check;
//!   * `rime_code_like` / `rime_has_non_ascii` — RimeSchema entry predicates.

/// `WubiInputMethod.isPrivateEditor`: password fields or editors that opted
/// out of personalised learning. Bit constants mirror
/// `android.view.inputmethod.EditorInfo` / `android.text.InputType`:
///   IME_FLAG_NO_PERSONALIZED_LEARNING = 0x08000000
///   TYPE_CLASS_TEXT = 1, TYPE_CLASS_NUMBER = 2
///   TYPE_TEXT_VARIATION_PASSWORD = 0x80, VISIBLE_PASSWORD = 0x90,
///   WEB_PASSWORD = 0xe0, TYPE_NUMBER_VARIATION_PASSWORD = 0x10
pub const IME_FLAG_NO_PERSONALIZED_LEARNING: i32 = 0x0800_0000;
pub const TYPE_CLASS_TEXT: i32 = 1;
pub const TYPE_CLASS_NUMBER: i32 = 2;
pub const TYPE_TEXT_VARIATION_PASSWORD: i32 = 0x80;
pub const TYPE_TEXT_VARIATION_VISIBLE_PASSWORD: i32 = 0x90;
pub const TYPE_TEXT_VARIATION_WEB_PASSWORD: i32 = 0xe0;
pub const TYPE_NUMBER_VARIATION_PASSWORD: i32 = 0x10;
pub const TYPE_MASK_CLASS: i32 = 0x0000_000f;
pub const TYPE_MASK_VARIATION: i32 = 0x0000_0ff0;

/// `WubiInputMethod.isPrivateEditor`: true for password / opt-out fields.
/// `has_info` is false when the EditorInfo is null.
pub fn is_private_editor(info_present: bool, ime_options: i32, input_type: i32) -> bool {
    if !info_present {
        return false;
    }
    if (ime_options & IME_FLAG_NO_PERSONALIZED_LEARNING) != 0 {
        return true;
    }
    let cls = input_type & TYPE_MASK_CLASS;
    let var = input_type & TYPE_MASK_VARIATION;
    if cls == TYPE_CLASS_TEXT {
        return var == TYPE_TEXT_VARIATION_PASSWORD
            || var == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            || var == TYPE_TEXT_VARIATION_WEB_PASSWORD;
    }
    if cls == TYPE_CLASS_NUMBER {
        return var == TYPE_NUMBER_VARIATION_PASSWORD;
    }
    false
}

/// `WubiInputMethod.computeSplit`: 0 = auto, 1 = force split, 2 = force off.
/// Auto splits only when the config says wide AND the live display agrees.
pub fn compute_split(
    mode: i32,
    screen_width_dp: i32,
    smallest_screen_width_dp: i32,
    live_width_dp: i32,
) -> bool {
    if mode == 1 {
        return true;
    }
    if mode == 2 {
        return false;
    }
    let by_config = screen_width_dp >= 600 || smallest_screen_width_dp >= 600;
    by_config && (live_width_dp <= 0 || live_width_dp >= 600)
}

/// `WubiInputMethod.splitGapPx`: 20% of the live width clamped to
/// [dp(70), dp(240)]. Returns 0 when split mode is off.
pub fn split_gap_px(split_mode: bool, live_width_px: i32, dp70: i32, dp240: i32) -> i32 {
    if !split_mode {
        return 0;
    }
    let v = (live_width_px as f32 * 0.20) as i32;
    if v < dp70 {
        dp70
    } else if v > dp240 {
        dp240
    } else {
        v
    }
}

/// `WubiInputMethod.autoHeightCapDp`: 40% of the screen height clamped to
/// [min_kb, 320].
pub fn auto_height_cap_dp(screen_height_dp: i32, min_kb_height_dp: i32) -> i32 {
    let v = (screen_height_dp as f32 * 0.40) as i32;
    v.clamp(min_kb_height_dp, 320)
}

/// `WubiInputMethod.savedHeightDp`: persisted height wins (clamped to the
/// cap); otherwise wide displays get 30% of the screen height, the rest keep
/// the default height.
pub fn saved_height_dp(
    has_pref: bool,
    pref_dp: i32,
    screen_height_dp: i32,
    smallest_screen_width_dp: i32,
    min_kb_height_dp: i32,
    default_kb_height_dp: i32,
    cap_dp: i32,
) -> i32 {
    if has_pref {
        return pref_dp.clamp(min_kb_height_dp, cap_dp);
    }
    if smallest_screen_width_dp >= 600 {
        let v = (screen_height_dp as f32 * 0.30) as i32;
        return v.clamp(min_kb_height_dp, cap_dp);
    }
    default_kb_height_dp.clamp(min_kb_height_dp, cap_dp)
}

/// `WubiInputMethod.foldedGlyphWidthCapSp`: narrow-cover CJK cap.
pub fn folded_glyph_width_cap_sp(w_dp: i32, cols: i32) -> f32 {
    if w_dp <= 0 {
        return 42.0;
    }
    let key_w = ((w_dp as f32 - cols as f32 * 2.0) / cols as f32).max(18.0);
    let cap = (key_w - 2.0) / 0.62;
    cap.clamp(19.0, 56.0)
}

/// `WubiInputMethod.foldedTwoCharCapSp`: two-character label cap.
pub fn folded_two_char_cap_sp(w_dp: i32, cols: i32) -> f32 {
    if w_dp <= 0 {
        return 18.0;
    }
    let key_w = ((w_dp as f32 - cols as f32 * 2.0) / cols as f32).max(18.0);
    let cap = (key_w - 6.0) / 2.0;
    cap.clamp(11.0, 18.0)
}

/// `WubiInputMethod.letterGlyphWidthCapSp`: folded-cover Latin cap.
pub fn letter_glyph_width_cap_sp(w_dp: i32, cols: i32) -> f32 {
    if w_dp <= 0 {
        return 56.0;
    }
    let key_w = ((w_dp as f32 - cols as f32 * 2.0) / cols as f32).max(18.0);
    let cap = (key_w - 1.0) / 0.56;
    cap.clamp(19.0, 72.0)
}

/// `WubiInputMethod.foldedSymbolCapSp`: full-width punctuation cap.
pub fn folded_symbol_cap_sp(w_dp: i32, cols: i32) -> f32 {
    if w_dp <= 0 {
        return 34.0;
    }
    let key_w = ((w_dp as f32 - cols as f32 * 2.0) / cols as f32).max(18.0);
    let cap = key_w - 5.0;
    cap.clamp(19.0, 44.0)
}

/// `WubiInputMethod.glyphTextSize`: glyph sp from the saved keyboard height,
/// the page row count, the user scale and the folded/letter flags.
#[allow(clippy::too_many_arguments)]
pub fn glyph_text_size(
    height_dp: i32,
    rows: i32,
    scale_pct: i32,
    folded: bool,
    letter_page: bool,
    w_dp: i32,
    cols: i32,
) -> f32 {
    let rows = rows.max(1);
    let row_dp = height_dp as f32 * 0.62 / rows as f32;
    let row_base = row_dp * 0.72;
    let scale = scale_pct as f32 / 100.0;
    let mut s;
    if folded {
        if letter_page {
            s = row_base * 4.0 * scale;
            let width_cap = letter_glyph_width_cap_sp(w_dp, cols);
            if s > width_cap {
                s = width_cap;
            }
            let row_cap = row_dp * 0.96;
            if s > row_cap {
                s = row_cap;
            }
            if s < 19.0 {
                s = 19.0;
            }
            if s > 72.0 {
                s = 72.0;
            }
        } else {
            s = row_base * 2.0 * scale;
            let width_cap = folded_glyph_width_cap_sp(w_dp, cols);
            if s > width_cap {
                s = width_cap;
            }
            let row_cap = row_dp * 0.88;
            if s > row_cap {
                s = row_cap;
            }
            if s < 19.0 {
                s = 19.0;
            }
            if s > 56.0 {
                s = 56.0;
            }
        }
    } else {
        s = row_base * scale;
        if s < 19.0 {
            s = 19.0;
        }
        if s > 54.0 {
            s = 54.0;
        }
    }
    s
}

/// `WubiInputMethod.labelTextSize`: typographic scale for one key label.
/// `len` is the Java `String.length()` (UTF-16 units), `rows` the page row
/// count used by the symbol-page ink cap.
#[allow(clippy::too_many_arguments)]
pub fn label_text_size(
    len: i32,
    glyph_size: f32,
    folded: bool,
    page: i32,
    w_dp: i32,
    cols: i32,
    height_dp: i32,
    rows: i32,
) -> f32 {
    if len <= 1 {
        let mut s = glyph_size;
        if folded && page != 0 {
            let sym_cap = folded_symbol_cap_sp(w_dp, cols);
            if s > sym_cap {
                s = sym_cap;
            }
        }
        if page == 2 {
            let rows = rows.max(1);
            let row_dp = height_dp as f32 * 0.62 / rows as f32;
            let ink_cap = (row_dp - 8.0) / 1.4;
            if ink_cap > 11.0 && s > ink_cap {
                s = ink_cap;
            }
        }
        return s;
    }
    let cap2 = if folded {
        folded_two_char_cap_sp(w_dp, cols)
    } else {
        18.0
    };
    if len == 2 {
        return cap2.min((glyph_size - 3.5).max(11.0)); // 设置 / 删除
    }
    if len == 3 {
        return 13.0; // 123 / 主键盘
    }
    12.0 // 空格 · 加词 / 回车 · 反查
}

/// `FloatingPanel.restoreGeometry`: initial (width, left, top, height) px.
/// `px` inputs are already multiplied by density; clamp bounds are px too.
pub fn panel_restore(
    parent_w: i32,
    parent_h: i32,
    w: i32,
    x: i32,
    y: i32,
    h: i32,
    dp220: i32,
    dp16: i32,
    dp4: i32,
    dp60: i32,
    dp150: i32,
    dp620: i32,
) -> (i32, i32, i32, i32) {
    let max_w = dp220.max(parent_w - dp16);
    let width = if w <= 0 {
        max_w
    } else {
        w.clamp(dp220, max_w)
    };
    let left = x.clamp(0, (parent_w - width - dp4).max(0));
    let top = y.clamp(0, (parent_h - dp60).max(0));
    let height = h.clamp(dp150, dp620);
    (width, left, top, height)
}

/// `FloatingPanel` drag move: new left/top for `start + delta`.
pub fn panel_drag_x(start_left: i32, delta_x: i32, panel_w: i32, parent_w: i32) -> i32 {
    (start_left + delta_x).clamp(0, (parent_w - panel_w).max(0))
}

pub fn panel_drag_y(start_top: i32, delta_y: i32, parent_h: i32, dp60: i32) -> i32 {
    (start_top + delta_y).clamp(0, (parent_h - dp60).max(0))
}

/// `FloatingPanel` resize move: new width, clamped to the parent.
pub fn panel_resize_w(start_w: i32, delta_x: i32, left: i32, parent_w: i32, dp220: i32) -> i32 {
    (start_w + delta_x).clamp(dp220, dp220.max(parent_w - left))
}

pub fn panel_resize_h(start_h: i32, delta_y: i32, dp180: i32, dp620: i32) -> i32 {
    (start_h + delta_y).clamp(dp180, dp620)
}

/// `delSwipeTouch` verdicts.
pub const DEL_SWIPE_DP: i32 = 40;
pub const DEL_SWIPE_SLOPE: f32 = 1.5;
pub const DEL_LONG_PRESS_MS: i64 = 500;
pub const DEL_REPEAT_DELAY_MS: i64 = 90;
pub const DEL_CLEAR_AFTER_MS: i64 = 2000;

/// `delSwipeTouch` MOVE: is this a leftward swipe that clears the row?
pub fn del_swipe_recognized(dx: f32, dy: f32, dp40: i32) -> bool {
    dx < -(dp40 as f32) && dx.abs() > dy.abs() * DEL_SWIPE_SLOPE
}

/// How many `repeatRun` ticks of `DEL_REPEAT_DELAY_MS` fit in one clear
/// window (2s long-press -> clear all). Pure count, used by tests + UI hint.
pub fn del_repeat_ticks() -> i32 {
    ((DEL_CLEAR_AFTER_MS - DEL_LONG_PRESS_MS) / DEL_REPEAT_DELAY_MS) as i32
}

/// `MinimalClock.formatTime`: "HH:mm" in 24-hour mode, "h:mm" in 12-hour
/// mode (no AM/PM suffix).
pub fn clock_format_time(hour24: i32, minute: i32, is_24h: bool) -> String {
    let h = if is_24h {
        hour24
    } else {
        let h = hour24 % 12;
        if h == 0 {
            12
        } else {
            h
        }
    };
    if is_24h {
        format!("{:02}:{:02}", h, minute)
    } else {
        format!("{}:{:02}", h, minute)
    }
}

/// `MinimalClock.nextMinuteDelay`: ms until the next wall-clock minute
/// boundary, 1..60000 (Java `Math.floorMod` semantics for negatives).
pub fn clock_next_minute_delay(now_ms: i64) -> i64 {
    const MINUTE_MS: i64 = 60_000;
    let into = now_ms.rem_euclid(MINUTE_MS);
    MINUTE_MS - into
}

/// `MinimalClock.onTap`: triple-tap state machine. `state` is
/// `(taps, last_tap_at)`; returns `(fired, new_taps, new_last_tap)`.
pub fn clock_tap(
    taps: i32,
    last_tap_at: i64,
    up_ms: i64,
    hold_ms: i64,
    max_hold_ms: i64,
    gap_ms: i64,
) -> (bool, i32, i64) {
    if hold_ms > max_hold_ms {
        return (false, 0, last_tap_at);
    }
    let mut t = taps;
    if t > 0 && up_ms - last_tap_at > gap_ms {
        t = 0;
    }
    let last = up_ms;
    t += 1;
    if t >= 3 {
        return (true, 0, last);
    }
    (false, t, last)
}

/// `NativeAutoEnable` debounce: given the pending edit sequence and the
/// rebuilt one, should the runnable rebuild now instead of re-queueing?
/// `now - first_pending_at < DEBOUNCE_MS` (still inside the quiet window) is
/// re-queued unless the max coalesce window has elapsed.
pub fn auto_debounce(
    edit_seq: i64,
    rebuilt_seq: i64,
    now_ms: i64,
    first_pending_at: i64,
    debounce_ms: i64,
    max_coalesce_ms: i64,
) -> bool {
    let recent = now_ms - first_pending_at < debounce_ms && edit_seq != rebuilt_seq;
    if recent && now_ms - first_pending_at < max_coalesce_ms {
        return false; // re-queue
    }
    true
}

/// `NativeJobQueue.post`: bounded queue admission. Returns false when the
/// queue is already at `max_pending`.
pub fn job_admit(pending: i32, max_pending: i32) -> bool {
    pending < max_pending
}

/// `NativeJobQueue.watchLoop`: has the running job overrun its deadline?
pub fn job_deadline_exceeded(deadline_ms: i64, now_ms: i64) -> bool {
    deadline_ms != 0 && now_ms > deadline_ms
}

/// `NativeJobQueue.post`: the effective deadline (le 0 falls back to default).
pub fn job_effective_limit(limit_ms: i64, default_limit_ms: i64) -> i64 {
    if limit_ms > 0 {
        limit_ms
    } else {
        default_limit_ms
    }
}

/// `WubiInputMethod` clipboard history capacity: the newest entry is inserted
/// at index 0 and the list is trimmed to 20 entries.
pub const CLIP_HISTORY_MAX: i32 = 20;

/// `onClipChanged`: truncate to MAX_CLIP_CHARS (2000) with an ellipsis.
/// Returns the text to keep; `None` when the clip must be rejected outright.
pub fn clip_accept(text_len: i32, min_len: i32, max_len: i32) -> Option<i32> {
    if text_len < min_len {
        return None;
    }
    Some(if text_len > max_len { max_len } else { text_len })
}

/// After inserting a new entry at index 0, how many entries must be evicted
/// from the tail to keep the list at `capacity`?
pub fn clip_evict_count(len_before: i32, capacity: i32) -> i32 {
    let len_after = len_before + 1;
    if len_after > capacity {
        len_after - capacity
    } else {
        0
    }
}

/// `RimeSchema.isCodeLike`: only `[a-zA-Z0-9]+`.
pub fn rime_code_like(s: &str) -> bool {
    !s.is_empty()
        && s.chars()
            .all(|c| c.is_ascii_alphanumeric())
}

/// `RimeSchema.hasNonAscii`: any UTF-16 unit > 127.
pub fn rime_has_non_ascii(s: &str) -> bool {
    s.encode_utf16().any(|u| u > 127)
}


/// v6.6.911: `WubiInputMethod.moveCandidateCursor` — wrap-around highlight
/// movement plus groupStart re-anchor when the highlight leaves the page.
/// Returns (highlighted, groupStart).
pub fn cand_cursor_move(highlighted: i32, group_start: i32, n: i32,
                        visible_group: i32, delta: i32) -> (i32, i32) {
    if n <= 0 {
        return (highlighted, group_start);
    }
    let mut idx = highlighted + delta;
    if idx < 0 {
        idx = n - 1;
    } else if idx >= n {
        idx = 0;
    }
    let step = visible_group.max(1);
    let mut gs = group_start;
    if idx < gs || idx >= gs + step {
        let max_start = ((n - 1) / step) * step;
        let want = (idx / step) * step;
        gs = if want > max_start { max_start } else { want };
    }
    (idx, gs)
}

/// v6.6.911: `WubiInputMethod.pageCandidates` — flip one whole group and
/// clamp groupStart to the last full page. Returns the new groupStart.
pub fn cand_page_start(group_start: i32, n: i32, visible_group: i32,
                       delta: i32) -> i32 {
    if n <= 0 {
        return group_start;
    }
    let step = visible_group.max(1);
    let max_start = ((n - 1) / step) * step;
    let mut gs = group_start + delta * step;
    if gs < 0 {
        gs = 0;
    }
    if gs > max_start {
        gs = max_start;
    }
    gs
}


/// v6.6.912: `SkinSnapshot.sameAs` — compare the 14 immutable fields.
/// Inputs are packed in the fixed order used by SkinSnapshot (booleans as
/// 0/1), so Java can pass two int[] of equal length.
pub fn skin_snapshot_same(a: &[i32], b: &[i32]) -> bool {
    if a.len() != b.len() || a.len() != 14 {
        return false;
    }
    a.iter().zip(b.iter()).all(|(x, y)| x == y)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn private_editor_matches_editor_info_bits() {
        // null EditorInfo
        assert!(!is_private_editor(false, 0, 0));
        // NO_PERSONALIZED_LEARNING alone
        assert!(is_private_editor(true, IME_FLAG_NO_PERSONALIZED_LEARNING, 0));
        // text password
        assert!(is_private_editor(true, 0, TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD));
        // visible password + web password
        assert!(is_private_editor(true, 0, TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        assert!(is_private_editor(true, 0, TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_WEB_PASSWORD));
        // number password
        assert!(is_private_editor(true, 0, TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_PASSWORD));
        // plain text / plain number
        assert!(!is_private_editor(true, 0, TYPE_CLASS_TEXT));
        assert!(!is_private_editor(true, 0, TYPE_CLASS_NUMBER));
        // other classes never private
        assert!(!is_private_editor(true, 0, 3 | TYPE_TEXT_VARIATION_PASSWORD));
    }

    #[test]
    fn split_and_gap_follow_display_width() {
        assert!(compute_split(1, 300, 300, 300));
        assert!(!compute_split(2, 900, 900, 900));
        // auto: config wide and live wide -> split
        assert!(compute_split(0, 800, 800, 800));
        // stale config wide but live narrow (folded cover) -> no split
        assert!(!compute_split(0, 800, 800, 360));
        // live metrics unavailable -> trust config
        assert!(compute_split(0, 800, 800, 0));
        // narrow config -> never split
        assert!(!compute_split(0, 360, 360, 360));
        // gap: 20% of width, clamped
        assert_eq!(split_gap_px(false, 1080, 70, 240), 0);
        assert_eq!(split_gap_px(true, 1000, 70, 240), 200);
        assert_eq!(split_gap_px(true, 200, 70, 240), 70);
        assert_eq!(split_gap_px(true, 2000, 70, 240), 240);
    }

    #[test]
    fn height_cap_and_defaults() {
        // 800dp * 0.40 = 320
        assert_eq!(auto_height_cap_dp(800, 200), 320);
        // 500dp * 0.40 = 200 -> min wins
        assert_eq!(auto_height_cap_dp(500, 200), 200);
        // 1200dp * 0.40 = 480 -> capped at 320
        assert_eq!(auto_height_cap_dp(1200, 200), 320);
        // pref wins, clamped to [min, cap]
        assert_eq!(saved_height_dp(true, 260, 800, 800, 200, 250, 320), 260);
        assert_eq!(saved_height_dp(true, 500, 800, 800, 200, 250, 320), 320);
        assert_eq!(saved_height_dp(true, 100, 800, 800, 200, 250, 320), 200);
        // no pref, wide -> 30% of height
        assert_eq!(saved_height_dp(false, 0, 1000, 800, 200, 250, 320), 300);
        // no pref, narrow -> default
        assert_eq!(saved_height_dp(false, 0, 1000, 360, 200, 250, 320), 250);
    }

    #[test]
    fn glyph_caps_match_java_formulas() {
        // w 360, cols 10 -> keyW = (360-20)/10 = 34
        assert!((folded_glyph_width_cap_sp(360, 10) - (32.0 / 0.62)).abs() < 1e-4);
        assert_eq!(folded_glyph_width_cap_sp(0, 10), 42.0);
        // 34-6=28 /2 = 14
        assert!((folded_two_char_cap_sp(360, 10) - 14.0).abs() < 1e-4);
        assert_eq!(folded_two_char_cap_sp(0, 10), 18.0);
        // 33 / 0.56 = 58.928.. clamped to 56? 58.93 <= 72 -> 58.93
        assert!((letter_glyph_width_cap_sp(360, 10) - (33.0 / 0.56)).abs() < 1e-3);
        // w 100, cols 10 -> keyW = max(18, (100-20)/10=8) = 18; (18-1)/0.56 = 30.357
        assert!((letter_glyph_width_cap_sp(100, 10) - (17.0 / 0.56)).abs() < 1e-3);
        // 34-5=29
        assert_eq!(folded_symbol_cap_sp(360, 10), 29.0);
        assert_eq!(folded_symbol_cap_sp(0, 10), 34.0);
    }

    #[test]
    fn glyph_text_size_branches() {
        // unfolded: rowDp = 300*0.62/4 = 46.5, rowBase = 33.48, scale 100%
        let v = glyph_text_size(300, 4, 100, false, true, 0, 10);
        assert!((v - 33.48).abs() < 1e-3, "v={}", v);
        // clamped to 54 max: tiny rows + big scale
        let v = glyph_text_size(300, 1, 160, false, true, 0, 10);
        assert!((v - 54.0).abs() < 1e-3, "v={}", v);
        // floor 19
        let v = glyph_text_size(100, 10, 70, false, true, 0, 10);
        assert!((v - 19.0).abs() < 1e-3, "v={}", v);
        // folded letter page: 4x rowBase then width/row caps, floor 19, cap 72
        let v = glyph_text_size(300, 4, 100, true, true, 360, 10);
        assert!(v <= 72.0 && v >= 19.0, "v={}", v);
        // folded symbol page: cap 56
        let v = glyph_text_size(600, 2, 160, true, false, 360, 10);
        assert!(v <= 56.0, "v={}", v);
    }

    #[test]
    fn label_text_size_tiers() {
        // single glyph, unfolded -> plain glyph size
        assert_eq!(label_text_size(1, 30.0, false, 0, 0, 10, 300, 4), 30.0);
        // single glyph folded on symbol page (2): capped by foldedSymbolCap
        // (29) AND by the symbol ink cap: rowDp 46.5 -> (46.5-8)/1.4 = 27.5
        let v = label_text_size(1, 40.0, true, 2, 360, 10, 300, 4);
        assert!((v - 27.5).abs() < 1e-3, "v={}", v);
        // symbol page ink cap: rowDp=300*0.62/4=46.5 -> (46.5-8)/1.4=27.5
        let v = label_text_size(1, 50.0, false, 2, 0, 10, 300, 4);
        assert!((v - 27.5).abs() < 1e-3, "v={}", v);
        // two chars unfolded: cap 18, glyph-3.5=26.5, max(11)=26.5 -> 18
        assert_eq!(label_text_size(2, 30.0, false, 0, 0, 10, 300, 4), 18.0);
        // two chars folded: cap2 = (34-6)/2 = 14 -> 14
        assert_eq!(label_text_size(2, 30.0, true, 0, 360, 10, 300, 4), 14.0);
        // three chars -> fixed 13
        assert_eq!(label_text_size(3, 30.0, false, 0, 0, 10, 300, 4), 13.0);
        // longer labels -> fixed 12
        assert_eq!(label_text_size(4, 30.0, false, 0, 0, 10, 300, 4), 12.0);
        assert_eq!(label_text_size(9, 30.0, false, 0, 0, 10, 300, 4), 12.0);
        // tiny glyph: max(11) floor for two chars -> min(18, 11)=11
        assert_eq!(label_text_size(2, 12.0, false, 0, 0, 10, 300, 4), 11.0);
    }

    #[test]
    fn panel_geometry_clamps() {
        // parent 1080x1920, saved w 0 -> maxW = max(220, 1064) = 1064
        let (w, x, y, h) = panel_restore(1080, 1920, 0, 8, 0, 300, 220, 16, 4, 60, 150, 620);
        assert_eq!(w, 1064);
        assert_eq!(x, 8);
        assert_eq!(y, 0);
        assert_eq!(h, 300);
        // saved x beyond the parent -> clamped to parent - w - 4
        let (_, x, _, _) = panel_restore(1080, 1920, 500, 900, 5000, 300, 220, 16, 4, 60, 150, 620);
        assert_eq!(x, 1080 - 500 - 4);
        // height clamped to [150, 620]
        let (_, _, _, h) = panel_restore(1080, 1920, 500, 0, 0, 9999, 220, 16, 4, 60, 150, 620);
        assert_eq!(h, 620);
        // drag clamps
        assert_eq!(panel_drag_x(100, -500, 400, 1080), 0);
        assert_eq!(panel_drag_x(100, 2000, 400, 1080), 680);
        assert_eq!(panel_drag_y(100, 5000, 1920, 60), 1860);
        // resize clamps
        assert_eq!(panel_resize_w(400, -999, 10, 1080, 220), 220);
        assert_eq!(panel_resize_w(400, 9999, 10, 1080, 220), 1070);
        assert_eq!(panel_resize_h(300, -999, 180, 620), 180);
        assert_eq!(panel_resize_h(300, 9999, 180, 620), 620);
    }

    #[test]
    fn delete_swipe_verdicts() {
        // leftward 50px with a small vertical drift -> recognized (dp40 = 40)
        assert!(del_swipe_recognized(-50.0, 5.0, 40));
        // 40px exactly is not < -40
        assert!(!del_swipe_recognized(-40.0, 0.0, 40));
        // vertical-dominant drag is not a swipe
        assert!(!del_swipe_recognized(-50.0, 100.0, 40));
        assert_eq!(del_repeat_ticks(), 16);
    }

    #[test]
    fn clock_format_and_delay() {
        assert_eq!(clock_format_time(9, 5, true), "09:05");
        assert_eq!(clock_format_time(0, 0, true), "00:00");
        assert_eq!(clock_format_time(13, 7, false), "1:07");
        assert_eq!(clock_format_time(0, 7, false), "12:07");
        assert_eq!(clock_format_time(12, 7, false), "12:07");
        assert_eq!(clock_next_minute_delay(0), 60_000);
        assert_eq!(clock_next_minute_delay(59_999), 1);
        assert_eq!(clock_next_minute_delay(60_000), 60_000);
        assert_eq!(clock_next_minute_delay(-1), 1);
    }

    #[test]
    fn clock_tap_state_machine() {
        let (f, t, l) = clock_tap(0, 0, 1000, 50, 250, 400);
        assert!(!f && t == 1 && l == 1000);
        let (f, t, l) = clock_tap(t, l, 1200, 50, 250, 400);
        assert!(!f && t == 2 && l == 1200);
        let (f, t, _) = clock_tap(t, l, 1400, 50, 250, 400);
        assert!(f && t == 0);
        // long press resets
        let (f, t, _) = clock_tap(2, 1000, 1200, 300, 250, 400);
        assert!(!f && t == 0);
        // slow tap resets the chain
        let (f, t, _) = clock_tap(2, 1000, 1500, 50, 250, 400);
        assert!(!f && t == 1);
    }

    #[test]
    fn auto_debounce_and_job_drop() {
        // inside the quiet window with a pending edit -> re-queue (false)
        assert!(!auto_debounce(5, 4, 1300, 1000, 800, 4000));
        // quiet window elapsed -> rebuild (true)
        assert!(auto_debounce(5, 4, 1800, 1000, 800, 4000));
        // nothing new -> rebuild attempt returns true (caller skips)
        assert!(auto_debounce(4, 4, 1100, 1000, 800, 4000));
        // max coalesce elapsed even inside the quiet window -> rebuild
        assert!(auto_debounce(5, 4, 5001, 1000, 800, 4000));
        assert!(!job_admit(16, 16));
        assert!(job_admit(15, 16));
        assert!(job_deadline_exceeded(1000, 1001));
        assert!(!job_deadline_exceeded(0, 1001));
        assert!(!job_deadline_exceeded(1000, 1000));
        assert_eq!(job_effective_limit(0, 30_000), 30_000);
        assert_eq!(job_effective_limit(-5, 30_000), 30_000);
        assert_eq!(job_effective_limit(500, 30_000), 500);
    }

    #[test]
    fn clip_capacity_rules() {
        assert_eq!(clip_accept(0, 1, 2000), None);
        assert_eq!(clip_accept(5, 1, 2000), Some(5));
        assert_eq!(clip_accept(3000, 1, 2000), Some(2000));
        assert_eq!(clip_evict_count(0, CLIP_HISTORY_MAX), 0);
        assert_eq!(clip_evict_count(19, CLIP_HISTORY_MAX), 0);
        assert_eq!(clip_evict_count(20, CLIP_HISTORY_MAX), 1);
        assert_eq!(clip_evict_count(25, CLIP_HISTORY_MAX), 6);
    }

    #[test]
    fn skin_snapshot_equality() {
        let a = [1, 1, 1, 1, 1, 1, 1, 28, 7, 1, 0, 20, 3, 6];
        assert!(skin_snapshot_same(&a, &a));
        let mut b = a;
        b[7] = 26;
        assert!(!skin_snapshot_same(&a, &b));
        assert!(!skin_snapshot_same(&a, &a[..13]));
        assert!(!skin_snapshot_same(&a, &[0; 14]));
    }

    #[test]
    fn cand_cursor_and_page_math() {
        // wrap-around
        assert_eq!(cand_cursor_move(0, 0, 5, 5, -1), (4, 0));
        assert_eq!(cand_cursor_move(4, 0, 5, 5, 1), (0, 0));
        // leave page -> re-anchor to page start
        assert_eq!(cand_cursor_move(2, 0, 12, 5, 3), (5, 5));
        assert_eq!(cand_cursor_move(6, 5, 12, 5, -2), (4, 0));
        // page flip clamps to last full page start
        assert_eq!(cand_page_start(0, 12, 5, 1), 5);
        assert_eq!(cand_page_start(5, 12, 5, 1), 10);
        assert_eq!(cand_page_start(10, 12, 5, 1), 10);
        assert_eq!(cand_page_start(0, 12, 5, -1), 0);
        assert_eq!(cand_page_start(0, 0, 5, 1), 0);
    }

    #[test]
    fn rime_predicates() {
        assert!(rime_code_like("abcd"));
        assert!(rime_code_like("A1"));
        assert!(!rime_code_like(""));
        assert!(!rime_code_like("ab-cd"));
        assert!(!rime_code_like("中文"));
        assert!(!rime_has_non_ascii("abc\t"));
        assert!(rime_has_non_ascii("abc中"));
    }
}
