package com.ergou.wubiime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LightingColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;

import java.util.HashMap;

/**
 * Keycap-style keyboard skin.
 *
 * References used while designing this (searched on the web):
 *   - Neumorphism key rendering (JapaneseKeyboard): a shadow layer with an
 *     right/bottom offset, a highlight layer with a left/top offset, and a
 *     flat surface layer; colors are derived by multiplying RGB by a factor.
 *   - Android LayerDrawable + StateListDrawable: offset layers for thickness
 *     and a separate pressed drawable, cheaper than per-key elevation/shadow
 *     (a keyboard has ~30 keys, real View shadows are a GPU hot spot).
 *   - One UI / Gboard key styling: large corner radius, soft 2-4dp shadow,
 *     top-to-bottom gradient on the key face, no hard border.
 *   - Round 3D keycaps: a true circular face (radius derived from the key's
 *     real bounds) with offset shadow / highlight discs, used for single
 *     glyph keys while function labels keep the rectangular cap.
 *
 * All drawables are built in code so no extra XML resources / aapt tables
 * are needed, and the look can be switched off at runtime from Settings.
 */
public final class KeySkin {

    /** 0 = flat (old look), 1 = soft, 2 = standard, 3 = pronounced. */
    public static final int FLAT = 0;
    public static final int SOFT = 1;
    public static final int STANDARD = 2;
    public static final int STRONG = 3;

    private KeySkin() {}

    /** Selectable hue ramps for the glyph text on single-char keys. */
    public static final String[] GRADIENT_NAMES =
            {"彩虹", "蓝调", "青紫", "暖橙", "松绿"};

    // v4.1.20: the hue ramps (GRADIENT_HUES), HSL -> ARGB conversion, the
    // wash factor, the vivid convergence loop, glyph colours, gradientRamp and
    // the channel multiply/blend helpers all live in rust_core/src/keyskin.rs;
    // this class keeps only the Android drawable builders and preference reads.

    // P0-2 (v6.6.896): all preference reads are pre-parsed once into the
    // immutable SkinSnapshot; these public accessors are now single volatile
    // field reads with zero SharedPreferences / lock / hash cost per keystroke.
    public static boolean gradientEnabled(Context ctx) {
        return SkinSnapshot.get().gradientLetters;
    }

    public static int gradientTheme(Context ctx) {
        return SkinSnapshot.get().gradientTheme;
    }

    /** Brightness presets for the glyph colours: 0 soft, 1 bright, 2 vivid. */
    public static final String[] GRADIENT_BRIGHTNESS_NAMES = {"柔和", "明亮", "鲜艳"};

    public static int brightnessLevel(Context ctx) {
        return SkinSnapshot.get().brightness;
    }

    /** 青简雕球候选样式（v4.0.7）：借鉴 PC 青简 BitmapRenderer 的球体渲染。 */
    public static boolean sphereEnabled(Context ctx) {
        return SkinSnapshot.get().sphere;
    }

    /**
     * v4.0.26: pay the one-off Lambert texture cost on a background thread,
     * the same "GpuWarm()" idea the PC independent renderer uses. The first
     * candidate row no longer has to generate 96x96 pixels on the IME thread.
     */
    public static void warmUp() {
        SphereChip.ballTexture();
    }

    /** v4.0.26: drop the bounded shader table when the system is short on memory. */
    public static void trimCaches() {
        SphereChip.clearShaders();
    }

    /**
     * v4.0.28: adaptive quality. 0 = full 96x96 Lambert texture, 1 = 48x48.
     * Switching regenerates the texture and invalidates the shader table once;
     * steady state keeps the same cached-bitmap cost as before.
     */
    private static volatile int sAdaptiveLevel;

    public static synchronized void setAdaptiveLevel(int level) {
        int next = level == 0 ? 0 : 1;
        if (sAdaptiveLevel == next) return;
        sAdaptiveLevel = next;
        SphereChip.setTextureSize(next == 0 ? 96 : 48);
    }

    /**
     * SOLID per-column colour applied through setTextColor(). This is the
     * reliable layer: some OEM TextView implementations ignore a paint
     * shader, but setTextColor always works, so the row stays colourful.
     */
    public static int gradientColorAt(Context ctx, int theme, float position) {
        return gradientColorAt(theme, SkinSnapshot.get().brightness, position);
    }

    /** v4.0.6: sp-free variant for the candidate chip loop. render()
     *  resolves theme / brightness ONCE and reuses them for every chip,
     *  so a candidate page never reads SharedPreferences N times.
     *  v4.0.30: desktop weasel.yaml uses candidate_text_color 0xFFF2F6FA and
     *  the GPU renderer draws the glyph at pure white on the dark ball —
     *  lift light 0.56 -> 0.68 and the 0.72 cap to 0.88 so the words read
     *  bright instead of muddy on the coloured sphere. */
    public static int gradientColorAt(int theme, int level, float position) {
        // v6.6.913: the fixed 10-slot memo (rounded slot, |f-slot|<0.001,
        // reset on theme/level change) lives in rust_core/src/keyskin.rs
        // (`gradient_slot` + `GradientSlots` via NativeCore.keySkinGradientColor).
        // 0 (impossible for an opaque ARGB colour) means the call failed ->
        // compute directly, same as the old on-grid cache-miss path.
        int c = NativeCore.keySkinGradientColor(theme, level, position);
        if (c != 0) return c;
        return keyGlyphColor(theme, position, level);
    }

