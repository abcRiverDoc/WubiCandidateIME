package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Multi-schema store (v3.9.0).
 *
 * Replaces the old "built-in OR one custom user_schema.db" switch with a real
 * registry: every imported schema owns its own directory and SQLite DB, and
 * the active one is chosen by id. The built-in schema is a normal entry too,
 * so it can be deleted (and restored from assets) like any other.
 *
 * State rules carried over from v3.8.9:
 *   - "ready" is decided by opening the DB and counting entries, NEVER by the
 *     existence of a marker / registry file;
 *   - every import writes to a .tmp file, is probed, then atomically replaces
 *     the live DB. Only after that does the registry / active id change;
 *   - a failed import removes its staging directory and reports the reason;
 *   - deleting the active schema first moves the selection to a valid one,
 *     and refuses when no other valid schema exists.
 */
public class SchemaStore {

    public static final String BUILTIN_ID = "builtin";
    public static final String BUILTIN_DB = "wubi98.db";
    public static final String LEGACY_DB = "user_schema.db";

    private static final String ROOT = "schemas";
    private static final String REGISTRY = "registry.json";
    private static final String DB_NAME = "dict.db";
    private static final long MAX_ENTRY_BYTES = 400L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 700L * 1024 * 1024;

    /** One row in the schema list. Probe results are always fresh. */
    public static class Entry {
        public String id;
        public String name;
        public String db;          // path relative to filesDir
        public boolean builtin;
        public boolean valid;      // real DB opened and entries > 0
        public boolean restoreable;// built-in DB missing but assets can restore it
        public long entries;
        public long ts;
    }

    /** Result of a mutating operation. Never silently "ok". */
    public static class Op {
        public boolean ok;
        public String msg;
        public String id;

        Op(boolean ok, String msg) { this(ok, msg, ""); }

        Op(boolean ok, String msg, String id) {
            this.ok = ok;
            this.msg = msg;
            this.id = id;
        }
    }

    private static File root(Context ctx) {
        return new File(ctx.getFilesDir(), ROOT);
    }

    private static File registryFile(Context ctx) {
        return new File(root(ctx), REGISTRY);
    }

    private static SharedPreferences sp(Context ctx) {
        return PreferenceManager.getDefaultSharedPreferences(ctx);
    }

    /** Signal the running IME that its open DB handle is stale. */
    private static void bumpRev(Context ctx) {
        sp(ctx).edit()
                .putLong(SettingsActivity.KEY_SCHEMA_REV, System.currentTimeMillis())
                .apply();
    }

    public static long currentRev(Context ctx) {
        return sp(ctx).getLong(SettingsActivity.KEY_SCHEMA_REV, 0L);
    }

    public static String activeId(Context ctx) {
        return sp(ctx).getString(SettingsActivity.KEY_ACTIVE_SCHEMA, BUILTIN_ID);
    }

    public static boolean isBuiltinActive(Context ctx) {
        return BUILTIN_ID.equals(activeId(ctx));
    }

    public static File dbFile(Context ctx, Entry e) {
        return new File(ctx.getFilesDir(), e.db);
    }

    /**
     * Open a candidate DB and count its entries. -1 means "not a usable DB".
     * This is the ONLY readiness test; no marker files are trusted.
     */
    /** meta.source written by tools/make_dict.py. A replaced table says rime-schema. */
    public static final String SHIPPED_SOURCE =
            "weasel-custom-src / wubi98_ci + wubi98_dz";

