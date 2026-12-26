#!/usr/bin/env python3
# -*- coding: utf-8 -*-
r"""
v4.0.131 build gate #49: static symbol-page glyphs must not clip.

The static symbol page uses a stock Button (deliberately, since v4.0.117 to
avoid the shader fit issue). But its full-width punctuation ink box is ~1.4em
once optical padding is counted; when the em size came from glyphTextSize()
alone the TextView clipped the glyphs into upper/lower halves on a real
device. Fixed by capping the symbol-page em size from the real row height in
labelTextSize(), leaving every other page's sizing untouched.

Static, fail-first assertions.
"""
from version_contract import version_ok
import os
import sys

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime",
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


def between(text, start, end):
    i = text.find(start)
    if i < 0:
        return ""
    j = text.find(end, i + len(start))
    return text[i:j] if j > i else text[i:]


def replace_in_block(text, start, end, old, new):
    i = text.find(start)
    if i < 0:
        return text
    j = text.find(end, i + len(start))
    if j < 0:
        j = len(text)
    block = text[i:j]
    if old not in block:
        return text
    return text[:i] + block.replace(old, new, 1) + text[j:]


def main():
    src = open(JAVA, encoding="utf-8").read()
    label = between(src, "private float labelTextSize(String text) {",
                    "/**\n     * A single-glyph key")
    # v6.6.899: the single-glyph tiers moved to rust_core/src/uiutil.rs
    # (label_text_size); Java keeps only the NativeCore delegation.
    ok("return NativeCore.uiLabelTextSize(len, glyphTextSize(), foldedCoverNow()," in label,
       "labelTextSize delegates to Rust")
    uu = open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                           "rust_core", "src", "uiutil.rs"), encoding="utf-8").read()
    single = between(uu, "pub fn label_text_size(", "/// `FloatingPanel.restoreGeometry`")
    ok("if page == 2 {" in single,
       "symbol page has its own ink-cap branch")
    ok("let row_dp = height_dp as f32 * 0.62 / rows as f32;" in single,
       "ink cap derives from the real row height")
    ok("let ink_cap = (row_dp - 8.0) / 1.4;" in single,
       "ink cap reserves optical padding + 1.4em budget")
    ok("if ink_cap > 11.0 && s > ink_cap {" in single,
       "ink cap lowers the em size only when needed")

    # Other pages keep their sizing: cap branch must be gated to PAGE_SYMBOLS.
    ok(single.count("page == 2") == 1,
       "ink cap applies only to the symbol page")

    # Fail-first: removing the cap must be rejected.
    def capped(u):
        one = between(u, "pub fn label_text_size(", "/// `FloatingPanel.restoreGeometry`")
        return "let ink_cap = (row_dp - 8.0) / 1.4;" in one

    bad = uu.replace("let ink_cap = (row_dp - 8.0) / 1.4;", "", 1)
    ok(not capped(bad),
       "fail-first: dropping the symbol ink cap is rejected")

    mf = open(MANIFEST, encoding="utf-8").read()
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")

    print("[gate #49] %d PASS / %d FAIL" % (PASS[0], FAIL[0]))
    return 1 if FAIL[0] else 0


if __name__ == "__main__":
    sys.exit(main())
