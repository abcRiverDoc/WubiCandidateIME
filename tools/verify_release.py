#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Release hygiene gate: standard-98 dictionary + no private data / credentials."""
import os
import re
import sqlite3
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DB = os.path.join(ROOT, "assets", "wubi98.db")
IDX = os.path.join(ROOT, "assets", "wubi_index.bin")
PFX = os.path.join(ROOT, "assets", "wubi_prefix.bin")
LICENSE = os.path.join(ROOT, "dict", "98wubi-tables", "LICENSE")

BAD_PATTERNS = [
    r"android\.permission\.INTERNET",
    r"C:/Users/", r"E:/cyime_ai_build", r"E:\\cyime_ai_build",
    r"xwechat_files", r"imisstar", r"@foxmail\.com", r"@126\.com",
    r"BEGIN (?:RSA|OPENSSH|EC) PRIVATE KEY",
    r"ghp_[A-Za-z0-9]{20,}", r"github_pat_[A-Za-z0-9_]{20,}",
]
TEXT_EXTS = {".java", ".rs", ".py", ".md", ".xml", ".toml", ".txt", ".yaml", ".yml", ".json", ".sh", ".c", ".h"}


def main():
    fails = []

    # 1. Standard-98 dictionary and derived indexes present and sane
    for p in (DB, IDX, PFX, LICENSE):
        if not os.path.isfile(p):
            fails.append("missing " + os.path.relpath(p, ROOT))
    if os.path.isfile(DB):
        con = sqlite3.connect(DB)
        src = con.execute("SELECT value FROM meta WHERE key='source'").fetchone()
        entries = con.execute("SELECT COUNT(*) FROM entries").fetchone()[0]
        chars = con.execute("SELECT COUNT(*) FROM chars").fetchone()[0]
        con.close()
        if not src or "98wubi-tables" not in src[0]:
            fails.append("dictionary source is not yanhuacuo/98wubi-tables")
        if entries < 90000 or chars < 90000:
            fails.append("unexpected dictionary size: entries=%s chars=%s" % (entries, chars))
        else:
            print("[OK] standard-98 dictionary: entries=%d chars=%d" % (entries, chars))
    if os.path.isfile(IDX):
        with open(IDX, "rb") as f:
            if f.read(4) != b"CYIM":
                fails.append("wubi_index.bin bad magic")
    if os.path.isfile(PFX):
        with open(PFX, "rb") as f:
            if f.read(8) != b"CYIMEPFX":
                fails.append("wubi_prefix.bin bad magic")

    # 2. No old 大猫 dictionary files in the release tree
    forbidden = ("wubi98_ci.dict.yaml", "wubi98_dz.dict.yaml", "wb_spelling.dict.yaml",
                 "userphrase.txt", "user.yaml")
    for dirpath, _, names in os.walk(ROOT):
        if os.path.basename(dirpath) in (".git", "target", "__pycache__"):
            continue
        for n in names:
            if n in forbidden:
                fails.append("private/old-dictionary asset: " + os.path.relpath(os.path.join(dirpath, n), ROOT))
            ext = os.path.splitext(n)[1].lower()
            if ext not in TEXT_EXTS:
                continue
            p = os.path.join(dirpath, n)
            if os.path.abspath(p) == os.path.abspath(__file__):
                continue
            try:
                text = open(p, "r", encoding="utf-8", errors="replace").read()
            except OSError:
                continue
            for pat in BAD_PATTERNS:
                if re.search(pat, text, re.I):
                    fails.append("sensitive pattern %s in %s" % (pat, os.path.relpath(p, ROOT)))

    if fails:
        for f in fails:
            print("[FAIL] " + f)
        return 1
    print("[OK] release hygiene: no private data, credentials, or old dictionary assets")
    return 0


if __name__ == "__main__":
    sys.exit(main())
