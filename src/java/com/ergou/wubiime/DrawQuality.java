package com.ergou.wubiime;

import android.content.Context;
import android.preference.PreferenceManager;

/**
 * v4.0.28: adaptive candidate draw quality, ported from the desktop
 * `d2d.cpp:1371-1447` quality controller (EMA 0.8/0.2, hysteresis, cooldown).
 *
 * Desktop tuned on glow/bloom cost with 2.5/9 ms thresholds and 45/20 frame
 * cooldowns. Android candidate drawing is cheaper, so the thresholds are
 * scaled to 6/12 ms. The controller is deliberately inert for the first 12
 * frames and only changes the shared Lambert texture resolution after a
 * sustained slow streak; normal typing keeps the full 96x96 texture.
 */
public final class DrawQuality {
    private static final String KEY = "adaptive_quality";

    private static volatile boolean enabled;
    private static boolean initialized;
    private static int level;   // 0 = full quality, 1 = reduced texture

    private DrawQuality() {}

    public static synchronized void init(Context ctx) {
        if (initialized) return;
        initialized = true;
        try {
            enabled = PreferenceManager.getDefaultSharedPreferences(ctx)
                    .getBoolean(KEY, true);
        } catch (Exception e) {
            enabled = true;
        }
    }

    /**
     * v4.0.66: cheap non-synchronised read so the candidate view can skip the
     * two nanoTime() calls and the locked noteDrawNanos() entirely when the
     * adaptive controller is switched off. Writing still happens only in the
     * synchronized init(), so the volatile flag is race-free.
     */
    public static boolean tracking() { return enabled; }

    /**
     * Call from the candidate view's dispatchDraw, on the UI thread.
     * v4.1.11: the controller state machine lives in rust_core/src/drawquality.rs.
     * v4.1.19: Java fallback state removed; -1 (native unavailable) is a no-op.
     */
    public static synchronized void noteDrawNanos(long nanos) {
        if (!enabled) return;
        int nl = NativeCore.drawQualityNote(nanos);
        if (nl < 0) return;
        if (nl != level) {
            level = nl;
            KeySkin.setAdaptiveLevel(level);
        }
    }

    public static synchronized void reset() {
        level = 0;
        NativeCore.drawQualityReset();
        KeySkin.setAdaptiveLevel(0);
    }

    public static synchronized int level() { return level; }

    public static synchronized String summary() {
        float e = NativeCore.drawQualityEma();
        return "绘制质量 " + (level == 0 ? "完整" : "省电")
                + " / EMA " + (Float.isNaN(e) || e < 0f ? "--" : String.format("%.2f", e)) + "ms";
    }
}
