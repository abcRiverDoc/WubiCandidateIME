//! v4.0.141 — number-page "=" expression evaluator, migrated from Java
//! `CalcEngine` (pure logic, zero Android / SQLite dependency).
//!
//! Behaviour is byte-for-byte identical to the Java class this replaces:
//!   * scan the tail of the editor text for a trailing numeric expression,
//!   * require a binary operator and a digit terminator,
//!   * evaluate with normal precedence and an exact fixed-point decimal,
//!   * degrade to `None` on ANY doubt (caller then commits a literal "=").
//!
//! Constants mirror the Java source exactly (MAX_SCAN 96 / MAX_EXPR 64).

// v6.6.922: lib-test-only lint noise (test helper shapes + one hex literal).
#![allow(clippy::needless_range_loop, clippy::type_complexity,
          clippy::unusual_byte_groupings)]

use crate::decimal::Dec;

const MAX_SCAN: usize = 96;
const MAX_EXPR: usize = 64;

/// A successfully parsed tail expression plus its formatted value.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TailResult {
    pub expr: String,
    pub value: String,
}

#[inline]
fn is_digit(c: char) -> bool {
    c.is_ascii_digit()
}

/// Characters that may belong to an expression; "*" and "/" are ASCII
/// aliases for × and ÷. v6.6.907: widened with the scientific charset
/// (CalcEngine.evaluateTail scans `isExprChar || SciEngine.isSciExprChar`)
/// so "sin(30)+2" is captured whole.
#[inline]
fn is_expr_char(c: char) -> bool {
    is_digit(c) || c == '.' || c == '+' || c == '-' || c == '×' || c == '÷'
        || c == '%' || c == '*' || c == '/' || c == '^' || c == '!' || c == '('
        || c == ')' || c == '√' || c == 'π' || c.is_ascii_alphabetic()
}

#[inline]
fn is_binary_op(c: char) -> bool {
    c == '+' || c == '-' || c == '×' || c == '÷' || c == '%'
        || c == '*' || c == '/'
}

/// True when an operator sits between two operands (not a leading sign).
fn has_binary_operator(chars: &[char]) -> bool {
    for k in 1..chars.len() {
        if is_binary_op(chars[k]) && is_digit(chars[k - 1]) {
            return true;
        }
    }
    false
}

/// Scan the tail of `before` (editor text before the caret) and evaluate a
/// trailing numeric expression. None when there is nothing to calculate.
pub fn evaluate_tail(before: &str) -> Option<TailResult> {
    evaluate_tail_deg(before, false)
}

/// v6.6.907: degree-mode-aware tail scan/evaluate — mirror of Java
/// `CalcEngine.evaluateTail(before, deg)`. The scan window uses the wider
/// scientific charset; a scientific expression routes to `sci::evaluate_sci`
/// and a plain one to the fixed-point evaluator. A valid tail may end in a
/// digit, `)` or `!`.
pub fn evaluate_tail_deg(before: &str, deg: bool) -> Option<TailResult> {
    if before.is_empty() {
        return None;
    }
    let all: Vec<char> = before.chars().collect();
    let start = all.len().saturating_sub(MAX_SCAN);
    let end = all.len();
    let mut i = end;
    while i > start && is_expr_char(all[i - 1]) {
        i -= 1;
    }
    if i == end {
        return None; // no expression chars at tail
    }
    let expr_chars = &all[i..end];
    // Accept a digit, ')' or '!' as a valid expression terminator.
    match *expr_chars.last()? {
        c if is_digit(c) || c == ')' || c == '!' => {}
        _ => return None,
    }
    let expr: String = expr_chars.iter().collect();
    if crate::sci::needs_sci(expr_chars) {
        let value = crate::sci::evaluate_sci(&expr, deg)?;
        return Some(TailResult { expr, value });
    }
    if expr_chars.len() > MAX_EXPR {
        return None;
    }
    if !has_binary_operator(expr_chars) {
        return None;
    }
    let value = evaluate(&expr)?;
    Some(TailResult { expr, value })
}

/// Evaluate a full expression string; None on any parse/arithmetic error.
pub fn evaluate(expr: &str) -> Option<String> {
    if expr.is_empty() {
        return None;
    }
    let chars: Vec<char> = expr.chars().collect();
    if chars.len() > MAX_EXPR {
        return None;
    }
    let mut parser = Parser { s: &chars, pos: 0 };
    let v = parser.parse_expr()?;
    if parser.pos != chars.len() {
        return None; // trailing junk
    }
    Some(v.to_plain_stripped())
}

struct Parser<'a> {
    s: &'a [char],
    pos: usize,
}