    /** v4.0.40: 键帽字母的鲜亮色带（原 v4.0.32 的候选配方）。 */
    public static int keyGlyphColor(int theme, float position, int level) {
        // v4.1.20: rust_core/src/keyskin.rs is the only implementation;
        // 0 (impossible for an opaque ARGB colour) means the call failed
        // and keeps a neutral grey glyph.
        int c = NativeCore.keySkinKeyGlyph(theme, position, level);
        return c == 0 ? 0xFF808080 : c;
    }

    public static int candidateGlyphColor(int theme, float position, int level) {
        // v4.0.39: 候选取掉球底改成透明后，浅色磨砂条上的字必须压深才读得清。
        // 明度 0.36~0.48、饱和度 0.90~0.98：仍是明确的彩色，但在白底上
        // 对比足够（青→深青、紫→深紫、玫红→深玫红），不会糊成一片。
        // v4.1.20: formula lives in rust_core/src/keyskin.rs; 0 = call failed.
        int c = NativeCore.keySkinCandidateGlyph(theme, position, level);
        return c == 0 ? 0xFF808080 : c;
    }

    /** v4.0.47: 候选条透明度（借鉴 Trime 的 style/layout/alpha），0..255。
     *  v6.6.901: 默认 192（约 75% 冷白底）—— 全透时深色候选字在深色/复杂
     *  应用背景上看不清；仍可在设置中选 0 恢复全透。 */
    private static int sStripAlpha = 0xC0;

    public static void setStripAlpha(int alpha) {
        sStripAlpha = alpha < 0 ? 0 : (alpha > 255 ? 255 : alpha);
    }

    public static int candidateStripColor() {
        // v6.6.901: 候选条恢复 75% 不透明冷灰白底，托住深色候选字；
        // 键盘托盘仍全透明，设置里可选 0 / 96 / 160 / 192 / 224 / 255。
        return (sStripAlpha << 24) | 0x00E9EFF5;
    }

    /** v4.0.37: 跟随悬浮卡是实心冷银白（浮在应用上方，需要自底）。 */
    public static int cardColor() {
        return 0xFFF2F6FA;
    }

    /** v6.6.901: 候选 chip 加淡冷白托底，深色字在任意宿主背景上都清晰；
     *  选中项更亮并带冷钢蓝细描边。 */
    public static Drawable candChip(Context ctx, boolean highlighted) {
        float d = ctx.getResources().getDisplayMetrics().density;
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(999f * d);
        g.setColor(highlighted ? 0xE6F2F8FF : 0xB3F2F6FA);
        if (highlighted) {
            g.setStroke(Math.max(1, Math.round(d)), 0xCC1D6FA5);
        }
        return g;
    }

    /**
     * Light -> dark ramp for ONE glyph, used only by the optional shader.
     * Deliberately ends much brighter than the old HSV ramp (V=0.46 looked
     * almost black on device), so the shader never drags the glyph down.
     */
    public static int[] gradientRamp(int theme, float position, int level) {
        // v4.1.20: stops computed in rust_core/src/keyskin.rs; a failed call
        // returns null and degrades to a neutral grey ramp.
        int[] r = NativeCore.keySkinGradientRamp(theme, position, level);
        if (r == null || r.length < 3) {
            return new int[]{0xFF808080, 0xFF808080, 0xFF808080};
        }
        return r;
    }

    /** Current level from the immutable skin snapshot; STANDARD by default. */
    public static int level(Context ctx) {
        SkinSnapshot s = SkinSnapshot.get();
        return s.skinEnabled ? s.skinLevel : FLAT;
    }

    public static int trayColor() {
        // v4.0.37: 用户要求整个键盘窗口透明 —— 键盘底板不再刷浅灰，
        // 只留键帽与候选球自身，背后直接透出宿主应用。
        return 0x00000000;
    }

    public static int stripColor() {
        // v6.6.895: 键盘/候选条全透明，面板分离关闭时也透出宿主应用。
        return 0x00000000;
    }

    // ------------------------------------------------------------------
    // Floating-panel theme, kept DELIBERATELY SEPARATE from the keyboard skin.
    // A floating card behaves like a dialog, not a key: switching the 3D keycap
    // level on/off must not restyle it. When "separate" is off the panel falls
    // back to the keyboard strip colors so users can still get one unified look.
    // ------------------------------------------------------------------

    public static int panelBackdrop(boolean separate) {
        return separate ? 0xFFE7ECF3 : stripColor();
    }

    public static int panelFace(boolean separate) {
        return separate ? 0xFFFFFFFF : 0xFFFDFEFF;
    }

    public static int panelBorder(boolean separate) {
        return separate ? 0xFF94ACD0 : 0xFFC6D2E2;
    }

    public static int panelTitle(boolean separate) {
        return separate ? 0xFF1C4E9B : 0xFF0A5BC4;
    }

    public static int panelHint(boolean separate) {
        return separate ? 0xFF62748C : 0xFF8A94A3;
    }

    public static int panelBar(boolean separate) {
        return separate ? 0xFFE3EDFB : 0x00000000;
    }

    /** Buttons inside a panel: flat neutral when the themes are separated. */
    public static Drawable panelButton(Context ctx, boolean separate, int level) {
        if (!separate) return key(ctx, true, level);
        float d = ctx.getResources().getDisplayMetrics().density;
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(8 * d);
        g.setColor(0xFFF2F6FC);
        g.setStroke(Math.max(1, (int) d), 0xFFC2D2EA);
        return g;
    }

    /** v6.6.889: skeuomorphic (retro-industrial) keycap switch. v6.6.890:
     *  default ON per user request — the retro-industrial caps are the new
     *  default look; users can still switch them off in Settings. */
    public static boolean skeuoEnabled(Context ctx) {
        return SkinSnapshot.get().skeuo;
    }

