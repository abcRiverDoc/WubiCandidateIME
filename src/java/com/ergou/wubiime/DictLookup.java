package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.preference.PreferenceManager;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dictionary reverse lookup. Ported from weasel CandidateOps.cpp:
 *   QueryOneDb()          - generic SQLite dictionary, auto-detects word column
 *   PrepareFreewbDb()     - Freewb Dict 2.0 (SQLite with patched magic)
 *   QueryFreewbDb()       - Library(code, content) with UTF-16LE XOR 0x18 BLOBs
 *
 * The 8 dictionaries from the user's %APPDATA%\Rime\dicts (listed in
 * dict_query.json) are shipped in assets/dicts and staged into private storage
 * on first launch. A user-specified external .db is queried in addition.
 */
public class DictLookup {

    private static final String SQLITE_MAGIC = "SQLite format 3";
    private static final String FREEWB_MAGIC = "Freewb Dict";
    private static final String READY = ".ready";

    private static final long MIN_DB_BYTES = 1024L;

    /**
     * v4.0.78: dictionaries that shipped in older builds but no longer do.
     * Only 极点汉语 is bundled now (the other seven cost ~79 MB compressed and
     * ~220 MB once staged into filesDir). These exact names are deleted from
     * the private copy directory so an upgrade reclaims that space; any other
     * file the user put there is left alone.
     */
    private static final String[] RETIRED_BUILTIN_DICTS = {
        "21世纪大英汉词典.mdx.db",
        "21世纪英汉汉英双向词典.mdx.db",
        "国标汉语.db",
        "牛津汉英.db",
        "牛津英汉.db",
        "简单英汉词典.db",
        "高级汉语.db",
    };
    private static volatile List<String> cachedNames = null;

    /**
     * Stage assets/dicts into files/dicts. Safe to call repeatedly.
     *
     * v3.8.9: a .ready marker is NOT proof of readiness. Previously a failed
     * copy was swallowed by an empty catch and the marker was written anyway,
     * so the IME reported "已就绪" forever with half or none of the DBs. Now:
     *  - every expected DB is verified by real file content (size);
     *  - each DB is staged through a .tmp file + rename (no half-written DB);
     *  - the marker is written ONLY when all of them are present, and is
     *    removed on any failure so the next start retries automatically.
     */
    public static synchronized boolean ensureBuiltinDicts(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "dicts");
        if (!dir.exists() && !dir.mkdirs()) return false;
        // v4.0.89: a COPY -- expectedNames() hands back the static cache, and
        // removeAll on it would permanently drop the disabled entries from the
        // built-in list for the rest of the process.
        List<String> names = new ArrayList<String>(expectedNames(ctx));
        names.removeAll(disabledNames(ctx));
        if (names.isEmpty()) return false;
        // v6.6.902: only delete a built-in that is truly absent from the APK
        // index.json. A user-DISABLED dictionary still ships in the APK, so
        // its staged copy must stay (deleting it made builtinReady() false and
        // killed reverse lookup across ALL dictionaries).
        List<String> shipped = expectedNames(ctx);
        for (String retired : RETIRED_BUILTIN_DICTS) {
            if (shipped.contains(retired)) continue;
            File old = new File(dir, retired);
            if (old.isFile()) {
                try { old.delete(); } catch (Exception ignored) {}
            }
        }
        File marker = new File(dir, READY);
        if (marker.exists() && allPresent(dir, names)) return true;
        if (marker.exists() && !marker.delete()) return false;

