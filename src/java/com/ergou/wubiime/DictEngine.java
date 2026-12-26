package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.preference.PreferenceManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Dictionary engine. Port of weasel's two-layer design:
 *   layer 1: built-in Rime code table (read-only SQLite from assets)
 *   layer 2: user overrides (delete / reorder / add) in a small local SQLite DB
 *
 * ApplyOverrides logic mirrors RimeWithWeasel CandidateOps.cpp and
 * Overrides are adjustment records, not edits to the yaml.
 */
public class DictEngine {
    public static final int ACT_DELETE = 1;
    public static final int ACT_REORDER = 2;
    public static final int ACT_ADD = 3;
    /** Per-character charset flags, long-pressed on a candidate. */
    public static final int ACT_EXTENDED = 4;  // treat as rare / extended
    public static final int ACT_COMMON = 5;    // always treat as common

    private static final String ASSET_DB = "wubi98.db";
    private static final String USER_DB = "user_overrides.db";
    public static final String CUSTOM_SCHEMA_DB = "user_schema.db";

    public static class Cand {
        public String text;
        public String code;
        public String comment;
        public boolean userAdded;
        public int engineIndex;

        Cand(String text, String code, String comment, boolean userAdded, int idx) {
            this.text = text;
            this.code = code;
            this.comment = comment;
            this.userAdded = userAdded;
            this.engineIndex = idx;
        }
    }

    private static class Ov {
        String text, code;
        int action, pos, weight;
    }

    private final SQLiteDatabase builtin;
    private final SQLiteDatabase user;
    private final WubiEncoder encoder;
    private final WubiSplit split;
    private final Context app;
    private final String builtinPath;
    /** v3.9.0: id + revision this engine was built for (rebuild detector). */
    private final String schemaId;
    private final long schemaRev;
    /** Optional Rust/JNI exact lookup. null => pure Java, always safe. */
    private volatile NativeCore nativeCore;

    private DictEngine(SQLiteDatabase builtin, SQLiteDatabase user,
                       WubiSplit split, Context app, String builtinPath,
                       NativeCore nativeCore, String schemaId, long schemaRev) {
        this.builtin = builtin;
        this.user = user;
        this.split = split;
        this.app = app;
        this.builtinPath = builtinPath;
        this.nativeCore = nativeCore;
        this.schemaId = schemaId;
        this.schemaRev = schemaRev;
        this.encoder = new WubiEncoder(builtin);
        user.execSQL("CREATE TABLE IF NOT EXISTS overrides("
                + "text TEXT NOT NULL, code TEXT NOT NULL, action INTEGER NOT NULL,"
                + "pos INTEGER DEFAULT -2, weight INTEGER DEFAULT 0, ts INTEGER)");
        user.execSQL("CREATE INDEX IF NOT EXISTS idx_ov_text ON overrides(text)");
        user.execSQL("CREATE INDEX IF NOT EXISTS idx_ov_code ON overrides(code)");
        ensurePermanentTables();
    }

    /** Permanent user dictionary: words written INTO the code table, not an override. */
    private void ensurePermanentTables() {
        user.execSQL("CREATE TABLE IF NOT EXISTS permanent("
                + "text TEXT NOT NULL, code TEXT NOT NULL,"
                + "weight INTEGER DEFAULT 0, ts INTEGER)");
        user.execSQL("CREATE INDEX IF NOT EXISTS idx_perm_text ON permanent(text)");
        user.execSQL("CREATE INDEX IF NOT EXISTS idx_perm_code ON permanent(code)");
        user.execSQL("CREATE TABLE IF NOT EXISTS perm_deleted(text TEXT PRIMARY KEY)");
        // Auto-memorized phrases: committed words bubble up on their own code.
        user.execSQL("CREATE TABLE IF NOT EXISTS learned("
                + "text TEXT NOT NULL, code TEXT NOT NULL,"
                + "weight INTEGER DEFAULT 0, ts INTEGER)");
        user.execSQL("CREATE INDEX IF NOT EXISTS idx_learned_code ON learned(code)");
    }

    public static DictEngine open(Context ctx) throws IOException {
        // v3.9.0: SchemaStore resolves the ACTIVE schema by id and probes the
        // real DB. It also migrates the old v3.8.x single custom schema and
        // restores the built-in DB when that entry is still selected.
        File chosen = SchemaStore.activeDb(ctx);
        String sid = SchemaStore.activeId(ctx);
        long rev = SchemaStore.currentRev(ctx);
        SQLiteDatabase b = SQLiteDatabase.openDatabase(
                chosen.getPath(), null, SQLiteDatabase.OPEN_READONLY);
        SQLiteDatabase u = ctx.openOrCreateDatabase(USER_DB, Context.MODE_PRIVATE, null);
        // v4.0.81: SQLite defaults to mmap_size = 0, so every read of the
        // 22 MB word table is a read() + copy. Read-path pragmas only.
        SqliteTuning.apply(b);
        SqliteTuning.apply(u);
        WubiSplit split = null;
        try {
            split = WubiSplit.open(ctx);
        } catch (Exception ignored) {
            // If the decomposition DB is unavailable, simply skip filtering.
        }
        Context appCtx = ctx.getApplicationContext();
        // v4.0.25: NEVER load the 12 MB index here -- onCreate() runs on the
        // IME main thread. The background warm-up attaches the core later;
        // until then this engine works on SQLite exactly as before.
        NativeCore nc = NativeCore.peek();
        return new DictEngine(b, u, split, appCtx, chosen.getPath(), nc, sid, rev);
    }

    /**
     * v4.0.25: attach the natively warmed core once the background warm-up
     * finishes. Before this point the engine works normally on SQLite, so a
     * slow disk NEVER blocks the IME main thread on the 12 MB index read.
     * The forced state refresh pushes the existing user snapshot into the
     * Rust pipeline here (on the background thread), which makes the very
     * next keystroke eligible for the native fast path.
     */
    public void attachNative(NativeCore nc) {
        if (nc == null || !nc.ready() || nativeCore == nc) return;
        nativeCore = nc;
        synchronized (this) {
            stateAt = 0L;
        }
        try {
            userState();
        } catch (Throwable ignored) {
            // A failed state push leaves the native path disabled; SQLite
            // stays available, so typing never depends on this attach.
        }
        bumpResultRev();
    }

    /**
     * v6.6.683: lazy native handle. A candidate edit may rebuild + hot-swap
     * the index AFTER this engine was opened (when native was still off, so
     * `nativeCore` was null). Peeking here means the very next keystroke picks
     * the freshly enabled core up without switching input methods.
     */
    private NativeCore nativeHandle() {
        NativeCore n = nativeCore;
        if (n != null && n.ready()) return n;
        NativeCore p = NativeCore.peek();
        if (p != null && p.ready()) {
            nativeCore = p;
            synchronized (this) {
                stateAt = 0L;
            }
            try {
                userState();
            } catch (Throwable ignored) {
            }
            bumpResultRev();
            return p;
        }
        return null;
    }

