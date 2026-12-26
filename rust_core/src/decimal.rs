//! v4.0.141 — zero-dependency fixed-point decimal for the number-page "="
//! evaluator, migrated from Java `CalcEngine`'s `BigDecimal`.
//!
//! WHY a hand-rolled decimal instead of `rust_decimal` / `bigdecimal`:
//! the host-side verifier must build with ZERO third-party crates (the jni /
//! libc deps are `cfg(target_os = "android")`-scoped), and adding a crate to
//! the ABI build would break the offline, reproducible four-ABI toolchain.
//! A finite fixed-point type is enough here: the expression is capped at 64
//! characters and every operation is `checked_*`, so an overflow returns
//! `None` and the caller degrades to a literal "=" -- exactly the Java
//! contract ("anything we cannot confidently parse returns null").
//!
//! Value = unscaled * 10^(-scale). Mirrors `java.math.BigDecimal` for the
//! operations the parser uses: add / sub / mul / divide(HALF_UP, scale 10) /
//! remainder / negate / compare_to_zero / strip_trailing_zeros / plain string.

/// A fixed-point decimal. `scale >= 0`; `unscaled` may be negative.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Dec {
    unscaled: i128,
    scale: u32,
}

impl Dec {
    /// Parse a plain number token such as "12", "0.1", ".5", "3.".
    /// `None` on overflow or malformed input (mirrors BigDecimal's parse that
    /// the caller guards with isDigit/seenDigit).
    pub fn parse(s: &str) -> Option<Dec> {
        if s.is_empty() {
            return None;
        }
        let bytes = s.as_bytes();
        let mut i = 0usize;
        let mut neg = false;
        if bytes[i] == b'-' {
            neg = true;
            i += 1;
        } else if bytes[i] == b'+' {
            i += 1;
        }
        let mut unscaled: i128 = 0;
        let mut frac = 0u32;
        let mut seen_dot = false;
        let mut seen_digit = false;
        while i < bytes.len() {
            let c = bytes[i];
            if c == b'.' && !seen_dot {
                seen_dot = true;
                i += 1;
                continue;
            }
            if !c.is_ascii_digit() {
                return None;
            }
            seen_digit = true;
            unscaled = unscaled.checked_mul(10)?.checked_add((c - b'0') as i128)?;
            if seen_dot {
                frac += 1;
            }
            i += 1;
        }
        if !seen_digit {
            return None;
        }
        if neg {
            unscaled = -unscaled;
        }
        Some(Dec { unscaled, scale: frac })
    }

    pub fn zero() -> Dec {
        Dec { unscaled: 0, scale: 0 }
    }

    pub fn is_zero(&self) -> bool {
        self.unscaled == 0
    }

    /// Bring both operands to a common scale. Returns None on overflow.
    fn align(&self, other: &Dec) -> Option<(i128, i128, u32)> {
        let scale = self.scale.max(other.scale);
        let a = self.unscaled.checked_mul(pow10(scale - self.scale)?)?;
        let b = other.unscaled.checked_mul(pow10(scale - other.scale)?)?;
        Some((a, b, scale))
    }

    pub fn add(&self, other: &Dec) -> Option<Dec> {
        let (a, b, scale) = self.align(other)?;
        Some(Dec { unscaled: a.checked_add(b)?, scale })
    }

    pub fn sub(&self, other: &Dec) -> Option<Dec> {
        let (a, b, scale) = self.align(other)?;
        Some(Dec { unscaled: a.checked_sub(b)?, scale })
    }

    pub fn negate(&self) -> Option<Dec> {
        Some(Dec { unscaled: self.unscaled.checked_neg()?, scale: self.scale })
    }

    pub fn mul(&self, other: &Dec) -> Option<Dec> {
        let scale = self.scale.checked_add(other.scale)?;
        Some(Dec { unscaled: self.unscaled.checked_mul(other.unscaled)?, scale })
    }