        int failed = 0;
        for (String name : names) {
            File dest = new File(dir, name);
            // v6.6.675: verify the real DB header, not just file size. A
            // truncated/corrupt dest larger than MIN_DB_BYTES used to be
            // skipped forever (marker deleted, dest never restaged).
            if (isUsableDb(dest)) continue;
            File tmp = new File(dir, name + ".tmp");
            InputStream src = null;
            OutputStream os = null;
            boolean ok = false;
            try {
                // v6.6.916: update packages omit unchanged heavy dicts; the
                // device copy is authoritative. Only a genuinely fresh
                // device (no staged file yet) needs the APK copy -- and an
                // update package that lacks it reports a clear stale-install
                // message instead of a raw IO error.
                try {
                    src = ctx.getAssets().open("dicts/" + name);
                } catch (IOException missingInApk) {
                    if (!AssetTier.isFirstInstallPackage(ctx)) {
                        // No staged copy and no bundled bytes: cannot stage.
                        // Keep the marker deleted so builtinReady() is honest.
                        failed++;
                        continue;
                    }
                    throw missingInApk;
                }
                if (src == null) { failed++; continue; }
                os = new FileOutputStream(tmp);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = src.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
                os.close();
                os = null;
                ok = isUsableDb(tmp);
                if (ok) {
                    // rename(2) replaces atomically on Android; only fall back
                    // to delete + rename if the filesystem refuses to replace.
                    if (!tmp.renameTo(dest)) {
                        if (!(dest.exists() && dest.delete() && tmp.renameTo(dest))) {
                            ok = false;
                        }
                    }
                }
            } catch (Exception ignored) {
                ok = false;
            } finally {
                if (src != null) try { src.close(); } catch (Exception ignored) {}
                if (os != null) try { os.close(); } catch (Exception ignored) {}
                if (!ok) { try { tmp.delete(); } catch (Exception ignored) {} }
            }
            if (!ok) failed++;
        }
        if (failed > 0 || !allPresent(dir, names)) {
            try { marker.delete(); } catch (Exception ignored) {}
            return false;
        }
        try {
            FileOutputStream f = new FileOutputStream(marker);
            f.write("ok".getBytes("UTF-8"));
            f.close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Expected DB names: assets/dicts/index.json first, directory listing as fallback. */
    private static List<String> expectedNames(Context ctx) {
        List<String> cached = cachedNames;
        if (cached != null && !cached.isEmpty()) return cached;
        List<String> names = new ArrayList<String>();
        InputStream in = null;
        try {
            in = ctx.getAssets().open("dicts/index.json");
            byte[] buf = new byte[8192];
            StringBuilder sb = new StringBuilder();
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
            JSONArray arr = new JSONObject(sb.toString()).getJSONArray("dicts");
            for (int i = 0; i < arr.length(); i++) {
                names.add(arr.getJSONObject(i).getString("name"));
            }
        } catch (Exception ignored) {
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
        if (names.isEmpty()) {
            try {
                for (String s : ctx.getAssets().list("dicts")) {
                    if (s.endsWith(".db")) names.add(s);
                }
            } catch (Exception ignored) {}
        }
        if (!names.isEmpty()) cachedNames = names;
        return names;
    }

    private static boolean allPresent(File dir, List<String> names) {
        for (String name : names) {
            if (!isUsableDb(new File(dir, name))) return false;
        }
        return true;
    }

    /**
     * v6.6.675: a staged DB is usable only when it is big enough AND starts
     * with the 16-byte SQLite header. Size alone let a corrupt-but-large file
     * keep the .ready marker forever and prevented automatic restaging.
     */
    private static boolean isUsableDb(File f) {
        if (f == null || !f.isFile() || f.length() <= MIN_DB_BYTES) return false;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] head = new byte[16];
            int off = 0;
            while (off < head.length) {
                int n = in.read(head, off, head.length - off);
                if (n <= 0) return false;
                off += n;
            }
            // v6.6.902: 5 of the 8 built-in dictionaries are Freewb Dict 2.0
            // (queryFreewb reads them directly), not SQLite. Accept BOTH
            // native headers so staging never rejects valid built-in DBs.
            byte[] sqlite = SQLITE_MAGIC.getBytes("US-ASCII");
            byte[] freewb = FREEWB_MAGIC.getBytes("US-ASCII");
            boolean isSqlite = head[15] == 0;
            for (int i = 0; i < sqlite.length; i++) {
                if (head[i] != sqlite[i]) { isSqlite = false; break; }
            }
            boolean isFreewb = true;
            for (int i = 0; i < freewb.length; i++) {
                if (head[i] != freewb[i]) { isFreewb = false; break; }
            }
            return isSqlite || isFreewb;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    /** Marker alone is not proof: verify the staged DB files too (v3.8.9). */
    public static boolean builtinReady(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "dicts");
        if (!new File(dir, READY).exists()) return false;
        // v6.6.902: check the same ENABLED set that ensureBuiltinDicts()
        // stages. Checking all 8 expected names here made one disabled dict
        // fail the whole reverse-lookup feature permanently.
        List<String> names = new ArrayList<String>(expectedNames(ctx));
        names.removeAll(disabledNames(ctx));
        return !names.isEmpty() && allPresent(dir, names);
    }

    public static List<File> builtinDicts(Context ctx) {
        List<File> out = new ArrayList<File>();
        File dir = new File(ctx.getFilesDir(), "dicts");
        File[] fs = dir.listFiles();
        if (fs == null) return out;
        for (File f : fs) if (f.isFile() && f.getName().endsWith(".db")) out.add(f);
        return out;
    }

    // ------------------------------------------------------------------
    // v4.0.89: dictionary management (order / import / delete)
    //
    // Lookup order = the explicit user order first, then anything unlisted in
    // name order. Deleted built-ins are remembered as DISABLED so
    // ensureBuiltinDicts() stops re-staging them from the APK on next launch.
    // ------------------------------------------------------------------

    static final String KEY_DICT_ORDER = "dict_order_v4089";
    static final String KEY_DICT_DISABLED = "dict_disabled_v4089";

    /**
     * v6.6.680: hard cap on the number of dictionaries that may take part in
     * reverse lookup at once. Files beyond the cap stay on disk (never silently
     * deleted) but are not opened, so a folder full of imported .db files can
     * never turn one lookup into an unbounded series of SQLite opens.
     */
    public static final int MAX_ACTIVE_DICTS = 12;
    static final String KEY_DICT_REJECTS = "dict_import_rejects_v6680";

    /**
     * v4.1.13: name-list helpers live in rust_core/src/dictnames.rs.
     * v4.1.19: Java fallbacks removed; native failure degrades to empty.
     */
    private static List<String> splitNames(String raw) {
        List<String> out = new ArrayList<String>();
        String[] flat = NativeCore.dictSplitNames(raw == null ? "" : raw);
        if (flat == null) return out;
        for (String s : flat) if (s != null) out.add(s);
        return out;
    }

    private static String joinNames(List<String> names) {
        String[] arr = names == null ? new String[0]
                : names.toArray(new String[names.size()]);
        String joined = NativeCore.dictJoinNames(arr);
        return joined == null ? "" : joined;
    }

    private static SharedPreferences prefs(Context ctx) {
        return PreferenceManager.getDefaultSharedPreferences(ctx);
    }

    /** Built-in names baked into the APK (assets/dicts/index.json). */
    public static List<String> builtinNames(Context ctx) {
        return expectedNames(ctx);
    }

    public static boolean isBuiltinName(Context ctx, String name) {
        return builtinNames(ctx).contains(name);
    }

    public static List<String> disabledNames(Context ctx) {
        return splitNames(prefs(ctx).getString(KEY_DICT_DISABLED, ""));
    }

    public static void setDisabled(Context ctx, String name, boolean disabled) {
        List<String> cur = disabledNames(ctx);
        String[] next = NativeCore.dictSetDisabled(
                cur.toArray(new String[cur.size()]), name, disabled);
        if (next == null) return;
        List<String> out = new ArrayList<String>(next.length);
        for (String s : next) if (s != null) out.add(s);
        prefs(ctx).edit().putString(KEY_DICT_DISABLED, joinNames(out)).apply();
    }

    /**
     * Every dictionary currently staged on the device, in lookup order:
     * the user's explicit order first, then the rest alphabetically.
     * v4.1.13: ordering lives in rust_core/src/dictnames.rs (Java fallback
     * removed in v4.1.19; native failure -> empty list).
     */
    public static List<File> orderedDicts(Context ctx) {
        List<File> all = builtinDicts(ctx);
        Map<String, File> byName = new LinkedHashMap<String, File>();
        for (File f : all) byName.put(f.getName(), f);
        List<String> order = splitNames(prefs(ctx).getString(KEY_DICT_ORDER, ""));
        String[] allNames = byName.keySet().toArray(new String[byName.size()]);
        String[] orderArr = order.toArray(new String[order.size()]);
        String[] resolved = NativeCore.dictOrderNames(allNames, orderArr);
        List<File> out = new ArrayList<File>();
        if (resolved == null) return out;
        for (String n : resolved) {
            File f = byName.get(n);
            if (f != null) {
                out.add(f);
                // v6.6.680: fail-closed bound even for folders that already
                // hold more than the cap from an earlier build.
                if (out.size() >= MAX_ACTIVE_DICTS) break;
            }
        }
        return out;
    }

    /** Number of dictionaries that would actually be opened by a lookup. */
    public static int activeDictCount(Context ctx) {
        return orderedDicts(ctx).size();
    }

    /** v6.6.680: zero-logcat observable counter for cap refusals. */
    public static int importRejectCount(Context ctx) {
        return prefs(ctx).getInt(KEY_DICT_REJECTS, 0);
    }

    private static void noteImportRejected(Context ctx) {
        int n = importRejectCount(ctx);
        if (n < Integer.MAX_VALUE) {
            prefs(ctx).edit().putInt(KEY_DICT_REJECTS, n + 1).apply();
        }
    }

    public static void setOrder(Context ctx, List<String> names) {
        prefs(ctx).edit().putString(KEY_DICT_ORDER, joinNames(names)).apply();
    }

    /** Move one dictionary up (-1) or down (+1) in the lookup order. */
    public static void moveDict(Context ctx, String name, int delta) {
        List<File> list = orderedDicts(ctx);
        List<String> names = new ArrayList<String>();
        for (File f : list) names.add(f.getName());
        String[] next = NativeCore.dictMove(
                names.toArray(new String[names.size()]), name, delta);
        if (next == null) return;
        List<String> out = new ArrayList<String>(next.length);
        for (String s : next) if (s != null) out.add(s);
        setOrder(ctx, out);
    }

    private static String displayName(Context ctx, Uri uri) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        String last = uri.getLastPathSegment();
        return last == null ? "" : last;
    }

