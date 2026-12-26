//! v4.0.668 — scientific expression evaluator for the scientific calculator page.
//!
//! The number page's `=` evaluator (`calc.rs`, fixed-point Dec) stays authoritative
//! for plain + - × ÷ % arithmetic so `0.1+0.2 == 0.3` exactly. This module handles
//! the richer scientific grammar that fixed-point cannot express:
//!   * parentheses, `^` power, `!` factorial
//!   * sin / cos / tan, sqrt (√), ln, log (base 10), abs
//!   * π / pi / e constants, unary minus
//!   * DEG / RAD angle mode passed in per call (no hidden global state)
//!
//! Design contract (mirrors the Java fallback `SciEngine.java` byte-for-byte
//! on the golden vectors):
//!   * STRICT whitelist: any character outside the accepted grammar => None.
//!   * Domain guards: sqrt/ln/log of bad domain, divide by zero, tan at
//!     singularities, NaN / Infinity results => None (caller commits literal "=").
//!   * `checked` arithmetic where possible; f64 results rounded to 10 decimals
//!     and stripped, integer results rendered without a decimal point.
//!   * Nothing here touches the dictionary, engine state or user data.

use core::f64::consts::{E, PI};

/// Maximum accepted expression length (mirrors CalcEngine.MAX_EXPR).
const MAX_EXPR: usize = 96;

/// Evaluate a scientific expression. `deg=true` means angles are in degrees;
/// `deg=false` means radians. None on any parse / domain / arithmetic error.
pub fn evaluate_sci(expr: &str, deg: bool) -> Option<String> {
    if expr.is_empty() || expr.len() > MAX_EXPR {
        return None;
    }
    let chars: Vec<char> = expr.chars().collect();
    let mut p = Parser { s: &chars, pos: 0, deg };
    let v = p.parse_expr()?;
    if p.pos != chars.len() {
        return None; // trailing junk
    }
    format_value(v)
}

/// Characters that may belong to a scientific expression. Used by the tail
/// scanner to know where the expression begins.
#[inline]
pub fn is_sci_expr_char(c: char) -> bool {
    c.is_ascii_digit()
        || matches!(c, '.' | '+' | '-' | '×' | '÷' | '%' | '*' | '/' | '^'
                      | '!' | '(' | ')' | '√')
        || c.is_ascii_lowercase()
        || c.is_ascii_uppercase()
        || c == 'π'
}

/// True when the expression contains a token the plain Dec evaluator cannot
/// handle, i.e. we must route it through the scientific engine.
pub fn needs_sci(chars: &[char]) -> bool {
    chars.iter().any(|&c| {
        matches!(c, '^' | '!' | '(' | ')' | '√' | 'π')
            || c.is_ascii_alphabetic()
    })
}

/// Render an f64 the way a pocket calculator would: round to 10 decimals to
/// kill binary-float dust (sin 90deg -> 1, not 0.9999999999), strip trailing
/// zeros, print integers without a decimal point. Reject non-finite values.
fn format_value(v: f64) -> Option<String> {
    if !v.is_finite() {
        return None;
    }
    let rounded = (v * 1e10).round() / 1e10;
    if rounded == 0.0 {
        return Some("0".to_string());
    }
    // Integer-valued result -> no decimal point.
    if rounded.fract() == 0.0 && rounded.abs() < 1e15 {
        return Some(format!("{}", rounded as i64));
    }
    let mut s = format!("{:.10}", rounded);
    while s.ends_with('0') {
        s.pop();
    }
    if s.ends_with('.') {
        s.pop();
    }
    Some(s)
}

struct Parser<'a> {
    s: &'a [char],
    pos: usize,
    deg: bool,
}

impl<'a> Parser<'a> {
    #[inline]
    fn peek(&self) -> Option<char> {
        self.s.get(self.pos).copied()
    }

    #[inline]
    fn eat(&mut self, c: char) -> bool {
        if self.peek() == Some(c) {
            self.pos += 1;
            true
        } else {
            false
        }
    }

    /// Match a literal word (function name / constant) at the cursor, without
    /// requiring a word boundary: "sin(" is the canonical form, but "sin x"
    /// also parses because parse_factor accepts a following expression.
    fn eat_word(&mut self, w: &str) -> bool {
        let wc: Vec<char> = w.chars().collect();
        if self.pos + wc.len() > self.s.len() {
            return false;
        }
        for (k, &ch) in wc.iter().enumerate() {
            if self.s[self.pos + k] != ch {
                return false;
            }
        }
        self.pos += wc.len();
        true
    }

