package com.ergou.wubiime;

import android.content.Context;

import java.io.InputStream;

/**
 * v4.0.999: Android wrapper around {@link SentenceCore}. The dictionary is
 * loaded once per process on a background thread (warmed when the IME starts)
 * so the first long code typed never blocks the UI thread.
 */
public final class SentenceEngine {
    private static final String ASSET = "wubi_sentence.bin";
    private static volatile SentenceCore shared;
    private static volatile boolean loading = false;
    private static volatile boolean failed = false;

    private SentenceEngine() {}

    public static SentenceCore peek() {
        return shared;
    }

    public static synchronized SentenceCore get(Context ctx) {
        if (shared != null) return shared;
        if (failed) return null;
        loading = true;
        try {
            InputStream in = ctx.getApplicationContext().getAssets().open(ASSET);
            SentenceCore core = SentenceCore.load(in);
            in.close();
            shared = core;
            return core;
        } catch (Throwable t) {
            failed = true;
            return null;
        } finally {
            loading = false;
        }
    }

    /** Non-blocking: loads the 10MB sentence table off the main thread. */
    public static void warm(final Context ctx) {
        if (shared != null || loading || failed) return;
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            public void run() {
                get(app);
            }
        }, "sentence-warm");
        t.setDaemon(true);
        t.start();
    }

    public static String decode(String code) {
        SentenceCore core = shared;
        return core == null ? null : core.decode(code);
    }
}