    /** Copy a user-picked .db into the private dictionary folder. */
    public static File importDict(Context ctx, Uri uri) throws Exception {
        // v6.6.680: refuse before copying anything. Reaching the cap is a
        // distinct, counted outcome -- not a generic I/O failure.
        if (activeDictCount(ctx) >= MAX_ACTIVE_DICTS) {
            noteImportRejected(ctx);
            throw new Exception("已启用 " + MAX_ACTIVE_DICTS
                    + " 本词典（上限），请先删除一本再导入");
        }
        File dir = new File(ctx.getFilesDir(), "dicts");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建词典目录");
        String name = displayName(ctx, uri);
        if (name == null || name.isEmpty()) name = "imported.db";
        name = name.replace('/', '_').replace('\\', '_');
        if (!name.toLowerCase().endsWith(".db")) name = name + ".db";
        String base = name.substring(0, name.length() - 3);
        File dest = new File(dir, name);
        int n = 2;
        while (dest.exists()) {
            dest = new File(dir, base + "_" + n + ".db");
            n++;
        }
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("打不开所选文件");
        File tmp = new File(dir, dest.getName() + ".tmp");
        try {
            OutputStream os = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                os.flush();
            } finally {
                try { os.close(); } catch (Throwable ignored) {}
            }
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
        if (tmp.length() <= MIN_DB_BYTES) {
            try { tmp.delete(); } catch (Throwable ignored) {}
            throw new Exception("文件太小或不是 SQLite 词典");
        }
        if (!tmp.renameTo(dest)) {
            try { tmp.delete(); } catch (Throwable ignored) {}
            throw new Exception("无法写入词典目录");
        }
        // A freshly imported dictionary goes to the FRONT of the order.
        List<String> order = new ArrayList<String>();
        order.add(dest.getName());
        for (File f : orderedDicts(ctx)) {
            if (!f.getName().equals(dest.getName())) order.add(f.getName());
        }
        setOrder(ctx, order);
        return dest;
    }

