package com.ergou.wubiime;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * v4.0.28: English scheme word list (10,814 words from eng.dict.txt).
 *
 * v4.1.9: the sorted table and the prefix query live in Rust
 * (rust_core/src/english.rs). load() hands the raw asset bytes to
 * NativeCore.englishLoad() once; candidates() forwards to
 * NativeCore.englishQuery().
 *
 * v4.1.19 (全盘 Rust 化): the Java loader + binary search fallback was removed.
 * If the asset or the native library is missing, load() returns an empty
 * engine: the toggle stays available but produces no candidates.
 */
public class EnglishEngine {
    private static final String ASSET = "rime/eng.dict.txt";
    /** v4.1.9: Rust owns the table; Java keeps no copy. */
    private boolean nativeBacked;
    private int nativeCount;

    public static EnglishEngine load(Context ctx) {
        EnglishEngine e = new EnglishEngine();
        byte[] raw = null;
        try {
            InputStream in = ctx.getAssets().open(ASSET);
            try {
                raw = readAll(in);
            } finally {
                in.close();
            }
        } catch (IOException ex) {
            raw = null;
        }
        if (raw != null) {
            int n = NativeCore.englishLoad(raw);
            if (n > 0) {
                e.nativeBacked = true;
                e.nativeCount = n;
            }
        }
        return e;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    public boolean ready() {
        return nativeBacked && nativeCount > 0;
    }

    public int size() {
        return nativeBacked ? nativeCount : 0;
    }

    /** Prefix candidates, exact word first, shortest/alphabetical after. */
    public List<DictEngine.Cand> candidates(String prefix, int limit) {
        List<DictEngine.Cand> out = new ArrayList<DictEngine.Cand>();
        if (!nativeBacked || prefix == null || prefix.length() == 0) return out;
        String q = prefix.toLowerCase();
        String[] flat = NativeCore.englishQuery(prefix, limit);
        if (flat == null) return out;
        for (int i = 0; i < flat.length; i++) {
            out.add(new DictEngine.Cand(flat[i], q, "", false, i));
        }
        return out;
    }
}
