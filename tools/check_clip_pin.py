#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.103 build gate #24: pinned clipboard entries (encrypted at rest since v4.0.668).

Locks the contract (Xime-style "clipboard pin", self-implemented):
  * pinnedClips is an in-memory list; since v4.0.668 it is also saved to an
    encrypted Keystore-backed vault (never plaintext / prefs / db);
  * pinned section is shown first and is exempt from the 20-entry rolling
    eviction (which only trims clipHistory);
  * each row = paste button + pin/unpin star; long-press the paste button
    still opens the add-word panel (old behaviour unchanged);
  * clicking a pinned item that is no longer the system clip falls back to
    commitText via pasteClipboardEntry() (no wrong paste / no clipboard write);
  * labels still truncated at 40 chars (no full-text TextView measurement);
  * help text + manifest version in sync.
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
    panel = between(wi, "private void showClipboardPanel()",
                    "// ------------------------------------------------------------------")
    addrow = between(wi, "private void addClipRow(", "private void showClipboardPanel()")

    print("== in-memory list, encrypted at rest ==")
    ok("private final List<String> pinnedClips = new ArrayList<String>();" in wi,
       "pinnedClips is an in-memory list")
    ok("pinnedClips" in wi and "SharedPreferences" not in addrow
       and "sp.edit()" not in addrow,
       "pin/unpin does not touch SharedPreferences")
    ok("KEY_CLIP_PIN" not in sa and "KEY_CLIP_PIN" not in wi
       and "clip_pin" not in sa and "clip_pin" not in wi,
       "no preference key named after pinned clips")
    ok("加密保存到本机" in panel, "panel states encrypted on-device persistence")

    print("== pinned section first, eviction-exempt ==")
    ok("if (!pinnedClips.isEmpty())" in panel
       and "for (String s : pinnedClips) addClipRow(body, s, true);" in panel,
       "pinned section rendered before the recent section")
    ok("pinnedClips" in panel and "clipHistory" in panel
       and "pinnedClips.contains(s)) continue;" in panel,
       "pinned entries de-duplicated from the recent section")
    # v6.6.899: the 20-entry arithmetic moved to rust_core/src/uiutil.rs
    # (clip_evict_count); Java keeps the eviction loop over clipHistory only.
    ok("NativeCore.uiClipEvictCount(clipHistory.size() - 1, 20)" in wi
       and "pinnedClips.remove" not in between(wi, "clipHistory.remove(t)",
                                                "clipHistory.remove(clipHistory.size() - 1)"),
       "20-entry eviction still applies only to clipHistory")

    print("== row: paste + star, long-press add-word intact ==")
    ok("private void addClipRow(LinearLayout body, final String s, final boolean pinned)" in wi,
       "dedicated row helper")
    ok("rowButton((pinned ? \"★ \" : \"\") + label" in addrow,
       "paste button marks pinned entries with a star")
    ok("rowButton(pinned ? \"☆\" : \"★\"" in addrow,
       "star button toggles pin/unpin")
    ok("pinnedClips.remove(s)" in addrow and "pinnedClips.add(0, s)" in addrow,
       "unpin removes; pin inserts at top")
    ok("showClipboardPanel();   // reopen with the new order" in addrow,
       "panel refreshes after toggle")
    ok("paste.setOnLongClickListener" in addrow and "showAddWordPanel(s);" in addrow,
       "long-paste still opens add-word (old behaviour)")
    ok("pasteClipboardEntry(s);" in addrow and "commitText" not in addrow,
       "paste goes through the guarded helper")

    print("== unchanged boundaries ==")
    ok("label.length() > 40" in addrow,
       "labels still truncated at 40 chars")
    ok("clipHistory" in panel and "for (String s : clipHistory)" in panel,
       "history loop retained")
    ok("剪贴板置顶" in sa, "help text documents pinning")

    print("== version + gate wiring ==")
    ok(version_ok(mf),
       "manifest version is current (>= baseline)")
    ok("check_clip_pin.py" in build, "gate #24 wired into build_apk.py")

    print("\nPASS: clipboard pin gate %d/%d" % (total[0] - len(fails), total[0]))
    if fails:
        print("[FAIL] %d checks failed" % len(fails))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
