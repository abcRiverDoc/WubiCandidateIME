package com.ergou.wubiime;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * v6.6.670 (P1-2): local N-gram next-word prediction glue.
 *
 * Mechanism borrowed from the laoshi IME (bigram seed + personal learning +
 * time decay + weight cap; implementation in rust_core/src/predict.rs). The
 * table stays on-device: a small private UTF-8 TSV file written debounced
 * after each learned pair. Native failure is fail-soft: query returns null and
 * the candidate row simply stays empty.
 */
final class Predict {
    /** Comment marker on prediction candidates (not shown in the chip text). */
    static final String COMMENT = "预测";
    /** Maximum prediction chips offered after one commit. */
    static final int MAX_SHOWN = 3;
    /** Longest term accepted as context / prediction (chars), same as Rust. */
    static final int MAX_TERM_CHARS = 12;

    private static final String FILE = "predict_ngram.tsv";
    private static final long SAVE_DELAY_MS = 4000L;
    /**
     * v6.6.673: single dedicated writer (weasel-rs Worker idea). flush() only
     * marks the latest snapshot dirty; one daemon thread serialises all file
     * writes, so overlapping flushNow() calls can never race on the temp file.
     */
    private static final Object WRITE_LOCK = new Object();

    private static boolean loaded = false;
    private static volatile File file = null;
    /**
     * v6.6.675: true while a saved table exists on disk but has not been
     * imported yet (e.g. cyime_core still in its 30s load-retry window).
     * flush() refuses to write while pending so a later export can never
     * overwrite the saved table with an empty snapshot.
     */
    private static boolean importPending = false;
    private static boolean writePending = false;
    private static boolean writerStarted = false;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final Runnable SAVE = new Runnable() {
        public void run() {
            flush();
        }
    };

    private Predict() {}

    private static synchronized void ensureLoaded(Context c) {
        if (loaded) return;
        File f = new File(c.getFilesDir(), FILE);
        file = f;
        boolean hasFile = f.isFile() && f.length() > 0 && f.length() < (1L << 20);
        if (!hasFile) {
            importPending = false;
            loaded = true;
            return;
        }
        // v6.6.675: a transient native-load failure must not count as "file
        // already consumed"; retry on the next call and keep flush() blocked
        // until the saved table has actually been imported.
        if (!NativeCore.coreReady()) {
            importPending = true;
            return;
        }
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            try {
                int off = 0;
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n <= 0) break;
                    off += n;
                }
                if (off != buf.length) {
                    // Short read: retry rather than import half the table and
                    // let the next flush truncate the file on disk.
                    importPending = true;
                    return;
                }
                NativeCore.predictImport(
                        new String(buf, 0, off, StandardCharsets.UTF_8));
            } finally {
                in.close();
            }
        } catch (Throwable ignored) {
            importPending = true;
            return;
        }
        importPending = false;
        loaded = true;
    }

    /**
     * Same term rules as Rust `sanitize_term`: strip whitespace / control
     * chars, reject empty, symbol-only and over-long (sentence) strings.
     * Returns null when the text must not be used as a prediction term.
     */
    static String normalize(String raw) {
        if (raw == null) return null;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (Character.isWhitespace(ch) || Character.isISOControl(ch)) continue;
            sb.append(ch);
        }
        int n = sb.length();
        if (n == 0 || n > MAX_TERM_CHARS) return null;
        boolean content = false;
        for (int i = 0; i < n; i++) {
            char ch = sb.charAt(i);
            if ((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '\u4e00' && ch <= '\u9fff')) {
                content = true;
                break;
            }
        }
        return content ? sb.toString() : null;
    }

    /** Records one committed transition prev -> next (fail-soft). */
    static void learn(Context c, String prev, String next) {
        String a = normalize(prev);
        String b = normalize(next);
        if (a == null || b == null) return;
        if (c != null) ensureLoaded(c);
        NativeCore.predictLearn(a, b, System.currentTimeMillis());
    }

    /** Top predictions for the last committed term, or null when none. */
    static String[] query(Context c, String context) {
        String a = normalize(context);
        if (a == null) return null;
        if (c != null) ensureLoaded(c);
        return NativeCore.predictQuery(a, System.currentTimeMillis(), MAX_SHOWN);
    }

    /** Debounced persistence (4s after the last learned pair). */
    static void scheduleSave() {
        ui.removeCallbacks(SAVE);
        ui.postDelayed(SAVE, SAVE_DELAY_MS);
    }

    /** Persist immediately (keyboard hidden / service destroyed). */
    static void flushNow() {
        ui.removeCallbacks(SAVE);
        flush();
    }

    private static void flush() {
        synchronized (WRITE_LOCK) {
            if (file == null || importPending) return;
            // Coalesce bursts: only the latest snapshot matters, so the writer
            // exports at drain time instead of queueing one task per flush.
            writePending = true;
            if (!writerStarted) {
                writerStarted = true;
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        writerLoop();
                    }
                }, "predict-save");
                t.setDaemon(true);
                t.start();
            }
            WRITE_LOCK.notifyAll();
        }
    }

    /** Single writer loop; coalesces pending flushes and replaces atomically. */
    private static void writerLoop() {
        while (true) {
            synchronized (WRITE_LOCK) {
                while (!writePending) {
                    try {
                        WRITE_LOCK.wait();
                    } catch (InterruptedException ignored) {
                        // Daemon writer: an interrupt must not kill persistence.
                    }
                }
                writePending = false;
            }
            File f = file;
            if (f == null) continue;
            String data;
            try {
                data = NativeCore.predictExport();
            } catch (Throwable ignored) {
                continue;
            }
            if (data == null) continue;
            try {
                File tmp = new File(f.getParentFile(), f.getName() + ".part");
                FileOutputStream out = new FileOutputStream(tmp);
                try {
                    out.write(data.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    try {
                        out.getFD().sync();
                    } catch (Throwable ignored) {
                    }
                } finally {
                    out.close();
                }
                // rename(2) on Android atomically replaces the destination,
                // so never delete the old snapshot first (that leaves a crash
                // window with no file). If rename somehow fails, keep the old
                // snapshot intact and drop only the temp file.
                if (!tmp.renameTo(f)) {
                    tmp.delete();
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
