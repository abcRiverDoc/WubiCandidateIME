package com.ergou.wubiime;

import android.content.Context;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.style.TypefaceSpan;

/**
 * v4.0.91: renderer for the Wubi98 radical glyphs stored in split.db.
 *
 * <p>The {@code glyph.roots} column does NOT contain Chinese characters. It
 * holds Private Use Area code points U+F0000..U+F016F (363 distinct values in
 * the shipped database), which only the 98WB-0 font can draw. Without it every
 * radical renders as a tofu box, e.g. "土 ff (⊠⊠⊠⊠)".
 *
 * <p>98WB-0.otf is only 88 KB and contains 369 PUA radicals + 264 ASCII
 * letters, but almost no CJK ideographs (9). Applying it to the whole TextView
 * would make the surrounding Chinese disappear. So we apply it ONLY to runs of
 * PUA code points and leave the rest on the system font.
 *
 * <p>Font coverage verified offline with fontTools: the font's cmap format 12
 * subtable covers U+F0000..U+F0170, a strict superset of the 363 code points
 * actually used by split.db (see tools/check_root_font.py).
 */
public final class RootFont {

    private static final String ASSET = "fonts/98WB-0.otf";
    // v4.1.22: the U+F0000..=U+F0FFF radical range and its run scan live in
    // rust_core/src/renderutil.rs (`pua_spans`).

    private static Typeface sTypeface;
    private static boolean sLoaded;

    private RootFont() {}

    /** Loaded once per process; a missing asset must never crash the panel. */
    public static Typeface typeface(Context ctx) {
        if (sLoaded) return sTypeface;
        sLoaded = true;
        try {
            sTypeface = Typeface.createFromAsset(
                    ctx.getApplicationContext().getAssets(), ASSET);
        } catch (Throwable ignored) {
            sTypeface = null;
        }
        return sTypeface;
    }

    /**
     * Wrap every consecutive run of PUA radicals in a TypefaceSpan.
     * Supplementary-plane code points occupy two chars, so the scan walks by
     * code point rather than by char.
     */
    public static CharSequence render(Context ctx, CharSequence text) {
        if (text == null) return "";
        Typeface tf = typeface(ctx);
        if (tf == null) return text;
        String s = text.toString();
        SpannableString sp = new SpannableString(s);
        // v4.1.22: UTF-16 PUA run scan lives in rust_core/src/renderutil.rs;
        // null (failed call) leaves the text plain instead of crashing.
        int[] spans = NativeCore.puaSpans(s);
        if (spans != null) {
            for (int k = 0; k + 1 < spans.length; k += 2) {
                sp.setSpan(new TypefaceSpan(tf), spans[k], spans[k + 1],
                        SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return sp;
    }
}
