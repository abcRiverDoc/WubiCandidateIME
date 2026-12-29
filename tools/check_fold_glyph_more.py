#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.113 build gate #32: folded-glyph size corrected after real screenshots.

User: "符号里面的字母太大了 已经全部不可用了 / 把字体调节下"

v4.0.112's 0.46em / 1dp / 78sp width-only budget let w/m and CJK
punctuation overflow the keycaps. v4.0.113 keeps the adaptive 2x target but
clamps by BOTH a conservative 0.62em width budget and the real row height.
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
    cap1 = between(wi, "private float foldedGlyphWidthCapSp(int wDp)",
                   "/** v4.0.110/112: two-character labels")

    # v6.6.899: branches + caps moved to rust_core/src/uiutil.rs.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    gfn = between(uu, "pub fn glyph_text_size(", "/// `WubiInputMethod.labelTextSize`")
    gc = between(uu, "pub fn folded_glyph_width_cap_sp(", "/// `WubiInputMethod.foldedTwoCharCapSp`")

    print("== v4.0.112 over-size clamp is gone ==")
    ok("0.46f" not in gc, "old 0.46em advance estimate removed")
    ok("key_w - 1.0" not in gc, "old 1dp padding budget removed")
    ok("78.0" not in gfn and "78.0" not in gc,
       "old 78sp folded ceiling removed")

    print("== v4.0.113 clamp is present and still post-scale ==")
    ok("let cap = (key_w - 2.0) / 0.62;" in gc,
       "2dp / 0.62em width budget wired")
    ok("cap.clamp(19.0, 56.0)" in gc,
       "width cap ceiling is 56sp")
    # v6.6.919: hand-written min/max pairs unified to `s.clamp(low, high)`.
    ok("s.clamp(19.0, 56.0)" in gfn,
       "final folded clamp is 56sp")
    ok("let row_cap = row_dp * 0.88;" in gfn
       and "if s > row_cap {\n                s = row_cap;" in gfn,
       "row-height clamp prevents vertical clipping")
    idx_target = gfn.find("s = row_base * 2.0 * scale;")
    idx_w = gfn.find("if s > width_cap {", idx_target)
    idx_r = gfn.find("if s > row_cap {", idx_w)
    ok(0 <= idx_target < idx_w < idx_r,
       "both clamps still apply after the user-scaled target")

    print("== sizes are smaller but still readable on common cover widths ==")
    for w in (280, 320, 360):
        old = cap(w, 10, 1.0, 0.46, 78)
        new = cap(w, 10, 2.0, 0.62, 56)
        ok(new < old * 0.80 and new >= 30.0,
           "%ddp cover: %.1fsp -> %.1fsp (fits keycap, still readable)"
           % (w, old, new))
    # 264dp keyboard / 3 letter rows: rowDp ~= 54.6dp, rowCap ~= 48sp.
    row_cap = 264.0 * 0.62 / 3.0 * 0.88
    ok(30.0 <= row_cap <= 50.0,
       "264dp row geometry caps glyphs at %.1fsp" % row_cap)

    print("== nothing else moved ==")
    ok("s = row_base * scale;" in gfn
       and "s.clamp(19.0, 54.0)" in gfn,
       "unfolded formula and 54sp ceiling unchanged")
    ok("KEY_GLYPH_SCALE" in sa, "reuses existing glyph-scale preference")
    for bad in ("android.permission", "INTERNET", "KEY_FOLD_GLYPH"):
        ok(bad not in glyph and bad not in gfn,
           "no new surface: " + bad)

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_fold_glyph_more.py" in build, "gate #32 wired into build_apk.py")

    print("\nPASS: folded glyph correction gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
