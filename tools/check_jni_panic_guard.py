#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v4.0.73 build gate: JNI panic firewall (three-layer defence).

Why this exists
---------------
Since Rust 1.81 a panic that escapes an `extern "system"` frame aborts the
process. On Android that is a native crash (SIGABRT tombstone): no Java
`try`/`catch` can see it, and killing an IME takes the host app with it.

The documented fix (Rust + NDK on Android part 8; fcitx5-android crash
isolation) is three layers:

  1. `panic = "unwind"` in `[profile.release]`. With `panic = "abort"` every
     `catch_unwind` is dead code because the panic aborts in place.
  2. a panic hook that writes the message to logcat: Android discards
     stderr, so a tombstone has a stack but no "why".
  3. `catch_unwind` at every JNI entry, wrapping ONLY the pure-Rust façade
     call. JNI marshalling stays outside and keeps reporting through Result.

The Java side already turns "call failed" (null / false / empty) into a
SQLite / nativeBase fallback, so a contained panic costs one keystroke's
fast path -- never the process.

This gate fails the build if any layer regresses, or if a future edit
re-introduces `panic = "abort"` (which would silently disable the firewall).
"""
import os
import re
import sys

try:
    sys.stdout.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CARGO = os.path.join(ROOT, "rust_core", "Cargo.toml")
LIB = os.path.join(ROOT, "rust_core", "src", "lib.rs")
NATIVECORE = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime",
                          "NativeCore.java")


def read(path):
    return open(path, encoding="utf-8").read() if os.path.isfile(path) else ""


def section(text, name):
    m = re.search(r"\[%s\](.*?)(?=\n\[|\Z)" % re.escape(name), text, re.S)
    return m.group(1) if m else ""


def bridge_body(src):
    m = re.search(r'mod bridge \{(.*?)\n\}', src, re.S)
    return m.group(1) if m else ""


def guarded_args(src):
    """Return the raw argument text of every `guarded(...)` CALL."""
    out = []
    for m in re.finditer(r"guarded\s*\(", src):
        i = m.end()
        start = i
        depth = 1
        while i < len(src) and depth:
            c = src[i]
            if c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
            i += 1
        out.append(src[start:i - 1])
    return out


def main():
    fails = []

    def ok(cond, msg):
        print(("  PASS  " if cond else "  FAIL  ") + msg)
        if not cond:
            fails.append(msg)

    cargo = read(CARGO)
    lib = read(LIB)
    nc = read(NATIVECORE)
    br = bridge_body(lib)
    rel = section(cargo, "profile.release")

    print("== layer 1: release profile must unwind ==")
    ok(bool(rel), "[profile.release] found")
    ok(re.search(r'^\s*panic\s*=\s*"unwind"\s*$', rel, re.M) is not None,
       'release profile sets panic = "unwind"')
    ok(re.search(r'^\s*panic\s*=\s*"abort"\s*$', rel, re.M) is None,
       'release profile does NOT set panic = "abort" (would kill catch_unwind)')

    print("== layer 2: panic hook -> logcat ==")
    ok("mod jni_panic" in lib, "jni_panic module present")
    ok('#[link(name = "log")]' in lib, "liblog linked for __android_log_write")
    ok("__android_log_write" in lib, "logcat writer declared")
    ok("std::panic::set_hook" in lib, "panic hook installed")
    ok("take_hook()" in lib, "hook chains the previous handler (cargo test keeps its output)")
    ok("INSTALL.call_once" in lib or "call_once" in lib, "hook installation is idempotent")
    ok("info.to_string()" in lib, "hook logs the panic message, not just a fixed string")

    print("== layer 3: catch_unwind firewall at JNI entries ==")
    ok("fn guarded<" in br, "guarded() helper lives in the JNI bridge")
    ok("std::panic::catch_unwind" in br, "bridge uses catch_unwind")
    ok("AssertUnwindSafe" in br, "bridge wraps the closure in AssertUnwindSafe")
    ok("crate::jni_panic::install();" in br, "guarded() installs the hook on first use")

    calls = guarded_args(br)
    ok(len(calls) >= 8, "%d guarded() call sites (expected 8: 7 exports, "
                        "nativeCandidates has 2)" % len(calls))

    print("== firewall wraps pure Rust only (JNI stays outside) ==")
    jni_tokens = ["env.", "get_string", "byte_array_from_slice", "new_string",
                  "new_object_array", "find_class", "set_object_array_element",
                  "exception_clear"]
    for c in calls:
        one = " ".join(c.split())
        label = (one[:64] + "...") if len(one) > 64 else one
        ok(one.startswith("|| crate::facade::"),
           "guarded arg starts with a façade closure: " + label)
        leaked = [t for t in jni_tokens if t in c]
        ok(not leaked,
           "no JNI call inside firewall (%s) :: %s"
           % (",".join(leaked) if leaked else "none", label))

    for fn in ["open_index", "open_prefix", "base", "disable_state",
               "set_user_state", "candidates_ready", "candidates", "exact"]:
        ok(("crate::facade::%s(" % fn) in br,
           "façade op %s still called from the bridge" % fn)

    print("== fallbacks match the Java-side degradation contract ==")
    joined = " ".join(" ".join(c.split()) for c in calls)
    for fb, label in [("false", "bool ops -> JNI_FALSE"),
                      ("None", "option ops -> null"),
                      ("Vec::new()", "exact -> empty array"),
                      ("()", "void op")]:
        ok(fb in joined, "fallback '%s' used (%s)" % (fb, label))

    print("== Java side really degrades instead of throwing ==")
    ok(nc.count("catch (Throwable") >= 5,
       "NativeCore catches Throwable at %d call sites" % nc.count("catch (Throwable"))
    ok("if (raw == null) return null;" in nc,
       "nativeCandidates null -> caller falls back")
    ok("return nativeBase(code);" in nc,
       "nativeBase fallback retained")

    print("\n%d checks failed" % len(fails))
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
