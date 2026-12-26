package com.ergou.wubiime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.View;

/**
 * v4.0.58 — Canvas A/B skeleton: paints ONE keyboard row in a single
 * {@link #onDraw} pass (借鉴 WindInputAndroid / ios-keyboard-android 的
 * View+Canvas 自绘路线).
 *
 * <p>The row's Buttons are kept as a TRANSPARENT hit layer on top, so touch,
 * long-press and four-way swipe are unchanged. This is the "骨架 A/B" step:
 * compare Canvas paint cost and visual parity first; removing the Button layer
 * is a separate, later decision.
 *
 * <p>Enabled only via {@code CYIME_CANVAS_KB} in Settings (default off).
 */
public final class CanvasKeyRow extends View {
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint debugPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String[] keys = new String[0];
    /** v4.0.106: display-mapped glyphs (⇧ / 删除 …); raw keys[] stay the
     *  fn-cap decision source. Falls back to keys[] when not supplied. */
    private String[] drawn = new String[0];
    /** v4.0.66: key caps / glyph colours are built ONCE in configure().
     *  Previously onDraw() rebuilt 10 StateListDrawables + ~30 RoundCaps on
     *  EVERY frame; the visible result was identical, but the allocation
     *  churn was the one real hot-path cost of the Canvas A/B mode. */
    private Drawable[] caps = new Drawable[0];
    private int[] glyphColors = new int[0];
    private float capPadY, capMargin, cw;
    private int theme;
    private int level;
    private float capScale = 1f;
    private float[] ratio = new float[0];
    private boolean debug;

    public CanvasKeyRow(Context c) {
        super(c);
        init();
    }

    public CanvasKeyRow(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    private void init() {
        textPaint.setTextAlign(Paint.Align.CENTER);
        debugPaint.setStyle(Paint.Style.STROKE);
        debugPaint.setColor(0x66FF0000);
        debugPaint.setStrokeWidth(1f);
    }

    /** Configure this row. `ratio` must match the Button layout weights.
     *  v4.0.106: `drawn` carries display-mapped glyphs; may be null/short. */
    public void configure(String[] keys, String[] drawn, int theme, int level,
                          float capScale, float textSize, boolean debug) {
        this.keys = keys;
        this.drawn = drawn;
        this.theme = theme;
        this.level = level;
        this.capScale = capScale;
        this.debug = debug;
        int n = keys.length;
        this.ratio = new float[n];
        caps = new Drawable[n];
        glyphColors = new int[n];
        for (int i = 0; i < n; i++) {
            // columnRatio = colour ramp position (0..1), NOT width weight.
            this.ratio[i] = WubiInputMethod.columnRatio(i, n);
            String label = keys[i];
            boolean fn = label.startsWith("@") || label.length() > 1;
            caps[i] = fn ? KeySkin.key(getContext(), true, level)
                         : KeySkin.roundKey(getContext(), level, capScale);
            glyphColors[i] = KeySkin.keyGlyphColor(theme, this.ratio[i], level);
        }
        textPaint.setTextSize(textSize);
        float d = getResources().getDisplayMetrics().density;
        capPadY = 2f * d;
        capMargin = 1f * d;
        cw = getWidth() / (float) Math.max(1, n);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        cw = w / (float) Math.max(1, keys.length);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int n = keys.length;
        if (n == 0 || caps.length != n) return;
        float h = getHeight();
        float x = 0f;
        float glyphMid = (textPaint.descent() + textPaint.ascent()) * 0.5f;
        for (int i = 0; i < n; i++) {
            Drawable cap = caps[i];
            int left = (int) (x + capMargin);
            int top = (int) capPadY;
            int right = (int) (x + cw - capMargin);
            int bottom = (int) (h - capPadY);
            cap.setBounds(left, top, right, bottom);
            cap.draw(canvas);
            if (debug) canvas.drawRect(left, top, right, bottom, debugPaint);
            float cx = (left + right) * 0.5f;
            float cy = (top + bottom) * 0.5f - glyphMid;
            textPaint.setColor(glyphColors[i]);
            // v4.0.106: draw the display-mapped glyph, fall back to the raw
            // label for safety (e.g. a caller that skipped the mapping).
            String glyph = (drawn != null && i < drawn.length && drawn[i] != null)
                    ? drawn[i] : keys[i];
            canvas.drawText(glyph, cx, cy, textPaint);
            x += cw;
        }
    }
}
