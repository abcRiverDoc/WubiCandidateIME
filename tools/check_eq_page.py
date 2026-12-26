#!/usr/bin/env python3
# -*- coding: utf-8 -*-
r"""
v4.0.670 build gate #61: equation / variable symbol page.

v4.0.668 shipped a scientific page whose right-hand column was
SPACE / ENTER / ENTER -- three caps that duplicated the fixed bottom row
(空格·加词 / 回车·反查 already exist on every page). v4.0.670 replaces them
with the equation variables x / y / z and adds a dedicated equation-symbol
page so expressions like "3x+15y=6" can be typed without leaving the IME.

Locked here:
  1. SCI's right column is x / y / z; no SPACE / ENTER cap remains on it.
  2. PAGE_EQ exists, PAGE_COUNT counts it, @eq routes both ways.
  3. PAGE_EQ joins the verbatim-commit branch, so its "=" is a plain
     character and never triggers the tail evaluator.
  4. The equation page shares the folded-cover fallback with SCI.
  5. Every EQ row carries 8 caps, no glyph is duplicated on the page.
  6. Manifest version is current (>= baseline).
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
SRC = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime")
LAYOUTS = os.path.join(SRC, "KeyLayouts.java")
RUST_LAYOUT = os.path.join(ROOT, "rust_core", "src", "keylayout.rs")
IME = os.path.join(SRC, "WubiInputMethod.java")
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


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def grid(src, name):
    """v6.6.666: grids live in rust_core/src/keylayout.rs as const NAME."""
    m = re.search(r"const %s: &\[&\[&str\]\] = &\[(.*?)\n\];" % name, src, re.S)
    return m.group(1) if m else ""


CONST_MAP = {
    "HOME": "@home", "TO_SCI": "@sci", "TO_EQ": "@eq", "DEL": "@del",
    "SPACE": "@space", "ENTER": "@enter", "NEXT": "@next", "DEG": "@deg",
    "CALC_CLEAR": "@calcclear", "MODE": "@mode", "SETTINGS": "@settings",
    "SHIFT": "@shift", "BACKSLASH": "@backslash", "FN_PREFIX": "@fn:",
}


def rows_of(body):
    """Split a layout body into per-row token lists.

    v6.6.666: rows are `&[ ... ]` groups in rust_core/src/keylayout.rs; each
    token is a quoted literal (including the "@fn:..." prefixed function keys).
    """
    out = []
    for group in re.findall(r"&\[([^\[\]]*)\]", body, re.S):
        toks = []
        for m in re.finditer(r'"([^"]*)"|([A-Z_]{2,})', group):
            if m.group(1) is not None:
                toks.append(m.group(1))
            else:
                word = m.group(2)
                if word == "FN_PREFIX":
                    continue
                toks.append(CONST_MAP.get(word, "@" + word.lower()))
        out.append(toks)
    return out


def main():
    lay = read(LAYOUTS)
    rlay = read(RUST_LAYOUT)
    ime = read(IME)

    # ---- scientific page: right column is x / y / z ---------------------
    sci_body = grid(rlay, "SCI")
    ok(sci_body != "", "keylayout.rs declares the SCI grid")
    # SPACE / ENTER are bare constants (not quoted); a mention inside the
    # grid body means a duplicated bottom-row cap came back.
    ok(not re.search(r"\bSPACE\b", sci_body),
       "scientific page no longer spends a cap on SPACE")
    ok(not re.search(r"\bENTER\b", sci_body),
       "scientific page no longer spends a cap on ENTER")
    sci_rows = rows_of(sci_body)
    ok(len(sci_rows) == 5, "scientific page keeps 5 rows (height unchanged)")
    ok(all(len(r) == 8 for r in sci_rows), "every scientific row has 8 caps")
    if len(sci_rows) == 5:
        ok(sci_rows[2][-1] == "x", "scientific row 3 ends with the x variable")
        ok(sci_rows[3][-1] == "y", "scientific row 4 ends with the y variable")
        ok(sci_rows[4][-1] == "z", "scientific row 5 ends with the z variable")

    # ---- equation page wiring ------------------------------------------
    ok("public static final int PAGE_EQ = 5;" in lay,
       "PAGE_EQ is declared right after PAGE_SCI")
    ok("public static final int PAGE_COUNT = 6;" in lay,
       "PAGE_COUNT counts the equation page")
    ok('public static final String TO_EQ = "@eq";' in lay,
       "TO_EQ key constant exists")
    ok("        5 => EQ," in rlay,
       "keylayout.rs routes the equation page to the EQ grid")
    ok('5 => "方程符号",' in rlay,
       "keylayout.rs labels the equation page")
    ok("NativeCore.keyLayoutRows(page, expanded)" in lay
       and "NativeCore.keyLayoutPageName(page)" in lay,
       "KeyLayouts.java fetches grids + labels from Rust")

    eq_body = grid(rlay, "EQ")
    ok(eq_body != "", "keylayout.rs declares the EQ grid")
    eq_rows = rows_of(eq_body)
    ok(len(eq_rows) == 5, "equation page has 5 rows like every other page")
    ok(all(len(r) == 8 for r in eq_rows), "every equation row has 8 caps")

    flat = [k for r in eq_rows for k in r]
    ok(len(flat) in (32, 40), "equation page is a full 5x8 = 40-cap grid")
    dupes = sorted({k for k in flat if flat.count(k) > 1})
    ok(not dupes, "no duplicated glyph on the equation page"
       + (" (dupes: %s)" % dupes if dupes else ""))

    # The page must be able to type a whole equation on its own: digits,
    # the four operators, relations, variables. A symbol-only page would
    # bounce the user back to another page mid-expression.
    required = ["0", "1", "2", "3", "4", "5", "6", "7", "8", "9", ".",
                "x", "y", "z", "a", "b", "c", "n", "t",
                "+", "-", "×", "÷", "=",
                "≠", "≈", "≤", "≥", "±", "°", "∠", "Δ", "²", "³", "√",
                "·", "∝"]
    missing = [k for k in required if k not in flat]
    ok(not missing, "equation page types a full expression on its own"
       + (" (missing: %s)" % missing if missing else ""))

    # Noto Sans CJK (the device fallback for CJK) has no U+207B, so a
    # superscript-minus reciprocal would paint a tofu box. It must not
    # come back.
    ok("\u207b" not in "".join(flat),
       "no unsupported superscript-minus glyph on the page")

    # Navigation only: @home / @sci / @del. Anything else prefixed with "@"
    # (SPACE / ENTER / NEXT) would be a duplicated or dead cap again.
    special = [k for k in flat if k.startswith("@")]
    ok(sorted(special) == ["@del", "@home", "@sci"],
       "equation page only carries DEL / HOME / SCI special keys"
       + (" (got: %s)" % special if special else ""))

    # ---- IME routing ----------------------------------------------------
    ok("if (KeyLayouts.TO_EQ.equals(k)) {" in ime,
       "onKeyTapInner routes the @eq key")
    ok("setPage(kbPage == KeyLayouts.PAGE_EQ\n                    ? KeyLayouts.PAGE_SCI"
       " : KeyLayouts.PAGE_EQ);" in ime,
       "the equation key toggles back to the scientific page")
    ok("if (kbPage == KeyLayouts.PAGE_SCI || kbPage == KeyLayouts.PAGE_EQ) {\n"
       "            commitCalcToken(k);" in ime,
       "equation-page glyphs commit verbatim (no punct remap, no eval)")
    # v6.6.899: displayLabel moved to rust_core/src/keylayout.rs; the Java side
    # delegates, so the label text is checked on the Rust table.
    kl = open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                           "rust_core", "src", "keylayout.rs"), encoding="utf-8").read()
    ok('if page == 5 { "科学" } else { "方程" }' in kl,
       "the @eq cap is labelled 方程 / 科学")

    ok("return NativeCore.displayLabel(k, chineseMode, kbPage, sciDeg);" in ime,
       "displayLabel delegates to Rust")
    # "=" must stay an evaluator trigger ONLY on the number and scientific
    # pages; the equation page always types a literal "=".
    ok('if ("=".equals(k) && (kbPage == KeyLayouts.PAGE_NUMBER\n'
       '                || kbPage == KeyLayouts.PAGE_SCI)) {' in ime,
       "the tail evaluator stays limited to number + scientific pages")

    # ---- folded cover fallback -----------------------------------------
    hits = ime.count("kbPage == KeyLayouts.PAGE_SCI || kbPage == KeyLayouts.PAGE_EQ")
    ok(hits >= 2, "both restore and fold-relayout drop the equation page"
       " (found %d guards)" % hits)

    # ---- version --------------------------------------------------------
    mf = read(MANIFEST)
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")

    print("[gate #61] %d PASS / %d FAIL" % (PASS[0], FAIL[0]))
    return 1 if FAIL[0] else 0


if __name__ == "__main__":
    sys.exit(main())
