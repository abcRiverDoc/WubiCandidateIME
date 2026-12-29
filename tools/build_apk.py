#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build the IME APK without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner."""
import argparse, glob, hashlib, json, os, re, shutil, subprocess, sys, time, zipfile

try:
    sys.stdout.reconfigure(errors="replace")
    sys.stderr.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# v6.6.922 minimal packaging: armeabi-v7a and x86/x86_64 are dropped from the
# APK (arm64-v8a is the only shipped ABI). The build tree keeps all four ABIs
# so the export contract and host verifiers keep working, but they are no
# longer packaged.
PACKAGED_ABIS_SKIP = {"armeabi-v7a", "x86", "x86_64"}


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(8 << 20), b""):
            h.update(b)
    return h.hexdigest()


def log(msg):
    # Never echo keystore passwords into a build log.
    msg = re.sub(r"pass:[^\s\"]+", "pass:***", msg)
    print("[build] " + msg, flush=True)


def run(cmd, env=None):
    log("CMD: " + os.path.basename(str(cmd[0])) + " " + " ".join(str(x) for x in cmd[1:])[:350])
    kw = {}
    if os.name == "nt":
        # Keep java/aapt2 from flashing console windows when called from the
        # --noconsole EXE.
        kw["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    r = subprocess.run(cmd, env=env, capture_output=True, text=True,
                       encoding="utf-8", errors="replace", **kw)
    if r.stdout and r.stdout.strip():
        print(r.stdout.strip()[:4000], flush=True)
    if r.returncode != 0:
        print((r.stderr or "").strip()[:6000], flush=True)
        raise RuntimeError("step failed (%d): %s" % (r.returncode, os.path.basename(str(cmd[0]))))
    return r


class Tools(object):
    def __init__(self, root):
        tc = os.path.join(root, "toolchain")
        jdks = glob.glob(os.path.join(tc, "jdk17", "jdk-*"))
        if not jdks:
            raise RuntimeError("JDK not found under toolchain/jdk17")
        self.jdk = jdks[0]
        binj = os.path.join(self.jdk, "bin")
        self.java = os.path.join(binj, "java.exe")
        self.javac = os.path.join(binj, "javac.exe")
        self.keytool = os.path.join(binj, "keytool.exe")
        self.jar = os.path.join(binj, "jar.exe")
        # v66c / SDK37: pick the HIGHEST installed platform. A stale android-36
        # sitting next to android-37 must never silently compile against the
        # old API surface (glob order is not guaranteed to be version order).
        plat = sorted(glob.glob(os.path.join(tc, "platform", "*", "android.jar")))
        if not plat:
            raise RuntimeError("android.jar not found")
        self.android_jar = plat[-1]
        log("platform jar: " + os.path.basename(os.path.dirname(self.android_jar)))
        # v4.0.999 SDK 37: pick the HIGHEST installed build-tools too. The old
        # directory names are misleading (android-14 actually holds r34), so
        # sort by the numeric revision parsed from the directory name; keep a
        # fixed fallback order for the legacy r36 zipalign directory.
        def bt_key(p):
            m = re.search(r"android-(\d+)(?:[._-](\d+))?", os.path.basename(p))
            return (int(m.group(1)) if m else -1,
                    int(m.group(2)) if m and m.group(2) else 0)

        bt = [p for p in glob.glob(os.path.join(tc, "build-tools", "*"))
              if os.path.isfile(os.path.join(p, "aapt2.exe"))]
        if not bt:
            raise RuntimeError("build-tools not found")
        bt.sort(key=bt_key)
        self.bt = bt[-1]
        log("build-tools: " + os.path.basename(self.bt))
        self.aapt2 = os.path.join(self.bt, "aapt2.exe")
        # 16KB page alignment needs `-P 16`, available from build-tools 35
        # onward. Use the selected newest build-tools; fall back to the
        # standalone r36 zipalign only on a partially installed toolchain.
        self.zipalign = os.path.join(self.bt, "zipalign.exe")
        if not os.path.isfile(self.zipalign):
            self.zipalign = os.path.join(tc, "build-tools", "android-16k",
                                         "zipalign.exe")
        if not os.path.isfile(self.zipalign):
            raise RuntimeError("missing zipalign with 16KB support")
        self.d8jar = os.path.join(self.bt, "lib", "d8.jar")
        self.apksignerjar = os.path.join(self.bt, "lib", "apksigner.jar")
        for n, p in [("java", self.java), ("javac", self.javac), ("keytool", self.keytool),
                     ("jar", self.jar), ("aapt2", self.aapt2), ("zipalign", self.zipalign),
                     ("d8.jar", self.d8jar), ("apksigner.jar", self.apksignerjar)]:
            if not os.path.isfile(p):
                raise RuntimeError("missing tool %s -> %s" % (n, p))
        env = os.environ.copy()
        env["JAVA_HOME"] = self.jdk
        env["PATH"] = binj + os.pathsep + env.get("PATH", "")
        self.env = env


