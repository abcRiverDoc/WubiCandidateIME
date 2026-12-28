package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.preference.PreferenceManager;

import dalvik.annotation.optimization.FastNative;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Rust/JNI bridge for the 五笔 core (v6.6.667: two-tier degradation).
 *
 * <p>Core candidate lookup is still optional acceleration: if the .so is
 * missing (unsupported ABI), the index asset is absent, the header is bad, or
 * any JNI call throws, {@link #exact} returns null and DictEngine falls back
 * to the SQLite path. Library loading/retry is centralised in
 * {@link NativeLoader}.
 *
 * <p>Pure-logic helpers migrated since v4.1.19 (colour maths, UI geometry,
 * key layouts, ASR text normalisation, render textures, ...) are native-only
 * fail-closed: their wrappers return a neutral default (0 / false / null /
 * original input) instead of resurrecting a Java fallback implementation.
 *
 * The index only mirrors the BUILT-IN code table. Custom schemas and any
 * deploy() that rewrites the built-in DB disable the native path via a
 * persisted flag, so it can never serve stale candidates. Once the built-in
 * table is restored, {@link #reenable} clears that flag -- but ONLY after
 * DictEngine.tryReenableNative() has verified that the index and the DB
 * still describe the same rows.
 */
public final class NativeCore {

    private static final String ASSET = "wubi_index.bin";
    private static final String PREFIX_ASSET = "wubi_prefix.bin";

    private static volatile boolean disabled = false;

    /**
     * v4.0.25: one process-wide instance, warmed OFF the IME main thread.
     *
     * The PC project measured a 5 ms "first full code" stall and fixed it by
     * pre-opening the dictionaries in the background. The phone had the same
     * shape of problem, only bigger: onCreate() -> DictEngine.open() used to
     * copy the 12 MB index + 1.7 MB prefix table and read both into a Vec on
     * the IME thread before the first key. Rust already owns the loaded data
     * in process-wide OnceLocks, so one warmed instance is safe to share with
     * every DictEngine in this process.
     */
    private static volatile NativeCore warmed;

    private boolean ready = false;
    private boolean baseReady = false;
    private boolean stateReady = false;

    private NativeCore() {}

    private static boolean ensureLoaded() {
        // v6.6.667: single process-wide load policy for cyime_core.
        return NativeLoader.cyimeCore();
    }

    /**
     * v6.6.675: true once cyime_core is usable (honours NativeLoader's 30s
     * retry window). Callers that replay persisted native state must not treat
     * a transient load failure as "state already consumed".
     */
    static boolean coreReady() {
        return ensureLoaded();
    }

    /** deploy() rewrote the on-device DB; the prebuilt index is now stale. */
    public static synchronized void disable(Context ctx) {
        disabled = true;
        // Any code-table change invalidates a device-rebuilt index too.
        try {
            PreferenceManager.getDefaultSharedPreferences(ctx)
                    .edit()
                    .putBoolean(SettingsActivity.KEY_NATIVE_DISABLED, true)
                    .putBoolean(SettingsActivity.KEY_NATIVE_REBUILT, false)
                    .apply();
        } catch (Exception ignored) {
        }
        // v6.6.683: a code-table rewrite is exactly when the user used to have
        // to tap 「重新启用 native 加速」 and then switch input methods. Arm the
        // debounced auto-rebuild so the native path comes back on its own and
        // takes effect in this process on the next keystroke.
        try {
            NativeAutoEnable.noteEdit(ctx.getApplicationContext());
        } catch (Throwable ignored) {
        }
    }

    /** Mark the filesDir index as device-rebuilt so open() keeps it. */
    public static synchronized void markRebuilt(Context ctx) {
        try {
            PreferenceManager.getDefaultSharedPreferences(ctx)
                    .edit()
                    .putBoolean(SettingsActivity.KEY_NATIVE_REBUILT, true)
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private static boolean isRebuilt(Context ctx) {
        try {
            return PreferenceManager.getDefaultSharedPreferences(ctx)
                    .getBoolean(SettingsActivity.KEY_NATIVE_REBUILT, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Recovery entry. Clears the persisted "native disabled" flag after the
     * built-in code table has been restored. Never call this directly: use
     * DictEngine.tryReenableNative(), which refuses to proceed unless the
     * prebuilt index and the DB still have the same row count.
     */
    public static synchronized void reenable(Context ctx) {
        disabled = false;
        try {
            PreferenceManager.getDefaultSharedPreferences(ctx)
                    .edit()
                    .putBoolean(SettingsActivity.KEY_NATIVE_DISABLED, false)
                    .putBoolean(SettingsActivity.KEY_NATIVE_REBUILT, false)
                    .apply();
        } catch (Exception ignored) {
        }
    }

    /**
     * Rebuilt-index recovery: clear the disabled flag but KEEP the rebuilt
     * marker so open() preserves the freshly generated filesDir index.
     */
    public static synchronized void reenableRebuilt(Context ctx) {
        disabled = false;
        try {
            PreferenceManager.getDefaultSharedPreferences(ctx)
                    .edit()
                    .putBoolean(SettingsActivity.KEY_NATIVE_DISABLED, false)
                    .apply();
        } catch (Exception ignored) {
        }
    }

    public static boolean isDisabled() { return disabled; }

    /**
     * v6.6.683: hot reload the rebuilt index / prefix table in THIS process.
     *
     * <p>Before this, a rebuilt index only took effect after switching input
     * methods or restarting: the Rust globals were OnceLocks set exactly once.
     * Now the index slot is swappable, so after the user deletes / reorders /
     * adds a candidate (which rebuilds the filesDir image) the very next
     * keystroke assembles from the new image.
     *
     * @return true when the index was swapped in. On failure the previously
     *         live index stays installed (fail-closed, never a stale mix).
     */
    public static synchronized boolean reloadNow(Context ctx) {
        if (!ensureLoaded()) return false;
        Context app = ctx.getApplicationContext();
        try {
            File idx = new File(app.getFilesDir(), ASSET);
            if (!idx.isFile()) return false;
            if (!nativeReload(idx.getPath())) return false;
            // Prefix table is optional: a missing/corrupt one must not undo an
            // index swap, so its result is ignored on purpose.
            try {
                File pfx = new File(app.getFilesDir(), PREFIX_ASSET);
                if (pfx.isFile()) nativeReloadPrefix(pfx.getPath());
            } catch (Throwable ignored) {
            }
            NativeCore w = warmed;
            if (w == null) {
                w = new NativeCore();
                w.ready = true;
                warmed = w;
            }
            w.ready = true;
            try {
                File pfx = new File(app.getFilesDir(), PREFIX_ASSET);
                w.baseReady = pfx.isFile();
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Non-blocking: only an already-warmed instance, NEVER loads anything. */
    public static NativeCore peek() { return warmed; }

    /**
     * Warm the native index in the CALLER's thread. Meant to be called once
     * from a background thread right after IME startup; afterwards every
     * open() (IME, settings, schema switch) is a single volatile read.
     */
    public static synchronized NativeCore warm(Context ctx) {
        NativeCore w = warmed;
        if (w != null) return w;
        NativeCore c = open(ctx);
        if (c != null) warmed = c;
        return c;
    }

    public static synchronized NativeCore open(Context ctx) {
        NativeCore w = warmed;
        if (w != null) return w;
        try {
            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(ctx);
            disabled = sp.getBoolean(SettingsActivity.KEY_NATIVE_DISABLED, false);
        } catch (Exception ignored) {
        }
        if (disabled || !ensureLoaded()) return null;
        boolean rebuilt = isRebuilt(ctx);
        try {
            File out = new File(ctx.getFilesDir(), ASSET);
            // A device-rebuilt index legitimately differs in size from the
            // shipped asset. Never overwrite it with the stale shipped copy.
            if (!rebuilt) {
                // v6.6.916: an update package omits unchanged heavy assets.
                // `len` stays -1 when the asset is absent -> keep the staged
                // copy if present; only a fresh device needs the APK bytes.
                long len = -1L;
                try {
                    InputStream probe = ctx.getAssets().open(ASSET);
                    try {
                        len = probe.available();
                    } finally {
                        probe.close();
                    }
                } catch (java.io.IOException missingInApk) {
                    if (!out.isFile()) {
                        // Fresh device with an update-only APK: nothing staged
                        // and nothing bundled. Fall through with out missing;
                        // nativeOpen() will fail and the caller degrades to
                        // the SQLite path with a clear state.
                        len = -2L;
                    }
                }
                if (len >= 0 && (!out.isFile() || (len > 0 && out.length() != len))) {
                    copyAsset(ctx, ASSET, out);
                }
            } else if (!out.isFile()) {
                // v6.6.676: only restore the shipped index when the on-device
                // table is still the shipped builtin with matching rows;
                // otherwise keep SQLite fallback (never serve stale rows for
                // a modified table).
                if (!shippedTableIntact(ctx)) return null;
                clearRebuilt(ctx);
                rebuilt = false;
                copyAsset(ctx, ASSET, out);
            }
            if (!nativeOpen(out.getPath())) {
                // v6.6.676: a corrupt/truncated rebuilt index self-heals only
                // for an intact shipped table; a modified table stays on the
                // SQLite path until the user rebuilds again.
                if (rebuilt && shippedTableIntact(ctx)) {
                    clearRebuilt(ctx);
                    rebuilt = false;
                    try { if (out.exists()) out.delete(); } catch (Throwable ignored) {}
                    copyAsset(ctx, ASSET, out);
                }
                if (!nativeOpen(out.getPath())) return null;
            }
            NativeCore c = new NativeCore();
            c.ready = true;
            // Optional acceleration: the offline prefix-completion table.
            // A missing/corrupt table must never be fatal -- `base()` then
            // returns null and DictEngine keeps using the SQLite path.
            try {
                File pfx = new File(ctx.getFilesDir(), PREFIX_ASSET);
                if (!rebuilt) {
                    // v6.6.916: absent prefix asset in an update package ->
                    // keep the device copy; never throw (prefix is optional).
                    long plen = -1L;
                    try {
                        InputStream pp = ctx.getAssets().open(PREFIX_ASSET);
                        try {
                            plen = pp.available();
                        } finally {
                            pp.close();
                        }
                    } catch (java.io.IOException missingInApk) {
                    }
                    if (plen >= 0 && (!pfx.isFile() || (plen > 0 && pfx.length() != plen))) {
                        copyAsset(ctx, PREFIX_ASSET, pfx);
                    }
                }
                // A rebuilt index without its own prefix table must not take
                // the stale shipped prefix; base() simply falls back to exact.
                c.baseReady = nativeOpenPrefix(pfx.getPath());
            } catch (Throwable ignored) {
                c.baseReady = false;
            }
            return c;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void copyAsset(Context ctx, String name, File dest)
            throws Exception {
        File tmp = new File(dest.getParentFile(), name + ".tmp");
        InputStream in = null;
        OutputStream os = null;
        try {
            in = ctx.getAssets().open(name);
            os = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (os != null) try { os.close(); } catch (Exception ignored) {}
        }
        // v6.6.675: rename(2) replaces atomically on Android; never delete the
        // previous good file first. Fall back to delete + rename only if the
        // filesystem refuses to replace.
        if (!tmp.renameTo(dest)) {
            if (!(dest.exists() && dest.delete() && tmp.renameTo(dest))) {
                throw new Exception("cannot install " + name);
            }
        }
    }

    /** v6.6.676: drop the rebuilt marker after falling back to shipped data. */
    private static void clearRebuilt(Context ctx) {
        try {
            PreferenceManager.getDefaultSharedPreferences(ctx)
                    .edit()
                    .putBoolean(SettingsActivity.KEY_NATIVE_REBUILT, false)
                    .apply();
        } catch (Exception ignored) {
        }
    }

    /**
     * v6.6.676: true only when the active schema is the built-in one, the
     * on-device DB is still the shipped builtin table (meta.source) and its
     * row count matches the shipped CYIMEIDX header. Only then may a bad
     * rebuilt index fall back to the shipped asset without stale rows.
     */
    private static boolean shippedTableIntact(Context ctx) {
        try {
            Context app = ctx.getApplicationContext();
            if (!SchemaStore.isBuiltinActive(app)) return false;
            File db = new File(app.getFilesDir(), "wubi98.db");
            if (!db.isFile() || !SchemaStore.isShippedBuiltin(db)) return false;
            long rows = -1L;
            SQLiteDatabase b = null;
            Cursor c = null;
            try {
                b = SQLiteDatabase.openDatabase(db.getPath(), null,
                        SQLiteDatabase.OPEN_READONLY);
                c = b.rawQuery("SELECT COUNT(*) FROM entries", null);
                if (c.moveToFirst()) rows = c.getLong(0);
            } finally {
                if (c != null) try { c.close(); } catch (Throwable ignored) {}
                if (b != null) try { b.close(); } catch (Throwable ignored) {}
            }
            return rows >= 0 && rows == DictEngine.shippedIndexRows(app);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * @return candidate texts in SQL order, or null when the caller must use
     *         the SQLite fallback. Never throws across the JNI boundary.
     */
    public String[] exact(String code, int limit) {
        if (!ready || disabled || code == null || code.isEmpty()) return null;
        try {
            return nativeExact(code, limit);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Exact + prefix-completion rows in one call.
     *
     * @return flat `[text, code, text, code, ...]`; a row whose code equals
     *         the input is an exact hit, otherwise it is a completion.
     *         null => caller MUST use the SQLite path.
     */
    public String[] base(String code) {
        if (!ready || !baseReady || disabled || code == null || code.isEmpty()) return null;
        try {
            return nativeBase(code);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public boolean ready() { return ready && !disabled; }

    /**
     * Push the Java UserState snapshot into the native pipeline. Called only
     * when the snapshot changes (user-DB write / TTL), never per keystroke.
     * A null blob or ANY failure disables the full-pipeline fast path.
     */
    public boolean setUserState(byte[] blob) {
        if (!ready || disabled || blob == null) {
            stateReady = false;
            try { nativeDisableState(); } catch (Throwable ignored) {}
            return false;
        }
        try {
            stateReady = nativeSetUserState(blob);
        } catch (Throwable ignored) {
            stateReady = false;
        }
        if (!stateReady) {
            try { nativeDisableState(); } catch (Throwable ignored) {}
        }
        return stateReady;
    }

    /**
     * The complete candidate list in ONE JNI call, transported as a single
     * UTF-8 byte[] (P3): the native side emits one array copy instead of ~44
     * NewStringUTF calls + an object array per keystroke, and we decode once
     * here. The byte[] is `null` only when the caller MUST fall back.
     *
     * @return flat `[text, code, comment, "1"/"0", ...]` per candidate, or
     *         null when the caller MUST use the Java/SQLite path.
     */
    public String[] candidates(String code, boolean commonOnly,
                               boolean showExtended) {
        if (!ready || !baseReady || !stateReady || disabled
                || code == null || code.isEmpty()) return null;
        try {
            byte[] raw = nativeCandidates(code, commonOnly, showExtended);
            if (raw == null) return null;
            return decodeCandidates(raw);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Decode the native wire format back into the flat
     * `[text, code, comment, "1"/"0", ...]` list. Fields are split by 0x02,
     * candidates by 0x03, and 0x01 escapes a literal 0x01/0x02/0x03. Bytes are
     * accumulated raw and decoded as UTF-8 only at field boundaries, so
     * multi-byte Chinese / emoji are never split into lone chars.
     */
    private static String[] decodeCandidates(byte[] raw) {
        if (raw == null || raw.length == 0) return null;
        ArrayList<String> out = new ArrayList<String>(raw.length / 4 + 4);
        byte[] field = new byte[64];
        int flen = 0;
        boolean esc = false;
        for (int i = 0; i < raw.length; i++) {
            int b = raw[i] & 0xFF;
            if (esc) {
                if (flen == field.length) field = Arrays.copyOf(field, flen * 2);
                field[flen++] = (byte) b;
                esc = false;
            } else if (b == ESC) {
                esc = true;
            } else if (b == REC_SEP || b == FIELD_SEP) {
                out.add(internField(field, flen));
                flen = 0;
            } else {
                if (flen == field.length) field = Arrays.copyOf(field, flen * 2);
                field[flen++] = (byte) b;
            }
        }
        out.add(internField(field, flen));
        return out.toArray(new String[out.size()]);
    }

    /**
     * v4.0.76: the four fields per candidate are text / code / comment / flag.
     * On a typical keystroke the flag is "0" or "1" and the comment is empty,
     * so allocating a fresh String for each of them meant ~2/3 of ALL String
     * objects created per key were duplicates of "", "0" or "1". Reusing the
     * constants removes them without changing a single character of output.
     */
    private static String internField(byte[] field, int len) {
        if (len == 0) return "";
        if (len == 1) {
            if (field[0] == '0') return "0";
            if (field[0] == '1') return "1";
        }
        return new String(field, 0, len, StandardCharsets.UTF_8);
    }

    private static final byte ESC = 0x01;
    private static final byte FIELD_SEP = 0x02;
    private static final byte REC_SEP = 0x03;

    private static native boolean nativeOpen(String path);
    private static native boolean nativeOpenPrefix(String path);
    /** v6.6.683: hot reload the index in THIS process (no IME switch). */
    private static native boolean nativeReload(String path);
    /** v6.6.683: hot reload the optional prefix table in THIS process. */
    private static native boolean nativeReloadPrefix(String path);
    @FastNative private static native String[] nativeBase(String code);
    private static native String[] nativeExact(String code, int limit);
    private static native boolean nativeSetUserState(byte[] blob);
    private static native void nativeDisableState();
    @FastNative private static native byte[] nativeCandidates(
            String code, boolean commonOnly, boolean showExtended);

    // ---- v4.0.141: pure-logic Rust fast path ----------------------------
    // CalcEngine / AmountCandidates call these FIRST. Unlike the index-backed
    // path above, these need NO open()/warm() -- only NativeLoader.cyimeCore() --
    // so they work from the very first keystroke. A null/empty answer means
    // "Rust unavailable OR expression invalid"; the Java callers then run
    // their frozen fallback, so functionality NEVER depends on the .so.
    public static String calcEval(String expr) {
        if (!ensureLoaded() || expr == null) return null;
        try { return nativeCalcEval(expr); } catch (Throwable ignored) { return null; }
    }

    public static String[] calcEvalTail(String before) {
        if (!ensureLoaded() || before == null) return null;
        try { return nativeCalcEvalTail(before); } catch (Throwable ignored) { return null; }
    }

    /** v6.6.907: degree-aware tail evaluation (whole scan lives in Rust). */
    public static String[] calcEvalTailDeg(String before, boolean deg) {
        if (!ensureLoaded() || before == null) return null;
        try { return nativeCalcEvalTailDeg(before, deg); } catch (Throwable ignored) { return null; }
    }

    // ---- v4.0.668: scientific evaluator fast path ----------------------
    // deg != 0 selects degree mode. Null means "Rust unavailable OR invalid";
    // SciEngine then runs its frozen Java fallback.
    public static String sciEval(String expr, boolean deg) {
        if (!ensureLoaded() || expr == null) return null;
        try { return nativeSciEval(expr, deg); } catch (Throwable ignored) { return null; }
    }

    /** v6.6.907: `SciEngine.needsSci` — pure-Rust scan (no Java fallback). */
    public static boolean sciNeeds(String expr) {
        if (!ensureLoaded() || expr == null) return false;
        try { return nativeSciNeeds(expr); } catch (Throwable ignored) { return false; }
    }

    /** v6.6.907: `SciEngine.isSciExprChar` — pure-Rust charset test. */
    public static boolean sciIsExprChar(char c) {
        if (!ensureLoaded()) return false;
        try { return nativeSciIsExprChar(c); } catch (Throwable ignored) { return false; }
    }

    public static String[] amountCandidates(String digits) {
        if (!ensureLoaded() || digits == null) return null;
        try { return nativeAmountCandidates(digits); } catch (Throwable ignored) { return null; }
    }

    public static String amountChinese(String digits, boolean upper) {
        if (!ensureLoaded() || digits == null) return null;
        try { return nativeAmountChinese(digits, upper); } catch (Throwable ignored) { return null; }
    }

    // ---- v4.0.666: SimpConverter pure-logic fast path ------------------
    // The t2s table is compiled into the .so, so this works from the very
    // first keystroke with no Context / no open()/warm(). Null means "Rust
    // unavailable"; the Java caller then runs its frozen fallback.
    public static String simpConvert(String text) {
        if (!ensureLoaded() || text == null) return null;
        try { return nativeSimpConvert(text); } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.6: pinyin flat-index engine (PinyinEngine) ----------------
    // PinyinEngine.load() hands the validated PYIDX01 blob over once; on
    // success Java drops its 10MB byte[]/int[] table and queries Rust.
    public static boolean pinyinLoad(byte[] data) {
        if (!ensureLoaded() || data == null) return false;
        try { return nativePinyinLoad(data); } catch (Throwable ignored) { return false; }
    }

    public static String[] pinyinQuery(String input, String scheme) {
        if (!ensureLoaded() || input == null || scheme == null) return null;
        try { return nativePinyinQuery(input, scheme); } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.8: pure-text P1 remainder (Symbols preset / StickyNotes) --
    // Flat [key, count, sym..., ...] rows; null means "Rust unavailable or
    // failed" so Symbols.java falls back to its frozen Java line parser.
    public static String[] symbolsParse(String text) {
        try {
            if (!ensureLoaded() || text == null) return null;
            return nativeSymbolsParse(text);
        } catch (Throwable ignored) { return null; }
    }

    // Null means "Rust unavailable or failed"; StickyNotes.sanitize then runs
    // its frozen javaSanitize() loop unchanged.
    public static String stickySanitize(String input) {
        try {
            if (!ensureLoaded() || input == null) return null;
            return nativeStickySanitize(input);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.9: English prefix dictionary (EnglishEngine) --------------
    // Returns the loaded word count (0 = Rust unavailable / empty table);
    // EnglishEngine then runs its frozen Java loader + binary search.
    public static int englishLoad(byte[] raw) {
        try {
            if (!ensureLoaded() || raw == null) return 0;
            return nativeEnglishLoad(raw);
        } catch (Throwable ignored) { return 0; }
    }

    // Flat word list; null means "Rust unavailable or failed".
    public static String[] englishQuery(String prefix, int limit) {
        try {
            if (!ensureLoaded() || prefix == null) return null;
            return nativeEnglishQuery(prefix, limit);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.10: ClipVault plaintext codec (serialize/deserialize) -----
    // Null means "Rust unavailable / failed"; ClipVault then runs its frozen
    // DataOutputStream / DataInputStream fallbacks.
    public static byte[] clipVaultEncode(List<String> recent, List<String> pinned) {
        try {
            if (!ensureLoaded()) return null;
            String[] r = recent == null ? new String[0]
                    : recent.toArray(new String[recent.size()]);
            String[] p = pinned == null ? new String[0]
                    : pinned.toArray(new String[pinned.size()]);
            return nativeClipVaultEncode(r, p);
        } catch (Throwable ignored) { return null; }
    }

    public static String[] clipVaultDecode(byte[] plain) {
        try {
            if (!ensureLoaded() || plain == null) return null;
            return nativeClipVaultDecode(plain);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.11: WubiSplit report / WubiEncoder / DrawQuality ----------
    // rows: 4 strings per code point [present, fullcode, pinyin, roots].
    // Null means "Rust unavailable / failed" -> WubiSplit.describeJava runs.
    public static String wubiDescribe(String word, String[] rows,
                                      String[] actualCodes, String autoCode) {
        try {
            if (!ensureLoaded() || word == null || rows == null || actualCodes == null) return null;
            return nativeWubiDescribe(word, rows, actualCodes,
                    autoCode == null ? "" : autoCode);
        } catch (Throwable ignored) { return null; }
    }

    // codes: [char0] | [char0, char1] | [char0, char1, char2] |
    // [char0, char1, char2, lastChar] full codes ("" = missing).
    /** v6.6.908: Freewb Dict 2.0 BLOB decoding (Rust `decode_freewb`). */
    public static String decodeFreewb(byte[] data) {
        if (!ensureLoaded() || data == null) return null;
        try { return nativeDecodeFreewb(data); } catch (Throwable ignored) { return null; }
    }

    /** v6.6.910: WubiEncoder.diagnose — reason when encoding fails. */
    public static String wubiDiagnose(String word, String[] codes) {
        if (!ensureLoaded() || word == null) return null;
        try { return nativeWubiDiagnose(word, codes); } catch (Throwable ignored) { return null; }
    }

    /** v6.6.910: DictLookup.looksLikeWordColumn — SQLite Word-column heuristic. */
    public static boolean dictLooksLikeWordColumn(String col) {
        if (!ensureLoaded() || col == null) return false;
        try { return nativeDictLooksLikeWordColumn(col); } catch (Throwable ignored) { return false; }
    }

    /** v6.6.910: SwipeConfig.allKeys — unique glyph keys across all pages. */
    public static String[] swipeAllKeys(int pages, boolean expanded) {
        if (!ensureLoaded()) return null;
        try { return nativeSwipeAllKeys(pages, expanded); } catch (Throwable ignored) { return null; }
    }

    public static String wubiEncode(String[] codes) {
        try {
            if (!ensureLoaded() || codes == null) return null;
            return nativeWubiEncode(codes);
        } catch (Throwable ignored) { return null; }
    }

    // DrawQuality: -1 means "Rust unavailable / failed" (Java fallback runs).
    public static int drawQualityNote(long nanos) {
        try {
            if (!ensureLoaded()) return -1;
            return nativeDrawQualityNote(nanos);
        } catch (Throwable ignored) { return -1; }
    }

    public static float drawQualityEma() {
        try {
            if (!ensureLoaded()) return Float.NaN;
            return nativeDrawQualityEma();
        } catch (Throwable ignored) { return Float.NaN; }
    }

    public static void drawQualityReset() {
        try {
            if (!ensureLoaded()) return;
            nativeDrawQualityReset();
        } catch (Throwable ignored) {}
    }

    // ---- v4.1.12: Rime schema / dict-header text parser (RimeSchema) -----
    // Flat header rows: [name, bodyStart, sawEnd, nCols, cols..., nImp, imps...].
    // Null means "Rust unavailable / failed" -> frozen Java parser runs.
    public static String[] rimeHeader(String text) {
        try {
            if (!ensureLoaded() || text == null) return null;
            return nativeRimeHeader(text);
        } catch (Throwable ignored) { return null; }
    }

    public static String[] rimeSchemaDicts(String text) {
        try {
            if (!ensureLoaded() || text == null) return null;
            return nativeRimeSchemaDicts(text);
        } catch (Throwable ignored) { return null; }
    }

    public static String rimeSchemaId(String text) {
        try {
            if (!ensureLoaded() || text == null) return null;
            return nativeRimeSchemaId(text);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.13: DictManager import / DictLookup names / SpeedMeter -----
    // Flat import rows: [text, code, weight, ...]. Null = fall back to Java.
    public static String[] dictImportParse(String text) {
        try {
            if (!ensureLoaded() || text == null) return null;
            return nativeDictImportParse(text);
        } catch (Throwable ignored) { return null; }
    }

    public static String[] dictSplitNames(String raw) {
        try {
            if (!ensureLoaded() || raw == null) return null;
            return nativeDictSplitNames(raw);
        } catch (Throwable ignored) { return null; }
    }

    public static String dictJoinNames(String[] names) {
        try {
            if (!ensureLoaded() || names == null) return null;
            return nativeDictJoinNames(names);
        } catch (Throwable ignored) { return null; }
    }

    public static String[] dictOrderNames(String[] all, String[] order) {
        try {
            if (!ensureLoaded() || all == null || order == null) return null;
            return nativeDictOrderNames(all, order);
        } catch (Throwable ignored) { return null; }
    }

    public static String[] dictSetDisabled(String[] cur, String name, boolean disabled) {
        try {
            if (!ensureLoaded() || cur == null || name == null) return null;
            return nativeDictSetDisabled(cur, name, disabled);
        } catch (Throwable ignored) { return null; }
    }

    public static String[] dictMove(String[] names, String name, int delta) {
        try {
            if (!ensureLoaded() || names == null || name == null) return null;
            return nativeDictMove(names, name, delta);
        } catch (Throwable ignored) { return null; }
    }

    public static boolean speedNote(int n, long now) {
        try {
            if (!ensureLoaded()) return false;
            return nativeSpeedNote(n, now);
        } catch (Throwable ignored) { return false; }
    }

    public static void speedReset() {
        try {
            if (!ensureLoaded()) return;
            nativeSpeedReset();
        } catch (Throwable ignored) {}
    }

    public static long speedIdleFor(long now) {
        try {
            if (!ensureLoaded()) return Long.MIN_VALUE;
            return nativeSpeedIdleFor(now);
        } catch (Throwable ignored) { return Long.MIN_VALUE; }
    }

    public static String speedBrief(long now) {
        try {
            if (!ensureLoaded()) return null;
            return nativeSpeedBrief(now);
        } catch (Throwable ignored) { return null; }
    }

    public static String speedDetail(long now) {
        try {
            if (!ensureLoaded()) return null;
            return nativeSpeedDetail(now);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.14: NativeIndexRebuilder images + SwipeConfig helpers ------
    // Packed rows -> [4B BE indexLen][CYIMEIDX][CYIMEPFX]. Null = Java fallback.
    public static byte[] indexBuild(byte[] packedRows) {
        try {
            if (!ensureLoaded() || packedRows == null) return null;
            return nativeIndexBuild(packedRows);
        } catch (Throwable ignored) { return null; }
    }

    public static String[] indexExact(byte[] blob, String code, int limit) {
        try {
            if (!ensureLoaded() || blob == null || code == null) return null;
            return nativeIndexExact(blob, code, limit);
        } catch (Throwable ignored) { return null; }
    }

    public static int swipeGroupOf(String key, int page) {
        try {
            if (!ensureLoaded() || key == null) return -1;
            return nativeSwipeGroupOf(key, page);
        } catch (Throwable ignored) { return -1; }
    }

    public static String[] swipeDefaults(int group, String key) {
        try {
            if (!ensureLoaded() || key == null) return null;
            return nativeSwipeDefaults(group, key);
        } catch (Throwable ignored) { return null; }
    }

    public static String swipeShortName(String action, int dir, String key, boolean pages) {
        try {
            if (!ensureLoaded() || action == null) return null;
            return nativeSwipeShortName(action, dir, key == null ? "" : key, pages);
        } catch (Throwable ignored) { return null; }
    }

    public static String swipeGroupName(int group) {
        try {
            if (!ensureLoaded()) return null;
            return nativeSwipeGroupName(group);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.15: WubiInputMethod text helpers + /xx symbol guide --------
    public static String asciiPunct(String s) {
        try {
            if (!ensureLoaded() || s == null) return null;
            return nativeAsciiPunct(s);
        } catch (Throwable ignored) { return null; }
    }

    public static String longPressAction(String label) {
        try {
            if (!ensureLoaded() || label == null) return null;
            return nativeLongPressAction(label);
        } catch (Throwable ignored) { return null; }
    }

    public static String notePreview(String value) {
        try {
            if (!ensureLoaded() || value == null) return null;
            return nativeNotePreview(value);
        } catch (Throwable ignored) { return null; }
    }

    public static int countChars(String s) {
        try {
            if (!ensureLoaded() || s == null) return -1;
            return nativeCountChars(s);
        } catch (Throwable ignored) { return -1; }
    }

    public static boolean symbolsSet(String[] flat) {
        try {
            if (!ensureLoaded() || flat == null) return false;
            return nativeSymbolsSet(flat);
        } catch (Throwable ignored) { return false; }
    }

    public static String[] symbolsCandidates(String code) {
        try {
            if (!ensureLoaded() || code == null) return null;
            return nativeSymbolsCandidates(code);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v6.6.902: \ guided 以形查音 tone-marked pinyin ------------------
    public static int zhuyinLoad(String raw) {
        try {
            if (!ensureLoaded() || raw == null) return 0;
            return nativeZhuyinLoad(raw);
        } catch (Throwable ignored) { return 0; }
    }

    public static String[] zhuyinAnnotate(String[] words) {
        try {
            if (!ensureLoaded() || words == null) return null;
            return nativeZhuyinAnnotate(words);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.16: DictEngine state blob encoder --------------------------
    public static byte[] stateEncode(String common, String[] deleted, String[] forceCommon,
                                     String[] forceExt, String[] adds, String[] perm,
                                     String[] learned, String[] pos) {
        try {
            if (!ensureLoaded() || common == null || deleted == null
                    || forceCommon == null || forceExt == null || adds == null
                    || perm == null || learned == null || pos == null) return null;
            return nativeStateEncode(common, deleted, forceCommon, forceExt,
                    adds, perm, learned, pos);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.17: SchemaStore registry.json reader -----------------------
    public static String[] registryItems(String text) {
        try {
            if (!ensureLoaded() || text == null) return null;
            return nativeRegistryItems(text);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.18: GlyphFit pure float helpers ----------------------------
    public static float glyphFitSize(float ascent, float descent, int availDp, float wantedSp) {
        try {
            if (!ensureLoaded()) return Float.NaN;
            return nativeGlyphFitSize(ascent, descent, availDp, wantedSp);
        } catch (Throwable ignored) { return Float.NaN; }
    }

    public static float glyphFitBaseline(float centreY, float ascent, float descent) {
        try {
            if (!ensureLoaded()) return Float.NaN;
            return nativeGlyphFitBaseline(centreY, ascent, descent);
        } catch (Throwable ignored) { return Float.NaN; }
    }

    // ---- v4.1.20: KeySkin colour maths -----------------------------------
    /** v6.6.915: `FlexCandidateView.applyCell` badge style (bg, fg, sizeSp). */
    public static int[] candBadgeStyle(int state) {
        if (!ensureLoaded()) return null;
        try { return nativeCandBadgeStyle(state); } catch (Throwable ignored) { return null; }
    }

    /** v6.6.915: `FlexCandidateView.applyCell` glow (color, radiusDp). */
    public static int[] candGlow(boolean highlighted) {
        if (!ensureLoaded()) return null;
        try { return nativeCandGlow(highlighted); } catch (Throwable ignored) { return null; }
    }

    /** v6.6.915: `KeySkin.skeuoStack` face colours (top, bottom). */
    public static int[] skuoFacePair(int base, float faceFactor, boolean function) {
        if (!ensureLoaded()) return null;
        try { return nativeSkuoFacePair(base, faceFactor, function); } catch (Throwable ignored) { return null; }
    }

    /** v6.6.915: `KeySkin.skeuoStack` layer insets (5 ints). */
    public static int[] skuoStackInsets(int e) {
        if (!ensureLoaded()) return null;
        try { return nativeSkuoStackInsets(e); } catch (Throwable ignored) { return null; }
    }

    /** v6.6.915: `KeySkin.skeuoStack` layer colours (shadow, light, stroke, sheen). */
    public static int[] skuoStackColors(int shadowA, int lightA, int base,
                                       float faceFactor, boolean function) {
        if (!ensureLoaded()) return null;
        try {
            return nativeSkuoStackColors(shadowA, lightA, base, faceFactor, function);
        } catch (Throwable ignored) { return null; }
    }

    /** v6.6.913: `KeySkin.gradientColorAt` — fixed 10-slot memo lookup in Rust. */
    public static int keySkinGradientColor(int theme, int level, float position) {
        try {
            if (!ensureLoaded()) return 0;
            return nativeKeySkinGradientColor(theme, level, position);
        } catch (Throwable ignored) { return 0; }
    }

    public static int keySkinKeyGlyph(int theme, float position, int level) {
        try {
            if (!ensureLoaded()) return 0;
            return nativeKeySkinKeyGlyph(theme, position, level);
        } catch (Throwable ignored) { return 0; }
    }

    public static int keySkinCandidateGlyph(int theme, float position, int level) {
        try {
            if (!ensureLoaded()) return 0;
            return nativeKeySkinCandidateGlyph(theme, position, level);
        } catch (Throwable ignored) { return 0; }
    }

    public static int[] keySkinGradientRamp(int theme, float position, int level) {
        try {
            if (!ensureLoaded()) return null;
            return nativeKeySkinGradientRamp(theme, position, level);
        } catch (Throwable ignored) { return null; }
    }

    public static int keySkinManipulate(int color, float factor) {
        try {
            if (!ensureLoaded()) return color;
            int r = nativeKeySkinManipulate(color, factor);
            return r == 0 ? color : r;
        } catch (Throwable ignored) { return color; }
    }

    public static int keySkinBlend(int colorA, int colorB, float k) {
        try {
            if (!ensureLoaded()) return colorA;
            int r = nativeKeySkinBlend(colorA, colorB, k);
            return r == 0 ? colorA : r;
        } catch (Throwable ignored) { return colorA; }
    }

    // ---- v4.1.21: scattered pure helpers -----------------------------------
    public static float visualWidth(String s) {
        try {
            if (!ensureLoaded() || s == null) return Float.NaN;
            return nativeVisualWidth(s);
        } catch (Throwable ignored) { return Float.NaN; }
    }

    public static String badgeNum(int n) {
        try {
            if (!ensureLoaded()) return null;
            return nativeBadgeNum(n);
        } catch (Throwable ignored) { return null; }
    }

    public static float columnRatio(int index, int count) {
        try {
            if (!ensureLoaded()) return Float.NaN;
            return nativeColumnRatio(index, count);
        } catch (Throwable ignored) { return Float.NaN; }
    }

    public static long mix64(long h, long v) {
        try {
            if (!ensureLoaded()) return h;
            return nativeMix64(h, v);
        } catch (Throwable ignored) { return h; }
    }

    public static long hashOf(String s) {
        try {
            if (!ensureLoaded() || s == null) return 0L;
            return nativeHashOf(s);
        } catch (Throwable ignored) { return 0L; }
    }

    public static String prefixUpper(String code) {
        try {
            if (!ensureLoaded() || code == null) return null;
            return nativePrefixUpper(code);
        } catch (Throwable ignored) { return null; }
    }

    public static int resultCodeHash(String code) {
        try {
            if (!ensureLoaded() || code == null) return 0;
            return nativeResultCodeHash(code);
        } catch (Throwable ignored) { return 0; }
    }

    // ---- v6.6.666: key layouts + ASR text ----------------------------------
    public static String[][] keyLayoutRows(int page, boolean expanded) {
        try {
            if (!ensureLoaded()) return null;
            return nativeKeyLayoutRows(page, expanded);
        } catch (Throwable ignored) { return null; }
    }

    public static String keyLayoutPageName(int page) {
        try {
            if (!ensureLoaded()) return null;
            return nativeKeyLayoutPageName(page);
        } catch (Throwable ignored) { return null; }
    }

    public static String normalizeAsrText(String text) {
        try {
            if (!ensureLoaded() || text == null) return null;
            return nativeNormalizeAsrText(text);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v4.1.22: render-side pure maths -----------------------------------
    public static int[] ballTexture(int n) {
        try {
            if (!ensureLoaded()) return null;
            return nativeBallTexture(n);
        } catch (Throwable ignored) { return null; }
    }

    public static int[] shadowTexture(int n) {
        try {
            if (!ensureLoaded()) return null;
            return nativeShadowTexture(n);
        } catch (Throwable ignored) { return null; }
    }

    public static int[] puaSpans(String text) {
        try {
            if (!ensureLoaded() || text == null) return null;
            return nativePuaSpans(text);
        } catch (Throwable ignored) { return null; }
    }

    public static long sizeCacheKey(String s, int tfId, int baseBits, int sdBits, int maxTextW) {
        try {
            if (!ensureLoaded() || s == null) return 0L;
            return nativeCandidateSizeKey(s, tfId, baseBits, sdBits, maxTextW);
        } catch (Throwable ignored) { return 0L; }
    }

    // v6.6.670 (P1-2/P1-3): local N-gram next-word prediction + persistence.
    public static void predictLearn(String prev, String next, long nowMs) {
        try {
            if (!ensureLoaded() || prev == null || next == null) return;
            nativePredictLearn(prev, next, nowMs);
        } catch (Throwable ignored) {}
    }

    public static String[] predictQuery(String context, long nowMs, int limit) {
        try {
            if (!ensureLoaded() || context == null) return null;
            return nativePredictQuery(context, nowMs, limit);
        } catch (Throwable ignored) { return null; }
    }

    public static String predictExport() {
        try {
            if (!ensureLoaded()) return null;
            return nativePredictExport();
        } catch (Throwable ignored) { return null; }
    }

    public static boolean predictImport(String data) {
        try {
            if (!ensureLoaded() || data == null) return false;
            return nativePredictImport(data);
        } catch (Throwable ignored) { return false; }
    }

    // v6.6.667 (P2): CandidateStyle pure numeric helpers (native-only).
    public static float candidateDisplayScale(int wDp, int swDp) {
        try {
            if (!ensureLoaded()) return 1.0f;
            return nativeCandidateDisplayScale(wDp, swDp);
        } catch (Throwable ignored) { return 1.0f; }
    }

    public static float candidateTextSize(int raw, float scale) {
        try {
            if (!ensureLoaded()) return 26.0f;
            return nativeCandidateTextSize(raw, scale);
        } catch (Throwable ignored) { return 26.0f; }
    }

    public static int candidateFontIndex(int v) {
        try {
            if (!ensureLoaded()) return 0;
            return nativeCandidateFontIndex(v);
        } catch (Throwable ignored) { return 0; }
    }

    public static int candidateGroupSize(int v) {
        try {
            if (!ensureLoaded()) return 20;
            return nativeCandidateGroupSize(v);
        } catch (Throwable ignored) { return 20; }
    }

    public static int candidateColumns(int v) {
        try {
            if (!ensureLoaded()) return 3;
            return nativeCandidateColumns(v);
        } catch (Throwable ignored) { return 3; }
    }

    public static int candidateRows(int v) {
        try {
            if (!ensureLoaded()) return 6;
            return nativeCandidateRows(v);
        } catch (Throwable ignored) { return 6; }
    }

    public static long candidateCustomStamp(long lastModified, long length) {
        try {
            if (!ensureLoaded()) return Long.MIN_VALUE;
            return nativeCandidateCustomStamp(lastModified, length);
        } catch (Throwable ignored) { return Long.MIN_VALUE; }
    }

    private static native boolean nativePinyinLoad(byte[] data);
    private static native String[] nativeSymbolsParse(String text);
    private static native String nativeStickySanitize(String input);
    private static native int nativeEnglishLoad(byte[] raw);
    private static native String[] nativeEnglishQuery(String prefix, int limit);
    private static native byte[] nativeClipVaultEncode(String[] recent, String[] pinned);
    private static native String[] nativeClipVaultDecode(byte[] plain);
    private static native String nativeWubiDescribe(String word, String[] rows,
                                                     String[] actualCodes, String autoCode);
    private static native String nativeWubiEncode(String[] codes);
    private static native String nativeWubiDiagnose(String word, String[] codes);
    private static native boolean nativeDictLooksLikeWordColumn(String col);
    private static native String[] nativeSwipeAllKeys(int pages, boolean expanded);
    private static native String nativeDecodeFreewb(byte[] data);
    private static native int nativeDrawQualityNote(long nanos);
    private static native float nativeDrawQualityEma();
    private static native void nativeDrawQualityReset();
    private static native String[] nativeRimeHeader(String text);
    private static native String[] nativeRimeSchemaDicts(String text);
    private static native String nativeRimeSchemaId(String text);
    private static native String[] nativeDictImportParse(String text);
    private static native String[] nativeDictSplitNames(String raw);
    private static native String nativeDictJoinNames(String[] names);
    private static native String[] nativeDictOrderNames(String[] all, String[] order);
    private static native String[] nativeDictSetDisabled(String[] cur, String name, boolean disabled);
    private static native String[] nativeDictMove(String[] names, String name, int delta);
    private static native boolean nativeSpeedNote(int n, long now);
    private static native void nativeSpeedReset();
    private static native long nativeSpeedIdleFor(long now);
    private static native String nativeSpeedBrief(long now);
    private static native String nativeSpeedDetail(long now);
    private static native String[] nativePinyinQuery(String input, String scheme);
    private static native String nativeCalcEval(String expr);
    private static native String[] nativeCalcEvalTail(String before);
    private static native String[] nativeCalcEvalTailDeg(String before, boolean deg);
    private static native String nativeSciEval(String expr, boolean deg);
    private static native boolean nativeSciNeeds(String expr);
    private static native boolean nativeSciIsExprChar(char c);
    private static native String[] nativeAmountCandidates(String digits);
    private static native String nativeAmountChinese(String digits, boolean upper);
    private static native String nativeSimpConvert(String text);
    private static native byte[] nativeIndexBuild(byte[] packedRows);
    private static native String[] nativeIndexExact(byte[] blob, String code, int limit);
    private static native int nativeSwipeGroupOf(String key, int page);
    private static native String[] nativeSwipeDefaults(int group, String key);
    private static native String nativeSwipeShortName(String action, int dir,
                                                      String key, boolean pages);
    private static native String nativeSwipeGroupName(int group);
    private static native String nativeAsciiPunct(String s);
    private static native String nativeLongPressAction(String label);
    private static native String nativeNotePreview(String value);
    private static native int nativeCountChars(String s);
    private static native boolean nativeSymbolsSet(String[] flat);
    private static native String[] nativeSymbolsCandidates(String code);
    private static native int nativeZhuyinLoad(String raw);
    private static native String[] nativeZhuyinAnnotate(String[] words);
    private static native byte[] nativeStateEncode(String common, String[] deleted,
            String[] forceCommon, String[] forceExt, String[] adds, String[] perm,
            String[] learned, String[] pos);
    private static native String[] nativeRegistryItems(String text);
    private static native float nativeGlyphFitSize(float ascent, float descent,
                                                   int availDp, float wantedSp);
    private static native float nativeGlyphFitBaseline(float centreY, float ascent, float descent);
    private static native int nativeKeySkinKeyGlyph(int theme, float position, int level);
    private static native int nativeKeySkinGradientColor(int theme, int level, float position);
    private static native int[] nativeCandBadgeStyle(int state);
    private static native int[] nativeCandGlow(boolean highlighted);
    private static native int[] nativeSkuoFacePair(int base, float faceFactor, boolean function);
    private static native int[] nativeSkuoStackInsets(int e);
    private static native int[] nativeSkuoStackColors(int shadowA, int lightA, int base,
            float faceFactor, boolean function);
    private static native int nativeKeySkinCandidateGlyph(int theme, float position, int level);
    private static native int[] nativeKeySkinGradientRamp(int theme, float position, int level);
    private static native int nativeKeySkinManipulate(int color, float factor);
    private static native int nativeKeySkinBlend(int colorA, int colorB, float k);
    private static native float nativeVisualWidth(String text);
    private static native String nativeBadgeNum(int n);
    private static native float nativeColumnRatio(int index, int count);
    private static native long nativeMix64(long h, long v);
    private static native long nativeHashOf(String text);
    private static native String nativePrefixUpper(String code);
    private static native int nativeResultCodeHash(String code);
    private static native int[] nativeBallTexture(int n);
    private static native int[] nativeShadowTexture(int n);
    private static native int[] nativePuaSpans(String text);
    private static native long nativeCandidateSizeKey(String s, int tfId, int baseBits,
                                                  int sdBits, int maxTextW);
    private static native String[][] nativeKeyLayoutRows(int page, boolean expanded);
    private static native String nativeKeyLayoutPageName(int page);
    private static native String nativeNormalizeAsrText(String text);
    private static native float nativeCandidateDisplayScale(int wDp, int swDp);
    private static native float nativeCandidateTextSize(int raw, float scale);
    private static native int nativeCandidateFontIndex(int v);
    private static native int nativeCandidateGroupSize(int v);
    private static native int nativeCandidateColumns(int v);
    private static native int nativeCandidateRows(int v);
    private static native long nativeCandidateCustomStamp(long lastModified, long length);
    // v6.6.670 (P1-2/P1-3): local N-gram next-word prediction.
    private static native void nativePredictLearn(String prev, String next, long nowMs);
    private static native String[] nativePredictQuery(String context, long nowMs, int limit);
    private static native String nativePredictExport();
    private static native boolean nativePredictImport(String data);

    // ---- v6.6.899: clipboard shape filter + digest, card layout signature ----
    public static boolean looksSensitiveClip(String s) {
        try {
            if (!ensureLoaded() || s == null) return false;
            return nativeLooksSensitiveClip(s);
        } catch (Throwable ignored) { return false; }
    }

    public static String clipDigest(String s) {
        try {
            if (!ensureLoaded() || s == null) return null;
            return nativeClipDigest(s);
        } catch (Throwable ignored) { return null; }
    }

    public static long followCardSignature(long contentSig, int widthCapPx, int heightCapPx,
                                           int styleGen, int chipsMaxH) {
        try {
            if (!ensureLoaded()) return 0L;
            return nativeFollowCardSignature(contentSig, widthCapPx, heightCapPx,
                    styleGen, chipsMaxH);
        } catch (Throwable ignored) { return 0L; }
    }

    public static String displayLabel(String k, boolean chineseMode, int page, boolean sciDeg) {
        try {
            if (!ensureLoaded() || k == null) return k;
            String r = nativeDisplayLabel(k, chineseMode, page, sciDeg);
            return r != null ? r : k;
        } catch (Throwable ignored) { return k; }
    }

    // ---- v6.6.899: SwipeConfig.actionsFor override resolution ----
    public static String[] swipeResolveActions(String[] builtin, int group, String key,
                                               boolean perKey, String[] overrides) {
        try {
            if (!ensureLoaded() || builtin == null || key == null) return null;
            return nativeSwipeResolveActions(builtin, group, key, perKey,
                    overrides == null ? new String[0] : overrides);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v6.6.899: Symbols.merge (chained preset merge) ----
    public static String[] symbolsMerge(String[] dst, String[] add) {
        try {
            if (!ensureLoaded() || dst == null) return null;
            return nativeSymbolsMerge(dst, add == null ? new String[0] : add);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v6.6.899: ImportGuard.bounded status truncation ----
    public static String boundedStatus(String msg, int max) {
        try {
            if (!ensureLoaded() || msg == null) return msg;
            return nativeBoundedStatus(msg, max);
        } catch (Throwable ignored) { return msg; }
    }

    // ---- v6.6.899: DictEngine.sinkLearnedWords stable partition ----
    public static int[] sinkLearned(String[] texts, boolean[] userAdded, String[] learned) {
        try {
            if (!ensureLoaded() || texts == null || learned == null || learned.length == 0) return null;
            String[] flags = new String[texts.length];
            for (int i = 0; i < texts.length; i++) {
                flags[i] = (userAdded != null && i < userAdded.length && userAdded[i])
                        ? "1" : "0";
            }
            int[] r = nativeSinkLearned(texts, flags, learned);
            return r != null && r.length > 0 ? r : null;
        } catch (Throwable ignored) { return null; }
    }

    // ---- v6.6.899: DictEngine common/extended filter loop ----
    public static int[] filterCommon(String[] texts, boolean[] userAdded,
                                     String[] deleted, String[] forceCommon,
                                     String[] forceExt, String[] commonSet,
                                     boolean commonOnly, boolean showExtended) {
        try {
            if (!ensureLoaded() || texts == null) return null;
            String[] flags = new String[texts.length];
            for (int i = 0; i < texts.length; i++) {
                flags[i] = (userAdded != null && i < userAdded.length && userAdded[i])
                        ? "1" : "0";
            }
            return nativeFilterCommon(texts, flags,
                    deleted == null ? new String[0] : deleted,
                    forceCommon == null ? new String[0] : forceCommon,
                    forceExt == null ? new String[0] : forceExt,
                    commonSet == null ? new String[0] : commonSet,
                    commonOnly, showExtended);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v6.6.899: StickyNotes slot order / add target / touch ----
    public static int[] stickySlotOrder(int[] raw) {
        try {
            if (!ensureLoaded()) return null;
            return nativeStickySlotOrder(raw == null ? new int[0] : raw);
        } catch (Throwable ignored) { return null; }
    }

    public static int stickyAddTarget(int[] order, String[] slots) {
        try {
            if (!ensureLoaded() || order == null || slots == null) return -1;
            return nativeStickyAddTarget(order, slots);
        } catch (Throwable ignored) { return -1; }
    }

    public static int[] stickyTouchOrder(int[] order, int slot, boolean pinNew) {
        try {
            if (!ensureLoaded() || order == null) return null;
            return nativeStickyTouchOrder(order, slot, pinNew);
        } catch (Throwable ignored) { return null; }
    }

    // ---- v6.6.899: KeySkin.skeuoBaseColor cold-metal tint ----
    public static int keySkinSkeuoBase(int level, boolean gradientEnabled,
                                       float position, boolean function) {
        try {
            if (!ensureLoaded()) return 0;
            return nativeKeySkinSkeuoBase(level, gradientEnabled, position, function);
        } catch (Throwable ignored) { return 0; }
    }

    // ---- v6.6.899 (batch 4): floating-card geometry + candidate grid ----
    public static boolean farFieldEditor(boolean cursorValid, int screenHpx, int keyboardHpx,
                                         float editorBottom, float cursorScreenY,
                                         int dp36, int dp180) {
        try {
            if (!ensureLoaded()) return false;
            return nativeFarFieldEditor(cursorValid, screenHpx, keyboardHpx,
                    editorBottom, cursorScreenY, dp36, dp180);
        } catch (Throwable ignored) { return false; }
    }

    public static int autoHeadroomNeeded(int screenHpx, int keyboardHpx, float cursorScreenY,
                                         int cardBudgetPx, int gapPx, int minPx, int maxPx) {
        try {
            if (!ensureLoaded()) return minPx;
            return nativeAutoHeadroomNeeded(screenHpx, keyboardHpx, cursorScreenY,
                    cardBudgetPx, gapPx, minPx, maxPx);
        } catch (Throwable ignored) { return minPx; }
    }

    public static int farFieldReachPct(int v) {
        try {
            if (!ensureLoaded()) return 45;
            return nativeFarFieldReachPct(v);
        } catch (Throwable ignored) { return 45; }
    }

    public static int farFieldCeiling(int physicalCap, int screenHpx, int reachPct) {
        try {
            if (!ensureLoaded()) return physicalCap;
            return nativeFarFieldCeiling(physicalCap, screenHpx, reachPct);
        } catch (Throwable ignored) { return physicalCap; }
    }

    public static int farFieldTarget(int screenHpx, int keyboardHpx, float editorBottom,
                                     boolean cursorValid, float cursorScreenY, int dp36,
                                     int fieldGapPx, int ceiling, int fixedPx) {
        try {
            if (!ensureLoaded()) return fixedPx;
            return nativeFarFieldTarget(screenHpx, keyboardHpx, editorBottom, cursorValid,
                    cursorScreenY, dp36, fieldGapPx, ceiling, fixedPx);
        } catch (Throwable ignored) { return fixedPx; }
    }

    public static int farFieldAuto(int screenHpx, int keyboardHpx, float editorBottom,
                                   int noCursorFieldPx, int fieldGapPx, int fixedPx,
                                   int physicalCap) {
        try {
            if (!ensureLoaded()) return fixedPx;
            return nativeFarFieldAuto(screenHpx, keyboardHpx, editorBottom,
                    noCursorFieldPx, fieldGapPx, fixedPx, physicalCap);
        } catch (Throwable ignored) { return fixedPx; }
    }

    /** v6.6.913: `WubiInputMethod.fixedHeadroomPx` — 60% cap, 80dp floor. */
    public static int followFixedHeadroom(int presetDp, int screenHLive, int dp80) {
        if (!ensureLoaded()) return dp80;
        try {
            return nativeFollowFixedHeadroom(presetDp, screenHLive, dp80);
        } catch (Throwable ignored) { return dp80; }
    }

    /** v6.6.913: `WubiInputMethod.panelHeadroomPx` — panel+raise, capped, 16dp floor. */
    public static int followPanelHeadroom(int panelH, int raisePx, int physicalCapPx, int dp16) {
        if (!ensureLoaded()) return dp16;
        try {
            return nativeFollowPanelHeadroom(panelH, raisePx, physicalCapPx, dp16);
        } catch (Throwable ignored) { return dp16; }
    }

    public static int followPhysicalCap(int screenHpx, int screenHLive, int keyboardHpx,
                                        int dp24, boolean compact, int dp72, int fixedPx) {
        try {
            if (!ensureLoaded()) return fixedPx;
            return nativeFollowPhysicalCap(screenHpx, screenHLive, keyboardHpx,
                    dp24, compact, dp72, fixedPx);
        } catch (Throwable ignored) { return fixedPx; }
    }

    public static boolean followCompactDisplay(int screenHpx, int keyboardHpx, int dp700) {
        try {
            if (!ensureLoaded()) return screenHpx < dp700;
            return nativeFollowCompactDisplay(screenHpx, keyboardHpx, dp700);
        } catch (Throwable ignored) { return screenHpx < dp700; }
    }

    public static int followCardAlpha(float top, float safeTop, float h, float kbTop) {
        try {
            if (!ensureLoaded()) return 0xFF;
            return nativeFollowCardAlpha(top, safeTop, h, kbTop);
        } catch (Throwable ignored) { return 0xFF; }
    }

    /** v6.6.899 (batch 6): fill badge label + dim flag for a whole
     *  candidate strip in ONE JNI call (replaces 2*n per-candidate calls). */
    public static void candChipBatch(java.util.List<String> texts, int groupStart,
                                     int count, String[] labels, boolean[] dims) {
        if (labels == null || dims == null || count <= 0) return;
        try {
            if (!ensureLoaded() || texts == null) return;
            String[] in = new String[count];
            for (int i = 0; i < count; i++) {
                int idx = groupStart + i;
                in[i] = (idx >= 0 && idx < texts.size()) ? texts.get(idx) : "";
            }
            byte[] batch = nativeCandChipBatch(in);
            if (batch == null || batch.length < 4) return;
            int n = (batch[0] & 0xFF) | ((batch[1] & 0xFF) << 8)
                    | ((batch[2] & 0xFF) << 16) | ((batch[3] & 0xFF) << 24);
            int pos = 4;
            int limit = batch.length - 4;
            for (int i = 0; i < n && i < count; i++) {
                if (pos + 3 > limit) break;
                dims[i] = batch[pos] != 0;
                int len = (batch[pos + 1] & 0xFF) | ((batch[pos + 2] & 0xFF) << 8);
                int start = pos + 3;
                if (len > 0 && start + len <= limit) {
                    labels[i] = utf8(batch, start, len);
                }
                pos = start + len;
            }
        } catch (Throwable ignored) { }
    }

    /** v6.6.913: `FlexCandidateView.vpadDp` — folded vpad (12dp floor). */
    public static int candCellVpadDp(int baseVpadDp, float displayScale) {
        if (!ensureLoaded()) return 12;
        try {
            return nativeCandCellVpadDp(baseVpadDp, displayScale);
        } catch (Throwable ignored) { return 12; }
    }

    /** v6.6.913: `FlexCandidateView.lineHeightDp` — size*1.4 floor vs measured. */
    public static int candLineHeightDp(float sizeSp, int measuredDp) {
        if (!ensureLoaded()) return measuredDp;
        try {
            return nativeCandLineHeightDp(sizeSp, measuredDp);
        } catch (Throwable ignored) { return measuredDp; }
    }

    /** v6.6.913: `FlexCandidateView.rowHeightDp` — row total (24dp floor). */
    public static int candRowHeightDp(int lineDp, int vpadDp, int marginDp, int dp24) {
        if (!ensureLoaded()) return dp24;
        try {
            return nativeCandRowHeightDp(lineDp, vpadDp, marginDp, dp24);
        } catch (Throwable ignored) { return dp24; }
    }

    public static float candFitFactor(float vw) {
        try {
            if (!ensureLoaded()) return 1.0f;
            return nativeCandFitFactor(vw);
        } catch (Throwable ignored) { return 1.0f; }
    }

    private static String utf8(byte[] b, int off, int len) {
        try {
            return new String(b, off, len, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return null;
        }
    }

    public static int[] candFlowGrid(int[] cells, int paddingLeft, int paddingTop,
                                     int paddingRight, int paddingBottom, int width,
                                     int maxColumns, boolean topTight,
                                     int minContentHeight) {
        try {
            if (!ensureLoaded() || cells == null) return null;
            return nativeCandFlowGrid(cells, paddingLeft, paddingTop, paddingRight,
                    paddingBottom, width, maxColumns, topTight, minContentHeight);
        } catch (Throwable ignored) { return null; }
    }

    private static native boolean nativeLooksSensitiveClip(String s);
    private static native String nativeClipDigest(String s);
    private static native long nativeFollowCardSignature(long contentSig, int widthCapPx,
            int heightCapPx, int styleGen, int chipsMaxH);
    private static native String nativeDisplayLabel(String k, boolean chineseMode,
            int page, boolean sciDeg);
    private static native String[] nativeSwipeResolveActions(String[] builtin, int group,
            String key, boolean perKey, String[] overrides);
    private static native String[] nativeSymbolsMerge(String[] dst, String[] add);
    private static native String nativeBoundedStatus(String msg, int max);
    private static native int[] nativeSinkLearned(String[] texts, String[] userAdded,
            String[] learned);
    private static native int[] nativeFilterCommon(String[] texts, String[] userAdded,
            String[] deleted, String[] forceCommon, String[] forceExt, String[] commonSet,
            boolean commonOnly, boolean showExtended);
    private static native int[] nativeStickySlotOrder(int[] raw);
    private static native int nativeStickyAddTarget(int[] order, String[] slots);
    private static native int[] nativeStickyTouchOrder(int[] order, int slot, boolean pinNew);
    // ---- v6.6.899 (batch 5): remaining UI/editor pure decisions ----
    public static boolean uiIsPrivateEditor(boolean infoPresent, int imeOptions, int inputType) {
        try {
            if (!ensureLoaded()) return false;
            return nativeUiIsPrivateEditor(infoPresent, imeOptions, inputType);
        } catch (Throwable ignored) { return false; }
    }

    public static boolean uiComputeSplit(int mode, int screenWDp, int smallestWDp, int liveWDp) {
        try {
            if (!ensureLoaded()) return mode == 1;
            return nativeUiComputeSplit(mode, screenWDp, smallestWDp, liveWDp);
        } catch (Throwable ignored) { return mode == 1; }
    }

    public static int uiSplitGapPx(boolean splitMode, int liveWPx, int dp70, int dp240) {
        try {
            if (!ensureLoaded()) return splitMode ? dp70 : 0;
            return nativeUiSplitGapPx(splitMode, liveWPx, dp70, dp240);
        } catch (Throwable ignored) { return splitMode ? dp70 : 0; }
    }

    public static int uiAutoHeightCapDp(int screenHDp, int minKbDp) {
        try {
            if (!ensureLoaded()) return 320;
            return nativeUiAutoHeightCapDp(screenHDp, minKbDp);
        } catch (Throwable ignored) { return 320; }
    }

    public static int uiSavedHeightDp(boolean hasPref, int prefDp, int screenHDp,
                                      int smallestWDp, int minKbDp, int defaultKbDp,
                                      int capDp) {
        try {
            if (!ensureLoaded()) return defaultKbDp;
            return nativeUiSavedHeightDp(hasPref, prefDp, screenHDp, smallestWDp,
                    minKbDp, defaultKbDp, capDp);
        } catch (Throwable ignored) { return defaultKbDp; }
    }

    public static float uiGlyphTextSize(int heightDp, int rows, int scalePct,
                                        boolean folded, boolean letterPage, int wDp,
                                        int cols) {
        try {
            if (!ensureLoaded()) return 18.0f;
            return nativeUiGlyphTextSize(heightDp, rows, scalePct, folded, letterPage,
                    wDp, cols);
        } catch (Throwable ignored) { return 18.0f; }
    }

    public static float uiLabelTextSize(int len, float glyph, boolean folded, int page,
                                        int wDp, int cols, int heightDp, int rows) {
        try {
            if (!ensureLoaded()) return 18.0f;
            return nativeUiLabelTextSize(len, glyph, folded, page, wDp, cols, heightDp, rows);
        } catch (Throwable ignored) { return 18.0f; }
    }

    public static int[] uiPanelRestore(int parentW, int parentH, int w, int x, int y, int h,
                                       int dp220, int dp16, int dp4, int dp60, int dp150,
                                       int dp620) {
        try {
            if (!ensureLoaded()) return null;
            return nativeUiPanelRestore(parentW, parentH, w, x, y, h, dp220, dp16, dp4,
                    dp60, dp150, dp620);
        } catch (Throwable ignored) { return null; }
    }

    public static int uiPanelDragX(int startLeft, int dx, int panelW, int parentW) {
        try {
            if (!ensureLoaded()) return startLeft + dx;
            return nativeUiPanelDragX(startLeft, dx, panelW, parentW);
        } catch (Throwable ignored) { return startLeft + dx; }
    }

    public static int uiPanelDragY(int startTop, int dy, int parentH, int dp60) {
        try {
            if (!ensureLoaded()) return startTop + dy;
            return nativeUiPanelDragY(startTop, dy, parentH, dp60);
        } catch (Throwable ignored) { return startTop + dy; }
    }

    public static int uiPanelResizeW(int startW, int dx, int left, int parentW, int dp220) {
        try {
            if (!ensureLoaded()) return startW + dx;
            return nativeUiPanelResizeW(startW, dx, left, parentW, dp220);
        } catch (Throwable ignored) { return startW + dx; }
    }

    public static int uiPanelResizeH(int startH, int dy, int dp180, int dp620) {
        try {
            if (!ensureLoaded()) return startH + dy;
            return nativeUiPanelResizeH(startH, dy, dp180, dp620);
        } catch (Throwable ignored) { return startH + dy; }
    }

    public static boolean uiDelSwipe(float dx, float dy, int dp40) {
        try {
            if (!ensureLoaded()) return false;
            return nativeUiDelSwipe(dx, dy, dp40);
        } catch (Throwable ignored) { return false; }
    }

    public static String uiClockFormatTime(int hour24, int minute, boolean is24h) {
        try {
            if (!ensureLoaded()) return null;
            return nativeUiClockFormatTime(hour24, minute, is24h);
        } catch (Throwable ignored) { return null; }
    }

    public static long uiClockMinuteDelay(long nowMs) {
        try {
            if (!ensureLoaded()) return 60000L;
            return nativeUiClockMinuteDelay(nowMs);
        } catch (Throwable ignored) { return 60000L; }
    }

    public static boolean uiAutoDebounce(long editSeq, long rebuiltSeq, long nowMs,
                                         long firstPendingAt, long debounceMs,
                                         long maxCoalesceMs) {
        try {
            if (!ensureLoaded()) return true;
            return nativeUiAutoDebounce(editSeq, rebuiltSeq, nowMs, firstPendingAt,
                    debounceMs, maxCoalesceMs);
        } catch (Throwable ignored) { return true; }
    }

    public static boolean uiJobAdmit(int pending, int maxPending) {
        try {
            if (!ensureLoaded()) return pending < maxPending;
            return nativeUiJobAdmit(pending, maxPending);
        } catch (Throwable ignored) { return pending < maxPending; }
    }

    public static int uiClipAccept(int textLen, int minLen, int maxLen) {
        try {
            if (!ensureLoaded()) return textLen >= minLen ? Math.min(textLen, maxLen) : -1;
            return nativeUiClipAccept(textLen, minLen, maxLen);
        } catch (Throwable ignored) { return textLen >= minLen ? Math.min(textLen, maxLen) : -1; }
    }

    public static int uiClipEvictCount(int lenBefore, int capacity) {
        try {
            if (!ensureLoaded()) return Math.max(0, lenBefore + 1 - capacity);
            return nativeUiClipEvictCount(lenBefore, capacity);
        } catch (Throwable ignored) { return Math.max(0, lenBefore + 1 - capacity); }
    }

    private static native boolean nativeFarFieldEditor(boolean cursorValid, int screenHpx,
            int keyboardHpx, float editorBottom, float cursorScreenY, int dp36, int dp180);
    private static native int nativeAutoHeadroomNeeded(int screenHpx, int keyboardHpx,
            float cursorScreenY, int cardBudgetPx, int gapPx, int minPx, int maxPx);
    private static native int nativeFarFieldReachPct(int v);
    private static native boolean nativeUiIsPrivateEditor(boolean infoPresent, int imeOptions,
            int inputType);
    private static native boolean nativeUiComputeSplit(int mode, int screenWDp,
            int smallestWDp, int liveWDp);
    private static native int nativeUiSplitGapPx(boolean splitMode, int liveWPx, int dp70,
            int dp240);
    private static native int nativeUiAutoHeightCapDp(int screenHDp, int minKbDp);
    private static native int nativeUiSavedHeightDp(boolean hasPref, int prefDp, int screenHDp,
            int smallestWDp, int minKbDp, int defaultKbDp, int capDp);
    private static native float nativeUiGlyphTextSize(int heightDp, int rows, int scalePct,
            boolean folded, boolean letterPage, int wDp, int cols);
    private static native float nativeUiLabelTextSize(int len, float glyph, boolean folded,
            int page, int wDp, int cols, int heightDp, int rows);
    private static native int[] nativeUiPanelRestore(int parentW, int parentH, int w, int x,
            int y, int h, int dp220, int dp16, int dp4, int dp60, int dp150, int dp620);
    private static native int nativeUiPanelDragX(int startLeft, int dx, int panelW,
            int parentW);
    private static native int nativeUiPanelDragY(int startTop, int dy, int parentH, int dp60);
    private static native int nativeUiPanelResizeW(int startW, int dx, int left, int parentW,
            int dp220);
    private static native int nativeUiPanelResizeH(int startH, int dy, int dp180, int dp620);
    private static native boolean nativeUiDelSwipe(float dx, float dy, int dp40);
    private static native String nativeUiClockFormatTime(int hour24, int minute,
            boolean is24h);
    private static native long nativeUiClockMinuteDelay(long nowMs);
    private static native boolean nativeUiAutoDebounce(long editSeq, long rebuiltSeq,
            long nowMs, long firstPendingAt, long debounceMs, long maxCoalesceMs);
    /** v6.6.911: candidate highlight wrap-around + page re-anchor. */
    public static int[] uiCandCursorMove(int highlighted, int groupStart, int n,
                                        int visibleGroup, int delta) {
        if (!ensureLoaded()) return null;
        try {
            return nativeUiCandCursorMove(highlighted, groupStart, n, visibleGroup, delta);
        } catch (Throwable ignored) { return null; }
    }

    /** v6.6.911: candidate whole-group paging clamp. */
    public static int uiCandPageStart(int groupStart, int n, int visibleGroup,
                                      int delta) {
        if (!ensureLoaded()) return groupStart;
        try {
            return nativeUiCandPageStart(groupStart, n, visibleGroup, delta);
        } catch (Throwable ignored) { return groupStart; }
    }

    /** v6.6.912: FollowCardMetrics geometry+digest equality. */
    public static boolean followCardMatches(long aSig, int aW, int aH, int aChips,
                                           long sig, int widthCap, int heightCap, int chips) {
        if (!ensureLoaded()) return false;
        try {
            return nativeFollowCardMatches(aSig, aW, aH, aChips, sig, widthCap, heightCap, chips);
        } catch (Throwable ignored) { return false; }
    }

    /** v6.6.912: SkinSnapshot 14-field equality. */
    public static boolean skinSnapshotSame(int[] a, int[] b) {
        if (!ensureLoaded() || a == null || b == null) return false;
        try {
            return nativeSkinSnapshotSame(a, b);
        } catch (Throwable ignored) { return false; }
    }

    public static long[] uiClockTap(int taps, long lastTapAt, long upMs, long holdMs,
                                    long maxHoldMs, long gapMs) {
        try {
            if (!ensureLoaded()) return null;
            return nativeUiClockTap(taps, lastTapAt, upMs, holdMs, maxHoldMs, gapMs);
        } catch (Throwable ignored) { return null; }
    }

    private static native long[] nativeUiClockTap(int taps, long lastTapAt, long upMs,
            long holdMs, long maxHoldMs, long gapMs);
    private static native int[] nativeUiCandCursorMove(int highlighted, int groupStart,
            int n, int visibleGroup, int delta);
    private static native int nativeUiCandPageStart(int groupStart, int n,
            int visibleGroup, int delta);
    private static native boolean nativeFollowCardMatches(long aSig, int aW, int aH, int aChips,
            long sig, int widthCap, int heightCap, int chips);
    private static native boolean nativeSkinSnapshotSame(int[] a, int[] b);
    public static boolean uiRimeCodeLike(String s) {
        try {
            if (!ensureLoaded() || s == null) return false;
            return nativeUiRimeCodeLike(s);
        } catch (Throwable ignored) { return false; }
    }

    public static boolean uiRimeHasNonAscii(String s) {
        try {
            if (!ensureLoaded() || s == null) return false;
            return nativeUiRimeHasNonAscii(s);
        } catch (Throwable ignored) { return false; }
    }

    private static native boolean nativeUiRimeCodeLike(String s);
    private static native boolean nativeUiRimeHasNonAscii(String s);
    private static native boolean nativeUiJobAdmit(int pending, int maxPending);
    private static native int nativeUiClipAccept(int textLen, int minLen, int maxLen);
    private static native int nativeUiClipEvictCount(int lenBefore, int capacity);
    private static native int nativeFarFieldCeiling(int physicalCap, int screenHpx,
            int reachPct);
    private static native int nativeFarFieldTarget(int screenHpx, int keyboardHpx,
            float editorBottom, boolean cursorValid, float cursorScreenY, int dp36,
            int fieldGapPx, int ceiling, int fixedPx);
    private static native int nativeFarFieldAuto(int screenHpx, int keyboardHpx,
            float editorBottom, int noCursorFieldPx, int fieldGapPx, int fixedPx,
            int physicalCap);
    private static native int nativeFollowPhysicalCap(int screenHpx, int screenHLive,
            int keyboardHpx, int dp24, boolean compact, int dp72, int fixedPx);
    private static native int nativeFollowFixedHeadroom(int presetDp, int screenHLive, int dp80);
    private static native int nativeFollowPanelHeadroom(int panelH, int raisePx, int physicalCapPx, int dp16);
    private static native boolean nativeFollowCompactDisplay(int screenHpx, int keyboardHpx,
            int dp700);
    private static native int nativeFollowCardAlpha(float top, float safeTop, float h,
            float kbTop);
    private static native byte[] nativeCandChipBatch(String[] texts);
    private static native float nativeCandFitFactor(float vw);
    private static native int nativeCandCellVpadDp(int baseVpadDp, float displayScale);
    private static native int nativeCandLineHeightDp(float sizeSp, int measuredDp);
    private static native int nativeCandRowHeightDp(int lineDp, int vpadDp, int marginDp, int dp24);
    private static native int[] nativeCandFlowGrid(int[] cells, int paddingLeft,
            int paddingTop, int paddingRight, int paddingBottom, int width, int maxColumns,
            boolean topTight, int minContentHeight);
    private static native int nativeKeySkinSkeuoBase(int level, boolean gradientEnabled,
            float position, boolean function);
}