    /**
     * Delete a staged dictionary. Built-ins are additionally marked DISABLED,
     * otherwise ensureBuiltinDicts() would copy them back from the APK.
     */
    public static boolean deleteDict(Context ctx, File f) {
        if (f == null || !f.isFile()) return false;
        String name = f.getName();
        boolean builtin = isBuiltinName(ctx, name);
        boolean gone = f.delete();
        if (builtin) {
            setDisabled(ctx, name, true);
            // The .ready marker must go too, or a later enable would believe
            // every dictionary is present when one was deleted.
            try { new File(f.getParentFile(), READY).delete(); } catch (Throwable ignored) {}
        }
        List<String> order = new ArrayList<String>();
        for (String n : splitNames(prefs(ctx).getString(KEY_DICT_ORDER, ""))) {
            if (!n.equals(name)) order.add(n);
        }
        setOrder(ctx, order);
        return gone;
    }

    /** Re-enable a disabled built-in so the next ensure copies it back. */
    public static void restoreBuiltin(Context ctx, String name) {
        setDisabled(ctx, name, false);
        try { new File(new File(ctx.getFilesDir(), "dicts"), READY).delete(); }
        catch (Throwable ignored) {}
    }

    public static File resolveUserDict(Context ctx) {
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(ctx);
        String path = sp.getString(SettingsActivity.KEY_DICT_PATH, "");
        if (path != null && !path.isEmpty()) {
            File f = new File(path);
            if (f.isFile() && f.canRead()) return f;
        }
        File internal = new File(ctx.getFilesDir(), SettingsActivity.CUSTOM_DICT_NAME);
        if (internal.isFile() && internal.canRead()) return internal;
        return null;
    }

