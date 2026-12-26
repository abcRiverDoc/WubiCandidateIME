package com.ergou.wubiime;

import java.util.ArrayList;
import java.util.List;

/**
 * v4.0.123: digit-string -> Chinese amount candidates.
 *
 * v4.0.141: the mapping and candidate order live in rust_core/src/amount.rs.
 * v4.1.19 (全盘 Rust 化): the Java tables/fallback were removed; native
 * failure degrades to null / empty list.
 */
public final class AmountCandidates {

    private AmountCandidates() {}

    /** Null / empty / non-digit / more than 12 significant digits -> null. */
    public static String toChinese(String digits, boolean upper) {
        if (digits == null || digits.length() == 0) return null;
        return NativeCore.amountChinese(digits, upper);
    }

    /** Candidate order: upper / upper+元整 / lower / original. */
    public static List<String> candidates(String digits) {
        List<String> out = new ArrayList<String>();
        if (digits == null || digits.length() == 0) return out;
        String[] rust = NativeCore.amountCandidates(digits);
        if (rust != null) {
            for (String s : rust) out.add(s);
        }
        return out;
    }
}
