#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.113 build gate #36: private-input policy (no learning / no user-data writes).

Migrated from Trime PR #2170 ideas, implemented on the project's own route:
EditorInfo detection + session-only in-memory guards. No network, no new
permission, no preference key, no SQLite schema change.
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
    helper = between(wi, "/** v4.0.113: detect fields that opted out",
                     "@Override\n    public void onStartInput")
    start = between(wi, "public void onStartInput(EditorInfo info, boolean restarting)",
                    "public void onStartInputView")
    view = between(wi, "public void onStartInputView(EditorInfo info, boolean restarting)",
                   "private void refreshUi")
    clip = between(wi, "private final ClipboardManager.OnPrimaryClipChangedListener",
                   "private static final int DEFAULT_KB_HEIGHT_DP")
    commit = between(wi, "private void commitCandidate(int idx)",
                     "private void panelCommitCandidate")
    menu = between(wi, "private void showCandidateMenu(final int index)",
                   "private void showAddWordPanel()")
    addword = between(wi, 'body.addView(panelButton("确定加入词库"',
                      'if (prefill == null && !candidates.isEmpty())')
    board = between(wi, "private void showClipboardPanel()",
                    "private void showPanel(String title, LinearLayout body)")

    print("== EditorInfo private-field detection ==")
    ok("private static boolean isPrivateEditor(EditorInfo info)" in helper,
       "helper reads EditorInfo")
    # v6.6.899: the bit test moved to rust_core/src/uiutil.rs (is_private_editor).
    ok("NativeCore.uiIsPrivateEditor(info != null," in helper,
       "Java delegates the bit test to Rust")
    uu = read(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                           "rust_core", "src", "uiutil.rs"))
    for flag in ("IME_FLAG_NO_PERSONALIZED_LEARNING",
                 "TYPE_TEXT_VARIATION_PASSWORD",
                 "TYPE_TEXT_VARIATION_VISIBLE_PASSWORD",
                 "TYPE_TEXT_VARIATION_WEB_PASSWORD",
                 "TYPE_NUMBER_VARIATION_PASSWORD"):
        ok(flag in uu, "detects " + flag)
    ok("updatePrivateInput(info);" in start and "updatePrivateInput(info);" in view,
       "both input callbacks enter/leave private mode")

    print("== session-only state and visible badge ==")
    ok("private boolean privateInputSession = false;" in wi,
       "private state is an in-memory boolean")
    ok("clipHistory.clear();" in helper and "pinnedClips.clear();" in helper
       and "liquidRecentSymbols.clear();" in helper,
       "entering a private field clears session traces")
    ok("private TextView privacyBadge;" in wi
       and 'privacyBadge.setText("隐私");' in wi,
       "visible private badge exists")
    ok("privacyBadge.setVisibility(now ? View.VISIBLE : View.GONE);" in helper,
       "badge follows the current field")
    ok("toast(\"隐私输入：不学习、不记录剪贴板、不写入词库\");" in helper,
       "user is told the policy once on entry")

    print("== every write path is guarded ==")
    ok("if (privateInputSession) return;" in clip,
       "clipboard history listener skips private fields")
    ok("if (privateInputSession) return;   // v4.0.113: private field, no learning" in commit,
       "candidate commit skips auto-learn")
    ok(menu.count("if (privateWriteBlocked()) return;") >= 7,
       "candidate delete / reorder / char-flag writes are guarded")
    ok("if (privateWriteBlocked()) return;" in addword,
       "manual add-word is guarded")
    ok("隐私输入：本次不读取 / 记录剪贴板内容" in board,
       "clipboard panel hides content in private fields")
    ok("private boolean privateWriteBlocked()" in wi
       and 'toast("隐私输入：本次不写入词库");' in wi,
       "shared guard gives explicit feedback")

    print("== no new surface ==")
    for bad in ("android.permission", "INTERNET", "KEY_PRIVATE"):
        ok(bad not in helper and bad not in menu and bad not in board,
           "no new surface: " + bad)
    ok("SQLiteDatabase" not in helper,
       "no schema / database change in the new helper")

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_private_input.py" in build, "gate #36 wired into build_apk.py")

    print("\nPASS: private-input gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
