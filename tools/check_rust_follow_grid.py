#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Gate #120 (v6.6.899): single-source (Rust-only) floating-card geometry and
candidate-grid layout.

Fourth migration pass — the last inline arithmetic in the 8.5k-line
`WubiInputMethod` and `FlexCandidateView` moves to two new pure-Rust modules:

  * `followlayout.rs`:
      WubiInputMethod.farFieldEditor / farFieldReachPct /
      farFieldHeadroomCeiling / farFieldTargetHeadroomPx /
      farFieldAutoHeadroomPx / physicalHeadroomCapPx / compactDisplay,
      plus the safe-area alpha helper;
  * `candlayout.rs`:
      FlexCandidateView badge table, fitTextSize factor and the flow-wrap
      grid used by onMeasure / onLayout.

Java keeps only the view plumbing (`setTranslationX/Y`, measure calls,
SharedPreferences) and delegates every decision to `NativeCore`.
"""
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from rust_gate_common import Gate, version_ok

G = Gate(120, "rust-follow-grid")

JNI = (
    "nativeFarFieldEditor", "nativeFarFieldReachPct", "nativeFarFieldCeiling",
    "nativeFarFieldTarget", "nativeFarFieldAuto", "nativeFollowPhysicalCap",
    "nativeFollowCompactDisplay", "nativeFollowCardAlpha", "nativeAutoHeadroomNeeded",
    "nativeCandBadgeText", "nativeCandBadgeDim", "nativeCandFitFactor",
    "nativeCandFlowGrid",
)


def main():
    java = "src/java/com/ergou/wubiime/"

    print("== rust_core/src/followlayout.rs ==")
    fl = G.read("rust_core/src/followlayout.rs")
    G.ok(bool(fl), "followlayout.rs exists")
    for marker in (
            "pub fn far_field_editor(",
            "pub fn far_field_reach_pct(v: i32) -> i32",
            "pub fn far_field_ceiling(",
            "pub fn far_field_target(",
            "pub fn far_field_auto(",
            "pub fn physical_headroom_cap(",
            "pub fn compact_display(",
            "pub fn auto_headroom_needed(",
            "pub fn card_alpha_for_edge(",
            "fn far_field_detection_matches_java()",
            "fn physical_cap_and_compact_display()",
            "fn auto_strip_uses_editor_rect_and_physical_cap()",
            "fn auto_headroom_needed_clamps_to_bounds()",
            "fn edge_alpha_full_inside_safe_area()"):
        G.ok(marker in fl, "followlayout.rs contains " + marker[:56])
    G.ok(fl.count("#[test]") >= 8, "followlayout.rs has >= 8 unit tests")
    # The Java branches must not survive as local fallbacks in Rust.
    G.ok("if v == 0 {\n        35" in fl, "reach percent table is Rust-owned")

    print("== rust_core/src/candlayout.rs ==")
    cl = G.read("rust_core/src/candlayout.rs")
    G.ok(bool(cl), "candlayout.rs exists")
    for marker in (
            "pub fn badge_text(slot: i32) -> (Option<String>, bool)",
            "pub fn fit_factor(vw: f32) -> f32",
            "pub fn fit_next_size(",
            "pub fn fit_text_size<M: FnMut(f32) -> f32>(",
            "pub fn flow_grid(",
            "pub struct CellBox",
            "pub struct GridResult",
            "fn badge_table_covers_all_slots()",
            "fn fit_factor_boundaries_match_java()",
            "fn flow_grid_wraps_by_columns_and_width()",
            "fn flow_grid_hard_column_cap_and_top_tight()"):
        G.ok(marker in cl, "candlayout.rs contains " + marker[:56])
    G.ok(cl.count("#[test]") >= 7, "candlayout.rs has >= 7 unit tests")

    print("== module wiring: lib.rs / facade.rs ==")
    lib = G.read("rust_core/src/lib.rs")
    for sym in JNI:
        G.ok(("Java_com_ergou_wubiime_NativeCore_" + sym) in lib,
             "lib.rs exports " + sym)
    for call in ("crate::facade::follow_far_field_editor(",
                 "crate::facade::follow_far_field_reach_pct(",
                 "crate::facade::follow_far_field_ceiling(",
                 "crate::facade::follow_far_field_target(",
                 "crate::facade::follow_far_field_auto(",
                 "crate::facade::follow_physical_cap(",
                 "crate::facade::follow_compact_display(",
                 "crate::facade::follow_card_alpha(",
                 "crate::facade::follow_auto_headroom_needed(",
                 "crate::facade::cand_badge_text(",
                 "crate::facade::cand_badge_dim(",
                 "crate::facade::cand_fit_factor(",
                 "crate::facade::cand_flow_grid("):
        G.ok(call in lib, "lib.rs guarded closure: " + call[:46])

    fac = G.read("rust_core/src/facade.rs")
    for sig in ("pub fn follow_far_field_editor(",
                "pub fn follow_far_field_reach_pct(v: i32) -> i32",
                "pub fn follow_far_field_ceiling(",
                "pub fn follow_far_field_target(",
                "pub fn follow_far_field_auto(",
                "pub fn follow_physical_cap(",
                "pub fn follow_compact_display(",
                "pub fn follow_card_alpha(",
                "pub fn follow_auto_headroom_needed(",
                "pub fn cand_badge_text(slot: i32) -> Option<String>",
                "pub fn cand_badge_dim(slot: i32) -> bool",
                "pub fn cand_fit_factor(vw: f32) -> f32",
                "pub fn cand_flow_grid("):
        G.ok(sig in fac, "facade.rs exposes " + sig[:46])

    print("== build_native_so.py export list ==")
    bns = G.exports_text()
    for sym in JNI:
        G.ok(('b"Java_com_ergou_wubiime_NativeCore_' + sym + '"') in bns,
             "REQUIRED_EXPORTS lists " + sym)

    print("== NativeCore.java wrappers ==")
    nc = G.read(java + "NativeCore.java")
    for marker in (
            "public static boolean farFieldEditor(boolean cursorValid, int screenHpx, int keyboardHpx,",
            "public static int autoHeadroomNeeded(int screenHpx, int keyboardHpx, float cursorScreenY,",
            "public static int farFieldReachPct(int v)",
            "public static int farFieldCeiling(int physicalCap, int screenHpx, int reachPct)",
            "public static int farFieldTarget(int screenHpx, int keyboardHpx, float editorBottom,",
            "public static int farFieldAuto(int screenHpx, int keyboardHpx, float editorBottom,",
            "public static int followPhysicalCap(int screenHpx, int screenHLive, int keyboardHpx,",
            "public static boolean followCompactDisplay(int screenHpx, int keyboardHpx, int dp700)",
            "public static int followCardAlpha(float top, float safeTop, float h, float kbTop)",
            "public static String candBadgeText(int slot)",
            "public static boolean candBadgeDim(int slot)",
            "public static float candFitFactor(float vw)",
            "public static int[] candFlowGrid(int[] cells, int paddingLeft, int paddingTop,",
            "private static native boolean nativeFarFieldEditor(",
            "private static native int nativeAutoHeadroomNeeded(int screenHpx, int keyboardHpx,",
            "private static native int nativeFarFieldReachPct(int v);",
            "private static native int nativeFarFieldCeiling(",
            "private static native int nativeFarFieldTarget(",
            "private static native int nativeFarFieldAuto(",
            "private static native int nativeFollowPhysicalCap(",
            "private static native boolean nativeFollowCompactDisplay(",
            "private static native int nativeFollowCardAlpha(",
            "private static native String nativeCandBadgeText(int slot);",
            "private static native boolean nativeCandBadgeDim(int slot);",
            "private static native float nativeCandFitFactor(float vw);",
            "private static native int[] nativeCandFlowGrid("):
        G.ok(marker in nc, "NativeCore.java contains " + marker[:58])

    print("== Java callers are native-only ==")
    wi = G.read(java + "WubiInputMethod.java")
    for marker in (
            "return NativeCore.farFieldEditor(cursorValid, screenHpx, keyboardHpx,",
            "return NativeCore.farFieldReachPct(uiPrefs().farFieldReach);",
            "return NativeCore.farFieldCeiling(physicalHeadroomCapPx(), screenHpx,",
            "return NativeCore.farFieldAuto(screenHpx, keyboardHpx, editorBottomScreenY,",
            "return NativeCore.farFieldTarget(screenHpx, keyboardHpx, editorBottomScreenY,",
            "return NativeCore.followCompactDisplay(sh, keyboardHpx, dp(700));",
            "int needed = NativeCore.autoHeadroomNeeded(screenHpx, keyboardHpx,",
            "return NativeCore.followPhysicalCap(screenHpx, liveSize[1], keyboardHpx,"):
        G.ok(marker in wi, "WubiInputMethod delegates: " + marker[:52])
    for gone in (
            "return (keyboardTop - bottom) > dp(180);",
            "return v == 0 ? 35 : (v == 2 ? 55 : 45);",
            "int safe = screenHpx > 0 ? screenHpx * farFieldReachPct() / 100 : cap;",
            "int byRatio = compactDisplay(sh) ? sh * 55 / 100 : byWindow;",
            "int floor = Math.min(dp(72), byRatio);",
            "int needed = (keyboardTop - (int) cursorScreenY) + cardBudget + gap;",
            "if (needed < min) needed = min;",
            "if (needed > max) needed = max;"):
        G.ok(gone not in wi, "Java arithmetic removed: " + gone[:52])

    fc = G.read(java + "FlexCandidateView.java")
    G.ok("String badgeText = NativeCore.candBadgeText(slot);" in fc
         and "boolean badgeDim = NativeCore.candBadgeDim(slot);" in fc,
         "badge table delegates to Rust")
    G.ok("float factor = NativeCore.candFitFactor(vw);" in fc,
         "fit factor delegates to Rust")
    G.ok("NativeCore.candFlowGrid(cells, getPaddingLeft(), getPaddingTop()," in fc,
         "flow grid delegates to Rust")
    for gone in ('else if (slot == 2) badgeText = "。";',
                 "vw <= 4.5f ? 0.90f",
                 "int topM = (topTight && firstRow) ? 0 : lp.topMargin;"):
        G.ok(gone not in fc, "FlexCandidateView arithmetic removed: " + gone[:52])

    print("== cargo test (host) ==")
    G.cargo(("followlayout", "candlayout"))

    print("== version + gate wiring ==")
    mf = G.read("src/AndroidManifest.xml")
    G.ok(version_ok(mf), "manifest version is current (>= baseline)")
    b = G.read("tools/build_apk.py")
    G.ok("check_rust_follow_grid.py" in b, "gate #120 wired into build_apk.py")

    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