    /// expr := term ((+|-) term)*
    fn parse_expr(&mut self) -> Option<f64> {
        let mut v = self.parse_term()?;
        loop {
            if self.eat('+') {
                v += self.parse_term()?;
            } else if self.eat('-') {
                v -= self.parse_term()?;
            } else {
                break;
            }
        }
        Some(v)
    }

    /// term := power ((×|÷|%|*|/) power)*
    fn parse_term(&mut self) -> Option<f64> {
        let mut v = self.parse_power()?;
        loop {
            let c = match self.peek() {
                Some(c) => c,
                None => break,
            };
            match c {
                '×' | '*' => {
                    self.pos += 1;
                    v *= self.parse_power()?;
                }
                '÷' | '/' => {
                    self.pos += 1;
                    let r = self.parse_power()?;
                    if r == 0.0 {
                        return None;
                    }
                    v /= r;
                }
                '%' => {
                    self.pos += 1;
                    let r = self.parse_power()?;
                    if r == 0.0 {
                        return None;
                    }
                    v = modulo(v, r);
                }
                _ => break,
            }
        }
        Some(v)
    }

    /// power := [+|-] postfix (^ power)?   (right-associative)
    /// Unary sign binds LOOSER than ^ (math convention: -2^2 == -4), so the
    /// sign is consumed here, outside the exponent chain, not in factor.
    fn parse_power(&mut self) -> Option<f64> {
        let neg = if self.eat('-') {
            true
        } else {
            self.eat('+');
            false
        };
        let base = self.parse_postfix()?;
        let v = if self.eat('^') {
            let exp = self.parse_power()?;
            pow(base, exp)?
        } else {
            base
        };
        Some(if neg { -v } else { v })
    }

    /// postfix := factor (!)*
    fn parse_postfix(&mut self) -> Option<f64> {
        let mut v = self.parse_factor()?;
        while self.eat('!') {
            v = factorial(v)?;
        }
        Some(v)
    }

    /// factor := primary  (unary sign is handled one level up in power)
    fn parse_factor(&mut self) -> Option<f64> {
        self.parse_primary()
    }

    /// primary := number | constant | function '(' expr ')' | '(' expr ')'
    fn parse_primary(&mut self) -> Option<f64> {
        // Parenthesized expression.
        if self.eat('(') {
            let v = self.parse_expr()?;
            if !self.eat(')') {
                return None;
            }
            return Some(v);
        }
        // Constants (longest first so "pi" is not read as "p" + ...).
        if self.eat_word("pi") || self.eat('π') {
            return Some(PI);
        }
        if self.eat_word("e") {
            return Some(E);
        }
        // Functions: try longest names first.
        for name in ["sqrt", "sin", "cos", "tan", "abs", "ln", "log"] {
            if self.eat_word(name) {
                // Accept both sqrt(x) and sqrt x; the reference layout always
                // commits "func(" so parentheses are the normal path.
                self.eat('(');
                let arg = self.parse_expr()?;
                self.eat(')');
                return apply_func(name, arg, self.deg);
            }
        }
        // √ is the glyph form of sqrt and is followed by its operand.
        if self.eat('√') {
            self.eat('(');
            let arg = self.parse_expr()?;
            self.eat(')');
            if arg < 0.0 {
                return None;
            }
            return Some(arg.sqrt());
        }
        self.parse_number()
    }

    fn parse_number(&mut self) -> Option<f64> {
        let begin = self.pos;
        let mut seen_digit = false;
        let mut seen_dot = false;
        while let Some(c) = self.peek() {
            if c.is_ascii_digit() {
                seen_digit = true;
                self.pos += 1;
            } else if c == '.' && !seen_dot {
                seen_dot = true;
                self.pos += 1;
            } else {
                break;
            }
        }
        if !seen_digit {
            return None;
        }
        let token: String = self.s[begin..self.pos].iter().collect();
        token.parse::<f64>().ok()
    }
}

/// Remainder with calculator semantics (truncate toward zero, like Java's %).
#[inline]
fn modulo(a: f64, b: f64) -> f64 {
    a - (a / b).trunc() * b
}

#[inline]
fn pow(base: f64, exp: f64) -> Option<f64> {
    // Reject real-domain failures such as (-1)^0.5.
    if base < 0.0 && exp.fract() != 0.0 {
        return None;
    }
    let v = base.powf(exp);
    if v.is_finite() { Some(v) } else { None }
}

