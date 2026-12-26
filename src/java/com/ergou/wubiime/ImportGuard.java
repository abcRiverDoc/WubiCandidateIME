package com.ergou.wubiime;

import java.util.concurrent.atomic.AtomicReference;

/**
 * v6.6.673: single-instance guard for heavy on-device dictionary operations.
 *
 * <p>Borrowed from weasel-rs deploy_job's SingleInstance: schema import,
 * YAML dictionary import, external .db import and the native index rebuild all
 * touch the same SQLite database / index files, so only one may run at a time.
 * A second attempt is rejected with a readable reason instead of racing the
 * first. Completion messages are bounded ({@link #bounded}) so an oversized
 * server/parse message can never flood the settings status view, while the
 * completion result itself is always still delivered.
 */
final class ImportGuard {
    /** Hard cap for any status string shown by settings. */
    static final int MAX_STATUS_CHARS = 600;

    private static final AtomicReference<String> RUNNING =
            new AtomicReference<String>();
    /** v6.6.676: the thread that currently owns the slot. */
    private static volatile Thread owner;

    private ImportGuard() {}

    /** Claims the heavy-op slot for {@code op}; false while another op runs. */
    static boolean tryEnter(String op) {
        String name = op == null ? "dict" : op;
        if (RUNNING.compareAndSet(null, name)) {
            owner = Thread.currentThread();
            return true;
        }
        // v6.6.676: if the owning thread died without reaching leave() (hard
        // kill / ThreadDeath), reclaim the slot instead of wedging every
        // later import for the rest of the process lifetime.
        Thread o = owner;
        if (o != null && !o.isAlive()) {
            String cur = RUNNING.get();
            if (cur != null && RUNNING.compareAndSet(cur, name)) {
                owner = Thread.currentThread();
                return true;
            }
        }
        return false;
    }

    static void leave() {
        // Only the owning thread may release; a stray call can never clear a
        // slot that has already been reclaimed by another operation.
        Thread o = owner;
        if (o != null && o != Thread.currentThread()) return;
        owner = null;
        RUNNING.set(null);
    }

    static String current() {
        return RUNNING.get();
    }

    /** Truncates a completion message to {@code max} chars (never drops it). */
    static String bounded(String msg, int max) {
        if (msg == null) return "";
        // v6.6.899: truncation lives in rust_core/src/textutil.rs.
        String r = NativeCore.boundedStatus(msg, max);
        return r == null ? msg : r;
    }
}
