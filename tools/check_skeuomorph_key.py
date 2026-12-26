#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Gate #106 (v6.6.889): skeuomorphic (retro-industrial) keycap contract.

Borrowed from TypewriterIME's skeuomorphic keyboard (MIT, zero-network) — the
idea layer only, drawn in code (no image assets) so the 394MB APK does not
grow and every resolution keeps crisp:

  * KeySkin gains a skeuo keycap style (v6.6.890: DEFAULT ON per user):
      - v6.6.894 cold-metal face (0xFFCFD9E2 ice-silver -> 0xFF8FA3B5
        blue-steel, 0xFF64788C gunmetal for function keys) with a subtle
        3%-8% top->bottom gradient (1.10 .. 0.84);
      - an ice-silver sheen band on the top third (`sheen` layer) instead of a
        plain flat face;
      - a dark gunmetal bottom rim (0x18,0x24,0x30) drawn below the face;
      - pressed state SINKS (smaller elevation, faceFactor 0.88) rather than
        the old float-up.
  * WubiInputMethod presses sink in skeuo mode: scale 0.955 + translationY
    down (dp(2)) with an OvershootInterpolator on release; the flat skin's
    old float-up (scale 1.26 / -dp(10)) is kept untouched for non-skeuo.
  * Settings: KEY_SKEUO_SKIN switch (default true) + explanatory label;
    the settings-two-level snapshot counts are updated with a comment line.
