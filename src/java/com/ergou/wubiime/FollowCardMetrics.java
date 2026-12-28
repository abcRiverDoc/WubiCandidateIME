package com.ergou.wubiime;

/**
 * P1-4 (v6.6.897): frame-stable metrics cache for the floating candidate card.
 *
 * Borrowed from rime.toy's `DrawCommand` + `TextMetrics<L>`: a layout signature
 * (content + width + font generation + row/column budget) gates remeasure and
 * requestLayout, so repeated refreshes with the same visual shape do zero
 * layout work and no reposition churn.
 *
 * Two independent immutable volatile slots (measure and budget) so a budget
 * change always forces one fresh measure without either cache invalidating
 * the other. Allocation happens once per real geometry change, never per key.
 */
public final class FollowCardMetrics {

    public final long sig;
    public final int widthCapPx;
    public final int heightCapPx;
    public final int measuredHeightPx;
    public final int chipsMaxH;

    private FollowCardMetrics(long sig, int widthCapPx, int heightCapPx,
                              int measuredHeightPx, int chipsMaxH) {
        this.sig = sig;
        this.widthCapPx = widthCapPx;
        this.heightCapPx = heightCapPx;
        this.measuredHeightPx = measuredHeightPx;
        this.chipsMaxH = chipsMaxH;
    }

    private static volatile FollowCardMetrics sMeasure;
    private static volatile FollowCardMetrics sBudget;

    public static FollowCardMetrics lastMeasure() { return sMeasure; }
    public static FollowCardMetrics lastBudget() { return sBudget; }

    /** Deterministic 64-bit signature of every input that affects card layout. */
    public static long signature(long contentSig, int widthCapPx, int heightCapPx,
                                 int styleGen, int chipsMaxH) {
        // v6.6.899: signature arithmetic lives in rust_core/src/textutil.rs.
        return NativeCore.followCardSignature(contentSig, widthCapPx, heightCapPx,
                styleGen, chipsMaxH);
    }

    private static boolean matches(FollowCardMetrics m, long sig, int widthCapPx,
                                   int heightCapPx, int chipsMaxH) {
        // v6.6.912: the equality test lives in Rust (`textutil::follow_card_matches`);
        // native failure falls back to the same field compare so a cache miss
        // just re-measures once (never wrong layout).
        if (m == null) return false;
        if (NativeCore.followCardMatches(m.sig, m.widthCapPx, m.heightCapPx, m.chipsMaxH,
                sig, widthCapPx, heightCapPx, chipsMaxH)) {
            return true;
        }
        return m.sig == sig && m.widthCapPx == widthCapPx
                && m.heightCapPx == heightCapPx && m.chipsMaxH == chipsMaxH;
    }

    public static boolean sameMeasure(long sig, int widthCapPx, int heightCapPx,
                                      int chipsMaxH) {
        return matches(sMeasure, sig, widthCapPx, heightCapPx, chipsMaxH);
    }

    public static FollowCardMetrics rememberMeasure(long sig, int widthCapPx,
                                                    int heightCapPx, int measuredHeightPx,
                                                    int chipsMaxH) {
        FollowCardMetrics m = new FollowCardMetrics(sig, widthCapPx, heightCapPx,
                measuredHeightPx, chipsMaxH);
        sMeasure = m;
        return m;
    }

    public static boolean sameLayout(long sig, int widthCapPx, int heightCapPx,
                                     int chipsMaxH) {
        return matches(sBudget, sig, widthCapPx, heightCapPx, chipsMaxH);
    }

    public static FollowCardMetrics rememberLayout(long sig, int widthCapPx,
                                                   int heightCapPx, int chipsMaxH) {
        FollowCardMetrics m = new FollowCardMetrics(sig, widthCapPx, heightCapPx,
                0, chipsMaxH);
        sBudget = m;
        return m;
    }

    /** Invalidate on fold / display / style changes. */
    public static void invalidate() {
        sMeasure = null;
        sBudget = null;
    }
}
