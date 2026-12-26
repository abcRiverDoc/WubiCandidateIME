package com.ergou.wubiime;

/**
 * In-memory typing speed meter.
 *
 * Privacy boundary: this class only keeps COUNTS and TIMESTAMPS in RAM for
 * the current keyboard session. It never sees the text that was typed, never
 * writes a file / preference / database, and never leaves the process.
 * Closing the keyboard or killing the app resets everything.
 *
 * v4.1.13: the counters and readouts live in rust_core/src/speed.rs.
 * v4.1.19 (全盘 Rust 化): the Java state/fallback was removed; native failure
 * degrades to neutral readouts (0/0 字/分, 没有上屏文字, Long.MAX_VALUE idle).
 */
public final class SpeedMeter {

    /** v4.1.13: a fresh meter always starts from an empty Rust slot. */
    public SpeedMeter() {
        NativeCore.speedReset();
    }

    public synchronized void note(int n, long now) {
        if (n <= 0) return;
        NativeCore.speedNote(n, now);
    }

    public synchronized void reset() {
        NativeCore.speedReset();
    }

    public synchronized long idleFor(long now) {
        long v = NativeCore.speedIdleFor(now);
        return v == Long.MIN_VALUE ? Long.MAX_VALUE : v;
    }

    /**
     * Compact CURRENT / AVERAGE readout for the candidate header (22sp).
     * Order is fixed: "62/48 字/分" = 当前 62 · 平均 48.
     */
    public synchronized String briefBoth(long now) {
        String s = NativeCore.speedBrief(now);
        return s == null ? "0/0 字/分" : s;
    }

    /** Longer explanation shown on tap; still no content, only counts. */
    public synchronized String detail(long now) {
        String s = NativeCore.speedDetail(now);
        return s == null ? "本次会话还没有上屏文字" : s;
    }
}