"""
import io
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)
from rust_gate_common import Gate  # noqa: E402

G = Gate(106, "skeuomorph-keycaps")

KS = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime", "KeySkin.java")
SKINSNAP = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime", "SkinSnapshot.java")
IME = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime", "WubiInputMethod.java")
SET = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime", "SettingsActivity.java")
SNAP = os.path.join(ROOT, "tools", "check_settings_two_level.py")
BUILD = os.path.join(ROOT, "tools", "build_apk.py")


def read(p):
    return io.open(p, encoding="utf-8").read()


def between(t, a, b):
    i = t.find(a)
    if i < 0:
        return ""
    j = t.find(b, i + len(a))
    return t[i:j if j >= 0 else len(t)]


def invariants(ks, ime, set_src, snap, kr=""):
    out = []

    def ok(c, m):
        out.append((bool(c), m))

    ok("public static boolean skeuoEnabled(Context ctx)" in ks,
       "KeySkin.skeuoEnabled reads the switch")
    ok('getBoolean(SettingsActivity.KEY_SKEUO_SKIN, true)' in snap,
       "skeuo default is ON (user request: 直接设置成启用)")
    ok("KEY_SKEUO_SKIN" in snap and "return SkinSnapshot.get().skeuo;" in ks,
       "SkinSnapshot reads KEY_SKEUO_SKIN; KeySkin reads the immutable snapshot")
    if not kr:
        kr = open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                               "rust_core", "src", "keyskin.rs"), encoding="utf-8").read()
    ok("public static Drawable skeuoKey(Context ctx" in ks, "skeuoKey API exists")
    ok("public static Drawable skeuoRoundKey(Context ctx" in ks,
       "skeuoRoundKey API exists")
    ok("private static final class RoundCap" in ks and "boolean skeuo" in ks,
       "RoundCap carries a skeuo flag")
    ok("density * 2.0f" in ks, "skeuo press sink uses a 2dp-scale shift")
    ok("float sink = pressedNow" in ks, "RoundCap sinks when pressed (skeuo)")
    # v6.6.899: the cold-metal faces moved to rust_core/src/keyskin.rs
    # (skeuo_base_color); Java calls NativeCore.keySkinSkeuoBase.
    ok("0xFFCF_D9E2" in kr and "0xFF8F_A3B5" in kr and "0xFF64_788C" in kr,
       "cold-metal ice-silver / blue-steel / gunmetal faces present (Rust)")
    ok("NativeCore.keySkinSkeuoBase(" in ks,
       "Java delegates skeuo base colour to Rust")
    ok("GradientDrawable sheen = new GradientDrawable(" in ks,
       "top sheen band present (a real GradientDrawable)")
    ok("0x18, 0x24, 0x30" in ks, "dark gunmetal bottom rim colour present")
    ok("skeuoStack(" in ks, "rectangular skeuo stack present")
    # WubiInputMethod
    ok("skeuoSkin" in ime and "KeySkin.skeuoEnabled(this)" in ime,
       "IME caches the skeuo switch")
    ok("KeySkin.skeuoRoundKey(this, skinLevel, cs, pos)" in ime,
       "letter keys use skeuoRoundKey in skeuo mode")
    ok("scaleX(0.955f)" in ime and "translationY(dp(2))" in ime,
       "skeuo press sinks (0.955 scale + +2dp)")
    ok("OvershootInterpolator(1.6f)" in ime, "skeuo release overshoot present")
    ok("scaleX(1.26f)" in ime and "translationY(-dp(10))" in ime,
       "flat-skin float-up press untouched")
    # settings
    ok('KEY_SKEUO_SKIN = "skeuo_skin"' in set_src, "KEY_SKEUO_SKIN declared")
    ok("拟物键帽" in set_src, "settings switch label mentions 拟物键帽")
    ok("sp.getBoolean(KEY_SKEUO_SKIN, true)" in set_src,
       "settings switch default is ON")
    return out


def main():
    ks, ime, set_src, snap = read(KS), read(IME), read(SET), read(SKINSNAP)
    snap2 = read(SNAP)

    print("== real source satisfies every skeuo invariant ==")
    for c, m in invariants(ks, ime, set_src, snap):
        G.ok(c, m)

    print("== settings snapshot updated honestly ==")
    G.ok('== 39' in snap2 and 'getBoolean count (39' in snap2,
         "settings-two-level getBoolean baseline bumped with a comment")
    G.ok('keys == 84' in snap2, "settings-two-level KEY_* baseline bumped")

    print("== fail-first defect samples ==")
    kr = open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                           "rust_core", "src", "keyskin.rs"), encoding="utf-8").read()
    samples = {
        "no-sink-offset": ks.replace("float sink = pressedNow ? density * 2.0f : 0f;",
                                     "float sink = 0f;"),
        "no-sheen": ks.replace("GradientDrawable sheen = new GradientDrawable(", "// sheen"),
        # v6.6.899: ice-silver now lives in rust_core/src/keyskin.rs; mutate the
        # Rust source so the sample still proves the metal-face invariant bites.
        "no-metal-face": kr.replace("0xFFCF_D9E2", "0xFFD9B0B0"),
        "ime-no-skeuo-round": ime.replace("KeySkin.skeuoRoundKey(this, skinLevel, cs, pos)",
                                          "KeySkin.roundKey(this, skinLevel, cs)"),
        "ime-no-sink": ime.replace("scaleX(0.955f).scaleY(0.955f)", "scaleX(1.26f).scaleY(1.26f)"),
    }
    for name, (perm, mut) in {
        "default-off": (3, snap.replace("getBoolean(SettingsActivity.KEY_SKEUO_SKIN, true)",
                                        "getBoolean(SettingsActivity.KEY_SKEUO_SKIN, false)")),
        "no-skeuo-switch-read": (3, snap.replace("KEY_SKEUO_SKIN", "KEY_SKIN_ENABLED")),
        "no-sink-offset": (0, samples["no-sink-offset"]),
        "no-sheen": (0, samples["no-sheen"]),
        "no-metal-face": (4, samples["no-metal-face"]),
        "ime-no-skeuo-round": (1, samples["ime-no-skeuo-round"]),
        "ime-no-sink": (1, samples["ime-no-sink"]),
    }.items():
        args = [ks, ime, set_src, snap, kr]
        if mut == args[perm]:
            G.ok(False, "defect sample did not apply: " + name)
            continue
        args[perm] = mut
        failed = [m for c, m in invariants(*args) if not c]
        G.ok(len(failed) >= 1, "defect rejected: " + name)

    print("== wiring + surface ==")
    G.ok("check_skeuomorph_key.py" in read(BUILD), "gate #106 wired into build_apk.py")
    G.ok("android.permission.INTERNET" not in read(os.path.join(ROOT, "src", "AndroidManifest.xml")),
         "no INTERNET permission")
    G.ok("Log." not in between(ks, "public static boolean skeuoEnabled",
                               "public static Drawable key"), "no logging in skeuo code")
    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
