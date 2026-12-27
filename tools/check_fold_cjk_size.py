#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.112/115 build gate #34: folded-cover CJK candidate typography.

User: "折叠屏折叠时汉字显示的太大了...调小一点" then
      "候选字体可以调大点"

Contract:
  * candidate displayScale uses LIVE width first (stale config safe);
  * v4.0.112 folded scale 0.85 -> 0.72; v4.0.115 raised it to 0.76 with 26sp
    (19.8sp effective); v6.6.901 raises default to 28sp and sets cover scale
    back to 0.72 (20.16sp effective), still below the 20.4sp that clipped 「中」;
  * unfolded stays 1.0, floor stays 14sp;
  * two-character key labels get a wider side budget (6dp) and 11..18sp cap;
  * no new preference / permission.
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
CS = os.path.join(JAVA, "CandidateStyle.java")
SNAP = os.path.join(JAVA, "SkinSnapshot.java")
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

    cs, snap, wi, sa, mf, build = (read(p) for p in (CS, SNAP, WI, SA, MF, BUILD))
    rs = read(os.path.join(ROOT, "rust_core", "src", "candstyle.rs"))
    scale = between(cs, "public static float displayScale(Context c)",
                    "/** Candidate text size in sp")
    textsize = between(cs, "public static float textSize(Context c)",
                       "/** v4.0.72")
    cap2 = between(wi, "private float foldedTwoCharCapSp(int wDp)",
                   "/** User-adjustable keyboard letter scale")
    label2 = between(wi, "private float labelTextSize(String text)",
                     "/**\n     * A single-glyph key")

    print("== live fold detection for candidate font ==")
    ok("dm.widthPixels / dm.density" in scale,
       "live display width is measured, not stale config")
    # v6.6.667 (P2): the pure numeric scale/clamp rules moved to
    # rust_core/src/candstyle.rs; Java only passes live Android metrics.
    ok("COVER_SCALE: f32 = 0.72" in rs and "if w_dp > 0 && w_dp < 600" in rs
       and "NativeCore.candidateDisplayScale(wDp, swDp)" in scale,
       "folded candidate scale is 0.72 (v6.6.901 raised default to 28sp)")
    ok("screenWidthDp" in scale and "if sw_dp > 0 && sw_dp < 600" in rs,
       "stale-config fallback also uses 0.72")
    ok("FULL_SCALE: f32 = 1.0" in rs, "unfolded stays 1.0")
    ok("0.85f" not in scale and "0.76f" not in scale and "0.85" not in rs
       and "0.76" not in rs,
       "old 0.85 and v4.0.115 0.76 folded scales are gone")

    print("== candidate text-size contract ==")
    ok("KEY_CAND_TEXT_SIZE, 28" in snap,
       "default candidate size raised to 28sp (parsed in SkinSnapshot)")
    ok("NativeCore.candidateTextSize(v, displayScale(c))" in textsize
       and "clamp_int(raw, 10, 34)" in rs,
       "user candidate size clamp 10..34 retained")
    ok("(v * scale).max(14.0)" in rs,
       "14sp floor retained")
    ok("20.16sp" in scale and "20.4sp" in scale,
       "28sp * 0.72 = 20.16sp, still below the old clipped 20.4sp")
    ok("return SkinSnapshot.get().candTextSize;" in cs,
       "settings readout follows the immutable 28sp snapshot")
    ok("KEY_CAND_TEXT_SIZE" in sa,
       "existing candidate-size preference is reused")

    print("== two-character function labels stop clipping ==")
    # v6.6.899: the two-char cap + label tiers moved to rust_core/src/uiutil.rs.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    tcp = between(uu, "pub fn folded_two_char_cap_sp(", "/// `WubiInputMethod.letterGlyphWidthCapSp`")
    lfn = between(uu, "pub fn label_text_size(", "/// `FloatingPanel.restoreGeometry`")
    ok("let cap = (key_w - 6.0) / 2.0;" in tcp,
       "side budget widened from 4dp to 6dp")
    ok("cap.clamp(11.0, 18.0)" in tcp,
       "two-char cap clamped to 11..18sp")
    ok("if w_dp <= 0 {\n        return 18.0;" in tcp,
       "missing live width falls back to 18sp")
    ok("cap2.min((glyph_size - 3.5).max(11.0))" in lfn,
       "labelTextSize lower bound follows the new cap")

    print("== no new surface + version ==")
    for bad in ("android.permission", "INTERNET", "KEY_FOLD_CJK"):
        ok(bad not in scale and bad not in textsize and bad not in cap2,
           "no new surface: " + bad)
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_fold_cjk_size.py" in build, "gate #34 wired into build_apk.py")

    print("\nPASS: folded CJK size gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