    /// Divide to `DIV_SCALE` (10) decimal places with HALF_UP rounding,
    /// exactly like `v.divide(r, 10, RoundingMode.HALF_UP)`.
    ///
    /// Result value = self / other, represented with scale = 10.
    /// We compute `(self.unscaled * 10^(10 + other.scale)) / (other.unscaled * 10^self.scale)`
    /// with HALF_UP on the absolute value, then sign the quotient.
    pub fn div_half_up_10(&self, other: &Dec) -> Option<Dec> {
        if other.is_zero() {
            return None;
        }
        const TARGET: u32 = 10;
        // numerator = self.unscaled * 10^(TARGET + other.scale)
        // denominator = other.unscaled * 10^self.scale
        let num = self.unscaled.checked_mul(pow10(TARGET.checked_add(other.scale)?)?)?;
        let den = other.unscaled.checked_mul(pow10(self.scale)?)?;
        let neg = (num < 0) ^ (den < 0);
        let an = num.unsigned_abs();
        let ad = den.unsigned_abs();
        let mut q = an / ad;
        let rem = an % ad;
        // HALF_UP: round away from zero when 2*rem >= den.
        if rem.checked_mul(2)? >= ad {
            q = q.checked_add(1)?;
        }
        let signed = if neg { -(q as i128) } else { q as i128 };
        Some(Dec { unscaled: signed, scale: TARGET })
    }

    /// Java `BigDecimal.remainder`: the exact remainder `a - b * trunc(a/b)`.
    /// It never rounds, and its scale is max(scale_a, scale_b).
    pub fn remainder(&self, other: &Dec) -> Option<Dec> {
        if other.is_zero() {
            return None;
        }
        let (a, b, scale) = self.align(other)?;
        let rem = a % b; // truncating integer remainder, sign follows `a` (Java semantics)
        Some(Dec { unscaled: rem, scale })
    }

    pub fn cmp_zero(&self) -> core::cmp::Ordering {
        self.unscaled.cmp(&0)
    }

    /// Java `stripTrailingZeros()` then `setScale(0)` if scale<0, then
    /// `toPlainString()`. Produces e.g. 4.0 -> "4", 0.3000 -> "0.3",
    /// 1E+2 (unscaled=1, scale=-2 in BigDecimal) is avoided because our
    /// scale is non-negative: 100 has unscaled=100, scale=0 already.
    pub fn to_plain_stripped(&self) -> String {
        let mut unscaled = self.unscaled;
        let mut scale = self.scale;
        // strip trailing zeros while there is a fractional part
        while scale > 0 && unscaled != 0 && unscaled % 10 == 0 {
            unscaled /= 10;
            scale -= 1;
        }
        if unscaled == 0 {
            return "0".to_string();
        }
        let neg = unscaled < 0;
        let digits = unscaled.unsigned_abs().to_string();
        let body = if scale == 0 {
            digits
        } else {
            let sc = scale as usize;
            if digits.len() <= sc {
                // e.g. unscaled=5, scale=3 -> 0.005
                let mut s = String::with_capacity(sc + 3);
                s.push_str("0.");
                for _ in 0..(sc - digits.len()) {
                    s.push('0');
                }
                s.push_str(&digits);
                s
            } else {
                let cut = digits.len() - sc;
                let mut s = String::with_capacity(digits.len() + 1);
                s.push_str(&digits[..cut]);
                s.push('.');
                s.push_str(&digits[cut..]);
                s
            }
        };
        if neg {
            format!("-{}", body)
        } else {
            body
        }
    }
}

/// 10^n computed with checked multiplication (i128 holds ~38 decimal digits).
/// Returns None past the point where 10^n overflows i128.
fn pow10(n: u32) -> Option<i128> {
    let mut v: i128 = 1;
    for _ in 0..n {
        v = v.checked_mul(10)?;
    }
    Some(v)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(s: &str) -> Dec {
        Dec::parse(s).unwrap()
    }

    #[test]
    fn decimal_basics() {
        assert_eq!(d("0.1").add(&d("0.2")).unwrap().to_plain_stripped(), "0.3");
        assert_eq!(d("10").div_half_up_10(&d("4")).unwrap().to_plain_stripped(), "2.5");
        assert_eq!(d("1.5").add(&d("2.5")).unwrap().to_plain_stripped(), "4");
        assert_eq!(d("10").remainder(&d("3")).unwrap().to_plain_stripped(), "1");
        assert_eq!(d("100").to_plain_stripped(), "100");
        assert_eq!(d("0.005").to_plain_stripped(), "0.005");
        assert_eq!(d("-3").add(&d("5")).unwrap().to_plain_stripped(), "2");
    }

    #[test]
    fn half_up_rounding() {
        // 2/3 = 0.6666666667 with scale 10, HALF_UP
        assert_eq!(d("2").div_half_up_10(&d("3")).unwrap().to_plain_stripped(),
                   "0.6666666667");
        // -2/3 rounds away from zero
        assert_eq!(d("-2").div_half_up_10(&d("3")).unwrap().to_plain_stripped(),
                   "-0.6666666667");
    }
}