    /** Full reverse-lookup report shown in the long-press-enter floating panel. */
    public static String lookup(Context ctx, DictEngine engine, String word) {
        StringBuilder sb = new StringBuilder();
        sb.append("【").append(word).append("】\n\n");

        List<String> codes = engine.codesOf(word);
        sb.append("■ 内置方案词库\n");
        if (codes.isEmpty()) sb.append("    无编码记录\n");
        else {
            sb.append("    ");
            for (int i = 0; i < codes.size(); i++) {
                if (i > 0) sb.append(" / ");
                sb.append(codes.get(i));
            }
            sb.append("\n");
        }
        sb.append("\n");

        File user = resolveUserDict(ctx);
        if (user != null) {
            sb.append("■ 指定词典：").append(user.getName()).append("\n");
            List<String> lines = new ArrayList<String>();
            queryOne(ctx, user, word, lines, 25);
            for (String l : lines) sb.append("  ").append(l).append("\n");
            if (lines.isEmpty()) sb.append("    没有匹配\n");
            sb.append("\n");
        }

        // v4.0.89: honour the user's order (and skip deleted dictionaries).
        List<File> builtins = orderedDicts(ctx);
        if (!builtinReady(ctx) || builtins.isEmpty()) {
            sb.append("■ 内置反查词典\n    正在准备（首次启动需从安装包复制词典），或已全部禁用\n");
            return sb.toString();
        }
        sb.append("■ 反查词典（").append(builtins.size()).append(" 本，按设置顺序）\n\n");
        for (File f : builtins) {
            List<String> lines = new ArrayList<String>();
            queryOne(ctx, f, word, lines, 12);
            sb.append("  ◆ ").append(f.getName())
                    .append("  （").append(lines.size()).append(" 条）\n");
            for (String l : lines) sb.append("    ").append(l).append("\n");
            sb.append("\n");
        }
        return sb.toString();
    }

    private static void queryOne(Context ctx, File file, String word,
                                 List<String> lines, int max) {
        if (file == null || !file.isFile()) {
            lines.add("· 打不开词典");
            return;
        }
        if (isFreewb(file)) queryFreewb(ctx, file, word, lines, max);
        else queryGeneric(file, word, lines, max);
    }

    // ------------------------------------------------------------------
    // generic SQLite
    // ------------------------------------------------------------------

    /** v6.6.910: column-name heuristic lives in Rust
     *  (`dictnames::looks_like_word_column`); false on native failure. */
    private static boolean looksLikeWordColumn(String col) {
        return col != null && NativeCore.dictLooksLikeWordColumn(col);
    }

