#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.105 build gate #26: fold-safe split-keyboard detection.

Locks the contract that fixes the folded-screen bottom-row overflow:
  * auto split mode trusts the LIVE display size (fillLiveSize) in addition
    to the (possibly stale after a fold) Configuration -- only split when
    both agree it is wide, so a folded cover screen never keeps the two-half
    layout that pushed space/enter off the edge;
  * manual modes (always-split / never-split) stay untouched;
  * splitGapPx() is computed from the live width too, so the middle gap can
    never be sized from a stale unfolded width;
  * no new dependency / preference / permission; help text + manifest sync.
"""
from version_contract import version_ok
import os
import sys

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime")
WI = os.path.join(JAVA, "WubiInputMethod.java")
SA = os.path.join(JAVA, "SettingsActivity.java")
MF = os.path.join(ROOT, "src", "AndroidManifest.xml")
BUILD = os.path.join(ROOT, "tools", "build_apk.py")


def read(path):
    try:
        return open(path, encoding="utf-8").read()
    except Exception:
        return ""


def between(text, start, end):
    i = text.find(start)
    if i < 0:
        return ""
    j = text.find(end, i + len(start))
    return text[i:j if j > 0 else len(text)]


def main():
    fails = []
    total = [0]

    def ok(cond, msg):
        total[0] += 1
        print(("  PASS  " if cond else "  FAIL  ") + msg)
        if not cond:
            fails.append(msg)

    wi, sa, mf, build = (read(p) for p in (WI, SA, MF, BUILD))
    cs = between(wi, "private boolean computeSplit()", "private int splitGapPx()")
    gap = between(wi, "private int splitGapPx()", "/**")

    uu = read(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                           "rust_core", "src", "uiutil.rs"))

    print("== manual modes untouched ==")
    ok("if mode == 1 {" in uu and "return true;" in uu,
       "always-split forces true")
    ok("if mode == 2 {" in uu and "return false;" in uu,
       "never-split forces false")
    ok("int mode = sp.getInt(SettingsActivity.KEY_SPLIT_MODE, 0);" in cs,
       "reads existing split-mode preference")
    ok("return NativeCore.uiComputeSplit(mode, c.screenWidthDp, c.smallestScreenWidthDp,"
       in cs, "computeSplit delegates to Rust")

    print("== live-display guard ==")
    ok("let by_config = screen_width_dp >= 600 || smallest_screen_width_dp >= 600;" in uu,
       "Configuration verdict retained")
    ok("fillLiveSize();" in cs, "queries live display size")
    ok("int liveWdp = liveSize[0] > 0 ? pxToDp(liveSize[0]) : 0;" in cs,
       "converts live width to dp")
    ok("by_config && (live_width_dp <= 0 || live_width_dp >= 600)" in uu,
       "split only when config AND live agree wide; live-unavailable falls back")

    print("== gap from live width ==")
    ok("fillLiveSize();" in gap, "gap reads live display size")
    ok("int w = liveSize[0] > 0 ? liveSize[0]" in gap,
       "gap prefers live widthPixels")
    ok("getResources().getDisplayMetrics().widthPixels" in gap,
       "gap falls back to resources only when live unavailable")
    ok("return NativeCore.uiSplitGapPx(splitMode, w, dp(70), dp(240));" in gap,
       "gap ratio / bounds delegated")
    ok("let v = (live_width_px as f32 * 0.20) as i32;" in uu,
       "gap ratio / bounds unchanged in Rust")

    print("== rebuild on fold still wired ==")
    ok("splitMode = computeSplit();" in wi, "split recomputed on config / window events")
    ok("buildPage(); buildBottom(); buildNumberRow();" in wi,
       "fold rebuilds all three keyboard rows together")

    print("== scope: no new surface ==")
    ok("KEY_SPLIT_MODE" in sa, "reuses existing setting; no new preference key")
    for bad in ("android.permission", "INTERNET", "setPrimaryClip"):
        ok(bad not in cs and bad not in gap, "no new surface: " + bad)

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_fold_split.py" in build, "gate #26 wired into build_apk.py")

    print("\nPASS: fold-split gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
