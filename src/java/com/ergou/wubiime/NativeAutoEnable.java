package com.ergou.wubiime;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * v6.6.683 — automatic native-acceleration rebuild scheduler.
 *
 * <p>The user asked that after deleting / reordering / adding a candidate the
 * native fast path comes back BY ITSELF, periodically and immediately — no
 * tapping 「重新启用 native 加速」 in Settings and no switching input methods.
 *
 * <p>Before this class the rewrite only happened on demand:
 *   * candidate overrides live in `user_overrides.db`, so the Rust index stayed
 *     usable but could not reflect baked-in edits;
 *   * a real code-table rewrite (`deploy()`, or importing a dictionary) set
 *     KEY_NATIVE_DISABLED and left native OFF until the user manually rebuilt;
 *   * `rebuildAndEnableNative()` produced a correct image but the Rust globals
 *     were OnceLocks, so the new image only appeared after an IME switch.
 *
 * <p>This class closes the loop:
 *   1. a candidate edit marks the index DIRTY (cheap counter atomic);
 *   2. a debounced background job (default 800 ms after the LAST edit, so a
 *      burst of deletes/reorders triggers ONE rebuild) runs;
 *   3. it rebuilds the filesDir image from the CURRENT code table, then
 *      hot-swaps it into the running process via {@link NativeCore#reloadNow}
 *      — the next keystroke assembles from the new image;
 *   4. failures keep the previous good index (fail-closed) and clear the dirty
 *      flag only on a verified swap.
 *
 * <p>All work runs on a private daemon thread in {@link NativeJobQueue}'s
 * serial lane, guarded by {@link ImportGuard} so it never races an import.
 * No logging calls (project privacy gate); no network; no new permission.
 */
final class NativeAutoEnable {

    /** Quiet window after the last candidate edit before rebuilding. */
    static final long DEBOUNCE_MS = 800L;
    /** If edits keep arriving, rebuild at least this often anyway. */
    static final long MAX_COALESCE_MS = 4000L;

    private static volatile NativeAutoEnable shared;

    private final HandlerThread thread;
    private final Handler handler;
    /** Edit sequence: bumped by every candidate write. */
    private final AtomicLong editSeq = new AtomicLong(0L);
    /** Highest editSeq already reflected in a verified rebuild. */
    private final AtomicLong rebuiltSeq = new AtomicLong(0L);
    /** Debounce runnable already queued? */
    private final AtomicInteger queued = new AtomicInteger(0);
    /** Scheduler-side counters (observable for tests; zero logcat). */
    private final AtomicInteger rebuilds = new AtomicInteger(0);
    private final AtomicInteger failures = new AtomicInteger(0);
    private final AtomicInteger skipped = new AtomicInteger(0);

    private volatile long firstPendingAt = 0L;

    private NativeAutoEnable() {
        thread = new HandlerThread("cyime-native-auto");
        thread.setDaemon(true);
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    static synchronized NativeAutoEnable get() {
        if (shared == null) shared = new NativeAutoEnable();
        return shared;
    }

    /** A candidate delete / reorder / add just happened. */
    static void noteEdit(Context ctx) {
        if (ctx == null) return;
        try {
            get().markEdit(ctx.getApplicationContext());
        } catch (Throwable ignored) {
        }
    }

    /**
     * v6.6.683: periodic safety net. Called when the keyboard is shown.
     *
     * <p>If the native flag is still disabled (e.g. the process was killed
     * between a code-table rewrite and the debounced rebuild) and the built-in
     * schema is active, arm the same debounced rebuild so the native path
     * recovers by itself — no 「重新启用」 tap, no input-method switch.
     *
     * <p>Cheap when nothing is wrong: one boolean pref read, no job posted.
     */
    static void maybeSchedulePeriodic(Context ctx) {
        if (ctx == null) return;
        try {
            Context app = ctx.getApplicationContext();
            boolean off = android.preference.PreferenceManager
                    .getDefaultSharedPreferences(app)
                    .getBoolean(SettingsActivity.KEY_NATIVE_DISABLED, false);
            if (!off) return;
            if (!SchemaStore.isBuiltinActive(app)) return;
            // A previous process may have left the file index behind; only
            // schedule when a code table exists to rebuild from.
            java.io.File db = new java.io.File(app.getFilesDir(), "wubi98.db");
            if (!db.isFile()) return;
            get().markEdit(app);
        } catch (Throwable ignored) {
        }
    }

    private void markEdit(final Context app) {
        editSeq.incrementAndGet();
        if (firstPendingAt == 0L) firstPendingAt = System.currentTimeMillis();
        // Coalesce: one pending run covers a whole burst of edits.
        if (queued.getAndSet(1) == 1) return;
        handler.postDelayed(new Runnable() {
            public void run() {
                queued.set(0);
                // If edits arrived while we waited and we are still inside the
                // quiet window, wait for the rest before rebuilding.
                long now = System.currentTimeMillis();
                // v6.6.899: the quiet-window decision lives in uiutil.rs.
                if (!NativeCore.uiAutoDebounce(editSeq.get(), rebuiltSeq.get(), now,
                        firstPendingAt, DEBOUNCE_MS, MAX_COALESCE_MS)) {
                    if (queued.compareAndSet(0, 1)) {
                        handler.postDelayed(this, DEBOUNCE_MS);
                    }
                    return;
                }
                runRebuild(app);
            }
        }, DEBOUNCE_MS);
    }

    private void runRebuild(final Context app) {
        NativeJobQueue.get().post(new Runnable() {
            public void run() {
                if (editSeq.get() == rebuiltSeq.get()) {
                    skipped.incrementAndGet();
                    return;
                }
                boolean ok = false;
                if (ImportGuard.tryEnter("native-auto")) {
                    try {
                        ok = DictEngine.rebuildAndEnableNative(app);
                    } catch (Throwable ignored) {
                    } finally {
                        ImportGuard.leave();
                    }
                } else {
                    skipped.incrementAndGet();
                }
                if (ok) {
                    rebuiltSeq.set(editSeq.get());
                    rebuilds.incrementAndGet();
                } else {
                    failures.incrementAndGet();
                }
                firstPendingAt = 0L;
            }
        }, "native-auto", NativeJobQueue.DEFAULT_LIMIT_MS);
    }

    // ---- observability (no logcat by privacy policy) ---------------------

    static int rebuildCount() { return shared == null ? 0 : shared.rebuilds.get(); }
    static int failureCount() { return shared == null ? 0 : shared.failures.get(); }
    static int skippedCount() { return shared == null ? 0 : shared.skipped.get(); }
}