def build(root, out_apk, ai_mode="auto", heavy_mode="update"):
    # Project rule 2026-12-01 (permanent): BEFORE anything else, verify the
    # Rust toolchain is the newest stable and librime / MiniIME / rime.toy
    # upstreams have been assessed / migrated. A stale Rust or an unassessed
    # upstream blocks the build; offline machines warn and reuse the checklist
    # baseline.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_upstream_versions.py")])

    # MANDATORY pre-build security gate. Fail-closed: a single HIGH finding
    # stops the build before aapt2/javac ever run. This applies to EVERY new
    # build, from the command line and from the Windows EXE alike.
    import safety_check
    rep = safety_check.run(
        root, emit=log,
        apk=out_apk if os.path.isfile(out_apk) else None)
    if not rep["passed"]:
        raise RuntimeError(
            "安全检查未通过（%d 项阻断），已中止构建；请看上方 [HIGH] 各项"
            % len(rep["blocking"]))

    t = Tools(root)
    src = os.path.join(root, "src")
    # A fresh directory per build: no bulk-delete of the previous run (which
    # also keeps a failed build from destroying a known-good intermediate).
    # v4.0.999: the 1.7GB bundled-model APK makes base/aligned/signed copies
    # huge, so CYIME_WORK_DIR can point the temp dir at a roomier drive.
    work_base = os.environ.get("CYIME_WORK_DIR") or os.path.join(root, "build")
    work = os.path.join(work_base,
                        "work_" + time.strftime("%Y%m%d_%H%M%S"))
    os.makedirs(os.path.dirname(out_apk), exist_ok=True)
    gen = os.path.join(work, "gen")
    classes = os.path.join(work, "classes")
    dex = os.path.join(work, "dex")
    for d in (gen, classes, dex):
        os.makedirs(d)

    manifest = os.path.join(src, "AndroidManifest.xml")
    # Version MUST come from the manifest. Passing a hard-coded --version-code
    # here used to override every manifest bump, so Android kept seeing 1/1.0
    # and installers treated each rebuild as the SAME version (silently
    # skipping the update on the device).
    with open(manifest, "r", encoding="utf-8") as f:
        manifest_text = f.read()
    m_code = re.search(r'android:versionCode="(\d+)"', manifest_text)
    m_name = re.search(r'android:versionName="([^"]+)"', manifest_text)
    version_code = m_code.group(1) if m_code else "1"
    version_name = m_name.group(1) if m_name else "1.0"
    log("version: %s / %s" % (version_code, version_name))
    asset_dir = os.path.join(root, "assets")
    db = os.path.join(asset_dir, "wubi98.db")
    if not os.path.isfile(manifest):
        raise RuntimeError("missing AndroidManifest.xml")
    if not os.path.isfile(db) or os.path.getsize(db) < 1048576:
        raise RuntimeError("missing assets/wubi98.db (run tools/make_dict.py first)")
    if not os.path.isdir(os.path.join(asset_dir, "rime")):
        raise RuntimeError("missing assets/rime (run tools/prepare_assets.py first)")

    # v6.6.916: heavy-asset tiering. Dictionaries / offline ASR model / Wubi
    # core tables only ship in the FIRST-INSTALL package. Later overwrite
    # builds omit every heavy asset whose sha256 is unchanged from the last
    # first-install package, so update APKs stay small; the device reuses its
    # staged copies. heavy_mode: "first" | "update".
    HEAVY_LOCK_PATH = os.path.join(root, "tools", "heavy_assets.json")
    HEAVY_LOCK = {}
    if os.path.isfile(HEAVY_LOCK_PATH):
        with open(HEAVY_LOCK_PATH, "r", encoding="utf-8") as hf:
            HEAVY_LOCK = {a["name"]: a for a in
                          json.load(hf).get("assets", [])}
    heavy_first = (heavy_mode == "first")
    # v6.6.918: the lock records the PREVIOUS release's heavy bytes, which is
    # exactly what the device is assumed to hold. An update package therefore
    # bundles every asset whose current sha differs from the lock. After the
    # release, `python tools/update_heavy_lock.py` advances the lock to the new
    # values (or use --first-install which keeps everything and does not read
    # the lock). `update_heavy_lock.py --check` is informational only.

    # Hard gate (project rule 2026-11-30): the shipped dictionary is read-only.
    # Any accidental change to wubi98.db / wubi_index.bin / wubi_prefix.bin
    # stops the build here instead of silently shipping wrong candidates.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_dict_integrity.py")], env=t.env)

    # v4.0.27: candidate ordering gate. The desktop project pins a 87,381-prefix
    # replay with a SHA-256 baseline; here we pin a representative set of codes
    # at the DB level so an accidental reshuffle fails the build instead of
    # silently changing what users see.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_candidate_golden.py"),
         "--root", root], env=t.env)

    # v4.0.55: caret-boundary DPAD guard. Fails if the swallow logic is
    # removed or reordered so boundary keypresses leak to the system.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_cursor_boundary.py")], env=t.env)

    # v4.0.56: unified press event model. Fails if the three press entries
    # stop routing through the single dispatchPress facade.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_press_model.py")], env=t.env)

    # v4.0.57: single-façade FFI seam. Fails if the JNI bridge leaks internal
    # core types/state again or drops any of the seven native symbols.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_ffi_facade.py")], env=t.env)

    # v4.0.58/66: Canvas A/B skeleton + allocation-free painter. Fails if the
    # opt-in painter, cached caps, or the transparent hit layer is removed.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_canvas_keyboard.py")], env=t.env)

    # v4.0.69: hot-path caches. Fails if remaining hot settings drift back to
    # SharedPreferences reads or dp()/pxToDp() hit Resources on every keystroke.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_hot_path_cache.py")], env=t.env)

    # v4.0.59: learned-word length weighting. Fails if the opt-in switch is
    # removed, defaults ON (which would change the shipping candidate order),
    # or the real-data A/B verifier is dropped.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_learn_len.py")], env=t.env)

    # v4.0.60: reverse-lookup window raise. Fails if the lookup-only flag,
    # the headroom lift or the physical-screen clamp is removed.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_lookup_raise.py")], env=t.env)

    # v4.0.62: two-level settings (collapsible groups + summary). Fails if a
    # section is dropped from a group or any preference key/default changes.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_settings_two_level.py")], env=t.env)

    # v4.0.65/66: caret-follow regression guard. Plain MONITOR stays primary;
    # filtered request is retry-only; mini-program estimate must win over the
    # no-caret / editor-rectangle branches and never leak as a real anchor.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_webview_caret.py")], env=t.env)

    # v4.0.67: flat sorted reverse-lookup indexes for BOTH pinyin schemes.
    # Fails if either scheme goes back to the nested TreeMap as its primary
    # path, or if any generated entry drifts from the real YAML sources.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_pinyin_flat.py")], env=t.env)

    # v4.0.73 (gate #14): JNI panic firewall. A Rust panic escaping an
    # extern "system" frame aborts the process (Rust 1.81+), which on Android
    # is a SIGABRT tombstone no Java try/catch can see. Fails if the release
    # profile stops unwinding, the logcat hook disappears, or any JNI entry
    # loses its catch_unwind guard (or starts wrapping JNI marshalling).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_jni_panic_guard.py")], env=t.env)

    # v4.0.74 (gate #15): zero-allocation candidate-cache lookup. Fails if the
    # key goes back to an owned String (one malloc per keystroke on a cache
    # hit), if the hit path stops byte-comparing the code (collision would
    # serve wrong candidates), or if the 3-row fallback returns to a heap Vec.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_cache_zero_alloc.py")], env=t.env)

    # v4.0.77 (gate #16): build-only assets must not ship. The dictionary YAML
    # sources must still exist on disk (they are the authoritative source), and
    # no runtime asset may be added to the skip list by mistake.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_asset_pack.py")], env=t.env)

    # v4.0.91 (gate #17): Wubi98 radical font. split.db stores glyph roots as
    # PUA code points, so the lookup panel shows tofu boxes whenever the font
    # is missing or the renderer stops applying it to the PUA runs. Verifies
    # the font's cmap against every code point used by split.db.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_root_font.py")], env=t.env)

    # v4.0.92 (gate #18): virtual-key long-press actions -- x = cut the
    # selection, long-press delete = clear the HOST editor (not just the IME's
    # composing code). Fails if either mapping or clearEditorText() vanishes.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_key_actions.py")], env=t.env)

    # v4.0.95 (gate #19): Rust read-only mmap of the binary index. This gate
    # was written and independently passed 19/19 but was NEVER WIRED INTO the
    # build until v4.0.117 -- a documented gate that never actually ran. It
    # locks host-side zero-dependency (libc must stay Android-target-scoped),
    # the shared header validator, PROT_READ/MAP_PRIVATE + munmap + fd close,
    # Send/Sync, the owned-Vec fallback, and all 6 as_slice() accesses.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_index_mmap.py")], env=t.env)

    # v4.0.96 (gate #20): liquid symbol panel. The long-press entry must stay
    # behind a default-OFF switch, the panel must reuse FloatingPanel, and
    # "recent" must remain in memory (no input-history persistence).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_liquid_symbols.py")], env=t.env)

    # v4.0.98 (gate #21): clipboard current-entry paste command. Default OFF,
    # only the item still matching the system clipboard uses the host paste
    # command; failures and history entries keep the old commitText path.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_clip_paste.py")], env=t.env)

    # v4.0.101 (gate #22): candidate-strip horizontal swipe paging. Default ON
    # and switchable; interception lives on the ViewGroup so chip click and
    # long-press drag-reorder keep working. Routes to pageCandidates().
    run([sys.executable, os.path.join(root, "tools",
                                      "check_cand_swipe.py")], env=t.env)

    # v4.0.102 (gate #23): highlighted candidate's Wubi-code hint. Default OFF
    # (zero cost when off); requery only when the highlighted chip changes.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_code_hint.py")], env=t.env)

    # v4.0.103 (gate #24): session-only pinned clipboard entries. In-memory
    # only, exempt from the 20-entry eviction, shown first; long-press add-word
    # and the guarded paste helper stay unchanged.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_clip_pin.py")], env=t.env)

    # v4.0.104 (gate #25): two-tap clear of the remembered clipboard history.
    # The system clipboard is never written; since v4.0.142 the encrypted
    # on-device copy is erased too (see gate #57).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_clip_clear.py")], env=t.env)

    # v4.0.105 (gate #26): fold-safe split detection. After a fold the
    # resources can still describe the unfolded display; split mode and its
    # middle gap must also trust the live display so the bottom row is not
    # crushed on a narrow cover screen.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_fold_split.py")], env=t.env)

    # v4.0.106 (gate #27): Canvas hit-layer scope. With Canvas A/B on, key()
    # must blank ONLY rows that have a CanvasKeyRow under them; the bottom
    # space/enter row is built separately and must stay visible. Locks the
    # "missing bottom row" root cause plus display-mapped Canvas glyphs.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_canvas_hitlayer.py")], env=t.env)

    # v4.0.107 (gate #28): visible top-strip 液体 shortcut for the classified
    # symbol panel. The panel used to hide behind a long-press on 「符号」; a
    # plain visible button now opens it, sharing the same on/off setting.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_liquid_shortcut.py")], env=t.env)

    # v4.0.108 (gate #29): candidate delete = permanent delete. No restore
    # list / buttons; addWord() clears perm_deleted so a word can be re-added.
    # Gate #23 is repurposed to assert the Wubi-code hint feature is gone.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_candidate_delete.py")], env=t.env)

    # v4.0.109/110 (gate #30): folded-cover glyph baseline — live-width fold
    # detection, width bucket in the cache key, unfolded screen untouched.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_fold_glyph.py")], env=t.env)

    # v4.0.110/111 (gate #31): folded glyphs grow towards 2x, then clamp by
    # the REAL key width so letters never touch. Two-character labels get
    # their own live-width cap. No new preference or permission.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_fold_glyph_adaptive.py")], env=t.env)

    # v4.0.111/112 (gate #32): second width-budget bump for folded letters.
    # Still post-scale, still width-clamped.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_fold_glyph_more.py")], env=t.env)

    # v4.0.112 (gate #33): reverse lookup renders real Wubi98 radical glyphs
    # from split.db through the bundled 98WB-0 font, in the user's requested
    # "字 = 根(d) + 根(h) ... 〔取码 dh〕 pinyin" format.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_root_lookup_format.py")], env=t.env)

    # v4.0.112 (gate #34): folded CJK glyphs shrink (0.85 -> 0.72) using live
    # width; two-character key labels get a wider side budget so they do not
    # clip. Unfolded screen and prefs stay unchanged.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_fold_cjk_size.py")], env=t.env)

    # v4.0.113 (gate #35): real-device screenshots showed folded glyphs
    # overflowing the keycaps. Bound letters by row height too and give
    # symbol/number pages a full-width advance cap.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_symbol_glyph_fit.py")], env=t.env)

    # v4.0.113 (gate #36): private input fields must not learn words, write
    # user dictionary overrides, or record clipboard history. Session-only,
    # no permission / network / preference key.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_private_input.py")], env=t.env)

    # v4.0.115 (gate #37): letter-page keys grow another 1x. Folded letters
    # aim at 4x row base, unfolded at 2x; both are clamped by the real key
    # width / row height. Symbol pages and two-char labels keep their fit.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_letter_glyph_double.py")], env=t.env)

    # v4.0.117 (gate #39): static symbol-page punctuation ("，" "。" "；")
    # must use the stock Button text path. GradientKeyButton's medium sans
    # advance + fitted shader made those glyphs render off-centre / blank on
    # device; letters and every other page keep their gradient.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_symbol_page_render.py")], env=t.env)

    # v4.0.118 (gate #40): a fold emits several config callbacks. Collapse the
    # burst into one immediate + one trailing rebuild so the keyboard stops
    # thrashing; the rebuild body itself and all字号公式 are unchanged.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_fold_relayout_debounce.py")], env=t.env)

    # v4.0.120 (gate #41): behaviour replay. Unlike the text-assertion gates,
    # this runs the real native pipeline over 810 recorded inputs and checks
    # candidate rows byte-for-byte against a frozen baseline. STRICT only --
    # --regen is an explicit human maintenance action, never used here.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_pipeline_replay.py")], env=t.env)

    # v4.0.122 (gate #42): behaviour-layer invariants for geometry / lifecycle
    # / focus -- the gap text assertions and engine replay cannot reach.
    # Fail-first self-check proves each invariant can still catch its defect.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_behavior_invariants.py")], env=t.env)

    # v4.0.127 (gate #43): digit-string amount candidates. Compiles the real
    # Java helper with the bundled JDK and runs golden vectors, then checks
    # that the mode stays isolated from the Wubi code path.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_amount_candidates.py")], env=t.env)

    # v4.0.127 (gate #44): commit matrix. Space / digit-pick x plain /
    # override must all commit the exact displayed Cand object. Fail-first
    # fixtures cover index remaps and raw-digit fallbacks.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_commit_matrix.py")], env=t.env)

    # v4.0.127 (gate #45): guided symbols must show the WHOLE catalogue and
    # the backslash punctuation sets must be reachable from the "/" key.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_symbol_guide_all.py")], env=t.env)

    # v4.0.128 (gate #46): number-page "=" evaluates the expression before
    # the caret. Compiles CalcEngine.java with the shipped JDK and runs
    # golden vectors, then fail-first checks the routing and safe degradation.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_calc_equal.py")], env=t.env)

    # v4.0.129 (gate #47): single-glyph key caps fit their real ink box so
    # digits/operators are not clipped into halves on the folded cover.
    # Compiles GlyphFit.java and runs golden vectors, then fail-first checks
    # the onSizeChanged fit and shader-baseline wiring.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_glyph_ink_fit.py")], env=t.env)

    # v4.0.130 (gate #48): the comma/period bottom-row keys must stay visible
    # under gradient skins and keep their state-derived labels (第4/第3 / ，。).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_comma_period_label.py")], env=t.env)

    # v4.0.131 (gate #49): static symbol-page glyphs must not be clipped.
    # Locks the real-row-height ink cap on the stock-Button symbol path.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_symbol_ink_cap.py")], env=t.env)

    # v4.0.132 (gate #50): no scripting-runtime surface anywhere in the IME.
    # Locks the removed suffix support, the removed whitelist entries, the
    # removed upstream Rime scripts and the native library symbol check.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_no_lua.py")], env=t.env)

    # v4.0.134 (gate #51): candidate-5/6 strip keeps the light caps.
    # Locks the shared palette with 上一组/下一组 (no dark sphere chip).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_number_row_style.py")], env=t.env)

    # v4.0.135 (gate #52): Chinese-semantic symbol guide entries.
    # Locks /fs /cf /dw /xl as non-empty read-only guide codes, with /cf
    # carrying the exponent glyphs; never touches the Wubi dictionary.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_symbol_semantic_guide.py")], env=t.env)

    # v4.0.136 (gate #53): candidate sort preference + auto-learn switch.
    # Locks the two pure-Java pref branches with byte-identical defaults,
    # cache isolation, and an autoLearn guard ahead of every DB write.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_sort_pref_learn_switch.py")], env=t.env)

    # v4.0.137 (gate #54): candidate-window role must not flip on a transient.
    # Locks the predicted-role return on the measurement-failure path so a
    # one-frame blip cannot toggle candBox and resize the IME window.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_flicker_role_stability.py")], env=t.env)

    # v4.0.139 (gate #55): stable-headroom architecture. The strip uses a truly
    # constant fixedHeadroomPx() (no keyboardHpx / caret dependency) so the IME
    # window never rises on the first key and the keyboard bottom row stays on
    # screen; the card floats inside it. Default on, switchable to legacy resize.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_stable_headroom.py")], env=t.env)

    # v4.0.140 (gate #56): far-field top search box gets a self-adjusting strip
    # sized from the field's real geometry (no 35/45/55% manual tier), capped
    # only by the physical room above the keyboard. Near-field stays frozen.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_farfield_adaptive.py")], env=t.env)

    # v4.0.142 (gate #57): encrypted on-device clipboard history. User asked
    # for history to survive app switches / restarts; this gate locks the
    # privacy boundaries (Keystore AES-GCM, privacy-field exclusion, switch,
    # erase-on-clear, no plaintext/pref/table) so the reversal stays safe.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_clip_vault.py")], env=t.env)

    # v4.0.666 (gate #58): SimpConverter migrated to Rust. The table is
    # compiled into the .so via include_str!; Java keeps a frozen fallback.
    # This gate runs the Java golden vectors and locks the Rust/JNI wiring.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_simp_converter.py")], env=t.env)

    # v4.0.667 (gate #59): on-device index rebuild. Byte-compares the Java
    # rebuilder output against the Python generators on the full code table.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_index_rebuild.py")], env=t.env)

    # v4.0.668 (gate #60): scientific calculator. Java-fallback golden vectors
    # + Rust parity anchors, scientific page layout, DEG toggle and JNI wiring.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_sci_calc.py")], env=t.env)

    # v4.0.669 (gate #61): equation / variable page. The scientific page's
    # right column became x / y / z (it used to repeat SPACE / ENTER / ENTER,
    # which the fixed bottom row already provides) and a dedicated equation
    # page carries = ≠ ≈ ≤ ≥ ± ° ∠ Δ ∞ ∝ ∑ ∫ and the superscript glyphs.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_eq_page.py")], env=t.env)

    # v4.0.673 (gate #62): signature-keyed pageRows cache. Mirrors the
    # row-cache + stale-row-hardening idea from fxliang/fcitx5-android, but
    # caches only buildPage() rows, bypasses Canvas A/B, and clears the whole
    # table at the keyboard-show / fold boundary.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_page_row_cache.py")], env=t.env)

    # v4.0.673 (gate #63): independent external-code intake audit. Fails the
    # build if an externally sourced feature is unregistered, hash-changed, or
    # carries high-risk code patterns without an explicit reviewed waiver.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_external_audit.py")], env=t.env)

    # v4.0.674 (gate #64): native 12-slot notes, system offline voice, and the
    # right-side collapsible quick bar. Locks the mic permission waiver, the
    # fixed-height header, no network fallback, and no external calculator.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_sticky_voice_quickbar.py")], env=t.env)

    # v4.0.999 (gate #65): bundled sherpa-onnx offline ASR. Pins the AAR,
    # model and native library hashes; forbids any system SpeechRecognizer or
    # INTERNET fallback; locks audio to an in-memory AudioRecord pipeline.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_offline_asr.py")], env=t.env)

    # v4.0.999 (gate #66): bundled Qwen3.5-2B AI completer + 五笔98整句.
    # Pins the model / JNI library / sentence table hashes, runs host tests
    # for the prompt/parser and sentence DP, and forbids network/server paths.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_ai_sentence.py")], env=t.env)

    # v4.1.8 (gate #68): Rust 化 P1 余项 — Symbols preset parser +
    # StickyNotes sanitizer in rust_core, and the default-lightweight
    # packaging rule (GGUF only with --bundle-ai-model).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_text.py")], env=t.env)

    # v4.1.9 (gate #69): Rust 化 — EnglishEngine prefix dictionary moved to
    # rust_core/src/english.rs (sorted table + exact-first prefix query).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_english.py")], env=t.env)

    # v4.1.10 (gate #70): Rust 化 — ClipVault plaintext byte codec moved to
    # rust_core/src/clipvault.rs (AES-GCM + Keystore stay in Java).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_clipvault.py")], env=t.env)

    # v4.1.11 (gate #71): Rust 化收尾 — WubiSplit report assembly,
    # WubiEncoder phrase rule and the DrawQuality adaptive controller.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_remaining.py")], env=t.env)

    # v4.1.12 (gate #72): Rust 化 — RimeSchema text parser (dict header /
    # schema dictionaries / schema_id) moved to rust_core/src/rimeschema.rs.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_rimeschema.py")], env=t.env)

    # v4.1.13 (gate #73): Rust 化 — DictManager YAML import parse,
    # DictLookup name helpers and the SpeedMeter state machine.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_dicts.py")], env=t.env)

    # v4.1.14 (gate #74): Rust 化 — NativeIndexRebuilder image builders +
    # SwipeConfig pure gesture helpers.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_index_swipe.py")], env=t.env)

    # v4.1.15 (gate #75): Rust 化 — WubiInputMethod text helpers + the
    # "/xx" symbol guide lookup.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_textutil.py")], env=t.env)

    # v4.1.16 (gate #76): Rust 化 — DictEngine state blob encoder.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_stateblob.py")], env=t.env)

    # v4.1.17 (gate #77): Rust 化 — SchemaStore registry.json reader.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_registry.py")], env=t.env)

    # v4.1.18 (gate #78): Rust 化 — GlyphFit pure float helpers.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_glyphfit.py")], env=t.env)

    # v4.1.20 (gate #79): Rust 化 — KeySkin colour maths (hue ramp -> HSL ->
    # ARGB, vivid loop, glyph colours, 3-stop ramp, multiply / blend).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_keyskin.py")], env=t.env)

    # v4.1.21 (gate #80): Rust 化 — remaining scattered pure helpers (visual
    # width / badge number / column ratio / mix64 / hashOf / prefixUpper /
    # resultCodeHash).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_uipure.py")], env=t.env)

    # v4.1.22 (gate #81): Rust 化 — render-side pure maths (sphere ball/shadow
    # textures, radical PUA spans, candidate size cache key).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_renderutil.py")], env=t.env)

    # v4.1.23 (gate #82): 「码表四码的单字全部放到最后」 — pipeline tail rule
    # + regenerated replay baseline invariant.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_full4_last.py")], env=t.env)

    # v4.1.24 (gate #83): remove the Rime shadow comparison engine (UI, Java,
    # Rust crate, native libs, assets, gates) and make the offline LLM always
    # enabled (no manual enable switch / preheat button).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_no_shadow_auto_ai.py")], env=t.env)

    # v6.6.666 (gate #84): last pure helpers — KeyLayouts page grids + page
    # names and OfflineVoice.normalizeAsrText moved to rust_core.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_layout_asrtext.py")], env=t.env)

    # v6.6.667 (gate #85): single-source JNI export contract — lib.rs derives
    # REQUIRED_EXPORTS for all four ABIs and matches Java native declarations.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_jni_export_contract.py")], env=t.env)

    # v6.6.667 (gate #86, P2): CandidateStyle pure numeric helpers -> rust_core.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_candstyle.py")], env=t.env)

    # v6.6.667 (gate #87, P2): physical-key Ctrl/Alt/Meta pass-through.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_physical_meta_state.py")], env=t.env)

    # v6.6.670 (gate #88, P1-2/P1-3): local N-gram next-word prediction and
    # bigram transition bonus (laoshi-inspired, pure Rust + ASCII TSV).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_predict.py")], env=t.env)

    # v6.6.670 (gate #89, P1-1): AI candidate generation timeout watchdog
    # (cooperative cancel in llama_jni.cpp + candSeq fail-cooldown).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_ai_timeout.py")], env=t.env)

    # v6.6.670 (gate #90, P2): import preflight before the heavy YAML parse.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_import_preflight.py")], env=t.env)

    # v6.6.673 (gate #91): weasel-rs hardenings -- single writer persistence,
    # bounded native job queue with deadline watchdog, ImportGuard single
    # instance + background dict ops, log privacy, key-pair/combo rules.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_weasel_rs_borrow.py")], env=t.env)

    # v6.6.674 (gate #92): persistence self-stabilization -- strict fail-closed
    # state blob parser + truncation/garbage sweeps for state/predict/dictimport.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_state_resilience.py")], env=t.env)

    # v6.6.676 (gate #93): host performance budgets for the hot paths
    # (predict query / transition_bonus, sentence decode_at) with fail-first
    # regression sample.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_perf_budget.py")], env=t.env)

    # v6.6.677 (gate #94): shipped-asset SHA-256 manifest (MiniIME 1.62.0
    # asset_manifest.json idea). Verifies the generator invariants and the
    # newest APK, with defect injections for deleted/tampered/extra entries.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_asset_manifest.py")], env=t.env)

    # v6.6.677 (gate #95): phrase-level continuation layer (MiniIME 1.62.0
    # next_phrases idea). Longest suffix, comma-aware clause, negation and
    # particle suppression; sentence DP and transition bonus stay untouched.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_phrase_continuations.py")], env=t.env)

    # v6.6.677 (gate #96): frozen candidate-quality report invariants. The
    # report itself is observation-only (MiniIME gold_* / latency discipline);
    # this gate only pins that separation and the metric's sensitivity.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_candidate_quality_eval.py")], env=t.env)

    # v6.6.677 (gate #97): minimal clock (MiniIME 1.18.0 / 1.19.1 idea) in
    # the fixed info row -- minute-aligned, shown-only, 12/24h system pref,
    # triple-tap toggle, no background timer / permission / Log.*.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_minimal_clock.py")], env=t.env)

    # v6.6.678 (gate #98): JDK / build-tools / platform / NDK are no longer
    # pinned; they must track the newest STABLE revision and be selected by
    # highest installed version. Fail-first samples reject legacy revisions
    # and a first-glob-wins selector.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_toolchain_currency.py")], env=t.env)

    # v6.6.679 (gate #99): MiniIME 1.62 P4-safe ranking normalization for the
    # association row only. The DP (sentence.rs / transition_bonus) is pinned
    # untouched so the 810-row strict replay and candidate goldens hold.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_assoc_ranking.py")], env=t.env)

    # v6.6.680 (gate #100): bounded external dictionary activation. The last
    # open item from the MiniIME 1.62 review -- a hard enable cap plus a
    # zero-logcat refusal counter. Fail-first samples reject an uncapped
    # orderedDicts, an uncounted refusal and a logcat leak.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_external_dict_budget.py")], env=t.env)

    # v6.6.681 (gate #101): MiniIME releases are the third mandatory
    # pre-build upstream check (user request). Pins API endpoint, checklist
    # baseline parsing, blocking comparison, report line and fail-first
    # fixtures so the new check can never silently disappear.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_upstream_miniime.py")], env=t.env)

    # v6.6.899 (gate #118): rime.toy head commit joined the mandatory update
    # check; a new upstream commit blocks until reviewed and the checklist
    # baseline is raised.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_upstream_rimetoy.py")], env=t.env)

    # v6.6.681 (gate #102): close residual risk (1) of the stabilization
    # audit -- a wedged native generate loop can no longer hold inFlight
    # forever. Bounded grace + generation isolation + ownership token.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_ai_stall_isolation.py")], env=t.env)

    # Pre-build gate #103 (v6.6.682): clipboard acceptance policy (length
    # gate + shape filter + coalesced vault write). Borrowed from Foxy
    # clipboard-sync.js's sync-policy layer; strictly local, no network.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_clip_filter.py")], env=t.env)

    # Pre-build gate #104 (v6.6.683): key-replay benchmark contract
    # (librime rime_bench idea: latency percentiles + cold start + peak RSS).
    # The numbers stay an observation; hard budgets remain gate #93.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_replay_percentiles.py")], env=t.env)

    # Pre-build gate #105 (v6.6.683): native acceleration auto-rebuild and
    # in-process hot reload after candidate edits (no manual re-enable / no
    # input-method switch).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_native_auto_enable.py")], env=t.env)

    # Pre-build gate #106 (v6.6.889): skeuomorphic (retro-industrial) keycap
    # style borrowed from TypewriterIME, drawn in code (no image assets).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_skeuomorph_key.py")], env=t.env)

    # Pre-build gate #107 (v6.6.891): number-page card hide, skeuo key
    # auto-dispatch, floating-card badge remap (three user-reported fixes).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_skeuo_card_number.py")], env=t.env)

    # Pre-build gate #108 (v6.6.892): AI candidates live in the in-keyboard
    # strip only; the floating card never shows AI and never hides normal ones.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_ai_cand_in_keyboard.py")], env=t.env)

    # Pre-build gate #109 (v6.6.893): ChenQiao-style sentence hint, rich AI
    # context (date/time/scene/Top-K) and per-column metal keycap tint.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_sentence_hint_ai_rich.py")], env=t.env)

    # Pre-build gate #110 (v6.6.894): cold-metal palette (ice-silver / blue-steel
    # / gunmetal, zero warm red) and AI-only in-keyboard strip (no duplication
    # with the floating card's normal candidates).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_cold_metal_ai_only.py")], env=t.env)

    # Pre-build gate #111 (v6.6.895): transparent keyboard background with
    # transparent candidate chips and cool-white halos for crisp glyphs.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_transparent_keyboard_bg.py")], env=t.env)

    # Pre-build gate #112 (v6.6.896, P0-2): immutable pre-parsed skin/typography
    # snapshot so the input hot path performs zero SharedPreferences reads.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_skin_snapshot.py")], env=t.env)

    # Pre-build gate #113 (v6.6.896, P0-1): single-slot frame-coalesced UI
    # refresh for the keystroke hot path; commits stay synchronous.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_frame_coalesced_refresh.py")], env=t.env)

    # Pre-build gate #114 (v6.6.897, P1-3): unified input-target revision so
    # stale AI replies, taps, hints and follow-card callbacks are dropped.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_input_revision.py")], env=t.env)

    # Pre-build gate #115 (v6.6.897, P1-4): frame-stable floating-card metrics
    # cache gating remeasure / requestLayout with unified layout signatures.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_follow_card_metrics.py")], env=t.env)

    # Pre-build gate #116 (v6.6.897, P2-5): layered end-to-end key-replay
    # percentile + RSS budgets on top of the #104 observation contract.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_replay_percentiles_budget.py")], env=t.env)

    # Pre-build gate #117 (v6.6.898): flush-before-read contract for the
    # frame-coalesced UI path, plus coalescing on remaining hot keystrokes.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_frame_flush_contract.py")], env=t.env)

    # Pre-build gate #119 (v6.6.899): Rust-only pure helpers — clipboard
    # shape filter + SHA-1 digest, card layout signature and keycap labels
    # moved to rust_core (textutil.rs / keylayout.rs).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_display_clip.py")], env=t.env)

    # Pre-build gate #120 (v6.6.899): floating-card geometry + candidate grid
    # moved to rust_core (followlayout.rs / candlayout.rs).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_follow_grid.py")], env=t.env)

    # Pre-build gate #121 (v6.6.899): remaining UI/editor pure decisions
    # (private editor bit test, split/gap, glyph sizes, panel geometry, clock,
    # debounce, job admission, clip capacity, rime predicates) in uiutil.rs.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_ui_util.py")], env=t.env)

    # Pre-build gate #122 (v6.6.902): `\` guided 以形查音 + `/xl` symbol
    # readiness — compact tone-marked pinyin asset, Rust zhuyin module,
    # batched JNI, startup warm-up and backslash digit/letter routing.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_zhuyin_guide.py")], env=t.env)

    # Pre-build gate #123 (v6.6.907): Rust shared-helper unification
    # (java_compat + GlobalSlot + deg-aware calc tail in Rust).
    run([sys.executable, os.path.join(root, "tools",
                                      "check_rust_shared_helpers.py")], env=t.env)

    # Pre-build gate #124 (v6.6.917): heavy-asset tier contract — first-install
    # ships the full heavy set, update packages omit unchanged heavy assets and
    # the device reuses its staged copies.
    run([sys.executable, os.path.join(root, "tools",
                                      "check_heavy_tier.py")], env=t.env)

    # Keep the Rust index in lockstep with the built-in code table. It is a
    # derived asset: regenerating here prevents a stale index ever shipping.
    idx = os.path.join(asset_dir, "wubi_index.bin")
    if (not os.path.isfile(idx)
            or os.path.getmtime(idx) < os.path.getmtime(db)):
        log("regenerating native index from wubi98.db")
        run([sys.executable, os.path.join(root, "tools",
                                          "make_native_index.py")], env=t.env)
    # Same for the precomputed prefix table: it is derived from BOTH the db
    # and the index, so it must never be older than either. A stale/missing
    # table only costs speed (NativeCore falls back to SQL), but shipping the
    # fast path with a wrong table would be a correctness bug.
    pfx = os.path.join(asset_dir, "wubi_prefix.bin")
    if (not os.path.isfile(pfx)
            or os.path.getmtime(pfx) < os.path.getmtime(db)
            or os.path.getmtime(pfx) < os.path.getmtime(idx)):
        log("regenerating prefix table from wubi98.db + wubi_index.bin")
        run([sys.executable, os.path.join(root, "tools",
                                          "make_prefix_table.py")], env=t.env)

    flat = os.path.join(work, "res.flata")
    run([t.aapt2, "compile", "--dir", os.path.join(src, "res"), "-o", flat], env=t.env)

    base = os.path.join(work, "base.apk")
    run([t.aapt2, "link", "-o", base, "-I", t.android_jar,
         "--manifest", manifest, "-R", flat, "--auto-add-overlay", "--java", gen,
         "--min-sdk-version", "28", "--target-sdk-version", "37",
         "--version-code", version_code, "--version-name", version_name], env=t.env)

    files = glob.glob(os.path.join(src, "java", "**", "*.java"), recursive=True)
    files += glob.glob(os.path.join(gen, "**", "*.java"), recursive=True)
    if not files:
        raise RuntimeError("no java sources")
    log("java sources: %d" % len(files))
    # v4.0.999: the bundled sherpa-onnx Java API and its Kotlin runtime are
    # compile-time dependencies. They are NOT copied into our source tree;
    # they stay in third_party/ as pinned, audited binaries.
    third = os.path.join(root, "third_party", "sherpa-onnx")
    asr_jars = [os.path.join(third, "sherpa-classes.jar"),
                os.path.join(third, "kotlin-stdlib.jar")]
    for j in asr_jars:
        if not os.path.isfile(j):
            raise RuntimeError("missing audited ASR jar: " + j)
    cp = os.pathsep.join([t.android_jar] + asr_jars)
    run([t.javac, "-encoding", "UTF-8", "-source", "8", "-target", "8",
         "-bootclasspath", t.android_jar, "-classpath", cp,
         "-d", classes] + files, env=t.env)

    jar = os.path.join(work, "classes.jar")
    run([t.jar, "cf", jar, "-C", classes, "."], env=t.env)
    run([t.java, "-cp", t.d8jar, "com.android.tools.r8.D8",
         "--lib", t.android_jar, "--min-api", "28", "--output", dex,
         jar] + asr_jars, env=t.env)
    dexfile = os.path.join(dex, "classes.dex")
    if not os.path.isfile(dexfile):
        raise RuntimeError("d8 produced no classes.dex")

    # v4.0.78: assets are packaged from an explicit RUNTIME WHITELIST.
    #
    # Two findings drove this:
    #  1. assets/rime/ still carried the upstream Rime engine's schema /
    #     custom files (40+ of them).
    #     This IME ships its own Rust core and never loads librime, so they are
    #     dead weight inside the APK. They stay on disk as reference.
    #  2. assets/dicts/ shipped 8 lookup dictionaries (~79 MB compressed).
    #     Only 极点汉语 is kept built-in; the others stay on disk for a future
    #     on-demand download.
    #
    # A whitelist beats a blacklist here: a NEW runtime asset has to be
    # declared before it can ship, and check_asset_pack.py verifies the list
    # against both the disk and the built APK.
    RUNTIME_RIME = {
        "eng.dict.txt",             # EnglishEngine
        "pinyin_common.idx.bin",    # PinyinEngine primary (common, freq-ranked)
        # v6.6.920 slimming: two compile-time-only inputs no longer ship.
        #   * pinyin_common.dict.txt -- build input for build_pinyin_index.py /
        #     build_hr_fst.py; the runtime fallback reader was deleted in the
        #     v4.1.19 full-Rust migration (PinyinEngine only loads the .idx.bin).
        #   * t2s_map.txt -- rust_core/src/simp.rs include_str! table; the Java
        #     SimpConverter.load() is a no-op, so the APK carried a duplicate.
        "symbols.yaml",             # Symbols panel (/xx guided symbols)
        "mysymbols.yaml",           # Symbols panel (\xx guided symbol sets)
        "zhuyin_pinyin.txt",        # `\` guided 以形查音 tone-marked pinyin
        # v4.0.78: the Terra scheme (pinyin_terra.idx.bin + terra_pinyin /
        # pinyin_simp_wiki yaml, 6.59 MB compressed) is NOT bundled. PinyinEngine
        # degrades a failed Terra load to the common scheme, so selecting Terra
        # in Settings still yields candidates. The sources stay on disk.
    }
    # v4.0.89: all eight built-in dictionaries ship again (the user found a
    # single one too thin). Everything must stay in step with
    # assets/dicts/index.json -- DictLookup.ensureBuiltinDicts() opens each name
    # listed there and refuses to write its .ready marker if any is missing.
    RUNTIME_DICTS = {
        "index.json",
        "极点汉语词典.db",
        "国标汉语.db",
        "牛津汉英.db",
        "牛津英汉.db",
        "高级汉语.db",
        "简单英汉词典.db",
        "21世纪英汉汉英双向词典.mdx.db",
        "21世纪大英汉词典.mdx.db",
    }

    # v4.0.999: bundled offline ASR model. Three model files plus the two
    # HomophoneReplacer resources; source tarballs, test wavs, the generation
    # script and the AAR stay outside assets/ and never ship.
    RUNTIME_ASR = {"encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"}
    RUNTIME_ASR_HR = {"lexicon.txt", "replace.fst"}

    # v4.0.91: glyph.roots holds PUA radicals (U+F0000..U+F016F) that only
    # 98WB-0 can draw. 88 KB, declared explicitly like the dictionaries.
    # Do NOT ship 98WB-1/2 (8.7 MB each): 98WB-0 covers 100% of the 363
    # code points actually used (tools/check_root_font.py verifies this).
    RUNTIME_FONTS = {
        "98WB-0.otf",
    }

    def keep_asset(rel):
        parts = rel.split("/")
        # v6.6.916: in an update package, any heavy asset whose bytes match
        # the lock (i.e. unchanged since the first-install package) is NOT
        # shipped again; the device keeps its staged copy.
        if not heavy_first and rel in HEAVY_LOCK:
            full = os.path.join(root, rel)
            if os.path.isfile(full) and \
                    sha256_file(full) == HEAVY_LOCK[rel].get("sha256"):
                return False
        if len(parts) >= 3 and parts[0] == "assets":
            if parts[1] == "rime":
                return parts[-1] in RUNTIME_RIME
            if parts[1] == "dicts":
                return parts[-1] in RUNTIME_DICTS
            if parts[1] == "fonts":
                return parts[-1] in RUNTIME_FONTS
            if parts[1] == "asr":
                if len(parts) >= 4 and parts[2] == "hr":
                    return parts[-1] in RUNTIME_ASR_HR
                return parts[-1] in RUNTIME_ASR
        return True

    # v4.0.999 (2026-12-20 policy) + v4.1.8 (2026-12-23 rule): default builds
    # NEVER bundle the 1.28GB GGUF — ship a lightweight update APK; AiComplete
    # reuses the filesDir/ai/model.gguf already on the device from the previous
    # install. Only an explicit --bundle-ai-model produces a model-bundled
    # installer (the legacy "auto" mode still bundles when sha256 differs).
    ai_model = os.path.join(root, "third_party", "ai", "Qwen3.5-2B-Q4_K_M.gguf")
    baseline_path = os.path.join(root, "tools", "ai_model_baseline.json")
    if not os.path.isfile(ai_model):
        raise RuntimeError("missing AI model source: " + ai_model)
    ai_sha = sha256_file(ai_model)
    ai_bytes = os.path.getsize(ai_model)
    baseline = {}
    if os.path.isfile(baseline_path):
        with open(baseline_path, "r", encoding="utf-8") as f:
            baseline = json.load(f)
    if ai_mode == "bundle":
        ai_bundle = True
    elif ai_mode == "skip":
        ai_bundle = False
    else:
        ai_bundle = (ai_sha != baseline.get("packaged_sha256"))
    ai_props = ("sha256=%s\nbytes=%d\nbundled=%d\nasset=ai/Qwen3.5-2B-Q4_K_M.gguf\n"
                % (ai_sha, ai_bytes, 1 if ai_bundle else 0))

    # v6.6.677 (gate #94): shipped-asset SHA-256 manifest, generated ONLY at
    # pack time from the exact bytes written to the zip. It is deliberately
    # not stored on disk, so no stale copy can ever be packaged by accident.
    # Entries cover every assets/ and lib/ member except the manifest itself.
    MANIFEST_NAME = "assets/asset_manifest.json"

    def manifest_add(rows, name, size, digest):
        rows.append({"name": name, "bytes": size, "sha256": digest})

    with zipfile.ZipFile(base, "a", zipfile.ZIP_DEFLATED) as z:
        z.write(dexfile, "classes.dex")
        manifest_rows = []
        n = 0
        skipped = 0
        for dirpath, dirnames, filenames in os.walk(asset_dir):
            for fn in filenames:
                full = os.path.join(dirpath, fn)
                rel = os.path.relpath(full, root).replace("\\", "/")
                if not keep_asset(rel):
                    skipped += 1
                    continue
                # Typeface.createFromAsset() wants an uncompressed asset on
                # some OEM builds; the OTF is tiny so store it verbatim.
                if rel.startswith("assets/fonts/"):
                    z.write(full, rel, compress_type=zipfile.ZIP_STORED)
                else:
                    z.write(full, rel)
                manifest_add(manifest_rows, rel, os.path.getsize(full),
                             sha256_file(full))
                n += 1
        log("assets packed: %d files (%d non-runtime files skipped)"
            % (n, skipped))
        # v6.6.916: heavy-asset manifests. First-install package advertises
        # every locked asset (so the device knows what a healthy install
        # looks like); update package advertises only the changed ones.
        if HEAVY_LOCK:
            rows = []
            for rel in sorted(HEAVY_LOCK):
                full = os.path.join(root, rel)
                entry = dict(HEAVY_LOCK[rel])
                entry["bundled"] = bool(keep_asset(rel))
                rows.append(entry)
            if heavy_first:
                payload = {"version": version_name, "kind": "first-install",
                           "assets": rows}
                target = "assets/heavy_manifest.json"
            else:
                changed = [r for r in rows if r["bundled"]]
                payload = {"version": version_name, "kind": "update",
                           "assets": changed}
                target = "assets/heavy_updates.json"
            blob = json.dumps(payload, ensure_ascii=False,
                              sort_keys=True, indent=1) + "\n"
            z.writestr(target, blob)
            manifest_add(manifest_rows, target, len(blob.encode("utf-8")),
                         hashlib.sha256(blob.encode("utf-8")).hexdigest())
            log("heavy tier: %s manifest %d entries (%d bundled)"
                % ("first-install" if heavy_first else "update",
                   len(rows), sum(1 for r in rows if r["bundled"])))
        # v4.0.999: model.properties is tiny and always present; the GGUF
        # itself is STORED only when ai_bundle is true.
        z.writestr("assets/ai/model.properties", ai_props)
        manifest_add(manifest_rows, "assets/ai/model.properties",
                     len(ai_props.encode("utf-8")),
                     hashlib.sha256(ai_props.encode("utf-8")).hexdigest())
        if ai_bundle:
            z.write(ai_model, "assets/ai/Qwen3.5-2B-Q4_K_M.gguf",
                    compress_type=zipfile.ZIP_STORED)
            manifest_add(manifest_rows, "assets/ai/Qwen3.5-2B-Q4_K_M.gguf",
                         ai_bytes, ai_sha)
            log("AI model packed: %d bytes sha256=%s" % (ai_bytes, ai_sha[:12]))
        else:
            log("AI model unchanged (sha256=%s); lightweight APK: model NOT bundled"
                % ai_sha[:12])
        # JNI libs must be STORED (uncompressed); zipalign -p page-aligns them
        # so Android can mmap them directly from the APK. Missing .so simply
        # makes NativeCore fall back to SQLite at runtime.
        jni_dir = os.path.join(root, "jniLibs")
        n_so = 0
        if os.path.isdir(jni_dir):
            for abi in sorted(os.listdir(jni_dir)):
                adir = os.path.join(jni_dir, abi)
                if not os.path.isdir(adir):
                    continue
                for fn in sorted(os.listdir(adir)):
                    if not fn.endswith(".so"):
                        continue
                    # v6.6.922: 32-bit ABIs and the i8mm llama variant stay in
                    # jniLibs (and the 4-ABI export contract) but are not
                    # packaged. Packaging keeps lib/ small; device-side
                    # NativeLoader falls back cleanly for unsupported ABIs.
                    if abi in PACKAGED_ABIS_SKIP:
                        continue
                    if abi == "arm64-v8a" and fn == "libllama_jni_i8mm.so":
                        continue
                    full = os.path.join(adir, fn)
                    zi = zipfile.ZipInfo("lib/%s/%s" % (abi, fn))
                    zi.compress_type = zipfile.ZIP_STORED
                    zi.external_attr = 0o100644 << 16
                    with open(full, "rb") as f:
                        data = f.read()
                    z.writestr(zi, data)
                    manifest_add(manifest_rows, "lib/%s/%s" % (abi, fn),
                                 len(data), hashlib.sha256(data).hexdigest())
                    n_so += 1
        log("native libs packed: %d" % n_so)
        manifest_rows.sort(key=lambda r: r["name"])
        payload = {
            "version": version_name,
            "versionCode": int(version_code),
            "generated_by": "tools/build_apk.py",
            "entries": manifest_rows,
        }
        z.writestr(MANIFEST_NAME, json.dumps(
            payload, ensure_ascii=False, sort_keys=True, indent=1) + "\n")
        log("asset manifest written: %d entries" % len(manifest_rows))
    log("assembled apk: %d bytes" % os.path.getsize(base))

    aligned = os.path.join(work, "aligned.apk")
    # -P 16 page-aligns every STORED .so to 16384; 4 keeps ordinary entries
    # 32-bit aligned. Both ELF segments and the ZIP offsets must be 16K-safe.
    run([t.zipalign, "-f", "-P", "16", "4", base, aligned], env=t.env)

    ks = os.path.join(root, "keystore", "debug.keystore")
    os.makedirs(os.path.dirname(ks), exist_ok=True)
    if not os.path.isfile(ks):
        run([t.keytool, "-genkeypair", "-keystore", ks,
             "-storepass", "android", "-keypass", "android",
             "-alias", "androiddebugkey", "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "10000",
             "-dname", "CN=WubiCandidateIME, OU=Tools, O=ErGou, L=CN, S=CN, C=CN"], env=t.env)

    signed = os.path.join(work, "signed.apk")
    run([t.java, "-jar", t.apksignerjar, "sign",
         "--ks", ks, "--ks-pass", "pass:android", "--key-pass", "pass:android",
         "--v1-signing-enabled", "true", "--v2-signing-enabled", "true",
         "--min-sdk-version", "28", "--out", signed, aligned], env=t.env)
    run([t.java, "-jar", t.apksignerjar, "verify", "--verbose",
         "--min-sdk-version", "21", signed], env=t.env)
    shutil.copyfile(signed, out_apk)
    log("DONE -> %s (%d bytes)" % (out_apk, os.path.getsize(out_apk)))
    if ai_bundle:
        try:
            baseline["sha256"] = ai_sha
            baseline["bytes"] = ai_bytes
            baseline["packaged_sha256"] = ai_sha
            baseline["packaged_bytes"] = ai_bytes
            baseline["last_bundled"] = time.strftime("%Y-%m-%d")
            with open(baseline_path, "w", encoding="utf-8") as f:
                json.dump(baseline, f, ensure_ascii=False, indent=2)
                f.write("\n")
            log("AI model baseline updated -> %s" % ai_sha[:12])
        except Exception as e:
            log("WARN baseline update failed: %s" % e)
    # Only the three big intermediates go away; keep gen/classes/dex for
    # debugging a failed compile. Deleting a handful of files never trips
    # the bulk-delete guard.
    for p in (base, aligned, signed):
        try:
            os.remove(p)
        except OSError:
            pass
    return out_apk


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=ROOT)
    ap.add_argument("--out", default=os.path.join(ROOT, "dist", "WubiCandidateIME.apk"))
    ap.add_argument("--bundle-ai-model", action="store_true",
                    help="force bundling the GGUF even if its sha256 is unchanged")
    ap.add_argument("--no-ai-model", action="store_true",
                    help="force a lightweight APK without the GGUF")
    ap.add_argument("--no-bump-version", action="store_true",
                    help="keep the current manifest version (skip the +1 bump of this build)")
    ap.add_argument("--first-install", action="store_true",
                    help="ship the full heavy assets (dictionaries/ASR/wubi core) "
                         "for a fresh device; default is an update package that "
                         "omits unchanged heavy assets")
    a = ap.parse_args()
    # Rule (2026-12-23): default packaging is LIGHTWEIGHT — never bundle the
    # GGUF unless --bundle-ai-model is passed explicitly. The device keeps the
    # model file installed by the previous full package.
    ai_mode = "bundle" if a.bundle_ai_model else "skip"
    heavy_mode = "first" if a.first_install else "update"
    # Rule (2026-12-22): every build bumps the version sequentially from the
    # previous one; bump_version also refreshes tools/version_baseline.json and
    # syncs the current audit record (version + AndroidManifest.xml hash).
    if not a.no_bump_version:
        try:
            import bump_version
            ncode, nname = bump_version.bump()
            print("[version] bumped to %s (%d)" % (nname, ncode), flush=True)
        except Exception as e:
            print("[FAIL] version bump: " + str(e), flush=True)
            return 1
    try:
        build(os.path.abspath(a.root), os.path.abspath(a.out), ai_mode=ai_mode,
              heavy_mode=heavy_mode)
        print("[OK] BUILD SUCCESS", flush=True)
        return 0
    except Exception as e:
        print("[FAIL] " + str(e), flush=True)
        return 1


if __name__ == "__main__":
    sys.exit(main())