    /** v6.6.889: skeuomorphic rectangular key (function keys). Deeper cast
     *  shadow, white top sheen, dark bottom rim, pressed = sink (smaller
     *  elevation + darker face) instead of the old float-up. */
    public static Drawable skeuoKey(Context ctx, boolean function, int level) {
        return skeuoKey(ctx, function, level, 0.5f);
    }

    /** v6.6.893: metal keycap tinted by the active gradient ramp at
     *  `position` (0 = left of row, 1 = right), so the retro-industrial
     *  skin carries the same per-column colour variety as the glyphs. */
    public static Drawable skeuoKey(Context ctx, boolean function, int level,
                                    float position) {
        float d = ctx.getResources().getDisplayMetrics().density;
        int radius = (int) (7 * d);
        int base = skeuoBaseColor(ctx, position, function);
        if (level <= FLAT) {
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius((int) (6 * d));
            g.setColor(function ? 0xFF9FB1C2 : 0xFFC4D0DC);
            return g;
        }
        int elev = (int) (Math.max(1, elevationDp(level) + 1) * d);
        int shadowA = Math.min(255, (int) (shadowAlpha(level) * 1.25f));
        int lightA = Math.min(255, (int) (highlightAlpha(level) * 1.15f));
        Drawable normal = skeuoStack(radius, elev, shadowA, lightA, base, 1.0f,
                function, d);
        Drawable pressed = skeuoStack(radius, Math.max(1, elev / 3),
                (int) (shadowA * 0.40f), (int) (lightA * 0.35f),
                base, 0.88f, function, d);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, pressed);
        sld.addState(new int[]{android.R.attr.state_focused}, normal);
        sld.addState(new int[]{}, normal);
        return sld;
    }

    /** v6.6.889: skeuomorphic round keycap for single-glyph keys. */
    public static Drawable skeuoRoundKey(Context ctx, int level, float capScale) {
        return skeuoRoundKey(ctx, level, capScale, 0.5f);
    }

    /** v6.6.893: colour-tinted round metal keycap. */
    public static Drawable skeuoRoundKey(Context ctx, int level, float capScale,
                                         float position) {
        if (level <= FLAT) return skeuoKey(ctx, false, FLAT, position);
        if (capScale < 0.5f) capScale = 0.5f;
        if (capScale > 1f) capScale = 1f;
        float d = ctx.getResources().getDisplayMetrics().density;
        int e = (int) (Math.max(2, elevationDp(level) + 1) * d);
        int sh = Math.min(255, (int) (shadowAlpha(level) * 1.25f));
        int li = Math.min(255, (int) (highlightAlpha(level) * 1.15f));
        int base = skeuoBaseColor(ctx, position, false);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed},
                new RoundCap(Math.max(1, e / 2), (int) (sh * 0.40f),
                        (int) (li * 0.35f), 0.88f, d, capScale, true, base));
        sld.addState(new int[]{android.R.attr.state_focused},
                new RoundCap(e, sh, li, 1.0f, d, capScale, true, base));
        sld.addState(new int[]{}, new RoundCap(e, sh, li, 1.0f, d, capScale, true, base));
        return sld;
    }

    /** v6.6.894: 冷金属色板（冰银 -> 蓝钢 -> 枪灰蓝）。
     *  调研配色依据：枪灰 #2A3439、蓝钢 #535A61、钛银 #C0C0C0、
     *  阳极氧化铝冷灰 #D0D0CE —— 同冷色相(约 200°-220°)、低饱和、
     *  按列做明度阶梯，严格排除暖红/橙/玫红。亮度档位只调节冷色阶深浅；
     *  关闭「彩色字母」恢复中性冷钛银。 */
    public static int skeuoBaseColor(Context ctx, float position, boolean function) {
        // v6.6.899: cold-metal colour maths lives in rust_core/src/keyskin.rs.
        int level = brightnessLevel(ctx);
        int c = NativeCore.keySkinSkeuoBase(level, gradientEnabled(ctx), position, function);
        return c == 0 ? 0xFFCFD9E2 : c;
    }

    /** v6.6.889: skeuomorphic rectangular keycap stack — one layer more than
     *  `stack()`: an ice-silver top sheen band above the face and a dark
     *  gunmetal bottom rim below it, giving the brushed-metal / machined-edge
     *  90s hardware look. v6.6.894: 渐变幅度收敛到 3%-8% 明度差（金属拉丝
     *  质感而非塑料高反差），高光改冰银 #DBE2E9，投影/暗边改冷枪灰。 */
    private static Drawable skeuoStack(int radius, int e, int shadowA, int lightA,
                                       int base, float faceFactor, boolean function,
                                       float density) {
        // v6.6.915: the stack's colour maths (shadow/light/stroke/face pair)
        // and layer insets live in Rust (renderutil::skuo_stack_*).
        int[] colors = NativeCore.skuoStackColors(shadowA, lightA, base,
                faceFactor, function);
        int shadowC = (colors != null && colors.length >= 4) ? colors[0]
                : Color.argb(Math.max(0, Math.min(255, shadowA)), 0x12, 0x1B, 0x26);
        int lightC = (colors != null && colors.length >= 4) ? colors[1]
                : Color.argb(Math.max(0, Math.min(255, lightA)), 0xDB, 0xE2, 0xE9);
        int top = (colors != null && colors.length >= 4) ? colors[2]
                : manipulate(base, 1.10f * faceFactor);
        int bottom = (colors != null && colors.length >= 4) ? colors[3]
                : manipulate(base, (function ? 0.80f : 0.84f) * faceFactor);
        int[] pairo = NativeCore.skuoFacePair(base, faceFactor, function);
        if (pairo != null && pairo.length >= 2) {
            top = pairo[0];
            bottom = pairo[1];
        }
        GradientDrawable shadow = rounded(radius, shadowC);
        GradientDrawable light = rounded(radius, lightC);
        GradientDrawable face = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        face.setCornerRadius(Math.max(1, radius - 1));
        face.setStroke(Math.max(1, (int) density),
                Color.argb(120, 0x18, 0x24, 0x30));
        // Thin ice-silver sheen band across the top third of the cap.
        GradientDrawable sheen = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(140, 0xDB, 0xE2, 0xE9),
                          Color.argb(0, 0xDB, 0xE2, 0xE9)});
        sheen.setCornerRadius(Math.max(1, radius - 1));
        LayerDrawable ld = new LayerDrawable(new Drawable[]{shadow, light, face, sheen});
        int[] ins = NativeCore.skuoStackInsets(e);
        if (ins == null || ins.length < 5) {
            int half0 = Math.max(1, e / 2);
            ins = new int[]{e, e, half0, Math.max(0, half0 + 1),
                    Math.max(half0 + 1, (int) (e * 1.2f))};
        }
        ld.setLayerInset(0, ins[0], ins[0], 0, 0);
        ld.setLayerInset(1, 0, 0, ins[1], ins[1]);
        ld.setLayerInset(2, ins[2], ins[2], ins[2], ins[2]);
        ld.setLayerInset(3, ins[3], ins[3], ins[3], ins[4]);
        return ld;
    }

    /** Full key background: normal + pressed states. v6.6.890: when the
     *  skeuomorphic skin is on (default), EVERY caller of key() automatically
     *  gets the metal keycap — function keys, number keys and toolbar all
     *  share one look instead of only the keys routed through key(). */
    public static Drawable key(Context ctx, boolean function, int level) {
        if (skeuoEnabled(ctx)) return skeuoKey(ctx, function, level);
        float d = ctx.getResources().getDisplayMetrics().density;
        int radius = (int) (9 * d);
        int base = function ? 0xFFD3DDEB : 0xFFF3F7FC;

        if (level <= FLAT) {
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius((int) (6 * d));
            g.setColor(function ? 0xFFD8DEE8 : 0xFFFFFFFF);
            return g;
        }

        int elev = (int) (elevationDp(level) * d);
        int shadowA = shadowAlpha(level);
        int lightA = highlightAlpha(level);

        Drawable normal = stack(radius, elev, shadowA, lightA, base, 1.0f,
                function, d);
        Drawable pressed = stack(radius, Math.max(1, elev / 2),
                (int) (shadowA * 0.55f), (int) (lightA * 0.45f),
                base, 0.90f, function, d);

        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, pressed);
        sld.addState(new int[]{android.R.attr.state_focused}, normal);
        sld.addState(new int[]{}, normal);
        return sld;
    }

    /**
     * Raised ROUND keycap for single-glyph keys (letters / digits / symbols).
     * When the 3D skin is switched off it falls back to the flat rectangular
     * cap, so Settings still controls the whole look.
     */
    /**
     * Raised ROUND keycap whose diameter also scales with the glyph size:
     * capScale is 1.0 at the largest glyph scale and < 1.0 below it, so the
     * letter keeps a constant share of the circle instead of overflowing or
     * floating in an over-large cap.
     */
    public static Drawable roundKey(Context ctx, int level, float capScale) {
        if (skeuoEnabled(ctx)) return skeuoRoundKey(ctx, level, capScale);
        if (level <= FLAT) return key(ctx, false, FLAT);
        if (capScale < 0.5f) capScale = 0.5f;
        if (capScale > 1f) capScale = 1f;
        float d = ctx.getResources().getDisplayMetrics().density;
        int e = (int) (elevationDp(level) * d);
        int sh = shadowAlpha(level);
        int li = highlightAlpha(level);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed},
                new RoundCap(Math.max(1, e / 2), (int) (sh * 0.55f),
                        (int) (li * 0.45f), 0.90f, d, capScale));
        sld.addState(new int[]{android.R.attr.state_focused},
                new RoundCap(e, sh, li, 1.0f, d, capScale));
        sld.addState(new int[]{}, new RoundCap(e, sh, li, 1.0f, d, capScale));
        return sld;
    }

    /** Candidate chip / panel button. When 青简雕球 mode is on the chip is a
     *  glossy sphere (see SphereChip); otherwise the classic key-cap stack. */
    public static Drawable chip(Context ctx, boolean highlighted, int level) {
        return chip(ctx, highlighted, level, 0);
    }

    /** @param accent 0 = no tint; otherwise an ARGB hue used to colour the ball. */
    public static Drawable chip(Context ctx, boolean highlighted, int level, int accent) {
        if (sphereEnabled(ctx)) {
            return new SphereChip(highlighted, level, accent,
                    ctx.getResources().getDisplayMetrics().density);
        }
        float d = ctx.getResources().getDisplayMetrics().density;
        int radius = (int) (10 * d);
        if (level <= FLAT) {
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius((int) (7 * d));
            g.setColor(highlighted ? 0xFFDCE9FF : 0x00000000);
            return g;
        }
        int base = highlighted ? 0xFFD3E4FF : 0xFFF7F9FC;
        int elev = (int) (Math.max(2, elevationDp(level) - 1) * d);
        return stack(radius, elev,
                (int) (shadowAlpha(level) * 0.75f), highlightAlpha(level),
                base, 1.0f, false, d);
    }

    // ------------------------------------------------------------------
    // Layer stack
    // ------------------------------------------------------------------

    /**
     * Layer 0 shadow   : bounds [e,W]   x [e,H]   -> visible at right/bottom
     * Layer 1 highlight: bounds [0,W-e] x [0,H-e] -> visible at left/top
     * Layer 2 face     : bounds [e/2,W-e/2]       -> the key cap itself
     *
     * v3.8.4: the face used to be inset by a FULL e on all four sides, making
     * it (W-2e) while shadow/highlight were (W-e): the cap sat a whole e
     * smaller and its shadow visibly drifted off the key. Insetting by e/2
     * makes all three layers the SAME size and concentric, with the shadow
     * and highlight mirrored around the face by exactly e/2.
     *
     * Pressing the key halves e and darkens the face, which reads as the
     * key sinking into the tray instead of a color-only press effect.
     */
    private static Drawable stack(int radius, int e, int shadowA, int lightA,
                                  int base, float faceFactor, boolean function,
                                  float density) {
        GradientDrawable shadow = rounded(radius,
                Color.argb(Math.max(0, Math.min(255, shadowA)), 0x1F, 0x2A, 0x3A));
        GradientDrawable light = rounded(radius,
                Color.argb(Math.max(0, Math.min(255, lightA)), 0xFF, 0xFF, 0xFF));

        int top = manipulate(base, 1.07f * faceFactor);
        int bottom = manipulate(base, (function ? 0.86f : 0.89f) * faceFactor);
        GradientDrawable face = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        face.setCornerRadius(Math.max(1, radius - 1));
        face.setStroke(Math.max(1, (int) density),
                Color.argb(45, 0xFF, 0xFF, 0xFF));

        LayerDrawable ld = new LayerDrawable(new Drawable[]{shadow, light, face});
        ld.setLayerInset(0, e, e, 0, 0);
        ld.setLayerInset(1, 0, 0, e, e);
        int half = Math.max(1, e / 2);
        ld.setLayerInset(2, half, half, half, half);
        return ld;
    }

    private static GradientDrawable rounded(int radius, int color) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(radius);
        g.setColor(color);
        return g;
    }

    /** Multiply RGB channels and clamp to [0,255]; this is the
     *  manipulateColor() idea from the neumorphism keyboard.
     *  v4.1.20: channel maths lives in rust_core/src/keyskin.rs. */
    private static int manipulate(int color, float factor) {
        return NativeCore.keySkinManipulate(color, factor);
    }

    /** Linear blend of two opaque ARGB colours (qingjian's per-pixel mix).
     *  v4.1.20: channel maths lives in rust_core/src/keyskin.rs. */
    private static int blend(int a, int b, float k) {
        return NativeCore.keySkinBlend(a, b, k);
    }

    private static int elevationDp(int level) {
        switch (level) {
            case SOFT:  return 2;
            case STRONG:return 6;
            default:    return 3;
        }
    }

    private static int shadowAlpha(int level) {
        switch (level) {
            case SOFT:  return 62;
            case STRONG:return 128;
            default:    return 96;
        }
    }

    private static int highlightAlpha(int level) {
        switch (level) {
            case SOFT:  return 118;
            case STRONG:return 190;
            default:    return 150;
        }
    }

    /**
     * A true circular 3D keycap drawn on the Canvas. Using a custom Drawable
     * (instead of an OVAL GradientDrawable) lets the radius follow the key's
     * real bounds, so the cap stays a circle even though the Button itself is
     * a wide rectangle. Layer order mirrors stack(): shadow -> highlight ->
     * gradient face -> white rim, with a smaller offset when pressed.
     */
    private static final class RoundCap extends Drawable {
        /**
         * v4.0.50: 同尺寸键帽的 LinearGradient 完全一样（颜色只跟档位/按压缩放有关，
         * 坐标只跟半径有关）。原来 30 个键各建一份 shader（StateList 里还有按下态，
         * 实际 60~90 份）。这里按「半径 + 档位 + 按压缩放」共享，热路径只剩查表。
         */
        private static final HashMap<Long, LinearGradient> sShaders = new HashMap<Long, LinearGradient>();
        // Qingjian's "one SDF pass" idea, mapped to Android Canvas: every
        // constant paint is built ONCE. The old draw() mutated a single Paint
        // 8 times per frame (setColor / setStyle / setShader -> 8 JNI calls
        // per key per frame). Now draw() only issues drawCircle calls.
        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint facePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float elev;
        private final float density;
        private final int levelCode;
        private final float faceFactor;
        // Diameter multiplier driven by the glyph-size setting (0.5..1.0).
        private final float capScale;
        private final int topColor;
        private final int bottomColor;
        // The face shader alone carries ALL of qingjian's lighting terms:
        // top white sheen (0..50%), vertical gradient, bottom shade (62%..),
        // and the 1px inner dark stroke at the very edge. One shader => the
        // GPU writes each pixel of the face once instead of layering drawables.
        private LinearGradient faceShader;
        private float shCx = Float.NaN, shCy = Float.NaN, shR = -1f;

        /** v6.6.889: 拟物(复古工业)键帽 flag — adds metal tone, top specular
         *  band, dark bottom rim and a pressed sink offset. */
        private final boolean skeuo;
        /** v6.6.893: tinted metal base; 0 = default neutral cap. */
        private final int tintBase;

        RoundCap(int elevationPx, int shadowAlphaValue, int lightAlphaValue,
                 float faceFactor, float densityValue, float capScaleValue) {
            this(elevationPx, shadowAlphaValue, lightAlphaValue, faceFactor,
                    densityValue, capScaleValue, false, 0);
        }

        RoundCap(int elevationPx, int shadowAlphaValue, int lightAlphaValue,
                 float faceFactor, float densityValue, float capScaleValue,
                 boolean skeuoValue) {
            this(elevationPx, shadowAlphaValue, lightAlphaValue, faceFactor,
                    densityValue, capScaleValue, skeuoValue, 0);
        }

        RoundCap(int elevationPx, int shadowAlphaValue, int lightAlphaValue,
                 float faceFactor, float densityValue, float capScaleValue,
                 boolean skeuoValue, int baseArg) {
            elev = elevationPx;
            density = densityValue;
            capScale = capScaleValue;
            this.levelCode = elevationPx;   // 用抬升高度区分档位（每个档位唯一）
            this.faceFactor = faceFactor;
            this.skeuo = skeuoValue;
            this.tintBase = baseArg;
            int base = skeuoValue
                    ? (baseArg != 0 ? baseArg : 0xFFB8C6D3) : 0xFFF3F7FC;
            topColor = manipulate(base, (skeuoValue ? 1.10f : 1.08f) * faceFactor);
            bottomColor = manipulate(base, (skeuoValue ? 0.84f : 0.87f) * faceFactor);
            shadowPaint.setColor(Color.argb(Math.max(0, Math.min(255, shadowAlphaValue)),
                    skeuoValue ? 0x12 : 0x1F, skeuoValue ? 0x1B : 0x2A,
                    skeuoValue ? 0x26 : 0x3A));
            glowPaint.setColor(Color.argb(Math.max(0, Math.min(255, lightAlphaValue)),
                    skeuoValue ? 0xDB : 0xFF, skeuoValue ? 0xE2 : 0xFF,
                    skeuoValue ? 0xE9 : 0xFF));
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(Math.max(1f, density));
            rimPaint.setColor(Color.argb(90,
                    skeuoValue ? 0xDB : 0xFF, skeuoValue ? 0xE2 : 0xFF,
                    skeuoValue ? 0xE9 : 0xFF));
        }

        private void buildShader(float cx, float cy, float r) {
            long shaderKey = ((long) Math.round(r) << 20)
                    | ((long) (levelCode & 0xFF) << 8)
                    | (long) Math.round(faceFactor * 100f)
                    | (skeuo ? 0x80000000L : 0L)
                    | ((long) (tintBase & 0xFFFFFF) << 32);
            LinearGradient shared = sShaders.get(shaderKey);
            if (shared != null) {
                faceShader = shared;
                facePaint.setShader(shared);
                shCx = cx; shCy = cy; shR = r;
                return;
            }
            int white = skeuo ? 0xFFDBE2E9 : 0xFFFFFFFF;
            int mid = blend(topColor, bottomColor, 0.5f);
            int low = blend(topColor, bottomColor, 0.82f);
            int[] colors = {
                    blend(topColor, white, skeuo ? 0.45f : 0.55f),  // 0.00 ice-silver sheen
                    blend(topColor, white, skeuo ? 0.16f : 0.20f),  // 0.16 sheen fading out
                    mid,                            // 0.50 neutral middle
                    low,                            // 0.68 bottom shade begins
                    bottomColor,                    // 0.90 full shade
                    manipulate(bottomColor, 0.835f)// 1.00 inner dark stroke
            };
            float[] stops = {0f, 0.16f, 0.50f, 0.68f, 0.90f, 1f};
            faceShader = new LinearGradient(cx, cy - r, cx, cy + r,
                    colors, stops, Shader.TileMode.CLAMP);
            if (sShaders.size() >= 64) sShaders.clear();
            sShaders.put(shaderKey, faceShader);
            facePaint.setShader(faceShader);
            shCx = cx; shCy = cy; shR = r;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float cx = b.centerX();
            float cy = b.centerY();
            // v3.8.7+: the circle follows the glyph scale. At the largest
            // glyph size capScale is 1.0 (full slot); smaller glyphs shrink
            // the cap so the letter keeps its share of the disc.
            float half = Math.min(b.width(), b.height()) / 2f * capScale;
            // v3.8.5: the offset shadow / highlight discs used to be drawn at
            // +/- elev with the FULL face radius (half - 1dp). They therefore
            // stuck out of the Button's rectangular bounds and were CLIPPED
            // into a flat-topped white square behind the circle -- the
            // "白色残缺" visible on the unfolded screen. Reserve the diagonal
            // extent (off * sqrt(2)) inside the bounds so every disc is a
            // complete circle, never a rectangle fragment.
            // v4.0.39: 用户要求字母圆圈再大一点 —— 旧算法为防阴影出界预留了
            // off*sqrt(2)≈4.2dp，圈径只占键位的 ~73%。改成阴影偏移取 elev*0.6、
            // 预留只算一次 off，并把描边余量收到 0.8dp，圈径提到 ~86% 键位。
            float off = Math.min(elev * 0.6f, Math.max(1f, half * 0.10f));
            float r = half - off - density * 0.8f;
            if (r < 2f) r = 2f;
            if (faceShader == null || cx != shCx || cy != shCy || r != shR) {
                buildShader(cx, cy, r);
            }
            if (skeuo) {
                // Pressed state (faceFactor < 1) SINKs the cap: shift it down
                // and let the cast shadow shrink, instead of the old float-up.
                boolean pressedNow = faceFactor < 0.99f;
                float sink = pressedNow ? density * 2.0f : 0f;
                float sOff = off * (pressedNow ? 0.55f : 1.25f);
                canvas.drawCircle(cx + sOff, cy + sOff + sink, r, shadowPaint);
                canvas.drawCircle(cx, cy + sink, r, facePaint);
                // dark gunmetal bottom rim gives the cap a machined edge
                rimPaint.setColor(Color.argb(120, 0x18, 0x24, 0x30));
                canvas.drawCircle(cx, cy + sink + density * 0.9f, r - density * 0.5f,
                        rimPaint);
                rimPaint.setColor(Color.argb(150, 0xDB, 0xE2, 0xE9));
                canvas.drawCircle(cx, cy + sink, r - density * 0.5f, rimPaint);
                return;
            }
            canvas.drawCircle(cx + off, cy + off, r, shadowPaint);
            // No full white disc any more: on a near-white cap it only reads as
            // a broken square. The face shader already carries the top-left
            // sheen and rimPaint adds the inner white rim.
            canvas.drawCircle(cx, cy, r, facePaint);
            canvas.drawCircle(cx, cy, r - density * 0.5f, rimPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            shadowPaint.setAlpha(alpha);
            glowPaint.setAlpha(alpha);
            facePaint.setAlpha(alpha);
            rimPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
            shadowPaint.setColorFilter(cf);
            glowPaint.setColorFilter(cf);
            facePaint.setColorFilter(cf);
            rimPaint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * 青简「雕球」候选背景（v4.0.7）。
     *
     * 借鉴 PC 青简 WeaselPanelQingjian.cpp / BitmapRenderer.cpp 的球体渲染：
     *   - 外层柔和投影（向下偏移，两层不同透明度模拟模糊）
     *   - 竖向渐变球脸（顶部高光 -> 底部压暗），accent!=0 时按色带着色成淡彩球
     *   - 底部厚度（暗边）模拟立体下沿
     *   - 1px 白色描边
     * 与 RoundCap 同理：所有 Paint 只在构造时建一次，渐变只在高度变化时重建，
     * 避免每帧重分配（Find N6 的 IME 热路径对分配很敏感）。
     */
    private static final class SphereChip extends Drawable {
        /** 预渲染灰度球纹理分辨率（v4.0.28: 自适应 96 / 48）。 */
        private static volatile int sBallN = 96;
        /** 所有 SphereChip 共享的灰度球纹理（生成一次）。 */
        private static Bitmap sBallTexture;

        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint facePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint specPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private final boolean flat;
        private final int FIX_SHADOW = 170, FIX_SPEC = 58, FIX_RIM = 92;
        private int baseAlpha = 255;

        // v4.0.23: 同一 (宽,高) 的 BitmapShader 全局共享。shader 设好
        // local matrix 后就是不可变的，多个 Paint 可以安全共用；原来每个
        // 球实例各建一份 BitmapShader + Matrix，候选词长一变就重建。
        // 有界 48 条：候选/键盘的尺寸种类很少，超了整表清空（同青简的
        // QingjianMeasureCache 硬上限策略，防长期累积）。
        private static final HashMap<Integer, BitmapShader> sShaders =
                new HashMap<Integer, BitmapShader>();
        // v4.0.30: 阴影与径向高光各自按 (w,h) 共享 shader，同样有界。
        private static final HashMap<Integer, BitmapShader> sShadowShaders =
                new HashMap<Integer, BitmapShader>();
        private static final HashMap<Integer, Shader> sSpecShaders =
                new HashMap<Integer, Shader>();
        private static final int SHADER_MAX = 48;
        private static Bitmap sShadowTexture;

        private static synchronized void clearShaders() {
            sShaders.clear();
            sShadowShaders.clear();
            sSpecShaders.clear();
        }

        private static synchronized void setTextureSize(int n) {
            if (sBallN == n) return;
            sBallN = n;
            sBallTexture = null;
            sShadowTexture = null;
            clearShaders();
        }

        private static synchronized BitmapShader shaderFor(int w, int h) {
            int key = (w << 16) | (h & 0xFFFF);
            BitmapShader s = sShaders.get(key);
            if (s != null) return s;
            s = new BitmapShader(ballTexture(),
                    Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            m.setScale(w / (float) sBallN, h / (float) sBallN);
            s.setLocalMatrix(m);
            if (sShaders.size() >= SHADER_MAX) sShaders.clear();
            sShaders.put(key, s);
            return s;
        }

        /**
         * v4.0.30: 逐像素灰度球纹理，参数逐条对齐桌面 tsf/sphere.rs:285-351：
         *   Lambert gain 0.40+0.78×lam（2026-11-26「3d 感不强」的修法，背光面更暗）
         *   镜面高光点收小到 0.05（不再是白点）
         *   内缘亮环 1.6px、t≈0.27 冷钢弧、菲涅尔 0.12 —— 「光刻玻璃」质感
         * draw 时用 LightingColorFilter 染成目标色；整张图只在首次/降档时生成。
         */
        private static synchronized Bitmap ballTexture() {
            if (sBallTexture != null) return sBallTexture;
            final int n = sBallN;
            // v4.1.22: per-pixel Lambert / rim / arc / Fresnel maths lives in
            // rust_core/src/renderutil.rs; null (failed call) degrades to a
            // transparent n*n texture so the chip still draws.
            int[] px = NativeCore.ballTexture(n);
            if (px == null || px.length != n * n) {
                sBallTexture = Bitmap.createBitmap(new int[n * n], n, n,
                        Bitmap.Config.ARGB_8888);
            } else {
                sBallTexture = Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888);
            }
            return sBallTexture;
        }

        /**
         * v4.0.30: 三趟盒式模糊的软投影贴图（≈高斯，桌面 sphere.rs:467-553）。
         * 只生成一次；pad = blur_r*2+2 保证模糊核不吃到贴图边界变成方框。
         * 绘制时按 (w,h) 拉伸并向下偏移 3px。
         */
        private static synchronized Bitmap shadowTexture() {
            if (sShadowTexture != null) return sShadowTexture;
            final int n = sBallN;
            final int blurR = 4;
            final int pad = blurR * 2 + 2;
            final int W = n + pad * 2;
            // v4.1.22: disc mask + three box-blur passes + alpha maths live in
            // rust_core/src/renderutil.rs; null degrades to a transparent
            // W*W shadow texture.
            int[] px = NativeCore.shadowTexture(n);
            if (px == null || px.length != W * W) {
                sShadowTexture = Bitmap.createBitmap(new int[W * W], W, W,
                        Bitmap.Config.ARGB_8888);
            } else {
                sShadowTexture = Bitmap.createBitmap(px, W, W, Bitmap.Config.ARGB_8888);
            }
            return sShadowTexture;
        }

        private static synchronized BitmapShader shadowFor(int w, int h) {
            int key = (w << 16) | (h & 0xFFFF);
            BitmapShader s = sShadowShaders.get(key);
            if (s != null) return s;
            Bitmap tex = shadowTexture();
            s = new BitmapShader(tex, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            m.setScale(w / (float) tex.getWidth(), h / (float) tex.getHeight());
            s.setLocalMatrix(m);
            if (sShadowShaders.size() >= SHADER_MAX) sShadowShaders.clear();
            sShadowShaders.put(key, s);
            return s;
        }

        /**
         * 桌面 weasel_gpu.cpp:800-827 的径向高光：中心偏左上
         * (cx-0.34rx, cy-0.42ry)，椭圆半径 0.23rx×0.15ry，
         * 三段 alpha 0.62→0.26→0。这里按 (w,h) 缓存，只叠一层柔和反光。
         */
        private static synchronized Shader specFor(int w, int h) {
            int key = (w << 16) | (h & 0xFFFF);
            Shader s = sSpecShaders.get(key);
            if (s != null) return s;
            float cx = w * 0.5f - w * 0.34f * 0.5f;   // 偏左
            float cy = h * 0.5f - h * 0.42f * 0.5f;   // 偏上
            float rx = Math.max(2f, w * 0.23f);
            float ry = Math.max(2f, h * 0.15f);
            // RadialGradient 画在单位圆上，再用 localMatrix 拉成椭圆并平移
            RadialGradient g = new RadialGradient(0f, 0f, 1f,
                    new int[]{0x9EFFFFFF, 0x42FFFFFF, 0x00FFFFFF},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            m.setScale(rx, ry);
            m.postTranslate(cx, cy);
            g.setLocalMatrix(m);
            if (sSpecShaders.size() >= SHADER_MAX) sSpecShaders.clear();
            sSpecShaders.put(key, g);
            return g;
        }

        SphereChip(boolean highlighted, int level, int accent, float density) {
            this.density = density;
            this.flat = level <= FLAT;
            // v4.0.33: 用户反馈纯黑球「太死」——改深空灰（带一点蓝），
            // 明显不是黑色，又能衬住彩色候选字；选中项再亮一档。
            int target = highlighted ? 0xFF5A6678 : 0xFF3B4452;
            // 用 LightingColorFilter 把灰度球染成目标色（mul=目标色 RGB、alpha 255）。
            facePaint.setColorFilter(new LightingColorFilter(target, 0x00000000));
            // 径向高光改冷蓝灰叠层，不再是白色小圆圈。
            specPaint.setColor(0xFFD4E4F7);
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(Math.max(1f, density));
            rimPaint.setColor(0xFF7C8CA3);
            applyAlpha();
        }

        private void applyAlpha() {
            shadowPaint.setAlpha(FIX_SHADOW * baseAlpha / 255);
            specPaint.setAlpha(FIX_SPEC * baseAlpha / 255);
            rimPaint.setAlpha(FIX_RIM * baseAlpha / 255);
            facePaint.setAlpha(baseAlpha);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width(), h = b.height();
            float left = b.left, top = b.top, right = b.right, bottom = b.bottom;
            // 胶囊形圆角 = 半高：短文字接近正圆、长文字两端半圆。
            float cr = h * 0.5f;

            if (!flat) {
                // v4.0.30: 三趟盒式模糊软投影（≈高斯），向下偏移 3px。
                // 贴图自带 pad，模糊不会在边界被截断成方框。
                float off = Math.min(density * 3f, h * 0.18f);
                shadowPaint.setShader(shadowFor((int) w, (int) h));
                canvas.drawRoundRect(left - w * 0.06f, top - h * 0.18f + off,
                        right + w * 0.06f, bottom + h * 0.18f + off,
                        cr + h * 0.18f, cr + h * 0.18f, shadowPaint);
            }

            // 主体：预渲染灰度球纹理（Lambert 加强 + 内缘环 + 冷钢弧 + 菲涅尔）染色填充
            facePaint.setShader(shaderFor((int) w, (int) h));
            canvas.drawRoundRect(left, top, right, bottom, cr, cr, facePaint);

            // v4.0.30: 径向高光——桌面 weasel_gpu.cpp 的椭圆反光，中心偏左上，
            // 白 alpha 0.62→0.26→0 三段渐变。用圆形贴图 + localMatrix 拉椭圆，
            // 不额外分配；强度由 FIX_SPEC 控制，避免变成「白色小圆圈」。
            specPaint.setShader(specFor((int) w, (int) h));
            canvas.drawRoundRect(left, top, right, bottom, cr, cr, specPaint);

            // 1px 白描边
            canvas.drawRoundRect(left + density * 0.5f, top + density * 0.5f,
                    right - density * 0.5f, bottom - density * 0.5f,
                    cr - density * 0.5f, cr - density * 0.5f, rimPaint);
        }

        @Override
        public void setAlpha(int alpha) { baseAlpha = alpha; applyAlpha(); }

        @Override
        public void setColorFilter(ColorFilter cf) {
            rimPaint.setColorFilter(cf);
            shadowPaint.setColorFilter(cf);
            // facePaint 已用 LightingColorFilter 染色，specPaint 是白色叠层，
            // 两者都不叠加外部 ColorFilter。
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