#[inline]
fn factorial(v: f64) -> Option<f64> {
    // Only non-negative integers up to 170 (171! overflows f64).
    if v < 0.0 || v.fract() != 0.0 || v > 170.0 {
        return None;
    }
    let mut acc = 1.0f64;
    let n = v as u32;
    for k in 2..=n {
        acc *= k as f64;
        if !acc.is_finite() {
            return None;
        }
    }
    Some(acc)
}

#[inline]
fn to_rad(x: f64, deg: bool) -> f64 {
    if deg { x * PI / 180.0 } else { x }
}

#[inline]
fn from_rad(x: f64, deg: bool) -> f64 {
    if deg { x * 180.0 / PI } else { x }
}

fn apply_func(name: &str, arg: f64, deg: bool) -> Option<f64> {
    let v = match name {
        "sin" => to_rad(arg, deg).sin(),
        "cos" => to_rad(arg, deg).cos(),
        "tan" => {
            let r = to_rad(arg, deg);
            // tan has singularities at 90° + k·180°; cos≈0 => reject.
            if r.cos().abs() < 1e-12 {
                return None;
            }
            r.tan()
        }
        "sqrt" => {
            if arg < 0.0 {
                return None;
            }
            arg.sqrt()
        }
        "ln" => {
            if arg <= 0.0 {
                return None;
            }
            arg.ln()
        }
        "log" => {
            if arg <= 0.0 {
                return None;
            }
            arg.log10()
        }
        "abs" => arg.abs(),
        _ => return None,
    };
    if v.is_finite() { Some(v) } else { None }
}

// `from_rad` is reserved for future inverse trig functions (asin/acos/atan).
// Kept alive here so the compiler does not warn about a dead helper.
#[allow(dead_code)]
fn _angle_helpers_kept(deg: bool) -> f64 {
    from_rad(PI, deg)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn check(expr: &str, deg: bool, want: Option<&str>) {
        assert_eq!(evaluate_sci(expr, deg).as_deref(), want, "expr={} deg={}", expr, deg);
    }

    #[test]
    fn golden_arithmetic_and_precedence() {
        check("2+3×4", false, Some("14"));
        check("(2+3)×4", false, Some("20"));
        check("2^10", false, Some("1024"));
        check("2^3^2", false, Some("512")); // right associative
        check("5!", false, Some("120"));
        check("0!", false, Some("1"));
        check("10%3", false, Some("1"));
        check("3+5%2", false, Some("4")); // % tighter than +
        check("-2^2", false, Some("-4")); // unary binds looser than power in most calculators
    }

    #[test]
    fn golden_trig_degrees() {
        check("sin(30)", true, Some("0.5"));
        check("cos(60)", true, Some("0.5"));
        check("sin(90)", true, Some("1"));
        check("tan(45)", true, Some("1"));
        check("sin(π/2)", false, Some("1"));
        check("cos(0)", false, Some("1"));
        check("tan(90)", true, None); // singularity
    }

    #[test]
    fn golden_log_root_constants() {
        check("√16", false, Some("4"));
        check("sqrt(144)", false, Some("12"));
        check("ln(1)", false, Some("0"));
        check("log(1000)", false, Some("3"));
        check("abs(-7)", false, Some("7"));
        check("π", false, Some("3.1415926536"));
        check("e", false, Some("2.7182818285"));
        check("2×π", false, Some("6.2831853072"));
    }

    #[test]
    fn golden_domain_guards() {
        check("√(-1)", false, None);
        check("sqrt(-4)", false, None);
        check("ln(0)", false, None);
        check("log(-2)", false, None);
        check("1÷0", false, None);
        check("(-1)^0.5", false, None);
        check("171!", false, None);
        check("2.5!", false, None);
        check("3.5+", false, None); // dangling operator
        check("sin(x)", false, None); // unknown token
    }

    #[test]
    fn golden_needs_sci() {
        let plain: Vec<char> = "12+34".chars().collect();
        assert!(!needs_sci(&plain));
        let sci: Vec<char> = "sin(30)+2".chars().collect();
        assert!(needs_sci(&sci));
        let pow: Vec<char> = "2^10".chars().collect();
        assert!(needs_sci(&pow));
        assert!(is_sci_expr_char('π'));
        assert!(is_sci_expr_char('s'));
        assert!(!is_sci_expr_char(' '));
    }
}
