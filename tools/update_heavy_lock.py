#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""v6.6.917: refresh tools/heavy_assets.json after a heavy asset change.

Usage:
  python tools/update_heavy_lock.py [--check] [--only NAME,...]

Default rewrites the lock with the current assets' sha256/bytes. `--check`
only reports which entries differ (exit 1 when any differs), used by the
build/CI gate so a changed dictionary cannot silently ship without an updated
lock (an unchanged sha in the lock would omit it from update packages).
"""
import hashlib
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LOCK = os.path.join(ROOT, "tools", "heavy_assets.json")


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(4 << 20), b""):
            h.update(b)
    return h.hexdigest()


def load():
    with open(LOCK, "r", encoding="utf-8") as f:
        return json.load(f)


def main():
    check = "--check" in sys.argv
    only = None
    for a in sys.argv[1:]:
        if a.startswith("--only="):
            only = set(a.split("=", 1)[1].split(","))
    if not os.path.isfile(LOCK):
        print("missing", LOCK)
        return 2
    data = load()
    rows = data.get("assets", [])
    diffs = []
    for row in rows:
        name = row.get("name", "")
        if only and name.split("/")[-1] not in only and name not in only:
            continue
        path = os.path.join(ROOT, name)
        if not os.path.isfile(path):
            diffs.append((name, "missing", ""))
            continue
        sha = sha256_file(path)
        size = os.path.getsize(path)
        if sha != row.get("sha256") or size != row.get("bytes"):
            diffs.append((name, row.get("sha256", "")[:12], sha[:12]))
            if not check:
                row["sha256"] = sha
                row["bytes"] = size
    if check:
        for n, old, new in diffs:
            print("DIFF %s  %s -> %s" % (n, old, new))
        print("heavy lock: %d entries, %d differ" % (len(rows), len(diffs)))
        return 1 if diffs else 0
    if diffs:
        with open(LOCK, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
            f.write("\n")
    print("heavy lock updated: %d changed" % len(diffs))
    for n, old, new in diffs:
        print("  %s  %s -> %s" % (n, old, new))
    return 0


if __name__ == "__main__":
    sys.exit(main())
