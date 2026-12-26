package com.ergou.wubiime;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 五笔98整句 decoder.
 *
 * v4.1.2: the WBS1 parser + DP live in the shared Rust module
 * `rust_core/src/sentence.rs`, reached through {@link PolicyNative}.
 * v4.1.19 (全盘 Rust 化): the Java table/DP fallback was removed — Rust is the
 * only implementation. load() throws IOException when the native table cannot
 * be loaded (SentenceEngine marks the feature failed and keeps Chinese input
 * working); decode() returns null while unavailable.
 */
public final class SentenceCore {
    private final boolean nativeBacked;

    private SentenceCore(boolean nativeBacked) {
        this.nativeBacked = nativeBacked;
    }

    private static byte[] readAll(InputStream raw) throws IOException {
        int hint = 0;
        try {
            hint = raw.available();
        } catch (Throwable ignored) {
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(hint > 0 ? hint : 1 << 20);
        BufferedInputStream in = new BufferedInputStream(raw);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    public static SentenceCore load(InputStream raw) throws IOException {
        byte[] data = readAll(raw);
        if (PolicyNative.available()) {
            try {
                if (PolicyNative.nativeSentenceLoad(data)) {
                    return new SentenceCore(true);
                }
            } catch (Throwable ignored) {
            }
        }
        throw new IOException("sentence table unavailable (native load failed)");
    }

    public int size() {
        if (!nativeBacked) return 0;
        try {
            return PolicyNative.nativeSentenceSize();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Returns the best whole-sentence text for the raw 2-letter-per-char code, or null. */
    public String decode(String code) {
        if (code == null || !nativeBacked) return null;
        try {
            return PolicyNative.nativeSentenceDecode(code);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
