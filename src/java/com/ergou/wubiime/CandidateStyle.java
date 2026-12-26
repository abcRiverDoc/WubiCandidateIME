package com.ergou.wubiime;

import android.content.Context;
import android.graphics.Typeface;

import java.io.File;

/** User-selectable candidate typography. All values are plain settings. */
public final class CandidateStyle {

    public static final int FONT_DEFAULT = 0;
    public static final int FONT_SANS = 1;
    public static final int FONT_SERIF = 2;
    public static final int FONT_MONO = 3;
    public static final int FONT_CUSTOM = 4;

    public static final String CUSTOM_FONT_FILE = "candidate_font.ttf";

    private CandidateStyle() {}

    /**
     * v4.0.49: 样式代际号。字体/字号/颜色/列数这些偏好一变就 +1，
     * FlexCandidateView 只在代际变化时重新读偏好，否则每次按键渲染
     * 都要做 10 次左右的 SharedPreferences 查表。
     */
    public static volatile int sGen = 1;

    public static void bumpGen() {
        sGen++;
    }

    // P0-2: every preference below is read from the immutable SkinSnapshot,
    // refreshed only on preference change — zero SharedPreferences on keystrokes.

    /**
     * v4.0.16: 折叠屏字号缩放系数。外屏（合上，窄屏）自动缩小，内屏（展开，
     * 宽屏）保持 1.0。借鉴 PC 青简 font_point / label_font_point /
     * comment_font_point 三套字号分离 + 按 DPI 自适应的思路——手机端用
     * 屏幕宽度判断折叠形态，避免外屏候选球太大把编码显示挤出 / 挡住。
     */
    public static float displayScale(Context c) {
        // v4.0.112: use LIVE metrics first — getResources() can still report
        // the unfolded screen right after a fold. v4.0.115 raises the cover
        // scale from 0.72 to 0.76 and the default from 24sp to 26sp:
        // 26 * 0.76 = 19.8sp, still below the old 0.85 * 24 = 20.4sp that
        // clipped 「中」, but visibly larger than the current 17.3sp.
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int wDp = dm.density > 0
                ? Math.round(dm.widthPixels / dm.density) : 0;
        int swDp = c.getResources().getConfiguration().screenWidthDp;
        // v6.6.667 (P2): fold-scale decision lives in rust_core/src/candstyle.rs.
        return NativeCore.candidateDisplayScale(wDp, swDp);
    }

    /** Candidate text size in sp (fold-adaptive). */
    public static float textSize(Context c) {
        int v = SkinSnapshot.get().candTextSize;
        return NativeCore.candidateTextSize(v, displayScale(c));
    }

    /** v4.0.72: keep the settings-page readout in sync with textSize()'s
     *  real default (26 since v4.0.115).  With 18 here an untouched install
     *  rendered the candidate text at the default but the settings page lied. */
    public static int textSizeRaw(Context c) {
        return SkinSnapshot.get().candTextSize;
    }

    /** ARGB candidate text colour. */
    public static int color(Context c) {
        return SkinSnapshot.get().candColor;
    }

    /** v4.0.6: candidates share the keyboard hue ramp when BOTH
     *  switches are on. Turning off either restores the plain colour. */
    public static boolean gradientEnabled(Context c) {
        return KeySkin.gradientEnabled(c) && SkinSnapshot.get().candGradient;
    }

    public static int fontIndex(Context c) {
        return NativeCore.candidateFontIndex(SkinSnapshot.get().candFont);
    }

    /** Number of candidates shown per elastic-box group. */
    public static int groupSize(Context c) {
        return NativeCore.candidateGroupSize(SkinSnapshot.get().candGroupSize);
    }

    /** v3.9.1: hard cap on chips per row (3 by default, 1..6). */
    public static int columns(Context c) {
        return NativeCore.candidateColumns(SkinSnapshot.get().candColumns);
    }

    /** v3.9.1: max chip rows per page; more candidates use 下一组. */
    public static int rows(Context c) {
        return NativeCore.candidateRows(SkinSnapshot.get().candRows);
    }

    // v4.0.23: 自定义字体原来每次 render() 都 new File + isFile() +
    // Typeface.createFromFile()，等于每击键做一次文件系统查询加一次字体解析。
    // 改成按 (长度, 修改时间) 缓存的单例：文件不换就直接返回。
    private static Typeface sCustom;
    private static long sCustomStamp = Long.MIN_VALUE;

    public static Typeface typeface(Context c) {
        switch (fontIndex(c)) {
            case FONT_SANS:  return Typeface.SANS_SERIF;
            case FONT_SERIF: return Typeface.SERIF;
            case FONT_MONO:  return Typeface.MONOSPACE;
            case FONT_CUSTOM: return customTypeface(c);
            default:
                return Typeface.DEFAULT;
        }
    }

    private static Typeface customTypeface(Context c) {
        File f = new File(c.getFilesDir(), CUSTOM_FONT_FILE);
        if (!f.isFile()) {
            sCustom = null;
            sCustomStamp = Long.MIN_VALUE;
            return Typeface.DEFAULT;
        }
        long stamp = NativeCore.candidateCustomStamp(f.lastModified(), f.length());
        if (sCustom != null && stamp == sCustomStamp) return sCustom;
        try {
            Typeface t = Typeface.createFromFile(f);
            if (t != null) {
                sCustom = t;
                sCustomStamp = stamp;
                return t;
            }
        } catch (Exception ignored) {}
        return Typeface.DEFAULT;
    }

    public static String fontName(Context c) {
        switch (fontIndex(c)) {
            case FONT_SANS:  return "无衬线";
            case FONT_SERIF: return "衬线";
            case FONT_MONO:  return "等宽";
            case FONT_CUSTOM: return "自定义字体";
            default:         return "系统默认";
        }
    }
}
