package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.preference.PreferenceManager;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * A real floating card that lives INSIDE the IME window, above the keyboard.
 *
 * Why not an android.app.Dialog: an InputMethodService is not an Activity, so
 * TYPE_APPLICATION_PANEL dialogs either fail with BadTokenException or steal
 * the input connection (which is why the add-word EditText could not be
 * typed into). Keeping the card in the IME's own view hierarchy gives us:
 *   - a reliable window token on every Android version,
 *   - the keyboard stays fully visible below the card,
 *   - the current IME can write into the card's EditTexts via our own
 *     key routing instead of a second InputConnection.
 *
 * Draggable by its title bar AND by the bottom hint bar; resizable by the
 * bottom-right grip. Geometry is remembered. The reverse-lookup panel uses
 * its own geometry slot, so moving the query window does not move the
 * add-word / reverse-lookup panels.
 *
 * The card uses KeySkin's PANEL theme, which is independent of the 3D keycap
 * skin: changing the keyboard skin level never restyles this dialog-like card.
 */
public class FloatingPanel extends LinearLayout {

    public interface Host {
        void onClose();
        /** Resize the container that holds this card (the "window"). */
        void onHostResize(int heightPx);
    }

    private final Context ctx;
    private final float d;
    private final Host host;
    private final boolean lookupSlot;
    private final boolean separate;
    private SharedPreferences sp;
    private LinearLayout bar;

    private float downX, downY;
    private int startLeft, startTop, startW, startH;
    private int lastHostH;

