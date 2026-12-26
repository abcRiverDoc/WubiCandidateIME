package com.ergou.wubiime;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the native mmap index + prefix table from the CURRENT on-device code
 * table. Byte-for-byte mirror of tools/make_native_index.py and
 * tools/make_prefix_table.py so the Rust reader sees exactly the same format.
 *
 * Kept in Java on purpose: this needs SQLite + Android Context, which is the
 * platform shell by design (see checklist 6.107). The Rust core stays pure.
 *
 * Fail-safe contract: nothing is published until BOTH files are generated AND
 * the index passes a self-check against SQLite. A failure leaves the shipped
 * index and the "native disabled" flag untouched.
 */
final class NativeIndexRebuilder {

    private static final byte[] MAGIC = {'C', 'Y', 'I', 'M', 'E', 'I', 'D', 'X'};
    private static final byte[] PFX_MAGIC = {'C', 'Y', 'I', 'M', 'E', 'P', 'F', 'X'};
    private static final int VERSION = 1;
    private static final int RECORD_SIZE = 24;
    private static final int HEADER_SIZE = 32;
    private static final int LIMIT = 120;
    private static final int PFX_ENTRY_SIZE = 108;
    private static final int PFX_MAX_ROWS = 24;
    private static final long PFX_UNUSED = 0xFFFFFFFFL;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private NativeIndexRebuilder() {}

    /** One row of the code table, exactly the four columns the index encodes. */
    private static final class Row {
        final String text;
        final String code;
        final long weight;
        final long ord;
        Row(String text, String code, long weight, long ord) {
            this.text = text; this.code = code; this.weight = weight; this.ord = ord;
        }
    }

