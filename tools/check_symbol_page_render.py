#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.117 build gate #39: static symbol-page punctuation must use the stock
Button text path, not GradientKeyButton's sans-serif-medium + fitted shader.

Real-device feedback: on PAGE_SYMBOLS, full-width glyphs such as "，" "。" ";"
were visibly off-centre / not rendered at all. The same em-box problem was
already documented in v4.0.40's commaPeriodKey() (self-drawn punctuation went
blank on device). This gate locks the narrow fix: only the static symbol page
is diverted; letters, number/more pages, the bottom comma/period keys and the
liquid symbol panel stay exactly as they were.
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


def gradient_for(page, text, canvas_mode, enabled):
    """Mirror of key()'s v4.0.117 gradient decision."""
    fn = text.startswith("@") or len(text) > 1
    symbol_page_glyph = page == 2 and len(text) == 1 and not fn
    return len(text) <= 1 and enabled and not canvas_mode and not symbol_page_glyph


def main():
    fails = []
    total = [0]

    def ok(cond, msg):
        total[0] += 1
        print(("  PASS  " if cond else "  FAIL  ") + msg)
        if not cond:
            fails.append(msg)

    wi, sa, mf, build = (read(p) for p in (WI, SA, MF, BUILD))
    keymethod = between(wi, "private Button key(String label, float weight, float position,",
                        "b.setOnClickListener(new View.OnClickListener()")
    gradient_class = between(wi, "private static class GradientKeyButton extends Button",
                             "/** Column position inside a row")
    comma_period = between(wi, "private Button commaPeriodKey(final boolean comma, float weight)",
                           "/** With candidates up")
    liquid = between(wi, "private void renderLiquidSymbols(LinearLayout grid",
                     "private void rememberLiquidSymbol")
    glyph = between(wi, "private float glyphTextSize()",
                    "/** v4.0.110: live display width")
    label = between(wi, "private float labelTextSize(String text)",
                    "/**\n     * A single-glyph key")

    print("== symbol page bypasses the fitted shader ==")
    ok("boolean symbolPageGlyph = kbPage == KeyLayouts.PAGE_SYMBOLS" in keymethod,
       "symbol-page glyphs are detected by the live page id")
    ok("&& text.length() == 1 && !fn;" in keymethod,
       "only single glyphs (not function keys) are diverted")
    ok("&& !canvasMode && !symbolPageGlyph;" in keymethod,
       "symbol-page glyphs are excluded from the gradient decision")
    ok("Button b = gradient ? new GradientKeyButton(this, theme, pos, brightness)"
       in keymethod and ": new Button(this);" in keymethod,
       "gradient path still exists; diverted path uses stock Button")
    ok(": (fn ? tabColor(pos) : 0xFF16202C));" in keymethod,
       "diverted glyphs keep solid dark text instead of a ramp colour")
    ok("setShader" not in keymethod and "setTypeface" not in keymethod,
       "no shader / medium typeface is applied on the static symbol-page path")

    print("== punctuation gets optical centring ==")
    ok("if (symbolPageGlyph) {" in keymethod
       and "b.setPadding(dp(6), dp(1), 0, Math.max(dp(4), padBottom));" in keymethod,
       "left/bottom padding lifts full-width ink back into the keycap")
    ok("int padBottom = (!fn && !canvasMode && kbPage != KeyLayouts.PAGE_LETTERS"
       in keymethod and "&& foldedCoverNow()) ? dp(4) : dp(1);" in keymethod,
       "existing folded sub-page bottom budget remains")

    print("== nothing else changed ==")
    ok("setTypeface(Typeface.create(\"sans-serif-medium\", Typeface.NORMAL));"
       in gradient_class and "new LinearGradient(x0, y0, x0 + tw, y1," in gradient_class,
       "GradientKeyButton itself is untouched for letter keys")
    # v6.6.899: glyph/label math moved to rust_core/src/uiutil.rs.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    gfn = between(uu, "pub fn glyph_text_size(", "/// `WubiInputMethod.labelTextSize`")
    lfn = between(uu, "pub fn label_text_size(", "/// `FloatingPanel.restoreGeometry`")
    ok("boolean letterPage = kbPage == KeyLayouts.PAGE_LETTERS;" in glyph
       and "s = row_base * 4.0 * scale;" in gfn,
       "folded letter-page 4x boost untouched")
    # v6.6.919: the 19..54 pair is now `s.clamp(19.0, 54.0)`.
    ok("s = row_base * scale;" in gfn
       and "s.clamp(19.0, 54.0)" in gfn,
       "unfolded letter-page revert untouched")
    ok("if folded && page != 0 {" in lfn
       and "let sym_cap = folded_symbol_cap_sp(w_dp, cols);" in lfn,
       "symbol font-size cap untouched")
    ok("Button b = new Button(this);" in comma_period
       and "GradientKeyButton" not in comma_period,
       "bottom comma / period keys still use the v4.0.40 system path")
    ok("Button sb = panelButton(s," in liquid,
       "liquid symbol panel still uses its own buttons")
    # v6.6.921: the Java cap helpers were removed (dead duplicates); the one
    # implementation lives in rust_core/src/uiutil.rs::folded_symbol_cap_sp.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    ok("pub fn folded_symbol_cap_sp(w_dp: i32, cols: i32) -> f32" in uu
       and "let cap = key_w - 5.0;" in uu
       and "cap.clamp(19.0, 44.0)" in uu,
       "symbol glyph fit helper lives in Rust (folded_symbol_cap_sp)")

    print("== decision-table simulation ==")
    ok(gradient_for(2, "，", False, True) is False,
       "symbols page: full-width comma is NOT gradient")
    ok(gradient_for(2, "。", False, True) is False,
       "symbols page: full-width period is NOT gradient")
    ok(gradient_for(2, "；", False, True) is False,
       "symbols page: full-width semicolon is NOT gradient")
    ok(gradient_for(0, "a", False, True) is True,
       "letters page: 'a' keeps its gradient")
    ok(gradient_for(1, "1", False, True) is True,
       "number page: '1' keeps its gradient")
    ok(gradient_for(3, "@", False, True) is True,
       "more page: ASCII glyph keeps its gradient")
    ok(gradient_for(2, "@del", False, True) is False,
       "symbol-page function keys are never gradient")
    ok(gradient_for(2, "，", True, True) is False,
       "canvas hit layer is never gradient on any page")
    ok(gradient_for(0, "a", False, False) is False,
       "gradient-off preference still wins")

    print("== no new surface ==")
    for bad in ("android.permission", "INTERNET", "KEY_SYMBOL_PAGE_RENDER"):
        ok(bad not in keymethod, "no new surface in key(): " + bad)
    ok("symbolPageGlyph" not in sa,
       "no new preference key for this fix")

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_symbol_page_render.py" in build, "gate #39 wired into build_apk.py")

    print("\nPASS: symbol page render gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