impl<'a> Parser<'a> {
    fn peek(&self) -> Option<char> {
        self.s.get(self.pos).copied()
    }

    /// expr := term ((+|-) term)*
    fn parse_expr(&mut self) -> Option<Dec> {
        let mut v = self.parse_term()?;
        while matches!(self.peek(), Some('+') | Some('-')) {
            let op = self.s[self.pos];
            self.pos += 1;
            let r = self.parse_term()?;
            v = if op == '+' { v.add(&r)? } else { v.sub(&r)? };
        }
        Some(v)
    }

    /// term := factor ((×|÷|%|*|/) factor)*
    fn parse_term(&mut self) -> Option<Dec> {
        let mut v = self.parse_factor()?;
        while let Some(c) = self.peek() {
            if !matches!(c, '×' | '÷' | '%' | '*' | '/') {
                break;
            }
            self.pos += 1;
            let r = self.parse_factor()?;
            v = match c {
                '÷' | '/' => {
                    if r.cmp_zero() == core::cmp::Ordering::Equal {
                        return None; // divide by zero
                    }
                    v.div_half_up_10(&r)?
                }
                '%' => {
                    if r.cmp_zero() == core::cmp::Ordering::Equal {
                        return None; // modulo by zero
                    }
                    v.remainder(&r)?
                }
                _ => v.mul(&r)?, // × or *
            };
        }
        Some(v)
    }

    /// factor := [+|-] number
    fn parse_factor(&mut self) -> Option<Dec> {
        let mut neg = false;
        if matches!(self.peek(), Some('+') | Some('-')) {
            neg = self.s[self.pos] == '-';
            self.pos += 1;
        }
        let v = self.parse_number()?;
        if neg { v.negate() } else { Some(v) }
    }

    fn parse_number(&mut self) -> Option<Dec> {
        let begin = self.pos;
        let mut seen_digit = false;
        let mut seen_dot = false;
        while let Some(c) = self.peek() {
            if is_digit(c) {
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
        Dec::parse(&token)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_eval() {
        let cases: &[(&str, Option<&str>)] = &[
            ("12+34", Some("46")),
            ("2+3×4", Some("14")),
            ("10÷4", Some("2.5")),
            ("0.1+0.2", Some("0.3")),
            ("10%3", Some("1")),
            ("-3+5", Some("2")),
            ("3×-2", Some("-6")),
            ("1.5+2.5", Some("4")),
            ("100-20-30", Some("50")),
            ("12÷0", None),
            ("123", Some("123")),
            ("12+", None),
            ("", None),
        ];
        for (expr, want) in cases {
            assert_eq!(evaluate(expr).as_deref(), *want, "expr={}", expr);
        }
    }

    #[test]
    fn golden_tail_deg_sci_and_plain() {
        // v6.6.907: mirrors Java CalcEngine.evaluateTail(before, deg) —
        // scientific tails route to the f64 engine, plain ones stay fixed-point.
        let cases: &[(&str, bool, Option<(&str, &str)>)] = &[
            ("sin(30)+2", false, Some(("sin(30)+2", "1.0119683759"))),
            ("sin(30)+2", true, Some(("sin(30)+2", "2.5"))),
            ("2^10", false, Some(("2^10", "1024"))),
            ("5!", false, Some(("5!", "120"))),
            ("12+34", true, Some(("12+34", "46"))),
            ("", false, None),
        ];
        for (before, deg, want) in cases {
            let got = evaluate_tail_deg(before, *deg);
            match want {
                None => assert!(got.is_none(), "before={} deg={}", before, deg),
                Some((we, wv)) => {
                    let g = got.unwrap();
                    assert_eq!(g.expr, *we, "before={} deg={}", before, deg);
                    assert_eq!(g.value, *wv, "before={} deg={}", before, deg);
                }
            }
        }
    }

    #[test]
    fn golden_tail() {
        let cases: &[(&str, Option<(&str, &str)>)] = &[
            ("小计12+34×2", Some(("12+34×2", "80"))),
            ("price123", None),
            ("abc12+", None),
            ("12+34=46", None),
            ("a 1+2 b", None),
            ("3*-2", Some(("3*-2", "-6"))),
            ("10÷4", Some(("10÷4", "2.5"))),
            ("", None),
        ];
        for (before, want) in cases {
            let got = evaluate_tail(before);
            match want {
                None => assert!(got.is_none(), "before={}", before),
                Some((we, wv)) => {
                    let g = got.unwrap();
                    assert_eq!(g.expr, *we, "before={}", before);
                    assert_eq!(g.value, *wv, "before={}", before);
                }
            }
        }
    }
}