    /**
     * Real-data check for "is this still the shipped code table?". Row count
     * alone is not enough: an imported table can coincidentally have the same
     * number of entries and would wrongly re-enable the Rust fast path.
     */
    public static boolean isShippedBuiltin(File f) {
        if (f == null || !f.isFile()) return false;
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            c = db.rawQuery("SELECT value FROM meta WHERE key = ?",
                    new String[]{"source"});
            return c.moveToFirst() && SHIPPED_SOURCE.equals(c.getString(0));
        } catch (Exception ignored) {
            return false;
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
            if (db != null) try { db.close(); } catch (Exception ignored) {}
        }
    }

    public static long probe(File f) {
        if (f == null || !f.isFile() || f.length() < 4096) return -1L;
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            c = db.rawQuery("SELECT COUNT(*) FROM entries", null);
            if (!c.moveToFirst()) return -1L;
            return c.getLong(0);
        } catch (Exception ignored) {
            return -1L;
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
            if (db != null) try { db.close(); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------
    // registry
    // ------------------------------------------------------------------

    private static JSONArray readItems(Context ctx) {
        File f = registryFile(ctx);
        if (!f.isFile()) return null;
        try {
            byte[] b = readAll(f);
            JSONObject o = new JSONObject(new String(b, "UTF-8"));
            return o.optJSONArray("items");
        } catch (Exception ignored) {
            return null;
        }
    }

    private static byte[] readAll(File f) throws IOException {
        InputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static boolean writeItems(Context ctx, JSONArray items) {
        File dir = root(ctx);
        if (!dir.exists() && !dir.mkdirs()) return false;
        File dest = registryFile(ctx);
        File tmp = new File(dir, REGISTRY + ".tmp");
        try {
            JSONObject o = new JSONObject();
            o.put("version", 1);
            o.put("items", items);
            OutputStream os = new FileOutputStream(tmp);
            try {
                os.write(o.toString(2).getBytes("UTF-8"));
                os.flush();
            } finally {
                os.close();
            }
            if (dest.exists() && !dest.delete()) return false;
            return tmp.renameTo(dest);
        } catch (Exception ignored) {
            return false;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static JSONObject builtinItem() throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", BUILTIN_ID);
        o.put("name", "内置大猫方案 wubi98_ci");
        o.put("db", BUILTIN_DB);
        o.put("builtin", true);
        o.put("ts", 0);
        return o;
    }

    /** First run: seed the built-in row, and migrate a v3.8.x custom schema. */
    private static void migrateIfNeeded(Context ctx) {
        if (readItems(ctx) != null) return;
        JSONArray items = new JSONArray();
        try {
            items.put(builtinItem());
        } catch (Exception ignored) {
        }
        SharedPreferences p = sp(ctx);
        String active = BUILTIN_ID;
        File legacy = new File(ctx.getFilesDir(), LEGACY_DB);
        if (p.getBoolean(SettingsActivity.KEY_USE_CUSTOM_SCHEMA, false)
                && probe(legacy) > 0) {
            String id = "legacy_custom";
            File dir = new File(root(ctx), id);
            File dest = new File(dir, DB_NAME);
            if (!dir.exists()) dir.mkdirs();
            if (copyFile(legacy, dest) && probe(dest) > 0) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    String name = p.getString(SettingsActivity.KEY_SCHEMA_FILE, "");
                    o.put("name", name.isEmpty() ? "旧版自定义方案" : name);
                    o.put("db", ROOT + "/" + id + "/" + DB_NAME);
                    o.put("builtin", false);
                    o.put("ts", System.currentTimeMillis());
                    items.put(o);
                    active = id;
                } catch (Exception ignored) {
                }
            } else {
                if (dest.exists()) dest.delete();
            }
        }
        writeItems(ctx, items);
        p.edit()
                .putString(SettingsActivity.KEY_ACTIVE_SCHEMA, active)
                .putBoolean(SettingsActivity.KEY_USE_CUSTOM_SCHEMA,
                        !BUILTIN_ID.equals(active))
                .apply();
    }

    /** All schemas, always with a fresh real-DB probe. Built-in is first. */
    public static List<Entry> list(Context ctx) {
        migrateIfNeeded(ctx);
        // v4.1.17: registry parsing lives in rust_core/src/registry.rs;
        // v4.1.19 Java/org.json list fallback removed -> empty list on failure.
        List<Entry> nativeOut = listNative(ctx);
        return nativeOut == null ? new ArrayList<Entry>() : nativeOut;
    }

    /**
     * v4.1.17: Rust registry.json parse + fresh probes. Null = fall back to
     * the frozen org.json path in list().
     */
    private static List<Entry> listNative(Context ctx) {
        File f = registryFile(ctx);
        if (!f.isFile()) return null;
        try {
            byte[] b = readAll(f);
            String[] flat = NativeCore.registryItems(new String(b, "UTF-8"));
            if (flat == null || flat.length % 5 != 0) return null;
            List<Entry> out = new ArrayList<Entry>();
            boolean seenBuiltin = false;
            for (int i = 0; i + 4 < flat.length; i += 5) {
                String id = flat[i];
                String db = flat[i + 2];
                if (id == null || id.isEmpty() || db == null || db.isEmpty()) continue;
                long ts;
                try {
                    ts = Long.parseLong(flat[i + 4]);
                } catch (Exception e) {
                    return null;
                }
                Entry e = new Entry();
                e.id = id;
                e.name = flat[i + 1] == null ? id : flat[i + 1];
                e.db = db;
                e.builtin = "1".equals(flat[i + 3]);
                e.ts = ts;
                e.entries = probe(new File(ctx.getFilesDir(), e.db));
                e.valid = e.entries > 0;
                e.restoreable = e.builtin && !e.valid;
                if (BUILTIN_ID.equals(e.id)) seenBuiltin = true;
                out.add(e);
            }
            if (!seenBuiltin) {
                Entry e = new Entry();
                e.id = BUILTIN_ID;
                e.name = "内置大猫方案 wubi98_ci";
                e.db = BUILTIN_DB;
                e.builtin = true;
                e.entries = probe(new File(ctx.getFilesDir(), BUILTIN_DB));
                e.valid = e.entries > 0;
                e.restoreable = !e.valid;
                out.add(0, e);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Entry find(Context ctx, String id) {
        for (Entry e : list(ctx)) if (e.id.equals(id)) return e;
        return null;
    }

    /** Name shown in the settings status line, with an honest fallback note. */
    public static String activeLabel(Context ctx) {
        String id = activeId(ctx);
        Entry e = find(ctx, id);
        if (e == null) return "无可用方案（已回退内置）";
        if (!e.valid) return e.name + "（词库不可用，已回退内置）";
        return e.name + (BUILTIN_ID.equals(id) ? "" : " 〔导入〕");
    }

    /**
     * DB that the engine should open. If the selected schema is broken, fall
     * back to another valid one and fix the preference so the UI catches up.
     */
    public static File activeDb(Context ctx) {
        String id = activeId(ctx);
        Entry chosen = find(ctx, id);
        if (chosen != null && chosen.valid) return dbFile(ctx, chosen);
        List<Entry> all = list(ctx);
        for (Entry e : all) {
            if (!e.valid || e.id.equals(id)) continue;
            sp(ctx).edit()
                    .putString(SettingsActivity.KEY_ACTIVE_SCHEMA, e.id)
                    .putBoolean(SettingsActivity.KEY_USE_CUSTOM_SCHEMA, !e.builtin)
                    .putString(SettingsActivity.KEY_SCHEMA_FILE, e.name)
                    .apply();
            return dbFile(ctx, e);
        }
        ensureBuiltin(ctx);
        sp(ctx).edit()
                .putString(SettingsActivity.KEY_ACTIVE_SCHEMA, BUILTIN_ID)
                .putBoolean(SettingsActivity.KEY_USE_CUSTOM_SCHEMA, false)
                .apply();
        return new File(ctx.getFilesDir(), BUILTIN_DB);
    }

    // ------------------------------------------------------------------
    // built-in restore / delete
    // ------------------------------------------------------------------

    /** Copy the shipped DB from assets, tmp + rename, then probe it. */
    public static boolean ensureBuiltin(Context ctx) {
        return ensureBuiltin(ctx, false);
    }

    /**
     * force=true always re-copies the shipped table. A user-facing "restore
     * built-in" must also undo a REPLACED built-in table: probe() alone would
     * see a perfectly valid DB and leave the imported words in place.
     */
    public static boolean ensureBuiltin(Context ctx, boolean force) {
        File dest = new File(ctx.getFilesDir(), BUILTIN_DB);
        if (!force && probe(dest) > 0) return true;
        File tmp = new File(ctx.getFilesDir(), BUILTIN_DB + ".tmp");
        InputStream in = null;
        OutputStream os = null;
        try {
            // v6.6.916: update packages omit unchanged wubi98.db; a fresh
            // device with an update-only APK has neither staged copy nor
            // bundled bytes -> fail cleanly (caller shows an error).
            try {
                in = ctx.getAssets().open(BUILTIN_DB);
            } catch (java.io.IOException missingInApk) {
                return false;
            }
            os = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
        } catch (Exception e) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (os != null) try { os.close(); } catch (Exception ignored) {}
        }
        // v6.6.675: rename(2) replaces atomically; only fall back to delete +
        // rename when the filesystem refuses to replace the destination.
        if (!tmp.renameTo(dest)) {
            if (!(dest.exists() && dest.delete() && tmp.renameTo(dest))) {
                tmp.delete();
                return false;
            }
        }
        return probe(dest) > 0;
    }

    public static Op restoreBuiltin(Context ctx) {
        boolean ok = ensureBuiltin(ctx, true);
        if (!ok) return new Op(false, "恢复失败：内置词库复制或校验未通过");
        bumpRev(ctx);
        // The table is byte-for-byte the shipped one now, so the Rust index
        // matches again. tryReenableNative() refuses when another schema is
        // active; in that case clear the flag directly (row count is guarded
        // by the exact copy above, not by a guess).
        if (!DictEngine.tryReenableNative(ctx) && !isBuiltinActive(ctx)) {
            NativeCore.reenable(ctx);
        }
        return new Op(true, "内置方案已恢复为 APK 原装词库，可在列表里设为当前");
    }

    /** Verify the target DB is real before persisting the selection. */
    public static Op setActive(Context ctx, String id) {
        Entry e = find(ctx, id);
        if (e == null) return new Op(false, "找不到这个方案");
        if (!e.valid) {
            return new Op(false, e.builtin
                    ? "内置词库已删除，请先点「恢复内置方案」"
                    : "这个方案的词库打不开，请重新导入");
        }
        sp(ctx).edit()
                .putString(SettingsActivity.KEY_ACTIVE_SCHEMA, id)
                .putBoolean(SettingsActivity.KEY_USE_CUSTOM_SCHEMA, !e.builtin)
                .putString(SettingsActivity.KEY_SCHEMA_FILE, e.name)
                .apply();
        bumpRev(ctx);
        return new Op(true, "已切换到：" + e.name + "（" + e.entries + " 词条）");
    }

    /** Never leave the IME without a usable schema. */
    public static Op remove(Context ctx, String id) {
        Entry e = find(ctx, id);
        if (e == null) return new Op(false, "找不到这个方案");
        String active = activeId(ctx);
        if (active.equals(id)) {
            String fallback = "";
            for (Entry x : list(ctx)) {
                if (!x.id.equals(id) && x.valid) {
                    fallback = x.id;
                    break;
                }
            }
            if (fallback.isEmpty()) {
                return new Op(false, "至少保留一个可用方案：请先导入新方案，或恢复内置方案");
            }
            Op sw = setActive(ctx, fallback);
            if (!sw.ok) return sw;
        }
        if (e.builtin) {
            File f = new File(ctx.getFilesDir(), BUILTIN_DB);
            if (f.exists() && !f.delete()) return new Op(false, "内置词库删除失败");
            return new Op(true, "内置方案已删除（APK 内仍保留，可随时恢复）");
        }
        File dir = new File(root(ctx), id);
        if (dir.exists() && !deleteTree(dir)) {
            return new Op(false, "方案目录删除失败：" + dir.getName());
        }
        JSONArray items = readItems(ctx);
        if (items == null) return new Op(false, "注册表不可读，删除未完成");
        JSONArray next = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            try {
                if (!id.equals(items.getJSONObject(i).optString("id", ""))) {
                    next.put(items.getJSONObject(i));
                }
            } catch (Exception ignored) {
            }
        }
        if (!writeItems(ctx, next)) return new Op(false, "方案已删，但注册表写入失败");
        return new Op(true, "已删除方案：" + e.name);
    }

    // ------------------------------------------------------------------
    // import / replace
    // ------------------------------------------------------------------

    /** Import a .zip schema pack or a single .schema.yaml / .dict.yaml. */
    public static Op importSchema(Context ctx, Uri uri, String hintName) {
        String id = "s" + System.currentTimeMillis();
        File dir = new File(root(ctx), id);
        File src = new File(dir, "src");
        if (!src.exists() && !src.mkdirs()) {
            return new Op(false, "无法创建方案目录");
        }
        try {
            unpack(ctx, uri, src);
            List<String> names = dictionaryNames(src);
            if (names.isEmpty()) {
                throw new Exception("文件里没有 .schema.yaml 或 .dict.yaml");
            }
            List<String> missing = new ArrayList<String>();
            List<File> chain = RimeSchema.resolveChain(src, names, missing);
            if (chain.isEmpty()) {
                throw new Exception("没找到码表，缺：" + missing.toString());
            }
            File tmp = new File(dir, DB_NAME + ".tmp");
            RimeSchema.Report rep = RimeSchema.importInto(chain, tmp);
            long n = probe(tmp);
            if (rep.entries == 0 || n <= 0) {
                throw new Exception("解析结果为空或词库打不开");
            }
            File dest = new File(dir, DB_NAME);
            if (!atomicReplace(tmp, dest)) {
                throw new Exception("词库落盘失败");
            }
            String name = hintName;
            if (name != null) {
                String low = name.toLowerCase();
                // A document filename is a poor display name; prefer the
                // schema's own id when the pack contains a .schema.yaml.
                if (low.endsWith(".zip") || low.endsWith(".yaml")
                        || low.endsWith(".yml") || low.endsWith(".txt")) name = "";
            }
            if (name == null || name.trim().isEmpty()) {
                List<File> schemas = RimeSchema.findSchemas(src);
                name = schemas.isEmpty() ? "导入方案 " + id
                        : schemas.get(0).getName().replace(".schema.yaml", "");
            }
            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("name", name);
            item.put("db", ROOT + "/" + id + "/" + DB_NAME);
            item.put("builtin", false);
            item.put("ts", System.currentTimeMillis());
            JSONArray items = readItems(ctx);
            if (items == null) items = new JSONArray();
            items.put(item);
            if (!writeItems(ctx, items)) {
                throw new Exception("注册表写入失败");
            }
            return new Op(true, "方案已导入：" + rep.entries + " 词条 / "
                    + rep.chars + " 单字全码 / " + rep.files.size() + " 个码表文件"
                    + (missing.isEmpty() ? "" : "；缺 " + missing.size() + " 个文件"),
                    id);
        } catch (Exception ex) {
            deleteTree(dir);
            return new Op(false, "导入失败：" + ex.getMessage());
        }
    }

    /**
     * Replace ONLY the code table of the current (or chosen) schema. The
     * schema config stays untouched. Backs up the live DB and restores it if
     * anything fails.
     */
    public static Op replaceDict(Context ctx, String id, Uri uri, String hintName) {
        Entry e = find(ctx, id);
        if (e == null) return new Op(false, "找不到这个方案");
        if (!e.valid && !e.builtin) {
            return new Op(false, "这个方案的词库已损坏，请删除后重新导入");
        }
        File dest = dbFile(ctx, e);
        File staging = new File(root(ctx), ".incoming_" + id);
        deleteTree(staging);
        if (!staging.mkdirs()) return new Op(false, "无法创建临时目录");
        try {
            unpack(ctx, uri, staging);
            List<String> names = dictionaryNames(staging);
            if (names.isEmpty()) {
                throw new Exception("文件里没有 .dict.yaml 或 .schema.yaml");
            }
            List<String> missing = new ArrayList<String>();
            List<File> chain = RimeSchema.resolveChain(staging, names, missing);
            if (chain.isEmpty()) {
                throw new Exception("没找到码表，缺：" + missing.toString());
            }
            File tmp = new File(dest.getParentFile(), dest.getName() + ".new");
            if (tmp.exists()) tmp.delete();
            RimeSchema.Report rep = RimeSchema.importInto(chain, tmp);
            long n = probe(tmp);
            if (rep.entries == 0 || n <= 0) {
                throw new Exception("解析结果为空或新词库打不开");
            }
            File backup = new File(dest.getParentFile(), dest.getName() + ".bak");
            if (backup.exists()) backup.delete();
            boolean had = dest.exists() && dest.renameTo(backup);
            if (!tmp.renameTo(dest)) {
                if (had) backup.renameTo(dest);
                throw new Exception("新词库替换失败，已回退");
            }
            if (e.builtin) {
                // The prebuilt Rust index only mirrors the SHIPPED code table.
                // A replaced built-in table must never use it.
                NativeCore.disable(ctx.getApplicationContext());
            }
            if (backup.exists()) backup.delete();
            bumpRev(ctx);
            return new Op(true, "词库已替换：" + rep.entries + " 词条 / "
                    + rep.chars + " 单字全码"
                    + (e.builtin ? "（native 加速已停用，索引不再匹配）" : ""));
        } catch (Exception ex) {
            return new Op(false, "词库替换失败：" + ex.getMessage());
        } finally {
            deleteTree(staging);
        }
    }

    /** Names for resolveChain: prefer the schema's translator/dictionary. */
    private static List<String> dictionaryNames(File dir) {
        List<String> names = new ArrayList<String>();
        List<File> schemas = RimeSchema.findSchemas(dir);
        if (!schemas.isEmpty()) {
            names.addAll(RimeSchema.schemaDictionaries(schemas.get(0)));
        }
        if (names.isEmpty()) {
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (f.isFile() && f.getName().endsWith(".dict.yaml")) {
                        String n = f.getName().replace(".dict.yaml", "");
                        if (!names.contains(n)) names.add(n);
                    }
                }
            }
        }
        return names;
    }

    // ------------------------------------------------------------------
    // file helpers
    // ------------------------------------------------------------------

    /**
     * Unpack into a FLAT directory (basename only, no Zip Slip). Detects zip
     * by its magic bytes, not by the SAF document's display name.
     */
    private static void unpack(Context ctx, Uri uri, File dir) throws Exception {
        InputStream raw = ctx.getContentResolver().openInputStream(uri);
        if (raw == null) throw new Exception("打不开所选文件");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建目录");
        BufferedInputStream bin = new BufferedInputStream(raw);
        byte[] buf = new byte[64 * 1024];
        long total = 0L;
        try {
            bin.mark(8);
            byte[] sig = new byte[4];
            int got = bin.read(sig);
            bin.reset();
            boolean zip = got == 4 && sig[0] == 'P' && sig[1] == 'K'
                    && sig[2] == 3 && sig[3] == 4;
            if (zip) {
                ZipInputStream zis = new ZipInputStream(bin);
                ZipEntry ze;
                while ((ze = zis.getNextEntry()) != null) {
                    String flat = flatten(ze.getName());
                    if (!ze.isDirectory() && isSourceFile(flat)) {
                        long written = writeOne(zis, new File(dir, flat), buf);
                        total += written;
                        if (total > MAX_TOTAL_BYTES) {
                            throw new Exception("方案包太大（超过 700 MB）");
                        }
                    }
                    zis.closeEntry();
                }
                zis.close();
            } else {
                String flat = flatten(uri.getLastPathSegment());
                if (!isSourceFile(flat)) {
                    throw new Exception("只支持 .zip / .yaml / .txt 文件");
                }
                writeOne(bin, new File(dir, flat), buf);
            }
        } finally {
            try { bin.close(); } catch (Exception ignored) {}
        }
        File[] fs = dir.listFiles();
        if (fs == null || fs.length == 0) throw new Exception("没有解出任何方案文件");
    }

    private static boolean isSourceFile(String name) {
        String s = name.toLowerCase();
        return s.endsWith(".yaml") || s.endsWith(".yml")
                || s.endsWith(".txt");
    }

    private static String flatten(String name) {
        if (name == null) return "";
        return new File(name.replace("\\", "/")).getName();
    }

    private static long writeOne(InputStream in, File dest, byte[] buf) throws Exception {
        OutputStream os = new FileOutputStream(dest);
        long n = 0L;
        try {
            int r;
            while ((r = in.read(buf)) > 0) {
                n += r;
                if (n > MAX_ENTRY_BYTES) throw new Exception("单个文件超过 400 MB");
                os.write(buf, 0, r);
            }
            os.flush();
        } finally {
            os.close();
        }
        return n;
    }

    private static boolean atomicReplace(File tmp, File dest) {
        File old = new File(dest.getParentFile(), dest.getName() + ".old");
        if (old.exists()) old.delete();
        boolean had = dest.exists() && dest.renameTo(old);
        if (!tmp.renameTo(dest)) {
            if (had) old.renameTo(dest);
            return false;
        }
        if (had) old.delete();
        return true;
    }

    private static boolean copyFile(File src, File dest) {
        InputStream in = null;
        OutputStream os = null;
        try {
            in = new java.io.FileInputStream(src);
            os = new FileOutputStream(dest);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            return true;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (os != null) try { os.close(); } catch (Exception ignored) {}
        }
    }

    private static boolean deleteTree(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) if (!deleteTree(k)) return false;
            }
        }
        return f.delete();
    }
}
