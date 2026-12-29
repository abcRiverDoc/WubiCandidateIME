#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.110 build gate #30: folded-cover glyph sizing baseline.

Contract kept from v4.0.109 and still enforced:
  * fold state comes from LIVE display width (<600dp), not getResources();
  * fold state and a coarse width bucket are in the glyph cache key;
  * unfolded screens keep the original 0.72 row-base coefficient and 54sp cap;
  * user KEY_GLYPH_SCALE is still the only user-facing glyph control;
  * two-character labels keep the len == 2 guard;
  * no new preference / permission / network surface.

Gate #31 (check_fold_glyph_adaptive.py) owns the new 2x target + width cap.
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
    foldfn = between(wi, "/** v4.0.109: true when the LIVE display",
                     "/** v4.0.110: widest row")
    label2 = between(wi, "private float labelTextSize(String text)",
                     "/**\n     * A single-glyph key")

    print("== live fold detection ==")
    ok("boolean folded = foldedCoverNow();" in glyph,
       "glyph size asks live fold state")
    ok("private int liveWidthDp()" in wi,
       "dedicated live-width helper exists")
    ok("fillLiveSize();" in wi[wi.find("private int liveWidthDp()"):
                              wi.find("private int liveWidthDp()") + 300],
       "live width uses live display metrics")
    ok("int wDp = liveWidthDp();" in foldfn,
       "fold verdict uses the live width helper")
    ok("return wDp > 0 && wDp < 600;" in foldfn,
       "narrow cover = <600dp; no metrics -> unfolded (safe)")

    print("== cache key refreshes on fold and resize ==")
    ok("((hDp * 64 + kbPage) * 256 + scale) * 2" in glyph,
       "height / page / user scale / fold bit stay in cache key")
    ok("(folded ? 1 : 0)) * 128) + (wDp / 8)" in glyph,
       "folded width bucket is in cache key")
    ok("if (cacheKey == glyphCacheKey) return glyphCacheSp;" in glyph,
       "cache short-circuit retained")

    # v6.6.899: glyph / label formulas moved to rust_core/src/uiutil.rs.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    ok("glyphCacheSp = NativeCore.uiGlyphTextSize(hDp, rows, scale, folded, letterPage,"
       in glyph, "glyphTextSize delegates to Rust")

    print("== unfolded screen is unchanged ==")
    ok("s = row_base * scale;" in uu,
       "unfolded branch keeps the original row-base formula")
    # v6.6.919: the three hand-written min/max pairs were unified to
    # `f32::clamp` (same bounds, same result); the gate asserts the bounds.
    ok("s.clamp(19.0, 54.0)" in uu and "s.clamp(19.0, 56.0)" in uu
       and "s.clamp(19.0, 72.0)" in uu,
       "unfolded safety clamp stays 54sp (and folded branches 72/56)")

    print("== two-char labels ==")
    ok("return NativeCore.uiLabelTextSize(len, glyphTextSize(), foldedCoverNow()," in label2,
       "labelTextSize delegates to Rust")
    ok("if len == 2 {" in uu and "folded_two_char_cap_sp(w_dp, cols)" in uu,
       "two-char cap from Rust, folded cap comes from live width")
    ok("cut2.min((glyph_size - 3.5).max(11.0))" in uu
       or "cap2.min((glyph_size - 3.5).max(11.0))" in uu,
       "two-char labels still derive from glyphTextSize()")

    print("== no new surface ==")
    ok("KEY_GLYPH_SCALE" in sa, "reuses existing glyph-scale preference")
    for bad in ("android.permission", "INTERNET", "KEY_FOLD_GLYPH"):
        ok(bad not in glyph and bad not in foldfn,
           "no new surface: " + bad)

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_fold_glyph.py" in build, "gate #30 wired into build_apk.py")

    print("\nPASS: fold-glyph baseline gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
