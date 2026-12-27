#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Gate #122 (v6.6.902): `\\` guided 以形查音 + `/xl` symbol-readiness contract.

Desktop 0.17.106 (unchanged in the 2026-12-27 source) decided:
  * `\\` + digits -> 大写金额 (amount mode);
  * `\\` + letters -> 以形查音 (wubi code -> candidates with tone-marked
    pinyin comments);
  * `/xx` (e.g. `/xl`) -> guided symbols, merged from symbols.yaml +
    mysymbols.yaml and pushed into the Rust guide table at startup.

This gate locks the Android port end to end: the compact pinyin asset,
Rust-only index/annotation, batched JNI bridge, startup loading, and the
backslash key routing.
"""
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from rust_gate_common import Gate, version_ok  # noqa: E402

G = Gate(122, "zhuyin-backslash-guide")


def main():
    print("== tone-marked pinyin asset (from desktop wb_spelling.dict.yaml) ==")
    asset = os.path.join(ROOT, "assets", "rime", "zhuyin_pinyin.txt")
    G.ok(os.path.isfile(asset), "zhuyin_pinyin.txt exists")
    lines = []
    if os.path.isfile(asset):
        lines = open(asset, encoding="utf-8").read().splitlines()
    G.ok(len(lines) >= 26_000, "pinyin table covers >= 26k chars (%d)" % len(lines))
    table = dict(l.split("\t", 1) for l in lines if "\t" in l)
    G.ok(table.get("一") == "yī" and table.get("中") == "zhōng"
       and table.get("国") == "guó" and table.get("好") == "hǎo",
       "tone-marked golden vectors")
    G.ok(all("\t" in l and len(l.split("\t")[0]) == 1 for l in lines),
       "every line is `char\\tpinyin`")
    # v6.6.906: clean the asset instead of shipping 71k `GBK` charset tags
    # from wb_spelling's 3-column radical rows and filtering them at runtime.
    tonal = "āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜüńňǹḿâêîôûăĕĭŏŭ"
    def valid_pinyin(s):
        return bool(s) and all(c.isascii() and c.islower() or c in tonal
                               or c in "'-" for c in s)
    G.ok(all(valid_pinyin(v) for v in table.values()),
       "asset has zero GBK / charset-tag noise (%d clean entries)" % len(table))

    print("== Rust zhuyin module + facade + JNI ==")
    rs = G.read("rust_core/src/zhuyin.rs")
    for marker in ("pub fn load(raw: &str) -> usize",
                   "pub fn phrase_pinyin(word: &str) -> String",
                   "pub fn annotate(words: &[String]) -> Vec<String>",
                   "parts.join(\"'\")", "#[cfg(test)]"):
        G.ok(marker in rs, "zhuyin.rs contains " + marker)
    G.ok(rs.count("#[test]") >= 1, "zhuyin.rs has unit tests")
    G.ok("pub mod zhuyin;" in G.read("rust_core/src/lib.rs"),
       "lib.rs declares zhuyin")
    fac = G.read("rust_core/src/facade.rs")
    G.ok("pub fn zhuyin_load(" in fac and "pub fn zhuyin_annotate(" in fac,
       "facade exposes zhuyin_load / zhuyin_annotate")
    lib = G.read("rust_core/src/lib.rs")
    G.ok("Java_com_ergou_wubiime_NativeCore_nativeZhuyinLoad" in lib
       and "Java_com_ergou_wubiime_NativeCore_nativeZhuyinAnnotate" in lib,
       "lib.rs exports both JNI symbols")
    G.cargo("zhuyin")

    print("== Java wrapper + IME routing ==")
    nc = G.read("src/java/com/ergou/wubiime/NativeCore.java")
    G.ok("public static int zhuyinLoad(" in nc
       and "public static String[] zhuyinAnnotate(" in nc
       and "private static native int nativeZhuyinLoad(" in nc
       and "private static native String[] nativeZhuyinAnnotate(" in nc,
       "NativeCore wrappers and native declarations present")
    zp = G.read("src/java/com/ergou/wubiime/ZhuyinPinyin.java")
    G.ok('"rime/zhuyin_pinyin.txt"' in zp
       and "NativeCore.zhuyinLoad(text)" in zp
       and "NativeCore.zhuyinAnnotate(words)" in zp,
       "ZhuyinPinyin reads the asset and batches annotations in one JNI call")
    ime = G.read("src/java/com/ergou/wubiime/WubiInputMethod.java")
    G.ok("private boolean backslashPending" in ime
       and "private boolean zhuyinMode" in ime,
       "IME tracks backslashPending and zhuyinMode")
    G.ok("backslashPending = true;" in ime
       and "数字→大写金额，字母→以形查音" in ime,
       "onBackslash defers digit/letter decision")
    G.ok("if (backslashPending) {\n            backslashPending = false;"
       in ime and "zhuyinMode = true;" in ime,
       "onLetter enters 以形查音 mode")
    G.ok("ZhuyinPinyin.annotate(candidates)" in ime
       and 'zhuyinMode ? "以形查音 "' in ime
       and 'shown = tx + " " + zhuyinPys[i]' in ime,
       "candidate refresh renders pinyin in chip text and shows the 以形查音 header")
    G.ok("int maxComposing = zhuyinMode ? 4" in ime,
       "zhuyin code length capped at 4 to match desktop max_code_len()")
    zr = G.read("rust_core/src/zhuyin.rs")
    G.ok("fn is_pinyin(" in zr and "if py.is_empty() || !is_pinyin(py)" in zr
       and '⺀\\tGBK\\n' in zr,
       "Rust loader rejects GBK charset tags and non-pinyin noise")
    G.ok("ZhuyinPinyin.load(WubiInputMethod.this);" in ime
       and "Symbols.load(WubiInputMethod.this);" in ime,
       "startup warm-up loads pinyin + symbol presets into Rust")
    for handler in ("private void onSpace()", "private void onEnter()",
                    "private void onLookupEnter()"):
        body = ime.split(handler, 1)[1].split("\n    }\n", 1)[0] if handler in ime else ""
        G.ok("backslashPending = false;" in body,
             "%s cancels a pending backslash route" % handler)

    print("== packaging whitelist + version ==")
    build = G.read("tools/build_apk.py")
    G.ok('"zhuyin_pinyin.txt"' in build.split("RUNTIME_RIME")[1].split("}")[0]
       and '"mysymbols.yaml"' in build.split("RUNTIME_RIME")[1].split("}")[0],
       "build_apk.py ships zhuyin_pinyin.txt and mysymbols.yaml")
    G.ok(version_ok(G.read("src/AndroidManifest.xml")),
       "manifest version is current (>= baseline)")
    G.ok("check_zhuyin_guide.py" in build,
       "gate #122 wired into build_apk.py")
    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