    private FloatingPanel(Context c, String title, View body, Host h,
                          boolean lookupSlot, View actions) {
        super(c);
        ctx = c;
        d = c.getResources().getDisplayMetrics().density;
        host = h;
        this.lookupSlot = lookupSlot;
        sp = PreferenceManager.getDefaultSharedPreferences(c);
        separate = sp.getBoolean(SettingsActivity.KEY_PANEL_SEPARATE, true);
        setOrientation(VERTICAL);
        setBackground(cardBackground());
        int pad = dp(10);
        setPadding(pad, dp(4), pad, pad);

        // ---- title bar (drag handle) ----
        bar = new LinearLayout(c);
        bar.setOrientation(HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        dragFeedback(false);
        TextView tv = new TextView(c);
        tv.setText(title);
        tv.setTextSize(16);
        tv.setTextColor(KeySkin.panelTitle(separate));
        tv.setSingleLine(true);
        bar.addView(tv, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button close = new Button(c);
        close.setText("X");
        close.setTextSize(15);
        close.setTextColor(KeySkin.panelTitle(separate));
        close.setBackground(KeySkin.panelButton(c, separate, KeySkin.FLAT));
        close.setAllCaps(false);
        close.setMinWidth(0);
        close.setMinimumWidth(0);
        close.setMinHeight(0);
        close.setMinimumHeight(0);
        close.setOnClickListener(new OnClickListener() {
            public void onClick(View v) { host.onClose(); }
        });
        bar.addView(close, new LinearLayout.LayoutParams(dp(42), dp(36)));
        bar.setOnTouchListener(dragListener);
        addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));

        // ---- content ----
        ScrollView sv = new ScrollView(c);
        sv.setFillViewport(true);
        sv.addView(body, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // v4.0.96: optional FIXED action bar (symbol panel backspace / enter /
        // close). It sits outside the ScrollView, so it never scrolls away.
        if (actions != null) {
            addView(actions, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        // ---- resize grip + second drag handle ----
        LinearLayout foot = new LinearLayout(c);
        foot.setOrientation(HORIZONTAL);
        foot.setGravity(Gravity.END);
        TextView hint = new TextView(c);
        hint.setText("拖标题或此栏移动 · 拖右下角改大小");
        hint.setTextSize(11);
        hint.setTextColor(KeySkin.panelHint(separate));
        foot.addView(hint, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        View grip = new View(c);
        GradientDrawable gg = new GradientDrawable();
        gg.setCornerRadius(dp(4));
        gg.setColor(KeySkin.panelBorder(separate));
        grip.setBackground(gg);
        grip.setOnTouchListener(resizeListener);
        foot.addView(grip, new LinearLayout.LayoutParams(dp(34), dp(20)));
        // The whole footer (except the grip, which has its own listener)
        // is a second, larger drag handle.
        foot.setOnTouchListener(dragListener);
        addView(foot, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(24)));

        post(new Runnable() {
            public void run() { restoreGeometry(); }
        });
    }

    public static FloatingPanel create(Context c, String title, View body,
                                       Host h) {
        return new FloatingPanel(c, title, body, h, false, null);
    }

    /** lookupSlot=true remembers the query window position separately. */
    public static FloatingPanel create(Context c, String title, View body,
                                       Host h, boolean lookupSlot) {
        return new FloatingPanel(c, title, body, h, lookupSlot, null);
    }

    /** v4.0.96: actions is a non-scrolling bottom bar; pass null for old panels. */
    public static FloatingPanel create(Context c, String title, View body,
                                       Host h, boolean lookupSlot, View actions) {
        return new FloatingPanel(c, title, body, h, lookupSlot, actions);
    }

    // ------------------------------------------------------------------
    // geometry
    // ------------------------------------------------------------------

    private FrameLayout.LayoutParams lp() {
        return (FrameLayout.LayoutParams) getLayoutParams();
    }

    private int parentW() {
        ViewParent p = getParent();
        int w = p instanceof View ? ((View) p).getWidth() : 0;
        return w > 0 ? w : (int) (340 * d);
    }

    private int parentH() {
        ViewParent p = getParent();
        int h = p instanceof View ? ((View) p).getHeight() : 0;
        return h > 0 ? h : (int) (300 * d);
    }

    private void restoreGeometry() {
        FrameLayout.LayoutParams p = lp();
        if (p == null) return;
        int maxW = Math.max(dp(220), parentW() - dp(16));
        int w = dp(lookupSlot
                ? sp.getInt(SettingsActivity.KEY_LOOKUP_W_DP, -1)
                : sp.getInt(SettingsActivity.KEY_PANEL_W_DP, -1));
        if (w <= 0) w = maxW;
        p.width = clamp(w, dp(220), maxW);
        int x = dp(lookupSlot
                ? sp.getInt(SettingsActivity.KEY_LOOKUP_X_DP, 8)
                : sp.getInt(SettingsActivity.KEY_PANEL_X_DP, 8));
        p.leftMargin = clamp(x, 0, Math.max(0, parentW() - p.width - dp(4)));
        int y = dp(lookupSlot
                ? sp.getInt(SettingsActivity.KEY_LOOKUP_Y_DP, 0)
                : sp.getInt(SettingsActivity.KEY_PANEL_Y_DP, 0));
        p.topMargin = clamp(y, 0, Math.max(0, parentH() - dp(60)));
        setLayoutParams(p);
        int hpx = dp(lookupSlot
                ? sp.getInt(SettingsActivity.KEY_LOOKUP_H_DP, 300)
                : sp.getInt(SettingsActivity.KEY_PANEL_H_DP, 240));
        lastHostH = clamp(hpx, dp(150), dp(620));
        if (host != null) host.onHostResize(lastHostH);
    }

    private void saveGeometry() {
        FrameLayout.LayoutParams p = lp();
        if (p == null) return;
        int x = pxToDp(p.leftMargin);
        int y = pxToDp(p.topMargin);
        int w = pxToDp(p.width);
        int h = pxToDp(lastHostH);
        SharedPreferences.Editor e = sp.edit();
        if (lookupSlot) {
            e.putInt(SettingsActivity.KEY_LOOKUP_X_DP, x)
                    .putInt(SettingsActivity.KEY_LOOKUP_Y_DP, y)
                    .putInt(SettingsActivity.KEY_LOOKUP_W_DP, w)
                    .putInt(SettingsActivity.KEY_LOOKUP_H_DP, h);
        } else {
            e.putInt(SettingsActivity.KEY_PANEL_X_DP, x)
                    .putInt(SettingsActivity.KEY_PANEL_Y_DP, y)
                    .putInt(SettingsActivity.KEY_PANEL_W_DP, w)
                    .putInt(SettingsActivity.KEY_PANEL_H_DP, h);
        }
        e.apply();
    }

    private void dragFeedback(boolean active) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(6));
        g.setColor(active ? 0xFFD2E3FB : KeySkin.panelBar(separate));
        bar.setBackground(g);
    }

    private final OnTouchListener dragListener = new OnTouchListener() {
        public boolean onTouch(View v, MotionEvent e) {
            FrameLayout.LayoutParams p = lp();
            if (p == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startLeft = p.leftMargin;
                    startTop = p.topMargin;
                    dragFeedback(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    p.leftMargin = clamp(startLeft + (int) (e.getRawX() - downX),
                            0, Math.max(0, parentW() - p.width));
                    p.topMargin = clamp(startTop + (int) (e.getRawY() - downY),
                            0, Math.max(0, parentH() - dp(60)));
                    setLayoutParams(p);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragFeedback(false);
                    saveGeometry();
                    return true;
            }
            return false;
        }
    };

    private final OnTouchListener resizeListener = new OnTouchListener() {
        public boolean onTouch(View v, MotionEvent e) {
            FrameLayout.LayoutParams p = lp();
            if (p == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startW = p.width > 0 ? p.width : parentW() - p.leftMargin;
                    startH = parentH();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    p.width = clamp(startW + (int) (e.getRawX() - downX),
                            dp(220), Math.max(dp(220), parentW() - p.leftMargin));
                    setLayoutParams(p);
                    lastHostH = clamp(startH + (int) (e.getRawY() - downY),
                            dp(180), dp(620));
                    if (host != null) host.onHostResize(lastHostH);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    saveGeometry();
                    return true;
            }
            return false;
        }
    };

    private LayerDrawable cardBackground() {
        GradientDrawable shadow = new GradientDrawable();
        shadow.setCornerRadius(dp(12));
        shadow.setColor(separate ? Color.argb(110, 0x1B, 0x36, 0x5E)
                                 : Color.argb(90, 0x1E, 0x2C, 0x40));
        GradientDrawable face = new GradientDrawable();
        face.setCornerRadius(dp(12));
        face.setColor(KeySkin.panelFace(separate));
        face.setStroke(separate ? Math.max(1, dp(2)) : Math.max(1, (int) d),
                KeySkin.panelBorder(separate));
        LayerDrawable ld = new LayerDrawable(new GradientDrawable[]{shadow, face});
        int e = dp(3);
        ld.setLayerInset(0, e, e, 0, 0);
        ld.setLayerInset(1, 0, 0, e, e);
        return ld;
    }

    private int dp(int v) { return (int) (v * d + 0.5f); }
    private int pxToDp(int px) { return (int) (px / d + 0.5f); }
    private int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
