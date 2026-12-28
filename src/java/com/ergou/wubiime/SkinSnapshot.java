package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

/**
 * P0-2 (v6.6.896): immutable, pre-parsed skin / typography snapshot.
 *
 * Borrowed from rime.toy's "schema/app styles are pre-parsed into an immutable
 * table, so switching styles costs zero I/O and the input hot path never
 * touches a settings store": all SharedPreferences reads used by KeySkin and
 * CandidateStyle are consolidated here and executed ONLY when:
 *   - the IME service is created, or
 *   - a relevant preference changes (OnSharedPreferenceChangeListener).
 *
 * Every field is final; `get()` is a single volatile read with no locks, no
 * SharedPreferences lookup and no string hashing on a keystroke. The public
 * KeySkin / CandidateStyle method signatures are preserved so existing callers
 * and gates keep working unchanged.
 */
public final class SkinSnapshot {

    public final boolean gradientLetters;
    public final int gradientTheme;
    public final int brightness;
    public final boolean sphere;
    public final boolean skinEnabled;
    public final int skinLevel;
    public final boolean skeuo;

    public final int candTextSize;
    public final int candColor;
    public final boolean candGradient;
    public final int candFont;
    public final int candGroupSize;
    public final int candColumns;
    public final int candRows;

    private SkinSnapshot(boolean gradientLetters, int gradientTheme, int brightness,
                         boolean sphere, boolean skinEnabled, int skinLevel,
                         boolean skeuo, int candTextSize, int candColor,
                         boolean candGradient, int candFont, int candGroupSize,
                         int candColumns, int candRows) {
        this.gradientLetters = gradientLetters;
        this.gradientTheme = gradientTheme;
        this.brightness = brightness;
        this.sphere = sphere;
        this.skinEnabled = skinEnabled;
        this.skinLevel = skinLevel;
        this.skeuo = skeuo;
        this.candTextSize = candTextSize;
        this.candColor = candColor;
        this.candGradient = candGradient;
        this.candFont = candFont;
        this.candGroupSize = candGroupSize;
        this.candColumns = candColumns;
        this.candRows = candRows;
    }

    private static SkinSnapshot defaults() {
        return new SkinSnapshot(
                true, 1, 1,
                true, true, KeySkin.STANDARD, true,
                26, 0xFF17212E, true, CandidateStyle.FONT_DEFAULT,
                20, 3, 6);
    }

    /** Single volatile read — safe and allocation-free on the keystroke path. */
    public static SkinSnapshot get() {
        return sCurrent;
    }

    private static volatile SkinSnapshot sCurrent = defaults();

    /** Re-parse preferences once. Only replaces the snapshot when a value
     *  actually changed, and bumps the candidate style generation so
     *  FlexCandidateView invalidates its cached paints in the same frame. */
    public static SkinSnapshot refresh(Context ctx) {
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(ctx);
        int theme = sp.getInt(SettingsActivity.KEY_GRADIENT_THEME, 1);
        if (theme < 0 || theme >= KeySkin.GRADIENT_NAMES.length) theme = 0;
        int bright = sp.getInt(SettingsActivity.KEY_GRADIENT_BRIGHTNESS, 1);
        if (bright < 0 || bright >= KeySkin.GRADIENT_BRIGHTNESS_NAMES.length) bright = 1;
        int level = sp.getInt(SettingsActivity.KEY_SKIN_LEVEL, KeySkin.STANDARD);
        if (level < KeySkin.FLAT) level = KeySkin.FLAT;
        if (level > KeySkin.STRONG) level = KeySkin.STRONG;

        SkinSnapshot next = new SkinSnapshot(
                sp.getBoolean(SettingsActivity.KEY_GRADIENT_LETTERS, true),
                theme,
                bright,
                sp.getBoolean(SettingsActivity.KEY_CAND_SPHERE, true),
                sp.getBoolean(SettingsActivity.KEY_SKIN_ENABLED, true),
                level,
                sp.getBoolean(SettingsActivity.KEY_SKEUO_SKIN, true),
                sp.getInt(SettingsActivity.KEY_CAND_TEXT_SIZE, 28),
                sp.getInt(SettingsActivity.KEY_CAND_COLOR, 0xFF17212E),
                sp.getBoolean(SettingsActivity.KEY_CAND_GRADIENT, true),
                sp.getInt(SettingsActivity.KEY_CAND_FONT, CandidateStyle.FONT_DEFAULT),
                sp.getInt(SettingsActivity.KEY_CAND_GROUP_SIZE, 20),
                sp.getInt(SettingsActivity.KEY_CAND_COLUMNS, 3),
                sp.getInt(SettingsActivity.KEY_CAND_ROWS, 6));
        if (!sameAs(sCurrent, next)) {
            sCurrent = next;
            CandidateStyle.bumpGen();
        }
        return sCurrent;
    }

    /** v6.6.912: field-by-field snapshot equality lives in Rust
     *  (`uiutil::skin_snapshot_same`); the 14 fields are packed into an
     *  int[] in declaration order. Native failure falls back to the same
     *  compare so a changed snapshot still bumps the generation. */
    private static boolean sameAs(SkinSnapshot a, SkinSnapshot b) {
        int[] pa = pack(a);
        int[] pb = pack(b);
        if (NativeCore.skinSnapshotSame(pa, pb)) return true;
        for (int i = 0; i < pa.length; i++) {
            if (pa[i] != pb[i]) return false;
        }
        return true;
    }

    private static int[] pack(SkinSnapshot s) {
        return new int[] {
                s.gradientLetters ? 1 : 0, s.gradientTheme, s.brightness,
                s.sphere ? 1 : 0, s.skinEnabled ? 1 : 0, s.skinLevel,
                s.skeuo ? 1 : 0, s.candTextSize, s.candColor,
                s.candGradient ? 1 : 0, s.candFont, s.candGroupSize,
                s.candColumns, s.candRows
        };
    }
}
