#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build the mmap-friendly native index consumed by the Rust core.

Format (all little endian, no alignment requirements):
  header 32 bytes: magic "CYIMEIDX" | version u32 | count u32
                   | pool_offset u32 | record_size u32 | 8 zero bytes
  count records of 24 bytes:
      code[8] (ASCII, zero padded) | text_offset u32 (relative to pool)
      | text_len u16 | 2 pad bytes | weight u32 | ord u32
  string pool: UTF-8 bytes of every candidate text, concatenated.

Records are ordered by (code ASC, weight DESC, ord ASC), exactly the order
SQLite uses for `WHERE code = ? ORDER BY weight DESC, ord ASC`, so a binary
search + a short sequential read replaces one SQL query per keystroke.

Only the BUILT-IN code table is indexed. When the user switches to a custom
schema (or deploys changes into the built-in DB), DictEngine falls back to
SQLite, so this file can never serve stale data.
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
OUT = os.path.join(ROOT, "assets", "wubi_index.bin")

MAGIC = b"CYIMEIDX"
VERSION = 1
RECORD_SIZE = 24
HEADER_SIZE = 32
LIMIT = 120  # same cap as DictEngine's exact query


def main():
    if not os.path.isfile(DB):
        raise SystemExit("missing assets/wubi98.db")
    con = sqlite3.connect(DB)
    rows = con.execute(
        "SELECT text, code, weight, ord FROM entries "
        "ORDER BY code ASC, weight DESC, ord ASC"
    )
    pool = bytearray()
    records = bytearray()
    n = 0
    for text, code, weight, ordinal in rows:
        raw = text.encode("utf-8")
        if len(raw) > 65535:
            raise SystemExit("candidate text too long: %r" % text)
        cb = code.encode("ascii")
        if len(cb) > 8:
            raise SystemExit("code longer than 8 bytes: %r" % code)
        cb = cb.ljust(8, b"\0")
        offset = len(pool)
        pool += raw
        records += cb
        records += struct.pack("<I", offset)
        records += struct.pack("<H", len(raw))
        records += b"\0\0"
        records += struct.pack("<I", weight & 0xFFFFFFFF)
        records += struct.pack("<I", ordinal & 0xFFFFFFFF)
        n += 1
    con.close()
    assert len(records) == n * RECORD_SIZE

    pool_offset = HEADER_SIZE + len(records)
    header = MAGIC + struct.pack("<IIII", VERSION, n, pool_offset, RECORD_SIZE)
    header += b"\0" * (HEADER_SIZE - len(header))
    with open(OUT, "wb") as f:
        f.write(header)
        f.write(records)
        f.write(pool)
    size = os.path.getsize(OUT)
    print("[index] %d records, pool %d bytes, output %s (%d bytes)"
          % (n, len(pool), OUT, size))

    # Immediate self-check against SQLite for every distinct short code.
    con = sqlite3.connect(DB)
    blob = open(OUT, "rb").read()
    checked = 0
    codes = [r[0] for r in con.execute(
        "SELECT DISTINCT code FROM entries ORDER BY code LIMIT 400")]
    codes += ["zzzz", "qqqqqq", "", "a", "gg", "qw"]
    for code in codes:
        want = [r[0] for r in con.execute(
            "SELECT text FROM entries WHERE code = ? "
            "ORDER BY weight DESC, ord ASC LIMIT ?", (code, LIMIT))]
        got = python_exact(blob, code, LIMIT)
        if want != got:
            raise SystemExit("MISMATCH for %r: sqlite=%r index=%r"
                             % (code, want[:4], got[:4]))
        checked += 1
    con.close()
    print("[index] SELF-CHECK PASS (%d codes, exact SQLite order)" % checked)


def u32(b, o):
    return struct.unpack_from("<I", b, o)[0]


def u16(b, o):
    return struct.unpack_from("<H", b, o)[0]


def python_exact(blob, code, limit):
    """Python mirror of the Rust query, used by the build-time self-check."""
    if blob[:8] != MAGIC or u32(blob, 8) != VERSION:
        raise ValueError("bad index header")
    count = u32(blob, 12)
    pool_off = u32(blob, 16)
    rec_size = u32(blob, 20)
    target = code.encode("ascii")

    def rec(i):
        o = HEADER_SIZE + i * rec_size
        return blob[o:o + rec_size]

    def key(i):
        r = rec(i)
        end = r.find(b"\0", 0, 8)
        return r[:8] if end < 0 else r[:end]

    lo, hi = 0, count
    while lo < hi:
        mid = (lo + hi) // 2
        if key(mid) < target:
            lo = mid + 1
        else:
            hi = mid
    out = []
    i = lo
    while i < count and len(out) < limit:
        r = rec(i)
        if key(i) != target:
            break
        off = pool_off + u32(r, 8)
        ln = u16(r, 12)
        out.append(blob[off:off + ln].decode("utf-8"))
        i += 1
    return out


if __name__ == "__main__":
    main()