    private static String q(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private static void queryGeneric(File file, String word, List<String> lines, int max) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(file.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            // v4.0.81: mmap the dictionary instead of read()-copying 7.8 MB
            // per reverse lookup. READONLY files are never written.
            SqliteTuning.apply(db);
        } catch (Exception e) {
            lines.add("· 打不开：" + e.getMessage());
            return;
        }
        try {
            List<String> tables = new ArrayList<String>();
            Cursor t = null;
            try {
                t = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
                while (t.moveToNext()) {
                    String name = t.getString(0);
                    if (name != null && !name.startsWith("sqlite_")) tables.add(name);
                }
            } catch (Exception ignored) {
            } finally {
                if (t != null) t.close();
            }
            int hits = 0;
            for (String table : tables) {
                if (hits >= max) break;
                String keyCol = null;
                Cursor ci = null;
                try {
                    ci = db.rawQuery("PRAGMA table_info(" + q(table) + ")", null);
                    while (ci.moveToNext()) {
                        String col = ci.getString(1);
                        if (col != null && keyCol == null && looksLikeWordColumn(col))
                            keyCol = col;
                    }
                } catch (Exception ignored) {
                } finally {
                    if (ci != null) ci.close();
                }
                if (keyCol == null) continue;
                for (int pass = 0; pass < 2 && hits < max; pass++) {
                    String sql = "SELECT * FROM " + q(table) + " WHERE " + q(keyCol)
                            + (pass == 0 ? " = ?" : " LIKE ?") + " LIMIT 8";
                    String param = pass == 0 ? word : "%" + word + "%";
                    Cursor r = null;
                    int rows = 0;
                    try {
                        r = db.rawQuery(sql, new String[]{param});
                        while (r.moveToNext() && hits < max) {
                            rows++;
                            String head = "", def = "";
                            for (int c = 0; c < r.getColumnCount(); c++) {
                                String v = r.getString(c);
                                if (v == null || v.isEmpty()) continue;
                                if (head.isEmpty()) head = v;
                                else { def = clip(v, 140); break; }
                            }
                            lines.add("· " + head + (def.isEmpty() ? "" : "：" + def));
                            hits++;
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (r != null) r.close();
                    }
                    if (rows > 0) break;
                }
            }
        } finally {
            db.close();
        }
    }

    // ------------------------------------------------------------------
    // Freewb Dict 2.0
    // ------------------------------------------------------------------

    private static boolean isFreewb(File f) {
        byte[] hdr = new byte[11];
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            return in.read(hdr) == 11
                    && new String(hdr, "US-ASCII").startsWith("Freewb Dict");
        } catch (Exception ignored) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static File patchedCopy(Context ctx, File src) {
        File tmp = new File(ctx.getCacheDir(), "freewb_patched.db");
        InputStream in = null;
        OutputStream os = null;
        try {
            in = new FileInputStream(src);
            os = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (os != null) try { os.close(); } catch (Exception ignored) {}
        }
        java.io.RandomAccessFile rf = null;
        try {
            rf = new java.io.RandomAccessFile(tmp, "rw");
            byte[] magic = new byte[16];
            byte[] s = SQLITE_MAGIC.getBytes("US-ASCII");
            System.arraycopy(s, 0, magic, 0, s.length);
            rf.seek(0);
            rf.write(magic);
        } catch (Exception e) {
            return null;
        } finally {
            if (rf != null) try { rf.close(); } catch (Exception ignored) {}
        }
        return tmp;
    }

    /** v6.6.908: Freewb Dict 2.0 BLOB decoding lives in Rust
     *  (`dictnames::decode_freewb`, reached via NativeCore.decodeFreewb).
     *  Null return = native unavailable -> empty text (no Java fallback). */
    private static String decodeFreewb(byte[] data) {
        if (data == null) return "";
        String decoded = NativeCore.decodeFreewb(data);
        if (decoded == null) return "";
        return clip(decoded, 180);
    }

    private static void queryFreewb(Context ctx, File file, String word,
                                    List<String> lines, int max) {
        File real = patchedCopy(ctx, file);
        if (real == null) {
            lines.add("· 无法准备极点词典副本");
            return;
        }
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(real.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            SqliteTuning.apply(db);   // v4.0.81: see above
        } catch (Exception e) {
            lines.add("· 打不开极点词典：" + e.getMessage());
            return;
        }
        try {
            int hits = 0;
            for (int pass = 0; pass < 2 && hits < max; pass++) {
                String sql = "SELECT code, content FROM Library WHERE code "
                        + (pass == 0 ? " = ?" : " LIKE ?") + " LIMIT 8";
                String param = pass == 0 ? word : "%" + word + "%";
                Cursor r = null;
                int rows = 0;
                try {
                    r = db.rawQuery(sql, new String[]{param});
                    while (r.moveToNext() && hits < max) {
                        rows++;
                        String code = r.getString(0);
                        String body = decodeFreewb(r.getBlob(1));
                        lines.add("· " + (code == null ? "" : code)
                                + (body.isEmpty() ? "" : "：" + body));
                        hits++;
                    }
                } catch (Exception ignored) {
                } finally {
                    if (r != null) r.close();
                }
                if (rows > 0) break;
            }
        } finally {
            db.close();
        }
    }

    private static String clip(String s, int maxChars) {
        if (s == null) return "";
        return s.length() <= maxChars ? s : s.substring(0, maxChars) + "…";
    }
}
