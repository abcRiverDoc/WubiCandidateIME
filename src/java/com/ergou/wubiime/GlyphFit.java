package com.ergou.wubiime;

/**
 * v4.0.129: glyph-box fitting helper for single-glyph key caps.
 *
 * The keyboard used to size a key by its em box, but sans-serif-medium has a
 * real ink box (FontMetrics.ascent .. descent) of roughly 1.25em. When the em
 * size approached the row height the TextView clipped the lower part of
 * digits/operators ("1" .. "0", + - × ÷ % =) into fragments, and low-ink
 * glyphs such as "." and "," disappeared entirely.
 *
 * Two pure helpers, kept free of Android APIs so the build gate can compile
 * and run them with the bundled JDK:
 *   - {@link #fittedTextSize(float, float, int, int)} shrinks the requested
 *     text size until the real font box fits inside the available cap height.
 *   - {@link #centredBaseline(float, float, float)} returns a baseline that
 *     centres the font box inside the cap, so the gradient shader and the
 *     drawn glyph share one vertical anchor.
 */
public final class GlyphFit {

    private GlyphFit() {
    }

    /**
     * Return a text size whose font box (ascent..descent) fits in availDp.
     *
     * @param ascent   negative FontMetrics.ascent at the requested size
     * @param descent  positive FontMetrics.descent at the requested size
     * @param availDp  usable cap height in dp (view height minus padding)
     * @param wantedSp the requested em size in sp
     * @return a size in the same unit as wantedSp, never above wantedSp
     */
    public static float fittedTextSize(float ascent, float descent,
                                       int availDp, float wantedSp) {
        // v4.1.19: Rust module rust_core/src/glyphfit.rs is the only
        // implementation; native failure keeps the requested size.
        float r = NativeCore.glyphFitSize(ascent, descent, availDp, wantedSp);
        return Float.isNaN(r) ? wantedSp : r;
    }

    /**
     * Baseline that vertically centres the font box around a given centre Y.
     * Android FontMetrics ascent is negative, descent positive; the box centre
     * relative to the baseline is (ascent + descent) / 2.
     */
    public static float centredBaseline(float centreY, float ascent, float descent) {
        // v4.1.19: Rust module rust_core/src/glyphfit.rs is the only
        // implementation; native failure keeps the box centred on centreY.
        float r = NativeCore.glyphFitBaseline(centreY, ascent, descent);
        return Float.isNaN(r) ? centreY : r;
    }
}
