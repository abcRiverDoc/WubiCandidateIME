#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.78 build gate: assets ship from an explicit RUNTIME WHITELIST.

`assets/` holds three very different things:

  1. RUNTIME assets the Java code opens by name -- eng.dict.txt, the two
     pinyin .idx.bin files, the three fallback dictionaries PinyinEngine
     parses when an index fails, t2s_map.txt, symbols.yaml, plus the built-in
     lookup dictionary (极点汉语) and its index.json.
  2. BUILD INPUTS -- .dict.yaml sources consumed by make_dict.py /
     build_pinyin_common.py / the offline WubiSplit generator.
  3. UPSTREAM REFERENCE -- the Rime engine's schema / custom files.
     This IME ships its own Rust core and never loads librime.

Only group 1 belongs in the APK. build_apk.py packages from RUNTIME_RIME /
RUNTIME_DICTS; this gate makes sure:

  * every whitelisted file still exists on disk (deleting a source would break
    dictionary regeneration -- see the read-only dictionary rule);
  * every asset the code opens by name is in the whitelist (no accidental
    removal), and the dictionary index.json lists exactly what ships;
  * the newest APK (if newer than build_apk.py) contains EXACTLY the
    whitelisted rime/dicts files -- nothing more, nothing missing.
"""
import json
import os
import re
import shutil
import sqlite3
import sys
import tempfile
import zipfile

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BUILD = os.path.join(ROOT, "tools", "build_apk.py")
ASSETS = os.path.join(ROOT, "assets")

# Opened by name at runtime; removing any of these breaks a feature.
REQUIRED_RIME = [
    "eng.dict.txt",
    # v4.0.78: the Terra scheme is no longer bundled; PinyinEngine degrades a
    # failed Terra load to the common scheme. mysymbols.yaml is required too:
    # Symbols.load() merges its \xx sets into the /xx guide table.
    "pinyin_common.idx.bin",
    # v6.6.920 slimming: pinyin_common.dict.txt is a build input only (the
    # runtime fallback reader died in the v4.1.19 full-Rust migration) and
    # t2s_map.txt is a compile-time include_str! input (simp.rs); neither has
    # an APK runtime reader, so both are no longer shipped.
    "symbols.yaml",
    "mysymbols.yaml",
    "zhuyin_pinyin.txt",
]
REQUIRED_DICTS = [
    "极点汉语词典.db", "国标汉语.db", "牛津汉英.db",
    "牛津英汉.db", "高级汉语.db", "简单英汉词典.db",
    "21世纪英汉汉英双向词典.mdx.db",
    "21世纪大英汉词典.mdx.db",
]
# v4.0.91: PUA radical font (U+F0000..U+F016F). Only 98WB-0 ships; 98WB-1/2
# are 8.7 MB each and add nothing for the radicals we actually use.
REQUIRED_FONTS = ["98WB-0.otf"]


def extract_set(src, name):
    m = re.search(name + r"\s*=\s*\{(.*?)\}", src, re.S)
    if not m:
        return None
    return set(re.findall(r'"([^"]+)"', m.group(1)))


def main():
    fails = []

    def ok(cond, msg):
        print(("  PASS  " if cond else "  FAIL  ") + msg)
        if not cond:
            fails.append(msg)

    src = open(BUILD, encoding="utf-8").read() if os.path.isfile(BUILD) else ""
    rime = extract_set(src, "RUNTIME_RIME")
    dicts = extract_set(src, "RUNTIME_DICTS")
    fonts = extract_set(src, "RUNTIME_FONTS")

    print("== whitelist present and consulted ==")
    ok(rime is not None, "RUNTIME_RIME found in build_apk.py")
    ok(dicts is not None, "RUNTIME_DICTS found in build_apk.py")
    ok(fonts is not None, "RUNTIME_FONTS found in build_apk.py")
    rime = rime or set()
    dicts = dicts or set()
    fonts = fonts or set()
    ok('if parts[1] == "fonts":' in src,
       "keep_asset() consults the font whitelist")
    ok("if not keep_asset(rel):" in src,
       "asset walk drops anything outside the whitelist")

    print("== every code-opened asset is whitelisted ==")
    for name in REQUIRED_RIME:
        ok(name in rime, "runtime rime asset whitelisted: %s" % name)
    for d in REQUIRED_DICTS:
        ok(d in dicts, "built-in dictionary whitelisted: %s" % d)
    ok("index.json" in dicts, "dictionary index.json whitelisted")
    for name in REQUIRED_FONTS:
        ok(name in fonts, "radical font whitelisted: %s" % name)

    print("== whitelisted files still exist on disk ==")
    for name in sorted(rime):
        ok(os.path.isfile(os.path.join(ASSETS, "rime", name)),
           "on disk: assets/rime/%s" % name)
    for name in sorted(dicts):
        ok(os.path.isfile(os.path.join(ASSETS, "dicts", name)),
           "on disk: assets/dicts/%s" % name)
    for name in sorted(fonts):
        ok(os.path.isfile(os.path.join(ASSETS, "fonts", name)),
           "on disk: assets/fonts/%s" % name)

    print("== dictionary index matches what ships ==")
    idx_path = os.path.join(ASSETS, "dicts", "index.json")
    if os.path.isfile(idx_path):
        try:
            listed = [d["name"] for d in
                      json.load(open(idx_path, encoding="utf-8"))["dicts"]]
        except Exception as e:
            listed = None
            ok(False, "index.json parses (%s)" % e)
        if listed is not None:
            ok(sorted(listed) == sorted(dicts - {"index.json"}),
               "index.json lists exactly the shipped dicts (%s)" % (listed,))
    else:
        ok(False, "assets/dicts/index.json exists")

    print("== shipped APK (if any) matches the whitelist exactly ==")
    apks = []
    dist = os.path.join(ROOT, "dist")
    if os.path.isdir(dist):
        apks = sorted((os.path.join(dist, f) for f in os.listdir(dist)
                       if f.endswith(".apk")), key=os.path.getmtime)
    if not apks or os.path.getmtime(apks[-1]) < os.path.getmtime(BUILD):
        print("  SKIP  newest APK predates the whitelist (rebuild to verify)")
    else:
        latest = apks[-1]
        with zipfile.ZipFile(latest) as z:
            names = z.namelist()
        shipped_rime = set(os.path.basename(n) for n in names
                           if n.startswith("assets/rime/"))
        shipped_dicts = set(os.path.basename(n) for n in names
                            if n.startswith("assets/dicts/"))
        # v6.6.916: update packages omit unchanged heavy assets (dicts that
        # match tools/heavy_assets.json). Those are expected to be absent.
        heavy_omitted = set()
        try:
            lock = json.load(open(os.path.join(ROOT, "tools", "heavy_assets.json"),
                                  encoding="utf-8"))
            omitted = [a["name"] for a in lock.get("assets", [])
                       if a["name"].startswith("assets/dicts/")]
            if "assets/heavy_updates.json" in [n.replace("\\", "/") for n in names]:
                heavy_omitted = set(n.split("/")[-1] for n in omitted)
        except Exception:
            pass
        if heavy_omitted:
            print("  NOTE  update package: %d unchanged heavy dicts omitted" %
                  len(heavy_omitted))
        expected_dicts = dicts - heavy_omitted
        extra_r = shipped_rime - rime
        missing_r = rime - shipped_rime
        extra_d = shipped_dicts - expected_dicts
        missing_d = expected_dicts - shipped_dicts
        ok(not extra_r, "no extra rime files shipped (%s)" % sorted(extra_r))
        ok(not missing_r, "no rime file missing (%s)" % sorted(missing_r))
        ok(not extra_d, "no extra dict files shipped (%s)" % sorted(extra_d))
        ok(not missing_d, "no dict file missing (%s)" % sorted(missing_d))
        shipped_fonts = set(os.path.basename(n) for n in names
                            if n.startswith("assets/fonts/"))
        for name in REQUIRED_FONTS:
            ok(name in shipped_fonts, "radical font ships in APK: %s" % name)
        total = sum(1 for n in names if n.startswith("assets/"))
        ok(total < 40, "asset count is lean (%d entries)" % total)

    print("== builtin dict readiness honours disabled names (v6.6.902) ==")
    dl = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime",
                      "DictLookup.java")
    src_dl = open(dl, encoding="utf-8").read() if os.path.isfile(dl) else ""
    ready = src_dl.split("public static boolean builtinReady(")[1].split("}")[0] \
        if "public static boolean builtinReady(" in src_dl else ""
    ok("names.removeAll(disabledNames(ctx));" in ready,
       "builtinReady() checks only enabled built-in dictionaries")
    stage = src_dl.split("public static synchronized boolean ensureBuiltinDicts(")[1] \
        .split("File marker = new File(dir, READY);")[0] \
        if "public static synchronized boolean ensureBuiltinDicts(" in src_dl else ""
    ok("if (shipped.contains(retired)) continue;" in stage,
       "retired-dict cleanup never deletes a user-disabled shipped dictionary")
    usable = src_dl.split("private static boolean isUsableDb(")[1].split("\n    }\n")[0] \
        if "private static boolean isUsableDb(" in src_dl else ""
    ok('FREEWB_MAGIC = "Freewb Dict"' in src_dl
       and "return isSqlite || isFreewb;" in usable,
       "isUsableDb() accepts both SQLite and Freewb Dict 2.0 headers")

    print("== Freewb Dict 2.0 end-to-end readability (v6.6.903) ==")
    # Staging acceptance alone is not enough: patchedCopy() must turn each
    # Freewb header into a readable SQLite DB with Library(code, content),
    # and decodeFreewb() must turn the BLOB into usable text.
    freewb = ["极点汉语词典.db", "国标汉语.db", "牛津汉英.db",
              "牛津英汉.db", "高级汉语.db"]
    query = src_dl.split("private static void queryFreewb(")[1] \
        if "private static void queryFreewb(" in src_dl else ""
    ok("patchedCopy(ctx, file)" in query
       and "SELECT code, content FROM Library" in query
       and "decodeFreewb(r.getBlob(1))" in query,
       "queryFreewb() patches header, reads Library(code, content), decodes BLOB")
    dn_rs = open(os.path.join(ROOT, "rust_core", "src", "dictnames.rs"),
                 encoding="utf-8").read()
    ok("pub fn decode_freewb(data: &[u8])" in dn_rs and "^ 0x18" in dn_rs
       and "SQLite format 3" in src_dl
       and "NativeCore.decodeFreewb(data)" in src_dl,
       "decodeFreewb() XOR 0x18 lives in Rust and patchedCopy() SQLite magic intact")

    def decode_freewb(data):
        chars = []
        for i in range(0, len(data) - 1, 2):
            v = data[i] | (data[i + 1] << 8)
            ch = chr(v ^ 0x18)
            if ch != "\r":
                chars.append(ch)
        s = "".join(chars)
        if s.startswith("\n"):
            nxt = s.find("\n", 1)
            if nxt >= 0:
                s = s[nxt + 1:]
        return s.replace("\n", " ")

    with tempfile.TemporaryDirectory(prefix="cyime_freewb_gate_") as tmp:
        for name in freewb:
            path = os.path.join(ASSETS, "dicts", name)
            if not os.path.isfile(path):
                ok(False, "Freewb dict exists: %s" % name)
                continue
            with open(path, "rb") as f:
                head = f.read(16)
            ok(head.startswith(b"Freewb Dict"),
               "Freewb header: %s" % name)
            patched = os.path.join(tmp, name)
            shutil.copyfile(path, patched)
            with open(patched, "r+b") as f:
                f.write(b"SQLite format 3\x00")
            try:
                db = sqlite3.connect("file:" + patched.replace("\\", "/")
                                     + "?mode=ro", uri=True)
                try:
                    cols = [r[1] for r in db.execute("PRAGMA table_info(Library)")]
                    rows = db.execute("SELECT count(*) FROM Library").fetchone()[0]
                    sample = db.execute("SELECT code, content FROM Library "
                                        "WHERE code = ? LIMIT 1", ("一",)).fetchone()
                    if sample is None:
                        sample = db.execute("SELECT code, content FROM Library "
                                            "LIMIT 1").fetchone()
                    body = decode_freewb(sample[1]) if sample else ""
                    readable = bool(body.strip()) and not body.startswith("SQLite format")
                    ok("code" in cols and "content" in cols and rows > 0,
                       "patched SQLite Library(code, content) readable: %s (%d rows)"
                       % (name, rows))
                    ok(readable, "decodeFreewb() yields text: %s" % name)
                finally:
                    db.close()
            except Exception as e:
                ok(False, "patched SQLite opens: %s (%s)" % (name, e))

    print("\n%d checks failed" % len(fails))
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
