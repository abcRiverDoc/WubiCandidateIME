package com.ergou.wubiime;

/**
 * Tiny expression evaluator behind the number page's "=" key.
 *
 * v4.0.128: scans the trailing numeric expression before the caret, then
 * evaluates it with normal operator precedence (+ - low, × ÷ % high).
 * Scientific tokens are routed to SciEngine.
 *
 * v4.0.141: evaluation lives in rust_core/src/calc.rs (fixed-point) and
 * rust_core/src/sci.rs (scientific). v4.1.19 (全盘 Rust 化): the Java
 * BigDecimal parser fallback was removed; a null native result means the
 * caller lets "=" commit as an ordinary character.
 */
public final class CalcEngine {

    /** Max editor characters to inspect before the caret. */
    private static final int MAX_SCAN = 96;
    /** Max accepted expression length. */
    private static final int MAX_EXPR = 64;

    private CalcEngine() {
    }

    /** A successfully parsed tail expression plus its formatted value. */
    public static final class Result {
        public final String expr;   // exact text to delete
        public final String value;  // formatted result to commit

        private Result(String expr, String value) {
            this.expr = expr;
            this.value = value;
        }
    }

    /**
     * Scan the tail of {@code before} (the editor text before the caret) and
     * evaluate a trailing numeric expression. Returns null when there is
     * nothing we should calculate.
     */
    public static Result evaluateTail(String before) {
        return evaluateTail(before, false);
    }

    /**
     * v4.0.668: angle-mode-aware tail evaluation. `deg=true` means trig
     * functions interpret their arguments in degrees.
     */
    public static Result evaluateTail(String before, boolean deg) {
        if (before == null || before.length() == 0) return null;
        // v6.6.907: the whole tail scan + evaluate decision lives in Rust
        // (calc::evaluate_tail_deg); the Java body below stays as the
        // no-.so fallback, matching the evaluate() split.
        String[] nativeOut = NativeCore.calcEvalTailDeg(before, deg);
        if (nativeOut != null && nativeOut.length >= 2) {
            return new Result(nativeOut[0], nativeOut[1]);
        }
        int start = Math.max(0, before.length() - MAX_SCAN);
        int end = before.length();

        // v4.0.668: scan with the WIDER scientific charset so "sin(30)+2" is
        // captured whole.
        int i = end;
        while (i > start && (isExprChar(before.charAt(i - 1))
                || SciEngine.isSciExprChar(before.charAt(i - 1)))) i--;
        if (i == end) return null;                       // no expression chars at tail

        String expr = before.substring(i, end);
        if (expr.length() == 0) return null;
        char last = expr.charAt(expr.length() - 1);
        // Accept a digit or ')' or '!' as a valid expression terminator.
        if (!isDigit(last) && last != ')' && last != '!') return null;

        // Scientific token? Route to the f64 scientific engine (Rust).
        if (SciEngine.needsSci(expr)) {
            String value = SciEngine.evaluate(expr, deg);
            if (value == null) return null;
            return new Result(expr, value);
        }
        if (expr.length() > MAX_EXPR) return null;

        // Plain arithmetic path: require a binary operator.
        if (!hasBinaryOperator(expr)) return null;
        String value = evaluate(expr);
        if (value == null) return null;
        return new Result(expr, value);
    }

    /** Evaluate a full expression string; null on any parse/arithmetic error. */
    public static String evaluate(String expr) {
        return evaluate(expr, false);
    }

    /** v4.0.668: angle-mode-aware full evaluation with scientific routing. */
    public static String evaluate(String expr, boolean deg) {
        if (expr == null || expr.length() == 0) return null;
        if (SciEngine.needsSci(expr)) return SciEngine.evaluate(expr, deg);
        if (expr.length() > MAX_EXPR) return null;
        // v4.0.141: fixed-point evaluator in rust_core/src/calc.rs.
        return NativeCore.calcEval(expr);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** Characters that may belong to an expression. * and / are ASCII aliases. */
    private static boolean isExprChar(char c) {
        return isDigit(c) || c == '.' || c == '+' || c == '-'
                || c == '×' || c == '÷' || c == '%'
                || c == '*' || c == '/';
    }

    /** True when some operator sits between two operands (not a leading sign). */
    private static boolean hasBinaryOperator(String expr) {
        for (int k = 1; k < expr.length(); k++) {
            char c = expr.charAt(k);
            if ((c == '+' || c == '-' || c == '×' || c == '÷' || c == '%'
                    || c == '*' || c == '/')
                    && isDigit(expr.charAt(k - 1))) {
                return true;
            }
        }
        return false;
    }
}
