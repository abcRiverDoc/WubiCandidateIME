package com.ergou.wubiime;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.util.HashMap;
import java.util.Map;

/**
 * Wubi98 phrase encoding, ported from weasel CandidateOps.cpp MakeWubiCode().
 *
 *   1 char : full code (first 4 letters)
 *   2 chars: A[0..1] + B[0..1]
 *   3 chars: A[0] + B[0] + C[0..1]
 *   4+     : A[0] + B[0] + C[0] + LAST[0]
 *
 * Full codes come from the `chars` table, which is built from the `stem`
 * column of wubi98_dz.dict.yaml (same source as Wubi98StemMap()).
 */
public class WubiEncoder {
    private final SQLiteDatabase db;
    private final Map<Character, String> cache = new HashMap<>();

    public WubiEncoder(SQLiteDatabase db) {
        this.db = db;
    }

    private String fullCode(char ch) {
        String hit = cache.get(ch);
        if (hit != null) {
            return hit.length() == 0 ? null : hit;
        }
        String result = null;
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT fullcode FROM chars WHERE ch = ?",
                    new String[]{String.valueOf(ch)});
            if (c.moveToFirst()) {
                result = c.getString(0);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        cache.put(ch, result == null ? "" : result);
        return result;
    }

    /**
     * v4.1.11: the phrase rule lives in rust_core/src/wubiencoder.rs.
     * v4.1.19: Java fallback removed; null native result -> "".
     */
    public String encode(String word) {
        if (word == null) return "";
        int n = word.length();
        if (n == 0) return "";
        String[] codes;
        if (n == 1) {
            codes = new String[]{fc(word.charAt(0))};
        } else if (n == 2) {
            codes = new String[]{fc(word.charAt(0)), fc(word.charAt(1))};
        } else if (n == 3) {
            codes = new String[]{fc(word.charAt(0)), fc(word.charAt(1)),
                    fc(word.charAt(2))};
        } else {
            codes = new String[]{fc(word.charAt(0)), fc(word.charAt(1)),
                    fc(word.charAt(2)), fc(word.charAt(n - 1))};
        }
        String nativeOut = NativeCore.wubiEncode(codes);
        return nativeOut == null ? "" : nativeOut;
    }

    private String fc(char ch) {
        String f = fullCode(ch);
        return f == null ? "" : f;
    }

    /** Human readable reason when encode() fails.
     *  v6.6.910: the diagnosis text lives in Rust (`wubiencoder::diagnose`);
     *  Java only prefetches the full codes. Null native = neutral "词条为空". */
    public String diagnose(String word) {
        if (word == null || word.isEmpty()) return "词条为空";
        String[] codes = new String[word.length()];
        for (int i = 0; i < word.length(); i++) {
            codes[i] = fc(word.charAt(i));
        }
        String out = NativeCore.wubiDiagnose(word, codes);
        return out == null || out.isEmpty() ? "词条为空" : out;
    }
}
