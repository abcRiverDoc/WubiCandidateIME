package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.text.format.DateFormat;
import android.view.View;
import android.widget.TextView;

import java.util.Calendar;
import java.util.Locale;

/**
 * v6.6.677: minimal clock in the fixed candidate info row.
 *
 * Borrowed from MiniIME 1.18.0 (bottom info bar time), 1.18.1 (restore
 * gesture fix) and 1.19.1 (triple-tap show/hide). The rules kept here:
 *   - system time zone and the system 12/24-hour preference;
 *   - minute precision, refreshed only while the keyboard is showing, aligned
 *     to the next minute boundary (never a background timer);
 *   - default visible, visibility preference persisted;
 *   - three quick taps on the info-row blank area toggle it (<=400ms between
 *     taps, each press <=250ms); cancel / multi-pointer / hidden window reset
 *     the count.
 *
 * Pure helpers {@link #formatTime(int, int, boolean)} and
 * {@link #nextMinuteDelay(long)} keep the formatting and scheduling rules
 * testable without an Android runtime. No logging calls (project zero-logcat
 * policy), no permission, no network, no new persisted input-history data.
 */
final class MinimalClock {
    static final String KEY_VISIBLE = "minimal_clock_visible";
    static final long TRIPLE_TAP_GAP_MS = 400L;
    static final long TAP_MAX_HOLD_MS = 250L;
    static final long MINUTE_MS = 60000L;

    private final Context ctx;
    private final TextView view;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        public void run() {
            if (!running) return;
            render();
            ui.postDelayed(this, nextMinuteDelay(System.currentTimeMillis()));
        }
    };
    private boolean running = false;
    private int taps = 0;
    private long lastTapAt = 0L;

    MinimalClock(Context c, TextView v) {
        ctx = c;
        view = v;
    }

    /** "HH:mm" in 24-hour mode, "h:mm" in 12-hour mode; no AM/PM suffix.
     *  v6.6.899: formatting lives in rust_core/src/uiutil.rs. */
    static String formatTime(int hour24, int minute, boolean is24Hour) {
        String r = NativeCore.uiClockFormatTime(hour24, minute, is24Hour);
        if (r != null) return r;
        // Native unavailable: neutral fallback keeps the readout readable.
        return is24Hour ? String.format(Locale.US, "%02d:%02d", hour24, minute)
                : (hour24 % 12 == 0 ? 12 : hour24 % 12) + ":"
                        + String.format(Locale.US, "%02d", minute);
    }

    /** Milliseconds until the next wall-clock minute boundary, 1..60000. */
    static long nextMinuteDelay(long nowMs) {
        return NativeCore.uiClockMinuteDelay(nowMs);
    }

    /**
     * Triple-tap state machine. Returns true exactly on the third qualifying
     * tap (which toggles visibility); long presses and slow taps reset it.
     */
    boolean onTap(long upMs, long holdMs) {
        // v6.6.899: triple-tap state machine lives in rust_core/src/uiutil.rs.
        long[] r = NativeCore.uiClockTap(taps, lastTapAt, upMs, holdMs,
                TAP_MAX_HOLD_MS, TRIPLE_TAP_GAP_MS);
        if (r == null || r.length < 3) {
            // Native unavailable: neutral "not fired" without losing state.
            return false;
        }
        taps = (int) r[0];
        lastTapAt = r[1];
        return r[2] != 0L;
    }

    void resetTaps() {
        taps = 0;
    }

    /** Keyboard shown: render once and align the next tick to the minute. */
    void start() {
        if (running) return;
        running = true;
        render();
        ui.postDelayed(tick, nextMinuteDelay(System.currentTimeMillis()));
    }

    /** Keyboard hidden / view finished: no background refresh at all. */
    void stop() {
        running = false;
        ui.removeCallbacks(tick);
        resetTaps();
    }

    /** Flip the persisted visibility preference and repaint immediately. */
    void toggle() {
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(ctx);
        boolean show = !sp.getBoolean(KEY_VISIBLE, true);
        sp.edit().putBoolean(KEY_VISIBLE, show).apply();
        render();
    }

    private void render() {
        if (view == null) return;
        boolean show = PreferenceManager.getDefaultSharedPreferences(ctx)
                .getBoolean(KEY_VISIBLE, true);
        view.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        Calendar cal = Calendar.getInstance();   // system time zone
        String t = formatTime(cal.get(Calendar.HOUR_OF_DAY),
                cal.get(Calendar.MINUTE), DateFormat.is24HourFormat(ctx));
        view.setText(t);
        view.setContentDescription("当前时间 " + t);
    }
}
