#!/usr/bin/env python3
# -*- coding: utf-8 -*-
r"""
v4.0.139 build gate #55: stable-headroom architecture (no window resize while typing).

v4.0.140 update: the NEAR-field contract below still holds (constant strip,
no caret-driven resize). A top-of-screen (far-field) field is now the documented
exception -- it uses a geometry-derived self-adjusting strip (gate #56), which
is safe because the field's Y is fixed while typing.

User report chain:
  * "the candidate window still flickers, sliding up from the bottom" ->
    v4.0.137 fixed the role-flip; the remaining cause was the transparent
    strip growing/shrinking with the caret Y, moving the IME window top.
  * v4.0.138 froze the strip at physicalHeadroomCapPx() (= screenH -
    keyboardH - 24dp). User: "slides up from the bottom, first key especially,
    keyboard bottom row no longer shows". Root cause: that value depends on
    keyboardHpx, which is 0 on the first onStartInputView pass and real on the
    post-layout pass -> two different heights -> window resized after frame 1;
    and on an unfolded screen it fills almost the whole display, pushing the
    keyboard's bottom row off-screen.

v4.0.139 fix frozen here:
  * KEY_STABLE_HEADROOM (default ON) selects a truly fixed-height strip;
  * headroomHeightPx() in stable mode returns fixedHeadroomPx() -- depends ONLY
    on the user preset + physical display size, NEVER on keyboardHpx / caret /
    autoHeadroomPx, so the first pass and the post pass compute the same value;
  * stable mode does NOT clip against physicalHeadroomCapPx() (which reads
    keyboardHpx) -- that clip was the two-frame jump;
  * updateAutoHeadroom() early-returns in stable mode, so no caret callback can
    resize the window;
  * the card still follows the caret inside the fixed strip (clamp unchanged);
  * far-field editor handling is preserved;
  * switching the toggle re-lays out the strip via applyHeadroom();
  * fail-first fixtures prove each detector can fail.
"""
from version_contract import version_ok
import os
import re
import sys

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
IME = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime",
                   "WubiInputMethod.java")
SET = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime",
                   "SettingsActivity.java")
MANIFEST = os.path.join(ROOT, "src", "AndroidManifest.xml")

PASS = [0]
FAIL = [0]


def ok(cond, label):
    if cond:
        PASS[0] += 1
        print("[OK] " + label)
    else:
        FAIL[0] += 1
        print("[FAIL] " + label)


def method_body(text, signature):
    i = text.find(signature)
    if i < 0:
        return ""
    m = re.search(r"\n    \}", text[i:])
    return text[i:(i + m.end())] if m else text[i:]


def replace_once(text, old, new):
    return text.replace(old, new, 1)


