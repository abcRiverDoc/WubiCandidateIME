//! v4.1.18 (Rust 化): `GlyphFit` pure float helpers.
//!
//! Mirrors `GlyphFit.java` with IEEE-754 single-precision arithmetic (Java
//! `float` == Rust `f32`):
//!   * `fitted_text_size` — shrink the requested text size until the real
//!     font box (ascent..descent) fits inside the cap, with a 1dp lip;
//!   * `centred_baseline` — baseline that centres the font box around Y.
//!
//! `avail_dp <= 0` / `wanted_sp <= 0` / degenerate box return `wanted_sp`
//! unchanged, exactly like the Java helpers.

pub fn fitted_text_size(ascent: f32, descent: f32, avail_dp: i32, wanted_sp: f32) -> f32 {
    if avail_dp <= 0 || wanted_sp <= 0.0 {
        return wanted_sp;
    }
    let ink = descent - ascent;
    if ink <= 0.0 {
        return wanted_sp;
    }
    let budget = (avail_dp as f32 - 1.0f32).max(1.0f32);
    if ink <= budget {
        return wanted_sp;
    }
    wanted_sp * (budget / ink)
}

pub fn centred_baseline(centre_y: f32, ascent: f32, descent: f32) -> f32 {
    centre_y - (ascent + descent) * 0.5f32
}

#[cfg(test)]
mod tests {
    use super::*;

    fn close(a: f32, b: f32) -> bool {
        (a - b).abs() <= 0.01f32
    }

    #[test]
    fn vector_1_25em_box_matches_gate_47() {
        // font box 1.25em: ascent=-40, descent=10 -> ink box=50, wanted=40
        assert!(close(fitted_text_size(-40.0, 10.0, 60, 40.0), 40.0));
        assert!(close(fitted_text_size(-40.0, 10.0, 40, 40.0), 31.2));
        assert!(close(fitted_text_size(-40.0, 10.0, 10, 40.0), 7.2));
        // 1.1em box: ascent=-36, descent=8 -> ink box=44
        assert!(close(fitted_text_size(-36.0, 8.0, 40, 40.0), 35.454_544));
    }

    #[test]
    fn passthrough_and_safety_lip() {
        assert_eq!(fitted_text_size(-40.0, 10.0, 0, 40.0), 40.0);
        assert_eq!(fitted_text_size(-40.0, 10.0, -5, 40.0), 40.0);
        assert_eq!(fitted_text_size(-40.0, 10.0, 60, 0.0), 0.0);
        assert_eq!(fitted_text_size(0.0, 0.0, 40, 40.0), 40.0);
        assert_eq!(fitted_text_size(10.0, 0.0, 40, 40.0), 40.0);
        // ink box == budget exactly at the boundary (box 49, avail 50 -> budget 49)
        assert_eq!(fitted_text_size(-40.0, 9.0, 50, 40.0), 40.0);
        // tiny avail clamps budget to 1f (not 0 or negative)
        assert!(close(fitted_text_size(-40.0, 10.0, 1, 40.0), 40.0 * (1.0 / 50.0)));
    }

    #[test]
    fn baseline_vectors() {
        assert_eq!(centred_baseline(100.0, -40.0, 10.0), 115.0);
        assert_eq!(centred_baseline(50.0, -30.0, 8.0), 61.0);
        assert_eq!(centred_baseline(0.0, 0.0, 0.0), 0.0);
    }
}
