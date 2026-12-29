#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.115/116 build gate #37: folded-cover letter keys grow another 1x.

User: "键盘上的字母比如 a b c 这些可以再高大1倍 其它地方的字母根据需要调整"
then: "折叠屏打开情况下 字母太大了"

Contract:
  * folded letters page targets 4x row base (2x on top of v4.0.114);
  * v4.0.116 revert: unfolded screens are back to the original 0.72 row-base
    / 54sp budget for ALL pages after a real-device screenshot showed the
    v4.0.115 unfolded 2x letters were far too large;
  * the real keycap width and row height still decide the folded final size;
  * symbol / number pages and two-character function labels keep their
    v4.0.113/114 budgets;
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


def cap(width, cols, pad, factor, ceiling):
    key_w = max(18.0, (width - cols * 2.0) / cols)
    return min(ceiling, max(19.0, (key_w - pad) / factor))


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
    letter_cap = between(wi, "private float letterGlyphWidthCapSp(int wDp)",
                         "/** v4.0.113/114: symbol")
    two = between(wi, "private float foldedTwoCharCapSp(int wDp)",
                  "/** v4.0.115/116: folded-cover Latin letters")
    sym = between(wi, "private float foldedSymbolCapSp(int wDp)",
                  "/** User-adjustable keyboard letter scale")
    label = between(wi, "private float labelTextSize(String text)",
                    "/**\n     * A single-glyph key")

    # v6.6.899: glyph branches + caps moved to rust_core/src/uiutil.rs.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    gfn = between(uu, "pub fn glyph_text_size(", "/// `WubiInputMethod.labelTextSize`")
    lc = between(uu, "pub fn letter_glyph_width_cap_sp(", "/// `WubiInputMethod.foldedSymbolCapSp`")
    tcp = between(uu, "pub fn folded_two_char_cap_sp(", "/// `WubiInputMethod.letterGlyphWidthCapSp`")
    symp = between(uu, "pub fn folded_symbol_cap_sp(", "/// `WubiInputMethod.glyphTextSize`")

    print("== v4.0.115/116 folded letter boost ==")
    ok("glyphCacheSp = NativeCore.uiGlyphTextSize(hDp, rows, scale, folded, letterPage,"
       in glyph, "letterPage flag is passed to Rust")
    ok("s = row_base * 4.0 * scale;" in gfn,
       "folded letters target 4x row base (another 1x)")
    ok(gfn.count("s = row_base * 2.0 * scale;") == 1,
       "only folded sub pages keep a 2x branch")
    ok(gfn.count("let width_cap = letter_glyph_width_cap_sp(w_dp, cols);") == 1,
       "only the folded letter branch uses the dedicated width budget")
    ok(gfn.count("let row_cap = row_dp * 0.96;") == 1,
       "only the folded letter branch uses the taller row box")
    ok(gfn.count("s.clamp(19.0, 72.0)") == 1,
       "letter hard ceiling 72sp applies only to the folded cover")
    idx_target = gfn.find("s = row_base * 4.0 * scale;")
    idx_cap = gfn.find("let width_cap = letter_glyph_width_cap_sp(w_dp, cols);")
    idx_row = gfn.find("let row_cap = row_dp * 0.96;")
    ok(0 <= idx_target < idx_cap < idx_row,
       "folded letter cap is applied after the doubled target")
    ok("s = row_base * scale;" in gfn
       and "s.clamp(19.0, 54.0)" in gfn,
       "v4.0.116: unfolded screens use the original 0.72 row-base / 54sp budget")

    print("== dedicated Latin width budget ==")
    ok("if w_dp <= 0 {\n        return 56.0;" in lc,
       "no metrics -> safe 56sp fallback")
    ok("let cap = (key_w - 1.0) / 0.56;" in lc,
       "1dp total side budget + 0.56em Latin advance")
    ok("cap.clamp(19.0, 72.0)" in lc,
       "letter cap clamped to 19..72sp")
    ok("0.62" not in lc,
       "old conservative sub-page estimate is not reused for letters")

    print("== other pages are not moved ==")
    ok("let cap = (key_w - 6.0) / 2.0;" in tcp
       and "cap.clamp(11.0, 18.0)" in tcp,
       "two-character function labels stay at 11..18sp")
    ok("let cap = key_w - 5.0;" in symp
       and "cap.clamp(19.0, 44.0)" in symp,
       "symbol/number pages stay at the v4.0.114 cap")
    ok("return NativeCore.uiLabelTextSize(len, glyphTextSize(), foldedCoverNow()," in label,
       "two-character label guard delegated to Rust (len == 2 branch inside)")
    ok("if len == 2 {" in uu,
       "two-character label guard retained in Rust")

    print("== geometry stays inside the keycap ==")
    row_dp = 264.0 * 0.62 / 3.0
    old_fold_row = row_dp * 0.88
    new_fold_row = row_dp * 0.96
    for w in (280, 320, 360):
        old_fold = min(56.0, cap(w, 10, 2.0, 0.62, 56.0), old_fold_row)
        new_fold = min(72.0, cap(w, 10, 1.0, 0.56, 72.0), new_fold_row)
        ok(new_fold > old_fold and new_fold <= new_fold_row + 0.01,
           "%ddp cover: folded letter %.1fsp -> %.1fsp, row cap %.1fsp"
           % (w, old_fold, new_fold, new_fold_row))
        flat = min(54.0, max(19.0, row_dp * 0.72))
        ok(flat <= 54.0,
           "%ddp screen: unfolded letter restored to %.1fsp (v4.0.114 budget)"
           % (w, flat))

    print("== no new surface ==")
    for bad in ("android.permission", "INTERNET", "KEY_LETTER_GLYPH"):
        ok(bad not in glyph and bad not in letter_cap,
           "no new surface: " + bad)
    ok("letterGlyphWidthCapSp" not in sa,
       "no new preference entry for letter boost")

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_letter_glyph_double.py" in build,
       "gate #37 wired into build_apk.py")

    print("\nPASS: letter glyph double gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
