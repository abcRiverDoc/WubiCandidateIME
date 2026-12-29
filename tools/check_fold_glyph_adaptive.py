#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.110/111/112 build gate #31: folded-cover glyphs grow towards 2x but
never squeeze together. v4.0.111/112 widen the clamp twice more.

User: "继续调大 可以做成自适应的 只要不挤到一起就好 键盘字母可以扩大一倍"

Contract:
  * folded target = rowBase * 2.0, user KEY_GLYPH_SCALE still multiplies;
  * the width cap is applied AFTER scaling, so 160% cannot overrun the key;
  * cap comes from the LIVE width, widest row column count and a 0.55em
    Latin advance estimate (1dp cap margin + 1dp Button padding each side);
  * two-character labels get their own, stricter width-derived cap;
  * unfolded screens are untouched (gate #30 owns that baseline);
  * no new preference / permission / network surface.
"""
from version_contract import version_ok
import os
import sys

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime")
WI = os.path.join(JAVA, "WubiInputMethod.java")
SA = os.path.join(JAVA, "SettingsActivity.java")
MF = os.path.join(ROOT, "src", "AndroidManifest.xml")
BUILD = os.path.join(ROOT, "tools", "build_apk.py")


def read(path):
    try:
        return open(path, encoding="utf-8").read()
    except Exception:
        return ""


def between(text, start, end):
    i = text.find(start)
    if i < 0:
        return ""
    j = text.find(end, i + len(start))
    return text[i:j if j > 0 else len(text)]


def main():
    fails = []
    total = [0]

    def ok(cond, msg):
        total[0] += 1
        print(("  PASS  " if cond else "  FAIL  ") + msg)
        if not cond:
            fails.append(msg)

    wi, sa, mf, build = (read(p) for p in (WI, SA, MF, BUILD))
    glyph = between(wi, "private float glyphTextSize()",
                    "/** v4.0.110: live display width")
    cols = between(wi, "private int maxKeyColumns()",
                   "/** v4.0.110: max single-glyph text size")
    cap1 = between(wi, "private float foldedGlyphWidthCapSp(int wDp)",
                   "/** v4.0.110/112: two-character labels")
    cap2 = between(wi, "private float foldedTwoCharCapSp(int wDp)",
                   "/** User-adjustable keyboard letter scale")
    label2 = between(wi, "private float labelTextSize(String text)",
                     "/**\n     * A single-glyph key")

    # v6.6.899: the folded/unfolded branches moved to rust_core/src/uiutil.rs
    # (glyph_text_size); Java keeps the cache key + NativeCore delegation.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    gfn = between(uu, "pub fn glyph_text_size(", "/// `WubiInputMethod.labelTextSize`")

    print("== 2x target with user scale ==")
    ok("let row_base = row_dp * 0.72;" in gfn,
       "row-based base is unchanged before the folded boost")
    ok("s = row_base * 2.0 * scale;" in gfn,
       "folded target is 2x and user scale still multiplies")
    ok("1.20f" not in gfn,
       "old fixed 1.20x folded boost is gone")

    print("== width cap AFTER scaling ==")
    ok("let width_cap = folded_glyph_width_cap_sp(w_dp, cols);" in gfn,
       "folded target is clamped by the live width cap")
    ok("if s > width_cap {\n                s = width_cap;" in gfn,
       "width cap wins even at 160% user scale")
    idx_target = gfn.find("s = row_base * 2.0 * scale;")
    idx_cap = gfn.find("if s > width_cap {", idx_target)
    ok(0 <= idx_target < idx_cap,
       "cap is applied after the scaled target, not before")
    ok("let row_cap = row_dp * 0.88;" in gfn
       and "if s > row_cap {\n                s = row_cap;" in gfn,
       "v4.0.113 clamps by the real row height, not width alone")
    # v6.6.919: hand-written min/max pairs unified to `s.clamp(low, high)`
    # (same bounds, same f32 result); the gate now asserts the clamp bounds.
    ok("s.clamp(19.0, 56.0)" in gfn,
       "folded hard ceiling lowered to 56sp after screenshot regression")
    ok("s.clamp(19.0, 56.0)" in gfn and "s.clamp(19.0, 72.0)" in gfn,
       "folded lower safety clamp retained")
    ok("glyphCacheSp = NativeCore.uiGlyphTextSize(" in glyph,
       "Java glyphTextSize delegates to Rust")

    print("== width cap derives from real key geometry ==")
    # v4.0.668: column count now follows the folded/unfolded layout variant.
    ok("String[][] rows = KeyLayouts.rowsForPage(kbPage, !foldedCoverNow());" in cols,
       "column count follows the current keyboard page and fold state")
    ok("if (row != null && row.length > max) max = row.length;" in cols,
       "widest row drives the cap (10 keys on letters page)")
    gc = between(uu, "pub fn folded_glyph_width_cap_sp(", "/// `WubiInputMethod.foldedTwoCharCapSp`")
    ok("let key_w = ((w_dp as f32 - cols as f32 * 2.0) / cols as f32).max(18.0);" in gc,
       "key width subtracts the 1dp cap margin on each side")
    ok("let cap = (key_w - 2.0) / 0.62;" in gc,
       "2dp button padding budget + conservative 0.62em advance")
    ok("cap.clamp(19.0, 56.0)" in gc,
       "single-glyph cap clamped to 19..56sp")
    ok("if w_dp <= 0 {\n        return 42.0;" in gc,
       "missing live metrics fall back to a safe 42sp ceiling")

    print("== two-char labels cannot touch ==")
    tc = between(uu, "pub fn folded_two_char_cap_sp(", "/// `WubiInputMethod.letterGlyphWidthCapSp`")
    ok("let cap = (key_w - 6.0) / 2.0;" in tc,
       "two Chinese glyphs budget two full advances plus side margins")
    ok("cap.clamp(11.0, 18.0)" in tc,
       "two-char cap clamped to 11..18sp")
    ok("return NativeCore.uiLabelTextSize(len, glyphTextSize(), foldedCoverNow()," in label2,
       "labelTextSize delegates to Rust (live-width two-char cap inside)")
    ok("if len == 2 {" in uu,
       "len == 2 guard still present")

    print("== no new surface ==")
    ok("KEY_GLYPH_SCALE" in sa, "reuses existing glyph-scale preference")
    for bad in ("android.permission", "INTERNET", "KEY_FOLD_GLYPH"):
        ok(bad not in glyph and bad not in cap1 and bad not in cap2,
           "no new surface: " + bad)

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_fold_glyph_adaptive.py" in build, "gate #31 wired into build_apk.py")

    print("\nPASS: adaptive fold-glyph gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
