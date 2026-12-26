#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Gate #121 (v6.6.899): single-source (Rust-only) remaining UI/editor pure
decisions.

Fifth migration pass — the last pure helpers scattered across the Android
glue classes move to `rust_core/src/uiutil.rs`:

  * `WubiInputMethod.isPrivateEditor`      -> `uiutil::is_private_editor`
  * `WubiInputMethod.computeSplit`         -> `uiutil::compute_split`
  * `WubiInputMethod.splitGapPx`           -> `uiutil::split_gap_px`
  * `WubiInputMethod.autoHeightCapDp` / `savedHeightDp`
                                           -> `uiutil::auto_height_cap_dp`
                                              / `saved_height_dp`
  * `WubiInputMethod.glyphTextSize` / `labelTextSize`
                                           -> `uiutil::glyph_text_size`
                                              / `label_text_size`
  * `WubiInputMethod.onClipChanged` length gate + eviction
                                           -> `uiutil::clip_accept`
                                              / `clip_evict_count`
  * `WubiInputMethod.delSwipeTouch` MOVE   -> `uiutil::del_swipe_recognized`
  * `FloatingPanel` restore / drag / resize
                                           -> `uiutil::panel_restore` etc.
  * `MinimalClock` format / delay / onTap  -> `uiutil::clock_*`
  * `NativeAutoEnable` debounce            -> `uiutil::auto_debounce`
  * `NativeJobQueue` admission             -> `uiutil::job_admit`
  * `RimeSchema` entry predicates          -> `uiutil::rime_*`
