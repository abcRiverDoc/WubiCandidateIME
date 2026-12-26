package com.ergou.wubiime;

/**
 * Traditional -> Simplified Chinese conversion for pinyin candidates.
 *
 * v4.0.666: the t2s table (OpenCC derived, longest match wins) is compiled
 * into rust_core/src/simp.rs and reached through NativeCore.simpConvert.
 * v4.1.19 (全盘 Rust 化): the Java table + fallback were removed;
 * a null native result returns the input unchanged.
 */
public final class SimpConverter {

    private SimpConverter() {}

    /** Kept for callers; the Rust table needs no asset loading. */
    public static void load(android.content.Context ctx) {
    }

    public static String convert(String s) {
        if (s == null || s.isEmpty()) return s;
        String fast = NativeCore.simpConvert(s);
        return fast == null ? s : fast;
    }
}
