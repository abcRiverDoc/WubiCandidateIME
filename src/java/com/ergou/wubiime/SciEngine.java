package com.ergou.wubiime;

/**
 * v4.0.668 — scientific calculator page helpers.
 *
 * Evaluation lives in rust_core/src/sci.rs (NativeCore.sciEval); the plain
 * four-function path stays in CalcEngine (fixed-point, exact decimals).
 * v4.1.19: the Java parser fallback was removed.
 *
 * Grammar: + - × ÷ % ^ ! ( ) sin cos tan √ sqrt ln log abs π pi e, unary sign.
 * DEG/RAD is passed per call. Strict whitelist + domain guards; any doubt
 * returns null and the caller commits a literal "=".
 */
public final class SciEngine {

    private static final int MAX_EXPR = 96;

    private SciEngine() {
    }

    /** True when the expression contains a token only the scientific engine handles. */
    static boolean needsSci(String expr) {
        if (expr == null) return false;
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == '^' || c == '!' || c == '(' || c == ')' || c == '√' || c == 'π'
                    || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                return true;
            }
        }
        return false;
    }

    /** Characters that may belong to a scientific expression (tail scanning). */
    static boolean isSciExprChar(char c) {
        return (c >= '0' && c <= '9') || c == '.' || c == '+' || c == '-'
                || c == '×' || c == '÷' || c == '%' || c == '*' || c == '/' || c == '^'
                || c == '!' || c == '(' || c == ')' || c == '√' || c == 'π'
                || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /**
     * Evaluate the scientific expression (rust_core/src/sci.rs).
     * v4.1.19: the Java parser fallback was removed; null = not evaluable.
     */
    public static String evaluate(String expr, boolean deg) {
        if (expr == null || expr.length() == 0 || expr.length() > MAX_EXPR) return null;
        return NativeCore.sciEval(expr, deg);
    }
}