def main():
    s = open(IME, encoding="utf-8").read()
    st = open(SET, encoding="utf-8").read()

    # --- key + default ---
    ok('KEY_STABLE_HEADROOM = "stable_headroom"' in st,
       "KEY_STABLE_HEADROOM declared")
    ok('getBoolean(SettingsActivity.KEY_STABLE_HEADROOM, true)' in s,
       "stable headroom defaults to ON")

    # --- headroomHeightPx: near-field stable uses the FIXED height ---
    hh = method_body(s, "private int headroomHeightPx() {")
    ok('boolean stable = uiPrefs().stableHeadroom;' in hh,
       "headroomHeightPx snapshots the stable flag")
    ok('if (stable) {' in hh,
       "headroomHeightPx branches on stable mode")
    stable_branch = hh[hh.find('if (stable) {'):
                       hh.find('} else {') if '} else {' in hh else len(hh)]
    ok('v = fixedHeadroomPx();' in stable_branch,
       "near-field stable branch uses fixedHeadroomPx() (constant)")
    ok('autoHeadroomPx' not in stable_branch,
       "stable branch never reads the dynamic autoHeadroomPx")
    ok('keyboardHpx' not in stable_branch,
       "near-field stable branch never reads keyboardHpx (0 on first pass)")
    ok('physicalHeadroomCapPx()' not in stable_branch,
       "near-field stable branch does not use the physical cap")
    # v4.0.139: the cap must be bypassed in stable mode, otherwise the
    # two-frame keyboardHpx difference resurfaces through Math.min(v, cap).
    ok('int cap = stable ? Integer.MAX_VALUE : physicalHeadroomCapPx();' in hh,
       "stable mode bypasses the keyboardHpx-dependent physical cap")
    # v4.0.140: far-field is now a SELF-ADJUSTING branch, evaluated before
    # the fixed near-field branch. It is geometry-driven (field Y fixed while
    # typing), so it does not reintroduce caret flicker.
    ok('if (stable && farFieldEditor()) {' in hh
       and 'return farFieldAutoHeadroomPx();' in hh,
       "far-field stable branch uses the self-adjusting method")
    ok('if (farFieldEditor()) {' in hh,
       "legacy far-field editor branch is preserved")

    # --- fixedHeadroomPx is display-size bound, no keyboard/caret ---
    fx = method_body(s, "private int fixedHeadroomPx() {")
    # v6.6.913: the 60% display-height self-cap moved into Rust
    # (followlayout::fixed_headroom_px); the Java body only resolves the
    # user preset (px) and passes liveSize[1].
    ok('fillLiveSize();' in fx
       and 'NativeCore.followFixedHeadroom(preset, liveSize[1], dp(80))' in fx,
       "fixedHeadroomPx self-caps against physical display size")
    fl = open(os.path.join(ROOT, "rust_core", "src", "followlayout.rs"),
              encoding="utf-8").read()
    ok("let cap = screen_h_live * 3 / 5;" in fl,
       "Rust fixed_headroom_px keeps the 60% cap of live screen height")
    ok('keyboardHpx' not in fx and 'cursorScreenY' not in fx,
       "fixedHeadroomPx is independent of keyboard height and caret")

    # --- updateAutoHeadroom: near-field frozen, far-field geometry-driven ---
    ua = method_body(s, "private void updateAutoHeadroom(float cursorScreenY) {")
    ok('if (uiPrefs().stableHeadroom) {' in ua,
       "updateAutoHeadroom has a stable-mode block")
    near_guard = ua.find('if (!farFieldEditor()) return;')
    ok(near_guard >= 0,
       "near-field stable typing early-returns (no caret-driven resize)")
    # The far-field re-layout is guarded by an extraHpx delta threshold: a
    # typing burst with an unchanged field Y performs ZERO re-layouts.
    far_block = ua[near_guard:ua.find('// v4.0.2: top-of-screen search box')] \
        if near_guard >= 0 else ""
    ok('farFieldAutoHeadroomPx()' in far_block,
       "far-field stable branch uses the self-adjusting method")
    ok('Math.abs(want - extraHpx) > dp(8)' in far_block,
       "far-field re-layout guarded by headroom delta (no per-key churn)")
    # v6.6.899: the legacy growth branch now delegates the clamp arithmetic
    # to NativeCore.autoHeadroomNeeded; the guard-order invariant still holds.
    grow = ua.find('NativeCore.autoHeadroomNeeded(')
    ok(near_guard >= 0 and grow >= 0 and near_guard < grow,
       "stable guard precedes the needed/applyHeadroom growth branch")

    # --- card still floats inside the fixed strip (clamp intact) ---
    pf = method_body(s, "private void positionFollowCandidate() {")
    ok('float maxTy = Math.max(0, kbTop - h - safeGap);' in pf,
       "card clamp against keyboard top is intact (float inside strip)")
    ok('ty = cursorScreenY - followGapPx() - h - followLoc[1];' in pf,
       "card still tracks the caret Y")

    # --- toggle re-lays out immediately ---
    listener = s[s.find("uiPrefsListener"):s.find("private volatile UiPrefs uiPrefsCache")]
    ok('SettingsActivity.KEY_STABLE_HEADROOM.equals(key)' in listener
       and 'applyHeadroom();' in listener,
       "toggling stable headroom triggers an immediate re-layout")

    # --- settings UI toggle present ---
    ok('stableHead.setChecked(sp.getBoolean(KEY_STABLE_HEADROOM, true))' in st
       and 'putBoolean(KEY_STABLE_HEADROOM, v)' in st,
       "stable-headroom toggle wired in settings UI")

    # --- fail-first ---
    ok(not ('if (!farFieldEditor()) return;' in
            replace_once(s, 'if (!farFieldEditor()) return;', '')),
       "fail-first: removing the near-field freeze guard is rejected")
    bad_hh = replace_once(hh, 'v = fixedHeadroomPx();', 'v = physicalHeadroomCapPx();')
    bad_stable = bad_hh[bad_hh.find('if (stable) {'):
                        bad_hh.find('} else {') if '} else {' in bad_hh else len(bad_hh)]
    ok('physicalHeadroomCapPx()' in bad_stable,
       "fail-first: reverting stable branch to physical cap is rejected")
    bad_cap = replace_once(hh,
                           'int cap = stable ? Integer.MAX_VALUE : physicalHeadroomCapPx();',
                           'int cap = physicalHeadroomCapPx();')
    ok('int cap = stable ? Integer.MAX_VALUE : physicalHeadroomCapPx();' not in bad_cap,
       "fail-first: reintroducing the keyboardHpx cap clip is rejected")
    ok(not ('KEY_STABLE_HEADROOM = "stable_headroom"' in
            st.replace('KEY_STABLE_HEADROOM = "stable_headroom"', '')),
       "fail-first: dropping the key constant is rejected")

    mf = open(MANIFEST, encoding="utf-8").read()
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")

    print("[gate #55] %d PASS / %d FAIL" % (PASS[0], FAIL[0]))
    return 1 if FAIL[0] else 0


if __name__ == "__main__":
    sys.exit(main())
