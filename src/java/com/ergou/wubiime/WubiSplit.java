package com.ergou.wubiime;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Wubi98 glyph decomposition and the common / extended character sets.
 *
 * Built offline from the standard Wubi-98 glyph spelling table:
 *   GB2312 (6763 chars) -> common set
 *   GBK-only            -> extended set
 * plus full code, pinyin and PUA root glyphs for every character.
 *
 * Used by the reverse-lookup panel (split result pinned at the top) and by
 * DictEngine (default common-char filtering). Purely local, read-only.
 */
public class WubiSplit {

    private static final String ASSET_DB = "split.db";
    private static final String LOCAL_DB = "split.db";

    public static class Row {
        public String ch;
        public String fullcode;
        public String pinyin;
        public String roots;
        public String charset;
    }

    private final SQLiteDatabase db;
    private final Set<String> common = new HashSet<String>();

    private WubiSplit(SQLiteDatabase db) {
        this.db = db;
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT ch FROM glyph WHERE charset = ?",
                    new String[]{"GB2312"});
            while (c.moveToNext()) common.add(c.getString(0));
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
    }

    public static WubiSplit open(Context ctx) throws IOException {
        File out = new File(ctx.getFilesDir(), LOCAL_DB);
        if (!out.exists() || out.length() < 1024 * 1024) {
            // v6.6.916: update packages omit unchanged heavy assets; the
            // staged copy is authoritative. Missing + absent -> clear error.
            try {
                copyAsset(ctx, ASSET_DB, out);
            } catch (IOException missingInApk) {
                throw new IOException("拆分表缺失：请安装完整包（split.db）", missingInApk);
            }
        }
        SQLiteDatabase d = SQLiteDatabase.openDatabase(
                out.getPath(), null, SQLiteDatabase.OPEN_READONLY);
        // v4.0.81: split.db is read on the candidate path for 常用字 / 拆分
        // filtering; mmap it instead of read()-copying pages.
        SqliteTuning.apply(d);
        return new WubiSplit(d);
    }

    private static void copyAsset(Context ctx, String name, File dest)
            throws IOException {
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
        if (dest.exists()) dest.delete();
        if (!tmp.renameTo(dest)) throw new IOException("cannot install " + name);
    }

    public int commonSize() { return common.size(); }

    /**
     * Every GB2312 common character joined by U+0001, for the native
     * user-state blob. Order is irrelevant (native side builds a HashSet).
     */
    public String commonBlob() {
        StringBuilder b = new StringBuilder(common.size() * 2);
        for (String ch : common) {
            if (b.length() > 0) b.append('\u0001');
            b.append(ch);
        }
        return b.toString();
    }

    /** A single CJK code point counts as one character (incl. supplementary). */
    /** Every GB2312 common character (for the Rust filter loop). */
    public String[] commonList() {
        return common.toArray(new String[common.size()]);
    }

    public boolean isCommon(String text) {
        if (text == null || text.isEmpty()) return true;
        if (text.codePointCount(0, text.length()) != 1) return true; // phrases
        return common.contains(text);
    }

    public Row row(String ch) {
        if (ch == null || ch.isEmpty()) return null;
        Row r = null;
        Cursor c = null;
        try {
            c = db.rawQuery(
                    "SELECT ch, fullcode, pinyin, roots, charset FROM glyph "
                            + "WHERE ch = ?", new String[]{ch});
            if (c.moveToFirst()) {
                r = new Row();
                r.ch = c.getString(0);
                r.fullcode = c.getString(1);
                r.pinyin = c.getString(2);
                r.roots = c.getString(3);
                r.charset = c.getString(4);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return r;
    }

    /**
     * Full decomposition report, pinned at the top of the lookup panel.
     * v4.1.11: the report assembly lives in rust_core/src/wubisplit.rs.
     * v4.1.19: Java fallback removed; null native result -> empty report.
     */
    public String describe(String word, List<String> actualCodes,
                           String autoCode) {
        if (word == null || word.isEmpty()) return "（没有可拆分的词条）";
        String nativeOut = describeNative(word, actualCodes, autoCode);
        return nativeOut == null ? "" : nativeOut;
    }

    /** v4.1.11: prefetch one SQLite row per code point, then ask Rust. */
    private String describeNative(String word, List<String> actualCodes,
                                  String autoCode) {
        List<String> chars = new ArrayList<String>();
        for (int i = 0; i < word.length(); ) {
            int cp = word.codePointAt(i);
            chars.add(new String(Character.toChars(cp)));
            i += Character.charCount(cp);
        }
        String[] rows = new String[chars.size() * 4];
        for (int i = 0; i < chars.size(); i++) {
            Row r = row(chars.get(i));
            rows[i * 4] = r == null ? "0" : "1";
            rows[i * 4 + 1] = r == null || r.fullcode == null ? "" : r.fullcode;
            rows[i * 4 + 2] = r == null || r.pinyin == null ? "" : r.pinyin;
            rows[i * 4 + 3] = r == null || r.roots == null ? "" : r.roots;
        }
        String[] codes = actualCodes == null ? new String[0]
                : actualCodes.toArray(new String[actualCodes.size()]);
        return NativeCore.wubiDescribe(word, rows, codes,
                autoCode == null ? "" : autoCode);
    }

    public void close() {
        try { db.close(); } catch (Exception ignored) {}
    }
}