    /**
     * Rebuild both files from db. Returns true only when the new index has been
     * verified against SQLite and atomically swapped into place.
     */
    static boolean rebuild(Context ctx, File db) {
        if (db == null || !db.isFile()) return false;
        SQLiteDatabase b = null;
        Cursor c = null;
        try {
            b = SQLiteDatabase.openDatabase(db.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            c = b.rawQuery(
                    "SELECT text, code, weight, ord FROM entries " +
                    "ORDER BY code ASC, weight DESC, ord ASC", null);
            List<Row> rows = new ArrayList<Row>();
            while (c.moveToNext()) {
                String text = c.getString(0);
                String code = c.getString(1);
                long weight = c.getLong(2);
                long ord = c.getLong(3);
                if (text == null || code == null) continue;
                rows.add(new Row(text, code, weight, ord));
            }
            if (rows.isEmpty()) return false;

            File dir = ctx.getFilesDir();
            File idxTmp = new File(dir, "wubi_index.bin.tmp");
            File pfxTmp = new File(dir, "wubi_prefix.bin.tmp");
            File idx = new File(dir, "wubi_index.bin");
            File pfx = new File(dir, "wubi_prefix.bin");

            // v4.1.14: both images are built by rust_core/src/nativeindex.rs.
            // v4.1.19: the Java builders were removed; null = rebuild failed.
            byte[][] built = buildImages(rows);
            byte[] indexBytes = built[0];
            if (indexBytes == null) return false;
            if (!writeAll(idxTmp, indexBytes)) return false;
            // Self-check: the freshly written index must answer like SQLite.
            if (!verify(idxTmp, b)) {
                idxTmp.delete();
                return false;
            }
            byte[] prefixBytes = built[1];
            if (prefixBytes == null) {
                idxTmp.delete();
                return false;
            }
            if (!writeAll(pfxTmp, prefixBytes)) {
                idxTmp.delete();
                return false;
            }
            // Atomic publish: index first, then prefix. Both are additive; a
            // crash between them leaves a valid index + an old (still valid)
            // prefix table, which is a safe state.
            if (!idxTmp.renameTo(idx)) {
                idxTmp.delete();
                pfxTmp.delete();
                return false;
            }
            if (!pfxTmp.renameTo(pfx)) {
                pfxTmp.delete();
                return false;
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
            if (b != null) try { b.close(); } catch (Throwable ignored) {}
        }
    }

    /** v4.1.14: image builders live in rust_core/src/nativeindex.rs. */
    private static byte[][] buildImages(List<Row> rows) {
        byte[][] out = new byte[2][];
        byte[] packed = packRows(rows);
        if (packed == null) return out;
        byte[] blob = NativeCore.indexBuild(packed);
        if (blob == null || blob.length < 4) return out;
        int idxLen = ((blob[0] & 0xFF) << 24) | ((blob[1] & 0xFF) << 16)
                | ((blob[2] & 0xFF) << 8) | (blob[3] & 0xFF);
        if (idxLen <= 0 || idxLen > blob.length - 4) return out;
        out[0] = Arrays.copyOfRange(blob, 4, 4 + idxLen);
        out[1] = Arrays.copyOfRange(blob, 4 + idxLen, blob.length);
        return out;
    }

    /** Big-endian row pack shared with rust_core nativeindex::parse_pack. */
    private static byte[] packRows(List<Row> rows) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(rows.size() * 40);
            java.io.DataOutputStream dos = new java.io.DataOutputStream(bos);
            dos.writeInt(rows.size());
            for (Row r : rows) {
                byte[] cb = r.code.getBytes(Charset.forName("US-ASCII"));
                byte[] tb = r.text.getBytes(UTF8);
                dos.writeInt(cb.length);
                dos.write(cb);
                dos.writeInt(tb.length);
                dos.write(tb);
                dos.writeLong(r.weight);
                dos.writeLong(r.ord);
            }
            dos.flush();
            return bos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Compare a handful of exact-code queries against the live SQLite DB. */
    private static boolean verify(File idx, SQLiteDatabase b) {
        byte[] blob;
        try {
            blob = readAll(idx);
        } catch (IOException e) {
            return false;
        }
        if (blob.length < HEADER_SIZE) return false;
        for (int i = 0; i < 8; i++) if (blob[i] != MAGIC[i]) return false;
        if (u32(blob, 8) != VERSION) return false;
        final int count = (int) u32(blob, 12);
        final int poolOff = (int) u32(blob, 16);
        final int recSize = (int) u32(blob, 20);
        if (recSize != RECORD_SIZE || count < 0) return false;
        if (poolOff > blob.length) return false;
        if ((long) HEADER_SIZE + (long) count * recSize != poolOff) return false;

        List<String> codes = new ArrayList<String>();
        Cursor cc = null;
        try {
            cc = b.rawQuery("SELECT DISTINCT code FROM entries ORDER BY code LIMIT 400", null);
            while (cc.moveToNext()) codes.add(cc.getString(0));
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (cc != null) try { cc.close(); } catch (Throwable ignored) {}
        }
        codes.addAll(Arrays.asList("zzzz", "qqqqqq", "", "a", "gg", "qw"));

        for (String code : codes) {
            List<String> want = new ArrayList<String>();
            Cursor wc = null;
            try {
                wc = b.rawQuery(
                        "SELECT text FROM entries WHERE code = ? " +
                        "ORDER BY weight DESC, ord ASC LIMIT ?",
                        new String[]{code, String.valueOf(LIMIT)});
                while (wc.moveToNext()) want.add(wc.getString(0));
            } finally {
                if (wc != null) try { wc.close(); } catch (Throwable ignored) {}
            }
            List<String> got = nativeExactResult(blob, code);
            if (got == null) return false;
            if (!want.equals(got)) return false;
        }
        return true;
    }

    /** v4.1.14: Rust exact() reader; null = native unavailable (verify fails). */
    private static List<String> nativeExactResult(byte[] blob, String code) {
        String[] rows = NativeCore.indexExact(blob, code, LIMIT);
        if (rows == null) return null;
        List<String> out = new ArrayList<String>(rows.length);
        for (String s : rows) out.add(s);
        return out;
    }

    private static long u32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }

    private static boolean writeAll(File dest, byte[] data) {
        OutputStream os = null;
        try {
            os = new FileOutputStream(dest);
            os.write(data);
            os.flush();
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (os != null) try { os.close(); } catch (Throwable ignored) {}
        }
    }

    private static byte[] readAll(File f) throws IOException {
        java.io.InputStream in = new java.io.FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }
}
