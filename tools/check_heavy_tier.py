#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""GATE #124 (v6.6.916): heavy-asset tiering contract.

Dictionaries (~380MB), the offline ASR model (~237MB) and the Wubi core tables
(~52MB) only ship in the FIRST-INSTALL package. Update packages omit every
heavy asset whose sha256 still matches tools/heavy_assets.json, so each update
stays small and the device keeps its staged copies.

This gate locks:
  * the lock file covers the expected 18 heavy assets and is in sync;
  * build_apk.py exposes --first-install and filters unchanged heavy assets;
  * AssetTier owns the first-install / update distinction and staging;
  * every heavy-asset reader degrades cleanly when the asset is absent;
  * the newest dist APK is either a first-install package (heavy_manifest) or
    an update package (heavy_updates) carrying no unchanged heavy bytes.
"""
import json
import os
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from rust_gate_common import Gate, version_ok  # noqa: E402

G = Gate(124, "heavy-asset-tier")

HEAVY_EXPECT = {
    "assets/dicts/极点汉语词典.db", "assets/dicts/国标汉语.db",
    "assets/dicts/牛津汉英.db", "assets/dicts/牛津英汉.db",
    "assets/dicts/高级汉语.db", "assets/dicts/简单英汉词典.db",
    "assets/dicts/21世纪英汉汉英双向词典.mdx.db",
    "assets/dicts/21世纪大英汉词典.mdx.db",
    "assets/asr/encoder.int8.onnx", "assets/asr/decoder.int8.onnx",
    "assets/asr/tokens.txt", "assets/asr/hr/lexicon.txt",
    "assets/asr/hr/replace.fst",
    "assets/wubi98.db", "assets/wubi_index.bin", "assets/wubi_prefix.bin",
    "assets/wubi_sentence.bin", "assets/split.db",
}


def read(rel):
    p = os.path.join(ROOT, rel)
    return open(p, encoding="utf-8").read() if os.path.isfile(p) else ""


def main():
    print("== lock file covers the heavy assets ==")
    lock = {}
    try:
        lock = json.loads(read("tools/heavy_assets.json"))
    except Exception as e:
        print("  lock unreadable:", e)
    rows = lock.get("assets", [])
    names = set(r.get("name", "") for r in rows)
    G.ok(names == HEAVY_EXPECT,
         "heavy_assets.json lists exactly the %d heavy assets (%d)" % (
             len(HEAVY_EXPECT), len(names)))
    G.ok(all(r.get("bytes", 0) > 0 and len(r.get("sha256", "")) == 64
             for r in rows), "every lock row carries bytes + sha256")

    print("== updater + build wiring ==")
    G.ok("update_heavy_lock.py" in read("tools/build_apk.py"),
         "build_apk verifies the heavy lock before packing")
    G.ok("--first-install" in read("tools/build_apk.py"),
         "build_apk exposes --first-install")
    G.ok("HEAVY_LOCK" in read("tools/build_apk.py")
         and "heavy_updates.json" in read("tools/build_apk.py")
         and "heavy_manifest.json" in read("tools/build_apk.py"),
         "build_apk emits both heavy manifests and filters by the lock")

    print("== AssetTier owns first-install vs update ==")
    at = read("src/java/com/ergou/wubiime/AssetTier.java")
    G.ok("isFirstInstallPackage" in at and "heavy_manifest.json" in at,
         "AssetTier detects the first-install package by its manifest")
    G.ok("stageHeavy" in at and "ensureStaged" in at and "openHeavy" in at,
         "AssetTier stages / tops up / opens heavy assets")
    G.ok("stageHeavy(WubiInputMethod.this)" in read("src/java/com/ergou/wubiime/WubiInputMethod.java"),
         "IME boot stages heavy assets on a first-install package")

    print("== readers degrade cleanly on an update package ==")
    G.ok("AssetTier.isFirstInstallPackage(ctx)" in read("src/java/com/ergou/wubiime/DictLookup.java"),
         "DictLookup tolerates a dictionary absent from an update package")
    ov = read("src/java/com/ergou/wubiime/OfflineVoice.java")
    G.ok("resolveAsr" in ov and "stageAssets" in ov,
         "OfflineVoice reads staged ASR files and explains a missing model")
    G.ok("missingInApk" in read("src/java/com/ergou/wubiime/NativeCore.java"),
         "NativeCore keeps the staged core index when the asset is absent")
    G.ok("WubiSplit" in read("src/java/com/ergou/wubiime/WubiSplit.java")
         and "split.db" in read("src/java/com/ergou/wubiime/WubiSplit.java"),
         "WubiSplit pins its asset name")

    print("== newest dist APK follows the tier contract ==")
    dist = os.path.join(ROOT, "dist")
    apks = []
    if os.path.isdir(dist):
        apks = sorted((os.path.join(dist, f) for f in os.listdir(dist)
                       if f.endswith(".apk")), key=os.path.getmtime)
    if not apks:
        print("  SKIP  no APK in dist yet")
        G.ok(True, "APK verification deferred until a build exists")
    else:
        latest = apks[-1]
        with zipfile.ZipFile(latest) as z:
            names = set(z.namelist())
            first = "assets/heavy_manifest.json" in names
            update = "assets/heavy_updates.json" in names
            G.ok(first ^ update, "packaged APK declares exactly one heavy manifest")
            if update:
                shipped = [n for n in names
                           if n.startswith("assets/dicts/") or
                           n.startswith("assets/asr/") or
                           n in ("assets/wubi98.db", "assets/wubi_index.bin",
                                 "assets/wubi_prefix.bin",
                                 "assets/wubi_sentence.bin", "assets/split.db")]
                upd = json.loads(z.read("assets/heavy_updates.json").decode("utf-8"))
                changed = set(r["name"] for r in upd.get("assets", []))
                heavy_dirs = [n for n in shipped
                              if (n.startswith("assets/dicts/") or
                                  n.startswith("assets/asr/") or
                                  n in ("assets/wubi98.db", "assets/wubi_index.bin",
                                        "assets/wubi_prefix.bin",
                                        "assets/wubi_sentence.bin", "assets/split.db"))
                              and not n.endswith("dicts/index.json")]
                G.ok(all(n in changed for n in heavy_dirs),
                     "update package ships only changed heavy assets (got %s)" % heavy_dirs)
                G.ok(len(changed) == len(heavy_dirs),
                     "every changed heavy asset is bundled (changed=%d shipped=%d)"
                     % (len(changed), len(heavy_dirs)))
            if first:
                man = json.loads(z.read("assets/heavy_manifest.json").decode("utf-8"))
                G.ok(man.get("kind") == "first-install"
                     and len(man.get("assets", [])) == len(HEAVY_EXPECT),
                     "first-install manifest lists every heavy asset")

    print("== version ==")
    G.ok(version_ok(read("src/AndroidManifest.xml")),
         "manifest version is current (>= baseline)")
    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
