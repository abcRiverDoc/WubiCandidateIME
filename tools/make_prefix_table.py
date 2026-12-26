#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Pre-compute every prefix-completion result into a compact binary table.

Why: the SQLite `WHERE code > ? AND code < ? ORDER BY LENGTH(code), weight DESC,
ord ASC LIMIT 24` runs on 99.9% of keystrokes and a one-letter prefix covers
~16k index records. Even a bounded top-K scan over those records costs ~140 us.
This script moves that work OFFLINE (build time), so the runtime is one binary
search + 24 random reads (~1 us).

Same discipline as the PC project: move per-keystroke
interpreted work into a pre-computed native structure, then gate it with a
byte-for-byte A/B comparison (rust_core verify_pipeline).

Format (little endian):
  header 32B: magic b"CYIMEPFX" | version u32 | entry_count u32
              | entry_size u32 | 12 zero bytes
  entries (sorted by prefix):
      prefix[8] ASCII zero-padded | n u16 | pad u16
      | 24 x record_index u32 (index into wubi_index.bin; 0xFFFFFFFF = unused)

Record indices MUST match tools/make_native_index.py, i.e. rows ordered by
(code ASC, weight DESC, ord ASC). Both scripts read the same DB with the same
ORDER BY, so no extra coupling is needed.
"""
import os
import sqlite3
import struct
import sys

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DB = os.path.join(ROOT, "assets", "wubi98.db")
OUT = os.path.join(ROOT, "assets", "wubi_prefix.bin")

MAGIC = b"CYIMEPFX"
VERSION = 1
MAX_ROWS = 24
ENTRY_SIZE = 8 + 2 + 2 + MAX_ROWS * 4  # 108
UNUSED = 0xFFFFFFFF


def main():
    if not os.path.isfile(DB):
        raise SystemExit("missing assets/wubi98.db")
    con = sqlite3.connect(DB)
    rows = con.execute(
        "SELECT code, weight, ord FROM entries "
        "ORDER BY code ASC, weight DESC, ord ASC"
    )
    buckets = {}
    idx = 0
    for code, weight, ordinal in rows:
        # row index == position in wubi_index.bin (same ORDER BY)
        if code and all("a" <= ch <= "z" for ch in code) and len(code) <= 8:
            for n in range(1, len(code)):
                buckets.setdefault(code[:n], []).append(
                    (len(code), -int(weight), int(ordinal), idx)
                )
        idx += 1

    out = bytearray()
    out += MAGIC
    out += struct.pack("<III", VERSION, len(buckets), ENTRY_SIZE)
    out += b"\0" * 12
    for prefix in sorted(buckets):
        rows_for_prefix = sorted(buckets[prefix], key=lambda r: (r[0], r[1], r[2]))
        picked = rows_for_prefix[:MAX_ROWS]
        out += prefix.encode("ascii").ljust(8, b"\0")
        out += struct.pack("<HH", len(picked), 0)
        for r in picked:
            out += struct.pack("<I", r[3])
        out += struct.pack("<I", UNUSED) * (MAX_ROWS - len(picked))

    with open(OUT, "wb") as f:
        f.write(out)
    print("[OK] records=%d prefixes=%d entries=%d bytes=%d -> %s"
          % (idx, len(buckets), len(buckets), len(out), OUT))
    for p in ("a", "aa", "aaa", "gg"):
        n = len(buckets.get(p, []))
        print("     prefix %-4s completion rows=%d stored=%d"
              % (p, n, min(n, MAX_ROWS)))


if __name__ == "__main__":
    main()
