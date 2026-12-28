package com.ergou.wubiime;

/**
 * Tiny expression evaluator behind the number page's "=" key.
 *
 * v4.0.128: scans the trailing numeric expression before the caret, then
 * evaluates it with normal operator precedence (+ - low, × ÷ % high).
 * Scientific tokens are routed to SciEngine.
 *
 * v4.0.141: evaluation lives in rust_core/src/calc.rs (fixed-point) and
 * rust_core/src/sci.rs (scientific). v6.6.907 (全盘 Rust 化): the Java
 * BigDecimal/scanner fallback is gone — Rust is the only implementation.
 * A null native result means the caller lets "=" commit as an ordinary
 * character (native unavailable or expression invalid).
 */
public final class CalcEngine {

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
        // v6.6.907: the whole tail scan + scientific routing lives in Rust
        // (calc::evaluate_tail_deg); no Java fallback remains.
        String[] out = NativeCore.calcEvalTailDeg(before, deg);
        if (out == null || out.length < 2) return null;
        return new Result(out[0], out[1]);
    }

    /** Evaluate a full expression string; null on any parse/arithmetic error. */
    public static String evaluate(String expr) {
        return evaluate(expr, false);
    }

    /** v4.0.668: angle-mode-aware full evaluation with scientific routing. */
    public static String evaluate(String expr, boolean deg) {
        if (expr == null || expr.length() == 0) return null;
        if (NativeCore.sciNeeds(expr)) {
            return NativeCore.sciEval(expr, deg);
        }
        return NativeCore.calcEval(expr);
    }
}
