#!/usr/bin/env python3
# -*- coding: utf-8 -*-
r"""
v4.0.140 build gate #56: far-field (top search box) self-adjusting headroom.

User report: "top-of-screen input: the candidate card is way too far below the
search field", then "can't drag the card up -- looks height-capped", then
"make it adaptive, don't make me adjust it by hand".

Root cause (v4.0.139 regression, self-inflicted): to kill the near-field
flicker, updateAutoHeadroom() early-returned unconditionally in stable mode.
That also disabled the far-field path, so a top search box was stuck at the
fixed 170dp strip -- never reaching a field near the status bar. The 35/45/55%
manual tier was the only workaround, and it was buried in a collapsed settings
group the user couldn't find.

v4.0.140 fix frozen here:
  * headroomHeightPx(): stable + farFieldEditor() -> farFieldAutoHeadroomPx(),
    evaluated BEFORE the near-field fixed branch;
  * farFieldAutoHeadroomPx(): want = keyboardTop - editorBottom - fieldGap,
    floored at fixedHeadroomPx() and capped ONLY by physicalHeadroomCapPx()
    (no 35/45/55% tier -- not a manual setting any more);
  * physicalHeadroomCapPx() is the sole ceiling -> keyboard bottom row cannot
    be pushed off-screen (the v4.0.138 regression stays fixed);
  * updateAutoHeadroom(): stable mode early-returns for NEAR-field only; the
    far-field re-layout is guarded by |want - extraHpx| > dp(8) so a typing
    burst (field Y fixed) performs ZERO re-layouts -> no flicker;
  * no caret Y (cursorScreenY) feeds the stable far-field height -> geometry,
    not caret, drives it;
  * fail-first fixtures prove each detector can fail.
"""
from version_contract import version_ok
import os
import re
import sys

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
IME = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime",
                   "WubiInputMethod.java")
MANIFEST = os.path.join(ROOT, "src", "AndroidManifest.xml")

PASS = [0]
FAIL = [0]


def ok(cond, label):
    if cond:
        PASS[0] += 1
        print("[OK] " + label)
    else:
        FAIL[0] += 1
        print("[FAIL] " + label)


def method_body(text, signature):
    i = text.find(signature)
    if i < 0:
        return ""
    m = re.search(r"\n    \}", text[i:])
    return text[i:(i + m.end())] if m else text[i:]


def replace_once(text, old, new):
    return text.replace(old, new, 1)