    public WubiSplit split() { return split; }
    /** The schema id this instance was opened for; IME uses it to detect a switch. */
    public String schemaId() { return schemaId; }
    /** Snapshot of the schema revision when this engine was opened. */
    public long schemaRev() { return schemaRev; }

    public static String sourceLabel(Context ctx) {
        return SchemaStore.activeLabel(ctx);
    }

    /**
     * P1 recovery entry for the native fast path.
     *
     * deploy() bakes user words into the on-device DB, which makes the
     * prebuilt index stale and used to disable native FOREVER. After
     * 「从标准98词库源文件重建索引」 the DB is back to its original contents,
     * so we can safely re-enable.
     *
     * Guard: compare COUNT(*) of the live built-in DB with the row count in
     * the shipped CYIMEIDX header. Different => still stale, refuse.
     * Custom schemas are refused too (they read a different DB file).
     *
     * @return true when the persisted flag was cleared. The old engine
     *         instance picks it up via prefsListener + bumpUserRev(); a cold
     *         start also works because the flag itself is persisted.
     */
    public static boolean tryReenableNative(Context ctx) {
        Context app = ctx.getApplicationContext();
        // v3.9.0: the prebuilt index only mirrors the built-in code table.
        // Any imported / replaced schema must stay on the Java+SQLite path.
        if (!SchemaStore.isBuiltinActive(app)) return false;
        File db = new File(app.getFilesDir(), ASSET_DB);
        if (!db.isFile()) return false;
        long rows = -1L;
        SQLiteDatabase b = null;
        Cursor c = null;
        try {
            b = SQLiteDatabase.openDatabase(db.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            c = b.rawQuery("SELECT COUNT(*) FROM entries", null);
            if (c.moveToFirst()) rows = c.getLong(0);
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
            if (b != null) b.close();
        }
        if (rows < 0 || rows != shippedIndexRows(app)) return false;
        // A replaced built-in table can have the same row count by chance.
        // Only the shipped table (meta.source written by make_dict.py) is safe
        // to serve from the prebuilt Rust index.
        if (!SchemaStore.isShippedBuiltin(db)) return false;
        NativeCore.reenable(app);
        bumpUserRev();          // refresh state blob and drop result caches
        return true;
    }

    /**
     * One-tap recovery for a MODIFIED built-in table (user added/deleted
     * words). Rebuilds the native index from the current on-device DB instead
     * of demanding it match the shipped index. Only the built-in schema is
     * eligible -- custom schemas read a different DB that the native path
     * must never touch. v6.6.683: the rebuilt image is hot-swapped into this
     * process by NativeCore.reloadNow(), so the next keystroke uses it with
     * no input-method switch.
     *
     * @return true when both index files were rebuilt, self-verified and the
     *         disabled flag cleared.
     */
    public static boolean rebuildAndEnableNative(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (!SchemaStore.isBuiltinActive(app)) return false;
        File db = new File(app.getFilesDir(), ASSET_DB);
        if (!db.isFile()) return false;
        if (!NativeIndexRebuilder.rebuild(app, db)) return false;
        NativeCore.markRebuilt(app);
        NativeCore.reenableRebuilt(app);
        // v6.6.683: hot swap the new image into THIS process right away.
        // Before, the rebuilt index only took effect after switching input
        // methods / restarting (the Rust globals were OnceLocks). Now the
        // next keystroke assembles from the new image.
        NativeCore.reloadNow(app);
        bumpUserRev();
        return true;
    }

    /** Row count from the shipped CYIMEIDX header (u32 LE at offset 12). */
    static long shippedIndexRows(Context ctx) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open("wubi_index.bin");
            byte[] h = new byte[16];
            int n = 0;
            while (n < h.length) {
                int r = in.read(h, n, h.length - n);
                if (r < 0) break;
                n += r;
            }
            if (n < 16) return -1L;
            final String magic = "CYIMEIDX";
            for (int i = 0; i < 8; i++) {
                if (h[i] != (byte) magic.charAt(i)) return -1L;
            }
            return ((long) (h[12] & 0xFF))
                    | ((long) (h[13] & 0xFF) << 8)
                    | ((long) (h[14] & 0xFF) << 16)
                    | ((long) (h[15] & 0xFF) << 24);
        } catch (Exception ignored) {
            return -1L;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

    // v3.9.0: asset staging moved to SchemaStore.ensureBuiltin(), which also
    // probes the resulting DB instead of trusting a file's existence.

    // ------------------------------------------------------------------
    // Candidate query
    // ------------------------------------------------------------------

    // Hot-path comparators: allocating an anonymous Comparator on EVERY
    // keystroke was pure garbage. Shared immutable instances instead.
    private static final Comparator<Ov> BY_WEIGHT_DESC = new Comparator<Ov>() {
        public int compare(Ov a, Ov b) { return b.weight - a.weight; }
    };
    private static final Comparator<Ov> BY_POS_ASC = new Comparator<Ov>() {
        public int compare(Ov a, Ov b) { return a.pos - b.pos; }
    };

    // ------------------------------------------------------------------
    // 五笔 hot path caches.
    //
    // Rust playbook, Java edition: build an immutable "user state" snapshot
    // ONCE and reuse it on every keystroke, then keep a tiny LRU of the
    // finished candidate list so repeated refreshUi() calls for the same
    // composing code cost ZERO SQL and ZERO allocations.  The pinyin path is
    // deliberately untouched: it is cold and correctness matters more there.
    // ------------------------------------------------------------------

    /** Bumped by ANY DictEngine instance (IME + settings share one process). */
    private static final AtomicLong USER_REV = new AtomicLong(0L);
    private static final AtomicLong RESULT_REV = new AtomicLong(0L);

    /** A write that changes the user-state snapshot: invalidate everything. */
    private static void bumpUserRev() {
        USER_REV.incrementAndGet();
        RESULT_REV.incrementAndGet();
    }

    /** A cheap write (auto-learn): keep the snapshot, drop only result lists. */
    private static void bumpResultRev() { RESULT_REV.incrementAndGet(); }

    /**
     * Safety net for writes made by ANOTHER connection / process. 30 s is
     * deliberately long: the real invalidation signal is USER_REV (bumped by
     * every write in this process). When the window expires we run ONE
     * `PRAGMA data_version` -- a constant-time SQLite counter -- and rebuild
     * the 24 KB snapshot only if another connection actually committed a
     * write. The old 2 s plain TTL re-ran 4 queries + a 24 KB StringBuilder
     * + a JNI blob after every typing pause: the biggest IME hot-path stall.
     */
    private static final long STATE_TTL_MS = 30000L;

    private static final class UserState {
        final Set<String> deleted = new HashSet<String>(32);
        final Set<String> forceExtended = new HashSet<String>(16);
        final Set<String> forceCommon = new HashSet<String>(16);
        final List<Ov> posRecs = new ArrayList<Ov>(8);    // sorted by pos ASC
        final List<Ov> adds = new ArrayList<Ov>(8);       // sorted by weight DESC
        final List<String[]> perm = new ArrayList<String[]>(); // weight DESC
        final Map<String, String[]> learned = new HashMap<String, String[]>();
    }

    private volatile UserState state;
    private volatile long stateRev = -1L;
    private volatile long stateAt = 0L;
    /** SQLite data_version captured when `state` was built (cross-connection). */
    private volatile long dbDataVersion = -1L;

    // ------------------------------------------------------------------
    // P0: one immutable snapshot of the hot-path preference flags.
    // Reading 4+ SharedPreferences.getBoolean() on EVERY keystroke was pure
    // garbage; the listener invalidates the cache as soon as any setting or
    // the deploy() flag changes (including writes from the settings screen).
    // ------------------------------------------------------------------
    private static final class Prefs {
        final boolean commonOnly, showExtended, custom, nativeOff;
        // v4.0.135: false = learned-first (legacy order), true = frequency-first.
        final boolean commonFirst;
        // v4.0.135: master switch for learn() writes; default on.
        final boolean autoLearn;

        Prefs(SharedPreferences sp) {
            boolean c = true, s = false, cu = false, n = false;
            boolean cf = false, al = true;
            try {
                c = sp.getBoolean(SettingsActivity.KEY_COMMON_ONLY, true);
                s = sp.getBoolean(SettingsActivity.KEY_SHOW_EXTENDED, false);
                cu = sp.getBoolean(SettingsActivity.KEY_USE_CUSTOM_SCHEMA, false);
                n = sp.getBoolean(SettingsActivity.KEY_NATIVE_DISABLED, false);
                cf = sp.getBoolean(SettingsActivity.KEY_CAND_SORT_PREF, false);
                al = sp.getBoolean(SettingsActivity.KEY_AUTO_LEARN, true);
            } catch (Exception ignored) {
                // Keep the safe defaults: Java/SQLite path, no native claim.
            }
            commonOnly = c;
            showExtended = s;
            custom = cu;
            commonFirst = cf;
            autoLearn = al;
            // The in-memory static can be set by deploy() before apply()
            // reaches the listener, so check it directly as well.
            nativeOff = n || NativeCore.isDisabled();
        }
    }

    /** Strong reference: Android keeps SP listeners only as weak references. */
    private final SharedPreferences.OnSharedPreferenceChangeListener prefsListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                    prefsCache = null;   // next keystroke re-reads once
                }
            };
    private volatile Prefs prefsCache;
    private boolean prefsRegistered;

    private Prefs prefs() {
        Prefs p = prefsCache;
        if (p != null) return p;
        synchronized (this) {
            if (prefsCache == null) {
                SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(app);
                if (!prefsRegistered) {
                    sp.registerOnSharedPreferenceChangeListener(prefsListener);
                    prefsRegistered = true;
                }
                prefsCache = new Prefs(sp);
            }
            return prefsCache;
        }
    }

    // v4.0.670: the finished-list cache used to concatenate `code|flags|rev`
    // into a String on EVERY keystroke -- a heap allocation even on a hit.
    // The native façade has been zero-allocation since v4.0.74; do the same on
    // the Java side with a PREALLOCATED direct-mapped table. The key is three
    // ints (FNV hash + display flags); the exact code is byte-compared on a
    // hit, so a hash collision can only cause a miss, never wrong candidates.
    // RESULT_REV still clears the whole table on any user-state change.
    private static final int RESULT_CACHE_CAP = 256;
    private static final int RESULT_CACHE_MASK = RESULT_CACHE_CAP - 1;

    private static final class ResultSlot {
        int hash;
        int flags;
        String code;
        List<Cand> value;
    }

    private final ResultSlot[] resultSlots = new ResultSlot[RESULT_CACHE_CAP];
    {
        for (int i = 0; i < RESULT_CACHE_CAP; i++) {
            resultSlots[i] = new ResultSlot();
        }
    }

    private final Object resultCache = new Object();
    /** RESULT_REV this table was built for; any change clears all dead keys. */
    private volatile long cacheRev = -1L;

    /** FNV-1a over a 1-6 byte Wubi code; no String/array allocation.
     *  v4.1.21: rust_core/src/uipure.rs 是唯一实现；失败返回 0（中性缓存键）。 */
    private static int resultCodeHash(String code) {
        return NativeCore.resultCodeHash(code);
    }

    private List<Cand> resultCacheGet(String code, int flags) {
        int h = resultCodeHash(code);
        ResultSlot s = resultSlots[h & RESULT_CACHE_MASK];
        if (s.value != null && s.hash == h
                && s.flags == flags && code.equals(s.code)) return s.value;
        return null;
    }

    private void resultCachePut(String code, int flags, List<Cand> value) {
        int h = resultCodeHash(code);
        ResultSlot s = resultSlots[h & RESULT_CACHE_MASK];
        // Direct-mapped: a collision simply evicts this bucket. It can never
        // serve another code's list because the exact code is compared on get.
        s.hash = h;
        s.flags = flags;
        s.code = code;
        s.value = value;
    }

    private void resultCacheClear() {
        for (int i = 0; i < RESULT_CACHE_CAP; i++) {
            ResultSlot s = resultSlots[i];
            s.hash = 0;
            s.flags = 0;
            s.code = null;
            s.value = null;
        }
    }

    // P4 (2026-11-11): bounded cross-key reverse-lookup cache, borrowed from
    // librime-next's "cross-key pure-query cache" (LOOKUP_GEN + 8192 cap).
    // codesOf(text) is a pure query over (builtin, user-overrides); its answer
    // can change ONLY when USER_REV moves. The pinyin reverse-lookup frame used
    // to run 2 SQLite queries for each of the first 12 candidates PER KEY.
    private static final int CODES_CACHE_MAX = 512;
    private final LinkedHashMap<String, List<String>> codesCache =
            new LinkedHashMap<String, List<String>>(128, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, List<String>> e) {
                    return size() > CODES_CACHE_MAX;
                }
            };
    private volatile long codesCacheGen = -1L;

    /**
     * SQLite's data_version changes when ANOTHER connection commits a write to
     * user_overrides.db. Writes from this process are already covered by
     * USER_REV / RESULT_REV. One PRAGMA every 30 s replaces four full queries
     * plus a 24 KB serialization after every typing pause.
     */
    private long dataVersion() {
        Cursor c = null;
        try {
            c = user.rawQuery("PRAGMA data_version", null);
            if (c != null && c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return dbDataVersion;   // unavailable => assume unchanged
    }

    private UserState userState() {
        long rev = USER_REV.get();
        UserState s = state;
        if (s != null && rev == stateRev) {
            long now = System.currentTimeMillis();
            if (now - stateAt < STATE_TTL_MS) return s;
            // Window expired: a single constant-time PRAGMA, not a rebuild.
            if (dataVersion() == dbDataVersion) {
                stateAt = now;      // slide the window, keep the snapshot
                return s;
            }
        }
        synchronized (this) {
            rev = USER_REV.get();
            if (state != null && rev == stateRev
                    && System.currentTimeMillis() - stateAt < STATE_TTL_MS)
                return state;
            UserState fresh = loadUserState();
            state = fresh;
            stateRev = rev;
            stateAt = System.currentTimeMillis();
            dbDataVersion = dataVersion();
            syncNativeState(fresh);
            return fresh;
        }
    }

    // ------------------------------------------------------------------
    // P1: push the UserState snapshot into the Rust pipeline exactly once
    // per snapshot refresh. Serialization is a plain UTF-8 text blob; see
    // rust_core/src/state.rs for the record format. Any failure disables the
    // native full-pipeline path and DictEngine keeps the Java/SQLite chain.
    // ------------------------------------------------------------------
    private byte[] serializeUserState(UserState s) {
        // split.db failed / truncated => an empty common set would make the
        // native filter drop every single-character candidate. Disable the
        // fast path instead (setUserState(null) turns it off on both sides).
        if (split == null || split.commonSize() < 1000) return null;
        // v4.1.16: encoder lives in rust_core/src/stateblob.rs (v4.1.19 fallback removed).
        return serializeUserStateNative(s);
    }

    private byte[] serializeUserStateNative(UserState s) {
        try {
            String common = split == null ? "" : split.commonBlob();
            String[] deleted = s.deleted.toArray(new String[s.deleted.size()]);
            String[] forceCommon = s.forceCommon.toArray(new String[s.forceCommon.size()]);
            String[] forceExt = s.forceExtended.toArray(new String[s.forceExtended.size()]);
            String[] adds = new String[s.adds.size() * 2];
            int p = 0;
            for (Ov r : s.adds) {
                adds[p++] = r.text == null ? "" : r.text;
                adds[p++] = r.code == null ? "" : r.code;
            }
            String[] perm = new String[s.perm.size() * 2];
            p = 0;
            for (String[] r : s.perm) {
                perm[p++] = r[0] == null ? "" : r[0];
                perm[p++] = r[1] == null ? "" : r[1];
            }
            int ln = 0;
            for (String[] v : s.learned.values()) ln += v.length;
            String[] learned = new String[ln * 2];
            p = 0;
            for (Map.Entry<String, String[]> e : s.learned.entrySet()) {
                String code = e.getKey() == null ? "" : e.getKey();
                for (String t : e.getValue()) {
                    learned[p++] = code;
                    learned[p++] = t == null ? "" : t;
                }
            }
            String[] pos = new String[s.posRecs.size() * 3];
            p = 0;
            for (Ov r : s.posRecs) {
                pos[p++] = r.code == null ? "" : r.code;
                pos[p++] = r.text == null ? "" : r.text;
                pos[p++] = String.valueOf(r.pos);
            }
            return NativeCore.stateEncode(common, deleted, forceCommon, forceExt,
                    adds, perm, learned, pos);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void syncNativeState(UserState s) {
        NativeCore nc = nativeHandle();
        if (nc == null) return;
        byte[] blob = null;
        try {
            blob = serializeUserState(s);
        } catch (Throwable ignored) {
            blob = null;
        }
        nc.setUserState(blob);
    }

    /** One-time full read of the small user DB; replaces 4 SQL queries per key. */
    private UserState loadUserState() {
        UserState s = new UserState();
        Cursor o = null;
        try {
            o = user.rawQuery("SELECT text, code, action, pos, weight FROM overrides "
                    + "ORDER BY ts ASC", null);
            while (o.moveToNext()) {
                Ov r = new Ov();
                r.text = o.getString(0);
                r.code = o.getString(1);
                r.action = o.getInt(2);
                r.pos = o.getInt(3);
                r.weight = o.getInt(4);
                if (r.action == ACT_DELETE) s.deleted.add(r.text);
                else if (r.action == ACT_REORDER) {
                    s.deleted.remove(r.text);
                    s.posRecs.add(r);
                } else if (r.action == ACT_ADD) {
                    s.deleted.remove(r.text);
                    s.adds.add(r);
                } else if (r.action == ACT_EXTENDED) {
                    s.forceCommon.remove(r.text);
                    s.forceExtended.add(r.text);
                } else if (r.action == ACT_COMMON) {
                    s.forceExtended.remove(r.text);
                    s.forceCommon.add(r.text);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (o != null) o.close();
        }

        // Permanent deletions: removed from the table for good.
        Cursor pd = null;
        try {
            pd = user.rawQuery("SELECT text FROM perm_deleted", null);
            while (pd.moveToNext()) s.deleted.add(pd.getString(0));
        } catch (Exception ignored) {
        } finally {
            if (pd != null) pd.close();
        }

        // Permanent words, already ordered exactly like the old per-key SQL.
        Cursor pc = null;
        try {
            pc = user.rawQuery("SELECT text, code FROM permanent "
                    + "ORDER BY weight DESC, ts ASC", null);
            while (pc.moveToNext()) s.perm.add(new String[]{pc.getString(0), pc.getString(1)});
        } catch (Exception ignored) {
        } finally {
            if (pc != null) pc.close();
        }

        // Auto-learned phrases grouped by code (same order + same 30-item cap).
        Cursor lc = null;
        try {
            lc = user.rawQuery("SELECT text, code FROM learned "
                    + "ORDER BY code ASC, weight DESC, ts ASC", null);
            String curCode = null;
            List<String> cur = null;
            while (lc.moveToNext()) {
                String lcCode = lc.getString(1);
                if (!lcCode.equals(curCode)) {
                    if (curCode != null) s.learned.put(curCode,
                            cur.toArray(new String[cur.size()]));
                    curCode = lcCode;
                    cur = new ArrayList<String>(8);
                }
                if (cur.size() < 30) cur.add(lc.getString(0));
            }
            if (curCode != null) s.learned.put(curCode,
                    cur.toArray(new String[cur.size()]));
        } catch (Exception ignored) {
        } finally {
            if (lc != null) lc.close();
        }

        Collections.sort(s.adds, BY_WEIGHT_DESC);
        Collections.sort(s.posRecs, BY_POS_ASC);
        return s;
    }

    /**
     * Upper bound for a prefix range scan.  "gg" -> "gh", "ggz" -> "h",
     * "zz" -> "zz{".  Replacing LIKE 'xxx%' with (code > ? AND code < ?)
     * is what makes SQLite actually use idx_code instead of scanning all
     * 370k rows of the code table on every keystroke.
     */
    private static String prefixUpper(String code) {
        // v4.1.21: rust_core/src/uipure.rs 是唯一实现；失败时原样返回 code。
        String r = NativeCore.prefixUpper(code);
        return r != null ? r : code;
    }

    public List<Cand> candidates(String code) {
        if (code == null || code.isEmpty()) return new ArrayList<Cand>(0);

        // P0: one cached immutable snapshot instead of 4+ SharedPreferences
        // reads on EVERY keystroke; invalidated by prefsListener on change.
        Prefs p = prefs();

        // P1: RESULT_REV alone is enough. The old wall-clock time slice minted
        // a brand-new key every 2 s forever, filling all 32 LRU slots with
        // dead entries. A revision change now clears the cache exactly once.
        long rev = RESULT_REV.get();
        // v4.0.670: pack the five display flags into one int; the revision is
        // handled by the clear-on-change guard below, not by a String suffix.
        int flags = (p.commonOnly ? 1 : 0)
                | ((p.showExtended ? 1 : 0) << 1)
                | ((p.custom ? 1 : 0) << 2)
                | ((p.nativeOff ? 1 : 0) << 3)
                | ((p.commonFirst ? 1 : 0) << 4);
        synchronized (resultCache) {
            if (rev != cacheRev) {
                resultCacheClear();
                cacheRev = rev;
            }
            List<Cand> hit = resultCacheGet(code, flags);
            if (hit != null) return hit;
        }

        UserState st = userState();
        // ---- P1: full native pipeline ----------------------------------
        // One JNI call returns the FINAL candidate list: exact + completion
        // + user overrides + learned phrases + common/extended filtering +
        // final ordering. Nothing is claimed for custom schemas, when native
        // was disabled, or when the state snapshot has not been synced; in
        // all those cases candidate() returns null and we run the Java chain
        // below, which in turn falls back to SQLite if needed.
        if (!p.custom && !p.nativeOff) {
            NativeCore nc = nativeHandle();
            String[] fast = nc == null ? null : nc.candidates(code, p.commonOnly, p.showExtended);
            if (fast != null && fast.length % 4 == 0) {
                List<Cand> result = new ArrayList<Cand>(fast.length / 4);
                for (int i = 0; i < fast.length; i += 4) {
                    boolean added = "1".equals(fast[i + 3]);
                    result.add(new Cand(fast[i], fast[i + 1], fast[i + 2],
                            added, added ? -1 : result.size()));
                }
                // v4.0.135: frequency-first mode sinks auto-learned words
                // back toward the built-in frequency order. Default path is
                // a no-op, so the legacy byte-for-byte order is untouched.
                if (p.commonFirst) sinkLearnedWords(result, st, code);
                synchronized (resultCache) {
                    if (rev == RESULT_REV.get()) resultCachePut(code, flags, result);
                }
                return result;
            }
        }

        // Pre-size the hot-path collections (Rust "with_capacity" idea):
        // exact hits are capped at 120, completion at 24, final list ~60.
        List<Cand> out = new ArrayList<Cand>(64);
        List<Cand> base = new ArrayList<Cand>(48);
        // Rust/JNI pipeline: one JNI call replaces the exact query AND the
        // prefix range scan (exact 120 + completion up to 24, capped at 36).
        // Any null result (missing .so, missing prefix table, non-lowercase
        // code, custom schema, deploy()) falls through to the exact same
        // SQLite queries below -- no behaviour change, only speed.
        NativeCore nbCore = (!p.custom && !p.nativeOff) ? nativeHandle() : null;
        String[] nb = nbCore != null ? nbCore.base(code) : null;
        if (nb != null) {
            for (int i = 0; i + 1 < nb.length; i += 2) {
                boolean isExact = code.equals(nb[i + 1]);
                base.add(new Cand(nb[i], nb[i + 1],
                        isExact ? "" : "〔补全〕", false, base.size()));
            }
        } else {
            // Rust/JNI exact lookup for the built-in schema. Any null result
            // (missing .so, bad header, custom schema, deploy()) falls through
            // to the exact same SQLite query -- no behaviour change, only speed.
            String[] nativeTexts = (!p.custom && !p.nativeOff && nbCore != null)
                    ? nbCore.exact(code, 120) : null;
            if (nativeTexts != null) {
                for (String t : nativeTexts) {
                    base.add(new Cand(t, code, "", false, base.size()));
                }
            } else {
                Cursor c = null;
                try {
                    c = builtin.rawQuery(
                            "SELECT text, code, weight, ord FROM entries WHERE code = ? "
                                    + "ORDER BY weight DESC, ord ASC LIMIT 120",
                            new String[]{code});
                    while (c.moveToNext()) {
                        base.add(new Cand(c.getString(0), c.getString(1), "",
                                false, base.size()));
                    }
                } catch (Exception ignored) {
                } finally {
                    if (c != null) c.close();
                }
            }

            if (base.size() < 12) {
                // Range scan on idx_code.  LIKE 'xxx%' silently degraded to a
                // full table scan on 371,923 entries (verified with EXPLAIN).
                // Custom schemas may contain non-lowercase codes: keep the old
                // LIKE semantics for those so no imported entry disappears.
                boolean asciiLower = true;
                for (int i = 0; i < code.length(); i++) {
                    char ch = code.charAt(i);
                    if (ch < 'a' || ch > 'z') { asciiLower = false; break; }
                }
                String sql = "SELECT text, code, weight, ord FROM entries WHERE "
                        + (asciiLower ? "code > ? AND code < ? "
                                     : "code LIKE ? AND code <> ? ")
                        + "ORDER BY LENGTH(code) ASC, weight DESC, ord ASC LIMIT 24";
                String[] args = asciiLower
                        ? new String[]{code, prefixUpper(code)}
                        : new String[]{code + "%", code};
                Cursor c2 = null;
                try {
                    c2 = builtin.rawQuery(sql, args);
                    while (c2.moveToNext() && base.size() < 36) {
                        base.add(new Cand(c2.getString(0), c2.getString(1),
                                "〔补全〕", false, base.size()));
                    }
                } catch (Exception ignored) {
                } finally {
                    if (c2 != null) c2.close();
                }
            }
        }

        // ---- apply the cached user state --------------------------------
        // (weasel ApplyOverrides). Overrides, permanent
        // words, permanent deletions and learned phrases are all in `st`;
        // no per-keystroke SQL against the user DB any more.
        // ---- common / extended character filtering --------------------
        // Only single characters are filtered; phrases and user-added words
        // always stay. GB2312 (6763 chars) is the common set, GBK-only is the
        // extended set. Long-press flags override the built-in classification.
        // v6.6.899: the common/extended filter loop lives in
        // rust_core/src/pipeline.rs (`filter_common`); Java only applies the
        // returned index lists to its Cand objects.
        Set<String> seen = new HashSet<String>(base.size() + 16);
        int nBase = base.size();
        String[] fTexts = new String[nBase];
        boolean[] fAdded = new boolean[nBase];
        for (int i = 0; i < nBase; i++) {
            Cand c = base.get(i);
            fTexts[i] = c.text;
            fAdded[i] = c.userAdded;
        }
        String[] fDeleted = st.deleted.toArray(new String[st.deleted.size()]);
        String[] fForceCommon = st.forceCommon.toArray(new String[st.forceCommon.size()]);
        String[] fForceExt = st.forceExtended.toArray(new String[st.forceExtended.size()]);
        String[] fCommon = split == null ? new String[0] : split.commonList();
        int[] filt = NativeCore.filterCommon(fTexts, fAdded, fDeleted, fForceCommon,
                fForceExt, fCommon, p.commonOnly && split != null, p.showExtended);
        if (filt != null && filt.length >= 1) {
            int keptCount = filt[0];
            for (int i = 0; i < keptCount && i + 1 < filt.length; i++) {
                int src = filt[i + 1];
                if (src >= 0 && src < nBase) {
                    Cand c = base.get(src);
                    out.add(c);
                    seen.add(c.text);
                }
            }
            for (int i = keptCount + 1; i < filt.length; i++) {
                int src = filt[i];
                if (src >= 0 && src < nBase) {
                    Cand c = base.get(src);
                    c.comment = "〔扩〕";
                    out.add(c);
                    seen.add(c.text);
                }
            }
        } else {
            // Native unavailable: keep the minimal fail-closed behaviour
            // (no single-char filtering) rather than a Java copy of the loop.
            for (int i = 0; i < nBase; i++) {
                Cand c = base.get(i);
                out.add(c);
                seen.add(c.text);
            }
        }
        // Never leave the user with an empty list for a code that has entries.
        if (out.isEmpty() && !base.isEmpty()) {
            int n = Math.min(3, base.size());
            for (int i = 0; i < n; i++) {
                Cand fallback = base.get(i);
                fallback.comment = "〔扩〕";
                out.add(fallback);
                seen.add(fallback.text);
            }
        }

        // User-added words first, higher weight first (same as weasel Action::Add).
        for (Ov r : st.adds) {
            if (r.code == null || !r.code.startsWith(code)) continue;
            if (seen.add(r.text)) {
                out.add(0, new Cand(r.text, r.code, "〔自建〕", true, -1));
            }
        }

        // Permanent words sit above everything: user wrote them INTO the table.
        int permCount = 0;
        int taken = 0;
        for (String[] pw : st.perm) {
            if (taken >= 60) break;
            if (pw[1] == null || !pw[1].startsWith(code)) continue;
            taken++;
            if (seen.add(pw[0])) {
                out.add(0, new Cand(pw[0], pw[1], "〔永久〕", true, -1));
                permCount++;
            }
        }

        // Auto-memorized phrases: bubble existing candidates up right after the
        // permanent words (most-used first), without duplicating anything.
        // v4.0.135: frequency-first mode skips the bubble so built-in order wins.
        String[] learned = st.learned.get(code);
        if (!p.commonFirst && learned != null && learned.length > 0) {
            int pos = permCount;
            for (String lt : learned) {
                int at = indexOfText(out, lt);
                if (at < 0 || at == pos) continue;
                Cand moved = out.remove(at);
                int target = pos;
                if (target > out.size()) target = out.size();
                out.add(target, moved);
                pos++;
            }
        }

        // Explicit position records: only for the code they were recorded under,
        // so adjusting "aa" does not reshuffle "aaa".
        for (Ov r : st.posRecs) {
            if (r.code == null || !r.code.equals(code)) continue;
            int at = indexOfText(out, r.text);
            if (at < 0) continue;
            Cand moved = out.remove(at);
            int target = r.pos;
            if (target < 0) target = 0;
            if (target > out.size()) target = out.size();
            out.add(target, moved);
        }

        // Cache only if nothing changed while we were building the list.
        synchronized (resultCache) {
            if (rev == RESULT_REV.get()) resultCachePut(code, flags, out);
        }
        return out;
    }

    private static int indexOfText(List<Cand> list, String text) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).text.equals(text)) return i;
        }
        return -1;
    }

    /**
     * v4.0.135 frequency-first mode: auto-learned words are normally bubbled
     * to the top by the native/Java pipeline. This stable-partitions those
     * words (never user-added / permanent ones) back behind the built-in
     * frequency order, keeping both groups' relative order. No-op when the
     * code has no learned words, so the default path is byte-for-byte intact.
     */
    private static void sinkLearnedWords(List<Cand> list, UserState st, String code) {
        String[] learned = st.learned.get(code);
        if (learned == null || learned.length == 0 || list.size() < 2) return;
        // v6.6.899: the stable partition lives in rust_core/src/pipeline.rs
        // (`sink_learned`); null / empty order = nothing to move.
        int n = list.size();
        String[] texts = new String[n];
        boolean[] added = new boolean[n];
        for (int i = 0; i < n; i++) {
            Cand c = list.get(i);
            texts[i] = c.text;
            added[i] = c.userAdded;
        }
        int[] order = NativeCore.sinkLearned(texts, added, learned);
        if (order == null || order.length != n) return;
        List<Cand> copy = new ArrayList<Cand>(n);
        for (int i = 0; i < n; i++) copy.add(list.get(i));
        list.clear();
        for (int i = 0; i < n; i++) {
            int src = order[i];
            if (src >= 0 && src < n) list.add(copy.get(src));
        }
    }

    /** Built-in reverse lookup: all codes that produce this word. */
    public List<String> codesOf(String text) {
        // One atomic read replaces two SQLite round-trips on a cache hit.
        // Empty / failed results are NOT cached (a transient DB failure must
        // not stick), matching the desktop shared-entries cache rule.
        long gen = USER_REV.get();
        synchronized (codesCache) {
            if (codesCacheGen != gen) {
                codesCache.clear();
                codesCacheGen = gen;
            }
            List<String> hit = codesCache.get(text);
            if (hit != null) return hit;
        }
        List<String> out = new ArrayList<>();
        Cursor c = null;
        try {
            c = builtin.rawQuery("SELECT code, weight, ord FROM entries WHERE text = ? "
                    + "ORDER BY weight DESC, ord ASC LIMIT 12", new String[]{text});
            while (c.moveToNext()) out.add(c.getString(0));
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        Cursor u = null;
        try {
            u = user.rawQuery("SELECT code FROM overrides WHERE text = ? AND action = ?",
                    new String[]{text, String.valueOf(ACT_ADD)});
            while (u.moveToNext()) {
                String code = u.getString(0);
                if (!out.contains(code)) out.add(code);
            }
        } catch (Exception ignored) {
        } finally {
            if (u != null) u.close();
        }
        if (out.isEmpty()) return out;
        List<String> frozen = Collections.unmodifiableList(out);
        synchronized (codesCache) {
            if (codesCacheGen == gen) codesCache.put(text, frozen);
        }
        return frozen;
    }

    public String autoCode(String word) { return encoder.encode(word); }
    public String diagnose(String word) { return encoder.diagnose(word); }

    // ------------------------------------------------------------------
    // Override mutations
    // ------------------------------------------------------------------

    private void removeAction(String text, int action) {
        user.execSQL("DELETE FROM overrides WHERE text = ? AND action = ?",
                new Object[]{text, action});
    }

    private long now() { return System.currentTimeMillis(); }

    /**
     * v6.6.683: a candidate edit just landed. Arm the debounced auto-rebuild
     * so the native index follows the edited table without any user action.
     */
    private void noteCandidateEdit() {
        NativeAutoEnable.noteEdit(app);
    }

    /** Hide a candidate. If it was a user-added word, remove the Add record instead. */
    public void delete(String text, String code) {
        bumpUserRev();
        boolean wasAdded = false;
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT 1 FROM overrides WHERE text = ? AND action = ? LIMIT 1",
                    new String[]{text, String.valueOf(ACT_ADD)});
            wasAdded = c.moveToFirst();
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        if (wasAdded) {
            removeAction(text, ACT_ADD);
            removeAction(text, ACT_REORDER);
            noteCandidateEdit();
            return;
        }
        removeAction(text, ACT_REORDER);
        user.execSQL("DELETE FROM overrides WHERE text = ? AND action = ?",
                new Object[]{text, ACT_DELETE});
        user.execSQL("INSERT INTO overrides(text,code,action,pos,weight,ts) VALUES(?,?,?,?,?,?)",
                new Object[]{text, code == null ? "" : code, ACT_DELETE, -1, 0, now()});
        noteCandidateEdit();
    }

    public void restore(String text) { bumpUserRev(); removeAction(text, ACT_DELETE); }

    public void reorder(String text, String code, int pos) {
        bumpUserRev();
        removeAction(text, ACT_REORDER);
        user.execSQL("DELETE FROM overrides WHERE text = ? AND action = ?",
                new Object[]{text, ACT_DELETE});
        user.execSQL("INSERT INTO overrides(text,code,action,pos,weight,ts) VALUES(?,?,?,?,?,?)",
                new Object[]{text, code == null ? "" : code, ACT_REORDER, pos, 0, now()});
        noteCandidateEdit();
    }

    public void addWord(String text, String code, int weight) {
        bumpUserRev();
        restore(text);
        // v4.0.108: candidate delete now goes through permanentDelete(), which
        // blacklists the text in perm_deleted. Clear that blacklist here so a
        // directly-deleted word can be re-formed / re-added by the user later
        // ("需要的时候会自己再组词回去的"), same as permanentAdd() already does.
        user.execSQL("DELETE FROM perm_deleted WHERE text = ?", new Object[]{text});
        user.execSQL("DELETE FROM overrides WHERE text = ? AND action = ?",
                new Object[]{text, ACT_ADD});
        user.execSQL("INSERT INTO overrides(text,code,action,pos,weight,ts) VALUES(?,?,?,?,?,?)",
                new Object[]{text, code, ACT_ADD, -2, weight, now()});
        noteCandidateEdit();
    }

    public List<String> hiddenWords() {
        List<String> out = new ArrayList<>();
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT text FROM overrides WHERE action = ? ORDER BY ts DESC",
                    new String[]{String.valueOf(ACT_DELETE)});
            while (c.moveToNext()) out.add(c.getString(0));
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    /** All user-added words, for exporting a standard Rime .dict.yaml. */
    public List<String[]> userAddedWords() {
        List<String[]> out = new ArrayList<String[]>();
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT text, code, weight FROM overrides "
                    + "WHERE action = ? ORDER BY weight DESC, ts DESC",
                    new String[]{String.valueOf(ACT_ADD)});
            while (c.moveToNext()) {
                out.add(new String[]{c.getString(0), c.getString(1),
                        String.valueOf(c.getInt(2))});
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    public int overrideCount() {
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT COUNT(*) FROM overrides", null);
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Exception ignored) {
            return 0;
        } finally {
            if (c != null) c.close();
        }
    }

    // ------------------------------------------------------------------
    // Common / extended character flags (long press on a candidate)
    // ------------------------------------------------------------------

    private void setCharFlag(String text, int action) {
        bumpUserRev();
        user.execSQL("DELETE FROM overrides WHERE text = ? AND action IN (?, ?)",
                new Object[]{text, ACT_EXTENDED, ACT_COMMON});
        user.execSQL("INSERT INTO overrides(text,code,action,pos,weight,ts) "
                        + "VALUES(?,?,?,?,?,?)",
                new Object[]{text, "", action, -1, 0, now()});
    }

    /** Mark as rare: hidden while common-only mode is on. */
    public void markExtended(String text) { bumpUserRev(); setCharFlag(text, ACT_EXTENDED); }

    /** Mark as common: always shown even if it is a GBK-only character. */
    public void markCommon(String text) { bumpUserRev(); setCharFlag(text, ACT_COMMON); }

    public void clearCharFlag(String text) {
        bumpUserRev();
        user.execSQL("DELETE FROM overrides WHERE text = ? AND action IN (?, ?)",
                new Object[]{text, ACT_EXTENDED, ACT_COMMON});
    }

    public void clearCharFlags() {
        bumpUserRev();
        user.execSQL("DELETE FROM overrides WHERE action IN (?, ?)",
                new Object[]{ACT_EXTENDED, ACT_COMMON});
    }

    public void clearAll() { bumpUserRev(); user.execSQL("DELETE FROM overrides"); }

    // ------------------------------------------------------------------
    // Deploy: bake all adjustments INTO the code-table file itself
    // ------------------------------------------------------------------

    public static class DeployResult {
        public int deleted;
        public int added;
    }

    /**
     * 部署：把「删除的词」从码表 entries 物理删除、把「新增的词」写入码表，
     * 然后清空对应的删除/新增调整记录（调序与字符集标记保留）。
     */
    public DeployResult deploy() {
        // v3.8.9: DO NOT disable the native path here. It used to be persisted
        // BEFORE the DB transaction, so a failed/aborted deploy left the code
        // table unchanged yet switched the Rust fast path off permanently --
        // the Android twin of "StartMaintenance() without EndMaintenance()".
        // The flag is now persisted ONLY after a verified successful commit.
        bumpUserRev();
        DeployResult r = new DeployResult();

        // 待删除：overrides ACT_DELETE + perm_deleted
        Set<String> del = new HashSet<String>();
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT text FROM overrides WHERE action = ?",
                    new String[]{String.valueOf(ACT_DELETE)});
            while (c.moveToNext()) del.add(c.getString(0));
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        del.addAll(permanentDeletedWords());

        // 待新增：overrides ACT_ADD + permanent
        List<String[]> adds = new ArrayList<String[]>();
        adds.addAll(userAddedWords());
        adds.addAll(permanentWords());

        boolean committed = false;
        SQLiteDatabase rw = null;
        try {
            rw = SQLiteDatabase.openDatabase(builtinPath, null,
                    SQLiteDatabase.OPEN_READWRITE);
            rw.beginTransaction();
            for (String t : del) {
                rw.execSQL("DELETE FROM entries WHERE text = ?", new Object[]{t});
                r.deleted++;
            }
            int maxOrd = 0;
            Cursor mo = rw.rawQuery("SELECT MAX(ord) FROM entries", null);
            if (mo.moveToFirst()) maxOrd = mo.getInt(0);
            mo.close();
            int ord = maxOrd + 1;
            for (String[] a : adds) {
                String text = a[0], code = a[1];
                if (text == null || code == null || text.isEmpty() || code.isEmpty()) continue;
                int weight = 0;
                try { weight = Integer.parseInt(a[2]); } catch (Exception ignored) {}
                Cursor ex = rw.rawQuery(
                        "SELECT 1 FROM entries WHERE text = ? AND code = ? LIMIT 1",
                        new String[]{text, code});
                boolean exists = ex.moveToFirst();
                ex.close();
                if (exists) continue;
                rw.execSQL("INSERT INTO entries(text,code,weight,ord) VALUES(?,?,?,?)",
                        new Object[]{text, code, weight, ord++});
                r.added++;
            }
            rw.setTransactionSuccessful();
            rw.endTransaction();
            committed = true;
        } catch (Exception ex) {
            try { rw.endTransaction(); } catch (Exception ignored) {}
            throw new RuntimeException("部署失败：" + ex.getMessage(), ex);
        } finally {
            if (rw != null) try { rw.close(); } catch (Exception ignored) {}
        }

        // Only now is the on-device code table genuinely different from the
        // prebuilt Rust index. Any earlier exit above leaves the flag untouched.
        if (committed) NativeCore.disable(app);

        // 清空已固化的记录（调序/字符集标记保留）
        user.execSQL("DELETE FROM overrides WHERE action IN (?, ?)",
                new Object[]{ACT_DELETE, ACT_ADD});
        user.execSQL("DELETE FROM permanent");
        user.execSQL("DELETE FROM perm_deleted");
        return r;
    }

    // ------------------------------------------------------------------
    // Permanent dictionary (words written INTO the code table, not overrides)
    // ------------------------------------------------------------------

    private boolean builtinHas(String text) {
        Cursor c = null;
        try {
            c = builtin.rawQuery("SELECT 1 FROM entries WHERE text = ? LIMIT 1",
                    new String[]{text});
            return c.moveToFirst();
        } catch (Exception ignored) {
            return false;
        } finally {
            if (c != null) c.close();
        }
    }

    private boolean permanentHas(String text) {
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT 1 FROM permanent WHERE text = ? LIMIT 1",
                    new String[]{text});
            return c.moveToFirst();
        } catch (Exception ignored) {
            return false;
        } finally {
            if (c != null) c.close();
        }
    }

    /** True if the word already exists anywhere (builtin / permanent / added). */
    public boolean hasWord(String text) {
        if (builtinHas(text) || permanentHas(text)) return true;
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT 1 FROM overrides WHERE text = ? AND action = ? LIMIT 1",
                    new String[]{text, String.valueOf(ACT_ADD)});
            return c.moveToFirst();
        } catch (Exception ignored) {
            return false;
        } finally {
            if (c != null) c.close();
        }
    }

    /**
     * Write a word into the permanent dictionary. Returns false (no-op) when
     * the word already exists anywhere — the de-dup rule (需求 5).
     */
    public boolean permanentAdd(String text, String code, int weight) {
        bumpUserRev();
        if (text == null || text.isEmpty() || code == null || code.isEmpty()) return false;
        if (hasWord(text)) return false;
        user.execSQL("DELETE FROM perm_deleted WHERE text = ?", new Object[]{text});
        removeAction(text, ACT_DELETE);
        removeAction(text, ACT_ADD);
        user.execSQL("INSERT INTO permanent(text,code,weight,ts) VALUES(?,?,?,?)",
                new Object[]{text, code, weight, now()});
        noteCandidateEdit();
        return true;
    }

    /** Remove a word from the code table for good (blacklist + immediate hide). */
    public void permanentDelete(String text) {
        bumpUserRev();
        user.execSQL("INSERT OR REPLACE INTO perm_deleted(text) VALUES(?)",
                new Object[]{text});
        user.execSQL("DELETE FROM permanent WHERE text = ?", new Object[]{text});
        removeAction(text, ACT_ADD);
        removeAction(text, ACT_REORDER);
        user.execSQL("DELETE FROM overrides WHERE text = ? AND action = ?",
                new Object[]{text, ACT_DELETE});
        user.execSQL("INSERT INTO overrides(text,code,action,pos,weight,ts) VALUES(?,?,?,?,?,?)",
                new Object[]{text, "", ACT_DELETE, -1, 0, now()});
        noteCandidateEdit();
    }

    public List<String[]> permanentWords() {
        List<String[]> out = new ArrayList<String[]>();
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT text, code, weight FROM permanent "
                    + "ORDER BY weight DESC, ts ASC", null);
            while (c.moveToNext()) {
                out.add(new String[]{c.getString(0), c.getString(1),
                        String.valueOf(c.getInt(2))});
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    public List<String> permanentDeletedWords() {
        List<String> out = new ArrayList<String>();
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT text FROM perm_deleted ORDER BY text", null);
            while (c.moveToNext()) out.add(c.getString(0));
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    public int permanentCount() {
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT COUNT(*) FROM permanent", null);
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Exception ignored) {
            return 0;
        } finally {
            if (c != null) c.close();
        }
    }

    /**
     * 自动学词：上屏一个多字词组后记录一次使用，下次该码的候选里这个词排前。
     * 单字不学（避免干扰单字常用性排序）。
     */
    public void learn(String text, String code) {
        if (text == null || code == null) return;
        if (text.codePointCount(0, text.length()) < 2) return;
        // v4.0.135: master auto-learn switch. Existing learned words are kept
        // and still served; only NEW writes stop. Default on (legacy behaviour).
        if (!prefs().autoLearn) return;
        boolean changed = false;
        Cursor c = null;
        try {
            c = user.rawQuery("SELECT weight FROM learned WHERE text = ? AND code = ?",
                    new String[]{text, code});
            if (c.moveToFirst()) {
                int w = c.getInt(0);
                user.execSQL("UPDATE learned SET weight = ?, ts = ? WHERE text = ? AND code = ?",
                        new Object[]{w + 1, now(), text, code});
            } else {
                user.execSQL("INSERT INTO learned(text,code,weight,ts) VALUES(?,?,1,?)",
                        new Object[]{text, code, now()});
            }
            changed = true;
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        if (!changed) return;
        // Incremental update: re-read ONLY this code's learned slice instead of
        // rebuilding the whole user-state snapshot (4 SQL) after every commit.
        // Result lists are dropped so the next keystroke sees the new order.
        String[] fresh = loadLearnedFor(code);
        UserState s = state;
        if (s != null && fresh != null) {
            synchronized (this) { s.learned.put(code, fresh); }
        }
        bumpResultRev();
    }

    /** Exact same order / cap as the old per-key learned query. */
    private String[] loadLearnedFor(String code) {
        List<String> out = new ArrayList<String>(8);
        Cursor lc = null;
        try {
            lc = user.rawQuery("SELECT text FROM learned WHERE code = ? "
                    + "ORDER BY weight DESC, ts ASC LIMIT 30", new String[]{code});
            while (lc.moveToNext()) out.add(lc.getString(0));
        } catch (Exception ignored) {
            return null;
        } finally {
            if (lc != null) lc.close();
        }
        return out.toArray(new String[out.size()]);
    }

    /** Streaming cursor over every builtin entry, for full export. */
    public Cursor builtinAll() {
        return builtin.rawQuery("SELECT text, code, weight FROM entries ORDER BY ord ASC", null);
    }

    public boolean builtinContains(String text) { return builtinHas(text); }

    public void close() {
        if (split != null) split.close();
        try { user.close(); } catch (Exception ignored) {}
        try { builtin.close(); } catch (Exception ignored) {}
    }
}
