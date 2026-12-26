package com.ergou.wubiime;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Pinyin reverse-lookup engine (type pinyin, get characters/words plus their
 * Wubi codes).
 *
 * The default scheme is tone-less full pinyin (朙月拼音 spelling), backed by a
 * frequency-ranked simplified dictionary built offline by
 * tools/build_pinyin_common.py -> assets/rime/pinyin_common.idx.bin. The legacy
 * 地球拼音 (Terra) scheme is still selectable in Settings; its assets are no
 * longer bundled, so a missing Terra index degrades to the common scheme.
 *
 * v4.1.6: the flat PYIDX01 index and prefix query live in the shared Rust
 * engine (rust_core/src/pinyin.rs), reached through NativeCore.pinyinLoad /
 * pinyinQuery.
 *
 * v4.1.19 (全盘 Rust 化): every Java-side fallback reader was removed —
 * Rust is the only implementation. If the index asset is missing or rejected,
 * the engine stays empty (candidates() returns an empty list) instead of
 * crashing.
 */
public class PinyinEngine {

    /** Standard tone-less full pinyin -- the default, matches mainstream IMEs. */
    public static final String SCHEME_COMMON = "common";
    /** Legacy tone-marked 地球拼音 (CC-CEDICT derived). */
    public static final String SCHEME_TERRA = "terra";

    private String scheme = SCHEME_COMMON;
    // v4.1.6: true when the shared Rust engine owns the index.
    private boolean nativeBacked;

    /** Load the scheme chosen in Settings; unknown values fall back to common. */
    public static PinyinEngine load(Context ctx, String scheme) throws IOException {
        PinyinEngine e = new PinyinEngine();
        e.scheme = SCHEME_TERRA.equals(scheme) ? SCHEME_TERRA : SCHEME_COMMON;
        // Safety net: no traditional characters should ever reach the screen.
        SimpConverter.load(ctx);
        if (SCHEME_TERRA.equals(e.scheme)) {
            try {
                e.loadIndex(ctx, "rime/pinyin_terra.idx.bin");
                return e;
            } catch (Exception ignored) {
                // Terra assets are not bundled: degrade to the common scheme.
                e.nativeBacked = false;
                e.scheme = SCHEME_COMMON;
            }
        }
        try {
            e.loadIndex(ctx, "rime/pinyin_common.idx.bin");
        } catch (Exception ignored) {
            e.nativeBacked = false;
        }
        return e;
    }

    public static PinyinEngine load(Context ctx) throws IOException {
        return load(ctx, SCHEME_COMMON);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 20);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** Read the flat PYIDX01 asset and hand it to the Rust engine. */
    private void loadIndex(Context ctx, String path) throws IOException {
        InputStream in = ctx.getAssets().open(path);
        byte[] raw;
        try {
            raw = readAll(in);
        } finally {
            in.close();
        }
        if (!NativeCore.pinyinLoad(raw)) {
            throw new IOException("pinyin index rejected: " + path);
        }
        nativeBacked = true;
    }

    /** Return candidates for a (possibly space-separated) pinyin prefix. */
    public List<DictEngine.Cand> candidates(String input) {
        List<DictEngine.Cand> out = new ArrayList<DictEngine.Cand>();
        if (input == null || !nativeBacked) return out;
        String[] flat = NativeCore.pinyinQuery(input, scheme);
        if (flat == null) return out;
        for (int i = 0; i + 2 < flat.length; i += 3) {
            out.add(new DictEngine.Cand(flat[i], flat[i + 1], flat[i + 2], false, -1));
        }
        return out;
    }
}
