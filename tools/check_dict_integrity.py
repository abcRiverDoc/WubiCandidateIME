#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Hard gate: the shipped dictionary must never change by accident.

Rule (project memory, 2026-11-30): assets/wubi98.db, assets/wubi_index.bin and
assets/wubi_prefix.bin are READ-ONLY build inputs. No optimisation, feature or
refactor may rewrite them. If a dictionary update is genuinely intended, the
baselines below must be updated in the same commit, deliberately.

Exit codes: 0 = intact, 1 = changed (build must stop).
Override for a deliberate dictionary release: set CYIME_ALLOW_DICT_CHANGE=1.
"""
import hashlib
import os
import sqlite3
import sys

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DB = os.path.join(ROOT, "assets", "wubi98.db")
IDX = os.path.join(ROOT, "assets", "wubi_index.bin")
PFX = os.path.join(ROOT, "assets", "wubi_prefix.bin")

# Baselines captured 2026-11-30 after verifying they reproduce from
# assets/rime/wubi98_ci.dict.yaml + assets/rime/wubi98_dz.dict.yaml.
# v6.6.918 (2026-12-29): deliberate dictionary release — rebuilt from the
# STANDARD 98 table (desktop src weasel/data/wubi98_ci.dict.yaml, 371,923
# clean rows, no personal timestamped words). The phone copy had 13 personal
# words (weight = unix timestamps) mixed in; released packages must ship the
# standard table, local personal dicts are not published.
BASELINE = {
    DB: ("abf85051361204a8b5b3e9cb245b61abb1eeff2fba01312a44b55bd34685cb3a", 22163456),
    IDX: ("b795dc757a07ed56df526ec267b8084352bfc2e25235fd4563b419695a730f71", 12188190),
    PFX: ("5c89e704437cf1a73169be6ea6182dd8fe132518daaabcde51f01fad4166dd0c", 1756220),
}
EXPECT_ENTRIES = 371923
EXPECT_CHARS = 27543
# A few rows that must always be present (regression sample, incl. ui).
SAMPLES = [
    ("ui", "冰"), ("ui", "阔"), ("ui", "瘠"),
    ("a", "工"), ("aa", "式"), ("aaaa", "藏匿"),
]


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    problems = []
    for path, (want_sha, want_size) in BASELINE.items():
        if not os.path.isfile(path):
            problems.append("missing " + os.path.basename(path))
            continue
        size = os.path.getsize(path)
        if size != want_size:
            problems.append("%s size %d != %d" % (os.path.basename(path), size, want_size))
            continue
        got = sha256(path)
        if got != want_sha:
            problems.append("%s sha256 %s != %s" % (os.path.basename(path), got[:16], want_sha[:16]))

    if not problems:
        con = sqlite3.connect(DB)
        # v6.6.918: release dictionary must be the STANDARD 98 table — no
        # personal words. Personal teaching entries carry unix-timestamp
        # weights (1.7e9..2e9); a standard-98 row has weight 0 (2-column
        # source lines) or small ordinal weights.
        ts = con.execute(
            "SELECT COUNT(*) FROM entries WHERE weight BETWEEN 1700000000"
            " AND 2000000000").fetchone()[0]
        if ts:
            problems.append("personal timestamp-weight entries present: %d" % ts)
        n = con.execute("SELECT COUNT(*) FROM entries").fetchone()[0]
        if n != EXPECT_ENTRIES:
            problems.append("entries %d != %d" % (n, EXPECT_ENTRIES))
        cn = con.execute("SELECT COUNT(*) FROM chars").fetchone()[0]
        if cn != EXPECT_CHARS:
            problems.append("chars %d != %d" % (cn, EXPECT_CHARS))
        for code, text in SAMPLES:
            hit = con.execute(
                "SELECT 1 FROM entries WHERE code=? AND text=? LIMIT 1",
                (code, text)).fetchone()
            if not hit:
                problems.append("sample missing: %s -> %s" % (code, text))
        con.close()

    if not problems:
        print("[OK] dictionary integrity: db/index/prefix unchanged, %d entries, %d chars"
              % (EXPECT_ENTRIES, EXPECT_CHARS))
        return 0

    if os.environ.get("CYIME_ALLOW_DICT_CHANGE") == "1":
        print("[WARN] dictionary changed on purpose (CYIME_ALLOW_DICT_CHANGE=1):")
        for p in problems:
            print("   -", p)
        return 0

    print("[FAIL] dictionary integrity violated:")
    for p in problems:
        print("   -", p)
    print("   The shipped dictionary is read-only. Revert the change, or update")
    print("   BASELINE in tools/check_dict_integrity.py for a deliberate release")
    print("   and rebuild db + index + prefix from assets/rime/*.dict.yaml.")
    return 1


if __name__ == "__main__":
    sys.exit(main())
