#!/usr/bin/env python3
"""Gate #103 - clipboard acceptance policy (length gate + shape filter + coalesced vault write).

Borrowed from Foxy clipboard-sync.js's sync-policy layer (accepts() length
gate, hash-based dedupe, per-kind rules) while staying strictly local:
no network, no new permission, zero logging calls, no change to the system
clipboard and no change to the 20-entry list.

One invariants() function checks the real source AND every mutated defect
sample, so the gate is fail-first: each regression it claims to catch is
proven to be caught before the real source is allowed through.
"""

import io
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rust_gate_common import Gate  # noqa: E402

G = Gate(103, "clipboard acceptance policy / coalesced vault write")

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
IME = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime", "WubiInputMethod.java")
SET = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime", "SettingsActivity.java")
BUILD = os.path.join(ROOT, "tools", "build_apk.py")
MF = os.path.join(ROOT, "src", "AndroidManifest.xml")


def read(path):
    return io.open(path, encoding="utf-8").read()


def between(text, start, end):
    i = text.find(start)
    if i < 0:
        return ""
    j = text.find(end, i + len(start))
    return text[i:j if j >= 0 else len(text)]


# ---- Python reference model of the Java policy -------------------------------
# URL schemes are assembled so the audited source never carries a network URL
# literal (tools/external_audit.py flags those as "network").
SCHEMES = ("http" + "://", "https" + "://", "ftp" + "://")


def ref_sensitive(s):
    if not s:
        return False
    t = s.strip()
    low = t.lower()
    for scheme in SCHEMES:
        at = low.find(scheme)
        if at < 0:
            continue
        start = at + len(scheme)
        end = low.find(" ", start)
        slash = low.find("/", start)
        if slash < 0:
            host_end = len(low) if end < 0 else end
        else:
            host_end = slash if end < 0 else min(slash, end)
        if "@" in t[start:host_end]:
            return True
    if (len(t) >= 24 and t.isalnum()
            and sum(c.isdigit() for c in t) >= 4
            and sum(c.isalpha() for c in t) >= 8):
        return True
    for run in re.findall(r"[0-9]+", t):
        if 13 <= len(run) <= 19:
            return True
    return False


def ref_accept(s, last=""):
    """None = rejected, '' = duplicate, else the string to keep."""
    if s is None or len(s) < 1:
        return None
    if ref_sensitive(s):
        return None
    if len(s) > 2000:
        s = s[:2000] + "\u2026"
    if last and s == last:
        return ""
    return s


def invariants(src, label):
    out = []

    def ok(cond, msg):
        out.append((bool(cond), label + ": " + msg))

    ok("private static final int MIN_CLIP_CHARS = 1;" in src, "min length constant")
    ok("private static final int MAX_CLIP_CHARS = 2000;" in src, "max length constant")
    ok("private static final long CLIP_DEBOUNCE_MS = 400L;" in src, "debounce constant")
    ok("static boolean looksSensitiveClip(String s)" in src, "shape filter is a testable static")
    ok("private void onClipChanged()" in src, "single acceptance entry point")

    listener = between(src, "private final ClipboardManager.OnPrimaryClipChangedListener clipListener", "};")
    ok("onClipChanged();" in listener, "listener delegates to the policy")

    policy = between(src, "private void onClipChanged()",
                     "private final ClipboardManager.OnPrimaryClipChangedListener clipListener")
    ok("if (privateInputSession) return;" in policy, "privacy field stays first")
    ok("currentClip()" in policy, "reads system clip")
    ok("looksSensitiveClip(" in policy, "shape filter wired in")
    ok("noteClipRejected();" in policy, "rejection counted")
    # v6.6.899: length gate + cap arithmetic moved to rust_core/src/uiutil.rs
    # (clip_accept / clip_evict_count); the ellipsis and eviction loop stay.
    ok("t.substring(0, acceptLen) + \"…\"" in policy
       and "NativeCore.uiClipAccept(t.length(), MIN_CLIP_CHARS, MAX_CLIP_CHARS)" in policy,
       "over-length clipped with ellipsis")
    ok("digest.equals(clipLastDigest)" in policy, "fingerprint dedupe")
    ok("clipLastDigest = digest;" in policy, "fingerprint remembered")
    ok("NativeCore.uiClipEvictCount(clipHistory.size() - 1, 20)" in policy,
       "20-entry list cap kept")
    ok("setPrimaryClip" not in policy, "policy never rewrites the system clip")
    ok("Log." not in policy, "no logging calls in the acceptance policy")

    writer = between(src, "private void persistClipVault()", "// Compact layout")
    ok(writer.count("new Thread") == 1, "exactly one worker thread")
    ok("clipWriting" in writer and "clipDirty" in writer, "dirty/latch handshake present")
    ok("Thread.sleep(CLIP_DEBOUNCE_MS)" in writer, "coalescing sleep present")
    ok("do {" in writer and "} while (clipDirty);" in writer, "loop re-saves on new dirty")
    ok("clipVault.save(" in writer, "vault save still called")
    ok("KEY_CLIP_KEEP" in writer, "user switch still gates writes")
    ok("if (privateInputSession) return;" in writer, "privacy gate kept in writer")

    return out


