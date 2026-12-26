#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.113 build gate #35: symbol/number page glyph fit on the cover screen.

User screenshot: folded-cover keys showed letters/punctuation far too large
and clipped into fragments. Letter keys keep the adaptive size; sub pages use
full-width CJK punctuation and need their own conservative cap.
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
    label = between(wi, "private float labelTextSize(String text)",
                    "/**\n     * A single-glyph key")
    sym = between(wi, "private float foldedSymbolCapSp(int wDp)",
                  "/** User-adjustable keyboard letter scale")
    glyph = between(wi, "private float glyphTextSize()",
                    "/** v4.0.110: live display width")
    keymethod = between(wi, "private Button key(String label, float weight, float position,",
                        "b.setOnClickListener(new View.OnClickListener()")

    # v6.6.899: symbol cap + label tiers moved to rust_core/src/uiutil.rs.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    symp = between(uu, "pub fn folded_symbol_cap_sp(", "/// `WubiInputMethod.glyphTextSize`")
    lfn = between(uu, "pub fn label_text_size(", "/// `FloatingPanel.restoreGeometry`")
    gfn = between(uu, "pub fn glyph_text_size(", "/// `WubiInputMethod.labelTextSize`")

    print("== symbol page gets its own live-width cap ==")
    ok("pub fn folded_symbol_cap_sp(w_dp: i32, cols: i32) -> f32" in uu,
       "dedicated symbol-page cap helper exists")
    ok("let cap = key_w - 5.0;" in symp,
       "full-width advance budget (1.0em) with 5dp side padding")
    ok("cap.clamp(19.0, 44.0)" in symp,
       "symbol cap clamped to 19..44sp")
    ok("if w_dp <= 0 {\n        return 34.0;" in symp,
       "no metrics -> safe 34sp fallback")

    print("== labelTextSize routes single glyphs correctly ==")
    ok("if len <= 1 {" in lfn and "let mut s = glyph_size;" in lfn,
       "single glyphs still start from the adaptive size")
    ok("if folded && page != 0 {" in lfn,
       "only folded sub pages get the extra cap")
    ok("let sym_cap = folded_symbol_cap_sp(w_dp, cols);" in lfn
       and "if s > sym_cap {\n                s = sym_cap;" in lfn,
       "symbol cap is applied after the adaptive size")
    ok("if len == 2 {" in lfn
       and "cap2.min((glyph_size - 3.5).max(11.0))" in lfn,
       "two-character function-label guard retained")
    ok("return NativeCore.uiLabelTextSize(len, glyphTextSize(), foldedCoverNow()," in label,
       "Java labelTextSize delegates to Rust")

    print("== full-width punctuation gets a bottom pad ==")
    ok("int padBottom = (!fn && !canvasMode && kbPage != KeyLayouts.PAGE_LETTERS" in keymethod
       and "&& foldedCoverNow()) ? dp(4) : dp(1);" in keymethod
       and "b.setPadding(dp(1), dp(1), dp(1), padBottom);" in keymethod,
       "folded sub-page glyphs are lifted off the bottom of the cap")

    print("== row-height guard still present ==")
    ok("let row_cap = row_dp * 0.88;" in gfn
       and "if s > row_cap {\n                s = row_cap;" in gfn,
       "vertical clipping guard applies to all pages")

    print("== readable and inside its own keycap ==")
    for w in (280, 320, 360):
        symbol = cap(w, 6, 5.0, 1.0, 44)
        letters = cap(w, 10, 2.0, 0.62, 56)
        sym_key = max(18.0, (w - 12.0) / 6.0)
        let_key = max(18.0, (w - 20.0) / 10.0)
        ok(19.0 <= symbol <= 44.0 and symbol * 1.0 <= sym_key - 5.0 + 0.01,
           "%ddp cover: symbol %.1fsp fits %.1fdp key" % (w, symbol, sym_key))
        ok(19.0 <= letters <= 56.0 and letters * 0.62 <= let_key - 2.0 + 0.01,
           "%ddp cover: letters %.1fsp fits %.1fdp key" % (w, letters, let_key))

    print("== no new surface ==")
    for bad in ("android.permission", "INTERNET", "KEY_SYMBOL_FIT"):
        ok(bad not in symp and bad not in label, "no new surface: " + bad)
    ok("foldedSymbolCapSp" not in sa,
       "no new preference entry for symbol fit")

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_symbol_glyph_fit.py" in build, "gate #35 wired into build_apk.py")

    print("\nPASS: symbol glyph fit gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
