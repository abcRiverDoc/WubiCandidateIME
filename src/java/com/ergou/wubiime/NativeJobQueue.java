package com.ergou.wubiime;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * v6.6.667: single-threaded serial queue for cold-start native warm-up.
 *
 * <p>Borrowed from TRIME's RimeDispatcher idea (serialise native calls on one
 * worker): KeySkin sphere textures, the 12MB native index mmap and the 22MB
 * builtin dictionary staging now run in strict order on one daemon thread
 * instead of racing each other for cold-start storage bandwidth. AI warm-up
 * additionally waits for {@link DictLookup#builtinReady} before extracting
 * the 1.28GB GGUF.
 *
 * <p>v6.6.673 (weasel-rs Worker/Running idea): the queue is now bounded
 * ({@link #MAX_PENDING}) so repeated rebinds cannot pile up work forever,
 * every job carries a deadline, and a daemon watchdog records overruns instead
 * of relying on heartbeats that would queue behind the very work being timed.
 */
final class NativeJobQueue {
    /** Hard cap on pending jobs; extra submissions are rejected, never queued. */
    static final int MAX_PENDING = 16;
    /** Default per-job deadline before the watchdog reports an overrun. */
    static final long DEFAULT_LIMIT_MS = 30_000L;
    /** Watchdog poll interval. */
    private static final long WATCH_INTERVAL_MS = 1_000L;

    private static volatile NativeJobQueue shared;

    private final HandlerThread thread;
    private final Handler handler;
    /** Queued + currently running jobs. */
    private final AtomicInteger pending = new AtomicInteger();
    /** Start time of the current job, 0 when idle. */
    private final AtomicLong runningSince = new AtomicLong();
    /** Absolute deadline of the current job, 0 when idle or already reported. */
    private final AtomicLong runningDeadline = new AtomicLong();
    private final AtomicInteger timeouts = new AtomicInteger();
    private final AtomicInteger rejected = new AtomicInteger();
    private final AtomicInteger failures = new AtomicInteger();

    private NativeJobQueue() {
        thread = new HandlerThread("cyime-native-warm");
        thread.setDaemon(true);
        thread.start();
        handler = new Handler(thread.getLooper());
        Thread watch = new Thread(new Runnable() {
            public void run() {
                watchLoop();
            }
        }, "cyime-job-watch");
        watch.setDaemon(true);
        watch.start();
    }

    static synchronized NativeJobQueue get() {
        if (shared == null) shared = new NativeJobQueue();
        return shared;
    }

    boolean post(Runnable job) {
        return post(job, "warm", DEFAULT_LIMIT_MS);
    }

    /**
     * Submits a job with an explicit name and deadline. Returns false when the
     * bounded queue is full (the caller may retry on the next rebind).
     */
    boolean post(final Runnable job, final String name, final long limitMs) {
        if (job == null) return false;
        if (!NativeCore.uiJobAdmit(pending.get(), MAX_PENDING)) {
            rejected.incrementAndGet();
            // No logcat by project privacy policy: the rejection is observable
            // through rejectedCount() for diagnostics/tests instead.
            return false;
        }
        pending.incrementAndGet();
        final long limit = limitMs > 0 ? limitMs : DEFAULT_LIMIT_MS;
        boolean queued = handler.post(new Runnable() {
            public void run() {
                long start = SystemClock.elapsedRealtime();
                runningSince.set(start);
                runningDeadline.set(start + limit);
                try {
                    job.run();
                } catch (Throwable ignored) {
                    // v6.6.675: a throwing job must never kill this dedicated
                    // worker thread (Looper.loop would exit and every later job
                    // would stay queued forever). Count it and keep serving.
                    failures.incrementAndGet();
                } finally {
                    runningDeadline.set(0L);
                    runningSince.set(0L);
                    pending.decrementAndGet();
                }
            }
        });
        if (!queued) {
            pending.decrementAndGet();
            rejected.incrementAndGet();
        }
        return queued;
    }

    /** Reports a job that overran its deadline once per run (never kills it). */
    private void watchLoop() {
        while (true) {
            try {
                Thread.sleep(WATCH_INTERVAL_MS);
            } catch (InterruptedException ignored) {
                // Daemon watcher: keep monitoring even after a spurious wake.
            }
            long deadline = runningDeadline.get();
            long now = SystemClock.elapsedRealtime();
            if (deadline != 0L && now > deadline) {
                if (runningDeadline.compareAndSet(deadline, 0L)) {
                    // Report once per run; never kills the job. Counters only:
                    // no logcat by project privacy policy.
                    timeouts.incrementAndGet();
                }
            }
        }
    }

    int pendingCount() {
        return pending.get();
    }

    int timeoutCount() {
        return timeouts.get();
    }

    int rejectedCount() {
        return rejected.get();
    }

    int failureCount() {
        return failures.get();
    }
}