def main():
    s = open(IME, encoding="utf-8").read()

    # v6.6.899: the geometry moved to rust_core/src/followlayout.rs; Java keeps
    # only the NativeCore delegation. The invariants are now checked on BOTH
    # the Java call site (must delegate) and the Rust implementation (must
    # keep the adaptive, caret-free, floor/cap-bounded arithmetic).
    fa = method_body(s, "private int farFieldAutoHeadroomPx() {")
    ok(bool(fa), "farFieldAutoHeadroomPx() exists")
    ok("NativeCore.farFieldAuto(" in fa
       and "editorBottomScreenY" in fa
       and "noCursorFieldPx()" in fa
       and "fieldGapPx()" in fa
       and "fixedHeadroomPx()" in fa
       and "physicalHeadroomCapPx()" in fa,
       "farFieldAuto passes editor/fallback/gap/floor/cap to Rust")
    ok("farFieldHeadroomCeiling()" not in fa
       and "farFieldReachPct()" not in fa
       and "farFieldReach" not in fa,
       "no 35/45/55% manual tier (fully adaptive)")
    ok("cursorScreenY" not in fa,
       "caret Y never feeds the stable far-field height (no flicker)")

    fl = open(os.path.join(ROOT, "rust_core", "src", "followlayout.rs"),
              encoding="utf-8").read()
    ok("pub fn far_field_auto(" in fl, "followlayout.rs owns far_field_auto")
    ok("(keyboard_top as f32 - bottom - field_gap_px as f32) as i32" in fl,
       "height = keyboardTop - editorBottom - fieldGap (hugs the field)")
    ok("if !editor_bottom.is_nan() {" in fl and "editor_bottom" in fl,
       "uses the real measured editor bottom edge")
    ok("if want > physical_cap {" in fl and "physical_cap" in fl,
       "capped ONLY by physical room (keyboard row never clipped)")
    ok("if want < fixed_px {" in fl and "fixed_px" in fl,
       "floored at fixed strip (never uselessly short)")
    auto_body = fl.split("pub fn far_field_auto(")[1]
    auto_body = auto_body.split("\npub fn ")[0]
    ok("cursor_screen_y" not in auto_body,
       "caret Y never feeds the stable far-field height (no flicker)")
    ok("(keyboard_top - no_cursor_field_px)" in fl,
       "no editor rect -> geometric fallback (never caret-derived)")

    # --- headroomHeightPx routes stable+far-field to the adaptive method ---
    hh = method_body(s, "private int headroomHeightPx() {")
    ok("if (stable && farFieldEditor()) {" in hh
       and "return farFieldAutoHeadroomPx();" in hh,
       "stable far-field routes to farFieldAutoHeadroomPx()")
    ff_pos = hh.find("if (stable && farFieldEditor())")
    near_pos = hh.find("if (stable) {")
    ok(ff_pos >= 0 and near_pos >= 0 and ff_pos < near_pos,
       "far-field branch evaluated BEFORE the near-field fixed branch")

    # --- updateAutoHeadroom: near-field frozen, far-field delta-guarded ---
    ua = method_body(s, "private void updateAutoHeadroom(float cursorScreenY) {")
    ng = ua.find("if (!farFieldEditor()) return;")
    ok(ng >= 0, "near-field stable typing early-returns (frozen)")
    fb = ua[ng:ua.find("// v4.0.2: top-of-screen search box")] if ng >= 0 else ""
    ok("farFieldAutoHeadroomPx()" in fb,
       "far-field stable branch calls the adaptive method")
    ok("Math.abs(want - extraHpx) > dp(8)" in fb and "applyHeadroom();" in fb,
       "far-field re-layout delta-guarded (zero churn while typing)")
    ok("uiPrefs().stableHeadroom) return;" not in ua,
       "no unconditional stable early-return (that was the regression)")

    # --- fail-first: build a defective variant, prove THIS detector rejects it ---
    def detects_caret_dep(rsrc):
        body = rsrc.split("pub fn far_field_auto(")[1].split("\npub fn ")[0]
        return "cursor_screen_y" in body

    bad_caret = fl.replace("(keyboard_top - no_cursor_field_px)",
                           "cursor_screen_y as i32", 1)
    ok(detects_caret_dep(bad_caret) and not detects_caret_dep(fl),
       "fail-first: caret-derived far-field height is detected")

    def detects_tier_cap(rsrc):
        body = rsrc.split("pub fn far_field_auto(")[1].split("\npub fn ")[0]
        return "far_field_ceiling" in body

    bad_cap = fl.replace("if want > physical_cap {\n        want = physical_cap;",
                         "if want > far_field_ceiling(physical_cap, screen_h_px, 45) {\n        want = physical_cap;", 1)
    ok(detects_tier_cap(bad_cap) and not detects_tier_cap(fl),
       "fail-first: reintroducing the 45% tier cap is detected")

    def detects_manual_route(method):
        return "return farFieldTargetHeadroomPx();" in method

    bad_route = replace_once(hh, "return farFieldAutoHeadroomPx();",
                             "return farFieldTargetHeadroomPx();")
    ok(detects_manual_route(bad_route) and not detects_manual_route(hh),
       "fail-first: routing to the manual-tier method is detected")

    def detects_no_freeze(method):
        return "if (!farFieldEditor()) return;" not in method

    bad_guard = replace_once(ua, "if (!farFieldEditor()) return;", "")
    ok(detects_no_freeze(bad_guard) and not detects_no_freeze(ua),
       "fail-first: removing the near-field freeze is detected")

    mf = open(MANIFEST, encoding="utf-8").read()
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")

    print("[gate #56] %d PASS / %d FAIL" % (PASS[0], FAIL[0]))
    return 1 if FAIL[0] else 0


if __name__ == "__main__":
    sys.exit(main())