"""
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from rust_gate_common import Gate, version_ok

G = Gate(121, "rust-uiutil")

JNI = (
    "nativeUiIsPrivateEditor", "nativeUiComputeSplit", "nativeUiSplitGapPx",
    "nativeUiAutoHeightCapDp", "nativeUiSavedHeightDp", "nativeUiGlyphTextSize",
    "nativeUiLabelTextSize", "nativeUiPanelRestore", "nativeUiPanelDragX",
    "nativeUiPanelDragY", "nativeUiPanelResizeW", "nativeUiPanelResizeH",
    "nativeUiDelSwipe", "nativeUiClockFormatTime", "nativeUiClockMinuteDelay",
    "nativeUiClockTap", "nativeUiAutoDebounce", "nativeUiJobAdmit",
    "nativeUiClipAccept", "nativeUiClipEvictCount", "nativeUiRimeCodeLike",
    "nativeUiRimeHasNonAscii",
)


def main():
    java = "src/java/com/ergou/wubiime/"

    print("== rust_core/src/uiutil.rs ==")
    uu = G.read("rust_core/src/uiutil.rs")
    G.ok(bool(uu), "uiutil.rs exists")
    for marker in (
            "pub fn is_private_editor(",
            "pub fn compute_split(",
            "pub fn split_gap_px(",
            "pub fn auto_height_cap_dp(",
            "pub fn saved_height_dp(",
            "pub fn folded_glyph_width_cap_sp(",
            "pub fn folded_two_char_cap_sp(",
            "pub fn letter_glyph_width_cap_sp(",
            "pub fn folded_symbol_cap_sp(",
            "pub fn glyph_text_size(",
            "pub fn label_text_size(",
            "pub fn panel_restore(",
            "pub fn panel_drag_x(",
            "pub fn panel_drag_y(",
            "pub fn panel_resize_w(",
            "pub fn panel_resize_h(",
            "pub fn del_swipe_recognized(",
            "pub fn clock_format_time(",
            "pub fn clock_next_minute_delay(",
            "pub fn clock_tap(",
            "pub fn auto_debounce(",
            "pub fn job_admit(",
            "pub fn clip_accept(",
            "pub fn clip_evict_count(",
            "pub fn rime_code_like(",
            "pub fn rime_has_non_ascii(",
            "IME_FLAG_NO_PERSONALIZED_LEARNING",
            "CLIP_HISTORY_MAX",
            "fn private_editor_matches_editor_info_bits()",
            "fn glyph_caps_match_java_formulas()",
            "fn label_text_size_tiers()",
            "fn panel_geometry_clamps()",
            "fn clock_tap_state_machine()",
            "fn clip_capacity_rules()"):
        G.ok(marker in uu, "uiutil.rs contains " + marker[:56])
    G.ok(uu.count("#[test]") >= 13, "uiutil.rs has >= 13 unit tests")
    G.ok("TYPE_CLASS_TEXT: i32 = 1" in uu and "TYPE_CLASS_NUMBER: i32 = 2" in uu,
         "EditorInfo / InputType bit constants are pinned")

    print("== module wiring: lib.rs / facade.rs ==")
    lib = G.read("rust_core/src/lib.rs")
    for sym in JNI:
        G.ok(("Java_com_ergou_wubiime_NativeCore_" + sym) in lib,
             "lib.rs exports " + sym)
    for call in ("crate::facade::ui_is_private_editor(",
                 "crate::facade::ui_compute_split(",
                 "crate::facade::ui_split_gap_px(",
                 "crate::facade::ui_auto_height_cap_dp(",
                 "crate::facade::ui_saved_height_dp(",
                 "crate::facade::ui_glyph_text_size(",
                 "crate::facade::ui_label_text_size(",
                 "crate::facade::ui_panel_restore(",
                 "crate::facade::ui_panel_drag_x(",
                 "crate::facade::ui_panel_drag_y(",
                 "crate::facade::ui_panel_resize_w(",
                 "crate::facade::ui_panel_resize_h(",
                 "crate::facade::ui_del_swipe_recognized(",
                 "crate::facade::ui_clock_format_time(",
                 "crate::facade::ui_clock_next_minute_delay(",
                 "crate::facade::ui_clock_tap(",
                 "crate::facade::ui_auto_debounce(",
                 "crate::facade::ui_job_admit(",
                 "crate::facade::ui_clip_accept(",
                 "crate::facade::ui_clip_evict_count(",
                 "crate::facade::ui_rime_code_like(",
                 "crate::facade::ui_rime_has_non_ascii("):
        G.ok(call in lib, "lib.rs guarded closure: " + call[:46])

    fac = G.read("rust_core/src/facade.rs")
    for sig in ("pub fn ui_is_private_editor(",
                "pub fn ui_compute_split(",
                "pub fn ui_split_gap_px(",
                "pub fn ui_auto_height_cap_dp(",
                "pub fn ui_saved_height_dp(",
                "pub fn ui_glyph_text_size(",
                "pub fn ui_label_text_size(",
                "pub fn ui_panel_restore(",
                "pub fn ui_panel_drag_x(",
                "pub fn ui_panel_drag_y(",
                "pub fn ui_panel_resize_w(",
                "pub fn ui_panel_resize_h(",
                "pub fn ui_del_swipe_recognized(",
                "pub fn ui_clock_format_time(",
                "pub fn ui_clock_next_minute_delay(",
                "pub fn ui_clock_tap(",
                "pub fn ui_auto_debounce(",
                "pub fn ui_job_admit(",
                "pub fn ui_clip_accept(",
                "pub fn ui_clip_evict_count(",
                "pub fn ui_rime_code_like(",
                "pub fn ui_rime_has_non_ascii("):
        G.ok(sig in fac, "facade.rs exposes " + sig[:46])

    print("== build_native_so.py export list ==")
    bns = G.exports_text()
    for sym in JNI:
        G.ok(('b"Java_com_ergou_wubiime_NativeCore_' + sym + '"') in bns,
             "REQUIRED_EXPORTS lists " + sym)

    print("== NativeCore.java wrappers ==")
    nc = G.read(java + "NativeCore.java")
    for marker in (
            "public static boolean uiIsPrivateEditor(boolean infoPresent, int imeOptions, int inputType)",
            "public static boolean uiComputeSplit(int mode, int screenWDp, int smallestWDp, int liveWDp)",
            "public static int uiSplitGapPx(boolean splitMode, int liveWPx, int dp70, int dp240)",
            "public static int uiAutoHeightCapDp(int screenHDp, int minKbDp)",
            "public static int uiSavedHeightDp(boolean hasPref, int prefDp, int screenHDp,",
            "public static float uiGlyphTextSize(int heightDp, int rows, int scalePct,",
            "public static float uiLabelTextSize(int len, float glyph, boolean folded, int page,",
            "public static int[] uiPanelRestore(int parentW, int parentH, int w, int x, int y, int h,",
            "public static int uiPanelDragX(int startLeft, int dx, int panelW, int parentW)",
            "public static int uiPanelDragY(int startTop, int dy, int parentH, int dp60)",
            "public static int uiPanelResizeW(int startW, int dx, int left, int parentW, int dp220)",
            "public static int uiPanelResizeH(int startH, int dy, int dp180, int dp620)",
            "public static boolean uiDelSwipe(float dx, float dy, int dp40)",
            "public static String uiClockFormatTime(int hour24, int minute, boolean is24h)",
            "public static long uiClockMinuteDelay(long nowMs)",
            "public static long[] uiClockTap(int taps, long lastTapAt, long upMs, long holdMs,",
            "public static boolean uiAutoDebounce(long editSeq, long rebuiltSeq, long nowMs,",
            "public static boolean uiJobAdmit(int pending, int maxPending)",
            "public static int uiClipAccept(int textLen, int minLen, int maxLen)",
            "public static int uiClipEvictCount(int lenBefore, int capacity)",
            "public static boolean uiRimeCodeLike(String s)",
            "public static boolean uiRimeHasNonAscii(String s)",
            "private static native boolean nativeUiIsPrivateEditor(",
            "private static native boolean nativeUiComputeSplit(",
            "private static native int nativeUiSplitGapPx(",
            "private static native int nativeUiAutoHeightCapDp(",
            "private static native int nativeUiSavedHeightDp(",
            "private static native float nativeUiGlyphTextSize(",
            "private static native float nativeUiLabelTextSize(",
            "private static native int[] nativeUiPanelRestore(",
            "private static native int nativeUiPanelDragX(",
            "private static native int nativeUiPanelDragY(",
            "private static native int nativeUiPanelResizeW(",
            "private static native int nativeUiPanelResizeH(",
            "private static native boolean nativeUiDelSwipe(",
            "private static native String nativeUiClockFormatTime(",
            "private static native long nativeUiClockMinuteDelay(",
            "private static native long[] nativeUiClockTap(",
            "private static native boolean nativeUiAutoDebounce(",
            "private static native boolean nativeUiJobAdmit(",
            "private static native int nativeUiClipAccept(",
            "private static native int nativeUiClipEvictCount(",
            "private static native boolean nativeUiRimeCodeLike(",
            "private static native boolean nativeUiRimeHasNonAscii("):
        G.ok(marker in nc, "NativeCore.java contains " + marker[:58])

    print("== Java callers are native-only ==")
    wi = G.read(java + "WubiInputMethod.java")
    for marker in (
            "return NativeCore.uiIsPrivateEditor(info != null,",
            "return NativeCore.uiComputeSplit(mode, c.screenWidthDp, c.smallestScreenWidthDp,",
            "return NativeCore.uiSplitGapPx(splitMode, w, dp(70), dp(240));",
            "return NativeCore.uiAutoHeightCapDp(c.screenHeightDp, MIN_KB_HEIGHT_DP);",
            "return NativeCore.uiSavedHeightDp(sp.contains(SettingsActivity.KEY_KB_HEIGHT_DP),",
            "glyphCacheSp = NativeCore.uiGlyphTextSize(hDp, rows, scale, folded, letterPage,",
            "return NativeCore.uiLabelTextSize(len, glyphTextSize(), foldedCoverNow(),",
            "if (!swiped && NativeCore.uiDelSwipe(dx, dy, dp(40))) {",
            "int acceptLen = NativeCore.uiClipAccept(t.length(), MIN_CLIP_CHARS, MAX_CLIP_CHARS);",
            "int evict = NativeCore.uiClipEvictCount(clipHistory.size() - 1, 20);"):
        G.ok(marker in wi, "WubiInputMethod delegates: " + marker[:52])
    for gone in ("return var == EditorInfo.TYPE_TEXT_VARIATION_PASSWORD",
                 "if (cls == EditorInfo.TYPE_CLASS_TEXT) {",
                 "return clamp((int) (c.screenHeightDp * 0.30f), MIN_KB_HEIGHT_DP, cap);",
                 "if (!swiped && dx < -dp(40)",
                 "s = rowBase * 4.0f * (scale / 100f);",
                 "if (len == 3) return 13f;"):
        G.ok(gone not in wi, "Java logic removed: " + gone[:52])

    fp = G.read(java + "FloatingPanel.java")
    G.ok("int[] g = NativeCore.uiPanelRestore(parentW(), parentH(), w, x, y, hpx," in fp,
         "FloatingPanel.restoreGeometry delegates to Rust")
    G.ok("p.leftMargin = NativeCore.uiPanelDragX(startLeft," in fp
         and "p.topMargin = NativeCore.uiPanelDragY(startTop," in fp,
         "FloatingPanel drag delegates to Rust")
    G.ok("p.width = NativeCore.uiPanelResizeW(startW," in fp
         and "lastHostH = NativeCore.uiPanelResizeH(startH," in fp,
         "FloatingPanel resize delegates to Rust")
    for gone in ("p.width = clamp(w, dp(220), maxW);",
                 "p.leftMargin = clamp(x, 0, Math.max(0, parentW() - p.width - dp(4)));",
                 "private int clamp(int v, int lo, int hi) {"):
        G.ok(gone not in fp, "FloatingPanel clamps removed: " + gone[:52])

    mc = G.read(java + "MinimalClock.java")
    G.ok("String r = NativeCore.uiClockFormatTime(hour24, minute, is24Hour);" in mc,
         "MinimalClock.formatTime delegates to Rust")
    G.ok("return NativeCore.uiClockMinuteDelay(nowMs);" in mc,
         "MinimalClock.nextMinuteDelay delegates to Rust")
    G.ok("long[] r = NativeCore.uiClockTap(taps, lastTapAt, upMs, holdMs," in mc,
         "MinimalClock.onTap delegates to Rust")
    for gone in ("return String.format(Locale.US, \"%02d:%02d\", h, minute);",
                 "int into = Math.floorMod(nowMs, MINUTE_MS);",
                 "if (holdMs > TAP_MAX_HOLD_MS) {"):
        G.ok(gone not in mc, "MinimalClock logic removed: " + gone[:52])

    na = G.read(java + "NativeAutoEnable.java")
    G.ok("if (!NativeCore.uiAutoDebounce(editSeq.get(), rebuiltSeq.get(), now," in na,
         "NativeAutoEnable debounce delegates to Rust")
    G.ok("long now = System.currentTimeMillis();" in na and "boolean recent =" not in na,
         "NativeAutoEnable quiet-window arithmetic removed")

    nj = G.read(java + "NativeJobQueue.java")
    G.ok("if (!NativeCore.uiJobAdmit(pending.get(), MAX_PENDING)) {" in nj,
         "NativeJobQueue admission delegates to Rust")

    rs = G.read(java + "RimeSchema.java")
    G.ok("return NativeCore.uiRimeCodeLike(s);" in rs
         and "return NativeCore.uiRimeHasNonAscii(s);" in rs,
         "RimeSchema predicates delegate to Rust")
    for gone in ("char c = s.charAt(i);",
                 "if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')))"):
        G.ok(gone not in rs, "RimeSchema char loop removed: " + gone[:52])

    print("== cargo test (host) ==")
    G.cargo(("uiutil",))

    print("== version + gate wiring ==")
    mf = G.read("src/AndroidManifest.xml")
    G.ok(version_ok(mf), "manifest version is current (>= baseline)")
    b = G.read("tools/build_apk.py")
    G.ok("check_rust_ui_util.py" in b, "gate #121 wired into build_apk.py")

    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