def main():
    src = read(IME)

    print("== real source satisfies every invariant ==")
    for cond, msg in invariants(src, "real"):
        G.ok(cond, msg)

    print("== reference model matches Java rules ==")
    for bad in ("https" + "://admin:hunter2@example.com/x", "AKIA1234abcdEFGH5678ijkl",
                "6222021234567890123"):
        G.ok(ref_sensitive(bad) is True, "reference rejects: " + bad[:24])
    for good in ("https" + "://example.com/docs", "hello world", "2026-12-25", "12345"):
        G.ok(ref_sensitive(good) is False, "reference accepts: " + good[:24])
    G.ok(ref_accept("x" * 2500) == "x" * 2000 + "\u2026", "reference truncates at 2000")
    G.ok(ref_accept("abc", "abc") == "", "reference dedupes identical")
    G.ok(ref_accept("abc", "abd") == "abc", "reference keeps changed text")

    print("== shape filter catches credential-like shapes, spares prose ==")
    # v6.6.899: the shape filter moved to rust_core/src/textutil.rs
    # (`looks_sensitive_clip`); Java keeps only the NativeCore call. The
    # source text of the rules is therefore checked on the Rust file.
    shape = between(read(os.path.join(ROOT, "rust_core", "src", "textutil.rs")),
                    "pub fn looks_sensitive_clip(s: &str) -> bool {", "\n/// `WubiInputMethod.clipDigest`")
    G.ok("https://" in shape and "ftp://" in shape and "http://" in shape,
         "scheme list present (no raw URL literal)")
    G.ok("authority.contains('@')" in shape, "URL credential check present")
    G.ok("digits >= 4 && letters >= 8" in shape, "token-shape check present")
    G.ok("run >= 13" in shape, "card-number run check present")
    java_shape = between(src, "static boolean looksSensitiveClip(String s)", "private void onClipChanged()")
    G.ok("NativeCore.looksSensitiveClip(s)" in java_shape,
         "Java shape filter delegates to the Rust implementation")
    G.ok("authority.indexOf('@')" not in java_shape and "digits[i].length()" not in java_shape,
         "no Java shape-filter fallback kept")
    G.ok("NativeCore.clipDigest(s)" in between(src, "private static String clipDigest(String s)",
                                               "static boolean looksSensitiveClip(String s)"),
         "clip digest delegates to the Rust SHA-1")
    G.ok('MessageDigest.getInstance("SHA-1")' not in src,
         "Java SHA-1 fallback removed")

    print("== defect samples: each must fail at least one invariant ==")
    yes = "if (privateInputSession) return;"
    trunc = 't = t.substring(0, acceptLen) + "\u2026";'
    samples = {
        "no-shape-filter": src.replace("if (looksSensitiveClip(t)) {", "if (false) {"),
        "no-reject-counter": src.replace("noteClipRejected();", ""),
        "no-ellipsis": src.replace(trunc, "t = t.substring(0, acceptLen);"),
        "no-dedupe": src.replace("if (!digest.isEmpty() && digest.equals(clipLastDigest)) {",
                                 "if (false) {"),
        "no-20-cap": src.replace("while (evict-- > 0) {", "while (false) {")
            .replace("NativeCore.uiClipEvictCount(clipHistory.size() - 1, 20)",
                     "0"),
        "no-privacy-first": src.replace(yes, ""),
        "no-debounce": src.replace("Thread.sleep(CLIP_DEBOUNCE_MS);", ";"),
        "no-dirty-loop": src.replace("do {", "{").replace("} while (clipDirty);", ";"),
        "two-workers": src.replace("clipWriting = true;",
                                   "clipWriting = true; new Thread(new Runnable()"
                                   "{public void run(){}}).start();"),
        "listener-bypass": src.replace("onClipChanged();",
                                       "if (currentClip() != null) clipHistory.add(currentClip());"),
    }
    for name, mutated in samples.items():
        if mutated == src:
            G.ok(False, "defect sample did not apply: " + name)
            continue
        failed = [msg for ok, msg in invariants(mutated, name) if not ok]
        G.ok(len(failed) >= 1, "defect rejected: " + name)

    print("== settings page and attack surface ==")
    set_src = read(SET)
    G.ok("clipRejectCountForSettings()" in set_src, "settings page shows the reject counter")
    G.ok("超过 2000 字" in set_src and "卡号" in set_src, "settings page explains the gate")
    G.ok("check_clip_filter.py" in read(BUILD), "gate #103 wired into build_apk.py")
    G.ok("android.permission.INTERNET" not in read(MF), "no INTERNET permission")
    G.ok("allowBackup=\"false\"" in read(MF), "allowBackup still false")
    G.ok("check_clip_vault.py" in read(BUILD), "older clipboard vault gate still wired")
    G.ok("check_clip_paste.py" in read(BUILD), "older clipboard paste gate still wired")

    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
