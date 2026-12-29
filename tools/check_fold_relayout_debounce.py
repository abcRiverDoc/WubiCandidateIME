#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.118 build gate #40: fold/unfold config bursts must not rebuild the
keyboard once per callback. v4.0.119 adds the lifecycle guard: the trailing
Runnable holds the service and MUST be cancelled in onDestroy().

Real foldables emit several onConfigurationChanged() callbacks while the hinge
settles. v4.0.117 ran the full rebuild body (three rows + two refreshUi passes)
on every one. v4.0.118 keeps the first pass immediate and collapses the rest
into ONE trailing pass on the main looper. The rebuild body, live-metric reads
and all字号公式 are unchanged; no new preference / permission / network.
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


def burst(times, window):
    """Mirror of onConfigurationChanged's leading + trailing decision."""
    last = -1
    immediate = 0
    deferred = 0
    for t in times:
        if last < 0 or t - last >= window:
            immediate += 1
            last = t
        else:
            deferred += 1
    return immediate, deferred


def main():
    fails = []
    total = [0]

    def ok(cond, msg):
        total[0] += 1
        print(("  PASS  " if cond else "  FAIL  ") + msg)
        if not cond:
            fails.append(msg)

    wi, sa, mf, build = (read(p) for p in (WI, SA, MF, BUILD))
    on_cfg = between(wi, "public void onConfigurationChanged(Configuration newConfig) {",
                     "private void applySavedGeometry()")
    apply_body = between(wi, "private void applyFoldRelayout() {",
                         "private void applySavedGeometry()")
    compute_split = between(wi, "private boolean computeSplit() {",
                            "private int splitGapPx()")
    fill_live = between(wi, "private void fillLiveSize() {",
                        "private void measureFollowGeometry()")
    glyph = between(wi, "private float glyphTextSize()",
                    "/** v4.0.110: live display width")
    keymethod = between(wi, "private Button key(String label, float weight, float position,",
                        "b.setOnClickListener(new View.OnClickListener()")

    print("== leading + trailing debounce ==")
    ok("private static final long FOLD_RELAYOUT_DEBOUNCE_MS = 140L;" in wi,
       "short fixed debounce window is 140ms")
    ok("private long lastFoldRelayoutMs = 0L;" in wi
       and "private boolean foldRelayoutPending = false;" in wi,
       "last-apply timestamp + pending flag exist")
    ok("new android.os.Handler(android.os.Looper.getMainLooper())" in wi,
       "trailing pass runs on the main looper without a new import")
    ok("private final Runnable foldRelayoutRunnable = new Runnable()" in wi
       and "foldRelayoutPending = false;" in on_cfg,
       "trailing runnable clears its pending flag")
    ok("super.onConfigurationChanged(newConfig);" in on_cfg,
       "Android config dispatch still forwarded")
    ok("lastFoldRelayoutMs == 0L" in on_cfg
       and "now - lastFoldRelayoutMs >= FOLD_RELAYOUT_DEBOUNCE_MS" in on_cfg,
       "first callback applies immediately")
    ok("cancelPendingFoldRelayout();" in on_cfg
       and "foldRelayoutHandler.removeCallbacks(foldRelayoutRunnable);" in wi,
       "stale trailing pass is cancelled before an immediate pass")
    ok("postDelayed(foldRelayoutRunnable, Math.max(1L, wait))" in on_cfg
       and "long wait = FOLD_RELAYOUT_DEBOUNCE_MS - (now - lastFoldRelayoutMs);" in on_cfg,
       "later callbacks collapse into one remaining-window trailing pass")
    ok(on_cfg.count("applyFoldRelayout();") == 1
       and "postDelayed(foldRelayoutRunnable" in on_cfg,
       "only the leading branch calls the rebuild directly")
    ok("onConfigurationChanged" not in apply_body,
       "no recursive config dispatch from the rebuild body")

    print("== lifecycle guard ==")
    destroy = between(wi, "public void onDestroy() {", "public boolean onEvaluateFullscreenMode()")
    ok("cancelPendingFoldRelayout();" in destroy,
       "onDestroy cancels the pending trailing pass before engine.close()")
    ok(destroy.find("cancelPendingFoldRelayout();") < destroy.find("engine.close();"),
       "cancel happens before the engine is closed")
    ok("foldRelayoutHandler.removeCallbacks(foldRelayoutRunnable);" in wi
       and "foldRelayoutPending = false;" in wi,
       "cancel helper clears both the queue and the pending flag")

    print("== rebuild body unchanged ==")
    for needle, label in (
        ("lastFoldRelayoutMs = SystemClock.uptimeMillis();", "timestamp refreshed on each pass"),
        ("invalidateHotPath();", "hot-path cache invalidated"),
        ("cachedStatusBarH = -1;", "status-bar cache invalidated"),
        ("splitMode = computeSplit();", "split recomputed"),
        ("measureFollowGeometry();", "follow geometry re-measured"),
        ("autoHeadroomPx = 0;", "stale headroom dropped"),
        ("cursorValid = false;", "stale caret dropped"),
        ("clearStaleEditorBounds();", "stale editor rect dropped"),
        ("inputViewShown = true;", "shown flag restored"),
        ("requestFollowCursorUpdates();", "cursor monitor re-armed"),
        ("refreshUi();", "candidate UI refreshed"),
        ("rootFrame.post(new Runnable()", "post-layout second pass retained"),
    ):
        ok(needle in apply_body, label)
    ok("buildPage();" in apply_body and "buildBottom();" in apply_body
       and "buildNumberRow();" in apply_body,
       "all three rows rebuilt together")

    print("== final geometry is still live ==")
    ok("fillLiveSize();" in compute_split
       and "int liveWdp = liveSize[0] > 0 ? pxToDp(liveSize[0]) : 0;" in compute_split,
       "computeSplit still trusts live width")
    ok("disp.getMetrics(dm);" in fill_live
       and "getResources().getDisplayMetrics()" in fill_live,
       "display metrics first, resources only as fallback")
    ok("w = dm.widthPixels;" in fill_live and "h = dm.heightPixels;" in fill_live,
       "live width/height still copied into liveSize")

    print("== no字号/功能回归 ==")
    # v6.6.899: glyph math moved to rust_core/src/uiutil.rs.
    uu = read(os.path.join(ROOT, "rust_core", "src", "uiutil.rs"))
    # v6.6.919: the 19..72 / 19..54 pairs are now `s.clamp(low, high)`.
    ok("s = row_base * 4.0 * scale;" in uu
       and "s.clamp(19.0, 54.0)" in uu,
       "folded 4x and unfolded 54sp letter budgets unchanged")
    ok("boolean symbolPageGlyph = kbPage == KeyLayouts.PAGE_SYMBOLS" in keymethod
       and "&& !canvasMode && !symbolPageGlyph;" in keymethod,
       "static symbol-page freeze from v4.0.117 untouched")
    ok("boolean symbolPageGlyph" not in on_cfg and "symbolPageGlyph" not in apply_body,
       "debounce never touches symbol-page rendering")

    print("== burst simulation ==")
    times = [0, 8, 17, 35, 72, 139]
    immediate, deferred = burst(times, 140)
    ok(immediate == 1 and deferred == 5,
       "6 callbacks in 140ms -> 1 immediate + 5 deferred")
    ok(burst([0, 150, 300], 140)[0] == 3,
       "settled callbacks still apply immediately")
    ok(burst([0, 50, 130, 210], 140) == (2, 2),
       "burst spanning two windows -> one pass per window")

    print("== no new surface ==")
    for bad in ("android.permission", "INTERNET", "KEY_FOLD_DEBOUNCE"):
        ok(bad not in on_cfg and bad not in apply_body, "no new surface: " + bad)
    ok("FOLD_RELAYOUT_DEBOUNCE_MS" not in sa,
       "no new preference key for the debounce")

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_fold_relayout_debounce.py" in build, "gate #40 wired into build_apk.py")

    print("\nPASS: fold relayout debounce gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
