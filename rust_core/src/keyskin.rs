//! v4.1.20: pure colour maths for the keycap skin (`KeySkin`).
//!
//! The Java class keeps only the Android pieces: `SharedPreferences` reads,
//! `GradientDrawable` / `LinearGradient` / `StateListDrawable` builders and
//! the 10-slot memo table. Everything numeric — hue ramp, HSL -> ARGB,
//! wash factor, vivid convergence loop, glyph colours, the 3-stop gradient
//! ramp, channel-wise multiply (`manipulate`) and the opaque blend — lives
//! here so the Java file carries no colour arithmetic.
//!
//! Arithmetic mirrors the original Java float code op-for-op (IEEE-754 f32,
//! `Math.round(float)` == `(v + 0.5).floor()`, `Color.rgb` == opaque ARGB),
//! so every golden vector from the old implementation stays bit-identical.

/// HSV hue (degrees) from the LEFT to the RIGHT end of a key row.
/// Order matches `KeySkin.GRADIENT_NAMES`: 彩虹 / 蓝调 / 青紫 / 暖橙 / 松绿.
/// The warm-orange ramp ends at 405 (= 360 + 45) to keep the interpolation
/// direction; it is wrapped back into [0, 360) by `hue_at`.
const GRADIENT_HUES: [(f32, f32); 5] = [
    (188.0, 356.0), // 彩虹：青 -> 蓝 -> 紫 -> 品红 -> 玫红
    (190.0, 300.0), // 蓝调：青蓝 -> 紫
    (170.0, 315.0), // 青紫：青 -> 品红
    (350.0, 405.0), // 暖橙：玫红 -> 红 -> 橙
    (140.0, 225.0), // 松绿：绿 -> 蓝
];

#[inline]
pub fn clamp255(v: i32) -> i32 {
    if v < 0 {
        0
    } else if v > 255 {
        255
    } else {
        v
    }
}

/// Java `Color.rgb(r, g, b)` — opaque ARGB.
#[inline]
fn rgb(r: i32, g: i32, b: i32) -> i32 {
    ((0xFFi32) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF)
}

/// Java `Color.argb(a, r, g, b)`.
#[inline]
fn argb(a: i32, r: i32, g: i32, b: i32) -> i32 {
    ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF)
}

/// Java `Math.round(float)` — `floor(v + 0.5)` rounded to i32.
#[inline]
fn jround(v: f32) -> i32 {
    (v + 0.5f32).floor() as i32
}

/// Hue at `position` (0 left .. 1 right, extrapolation allowed) for `theme`.
/// An out-of-range theme falls back to ramp 0 instead of panicking (the JNI
/// boundary must never abort a keystroke).
pub fn hue_at(theme: i32, position: f32) -> f32 {
    let i = if theme >= 0 && (theme as usize) < GRADIENT_HUES.len() {
        theme as usize
    } else {
        0
    };
    let (h0, h1) = GRADIENT_HUES[i];
    let h = (h0 + (h1 - h0) * position) % 360.0;
    if h < 0.0 {
        h + 360.0
    } else {
        h
    }
}

/// HSL -> opaque ARGB (same colour model as CSS `hsl()`, matching preview).
pub fn hsl(h: f32, s: f32, l: f32) -> i32 {
    let h = ((h % 360.0) + 360.0) % 360.0;
    let c = (1.0 - (2.0 * l - 1.0).abs()) * s;
    let x = c * (1.0 - ((h / 60.0) % 2.0 - 1.0).abs());
    let m = l - c * 0.5;
    let (r, g, b);
    if h < 60.0 {
        r = c;
        g = x;
        b = 0.0;
    } else if h < 120.0 {
        r = x;
        g = c;
        b = 0.0;
    } else if h < 180.0 {
        r = 0.0;
        g = c;
        b = x;
    } else if h < 240.0 {
        r = 0.0;
        g = x;
        b = c;
    } else if h < 300.0 {
        r = x;
        g = 0.0;
        b = c;
    } else {
        r = c;
        g = 0.0;
        b = x;
    }
    rgb(
        clamp255(((r + m) * 255.0 + 0.5) as i32),
        clamp255(((g + m) * 255.0 + 0.5) as i32),
        clamp255(((b + m) * 255.0 + 0.5) as i32),
    )
}

/// Light hues wash out on a white keycap; pull them down just a little.
pub fn wash_factor(h: f32) -> f32 {
    if h > 38.0 && h < 80.0 {
        0.78 // yellow
    } else if h >= 80.0 && h < 165.0 {
        0.88 // yellow-green / green
    } else if h >= 165.0 && h < 200.0 {
        0.94 // cyan
    } else {
        1.0
    }
}

/// Two-layer shaded glyph colour for the gradient keycap face.
pub fn glyph_color(theme: i32, position: f32, level: i32, sat: f32, light: f32) -> i32 {
    let h = hue_at(theme, position);
    let l_scale = if level == 0 {
        0.78
    } else if level == 2 {
        1.08
    } else {
        1.0
    };
    let s_scale = if level == 2 { 1.10 } else { 1.0 };
    let l = (light * l_scale * wash_factor(h)).min(0.72);
    let s = (sat * s_scale).min(1.0);
    hsl(h, s, l)
}

/// Hue-preserving lift: if the darkest channel climbs above 150 the colour is
/// drifting to white, so step lightness down and saturation up (max 10 iters).
pub fn vivid(h: f32, mut s: f32, mut l: f32) -> i32 {
    let mut c = hsl(h, s, l);
    for _ in 0..10 {
        let min = ((c >> 16) & 0xFF).min((c >> 8) & 0xFF).min(c & 0xFF);
        if min <= 150 {
            break;
        }
        l -= 0.03;
        s = (s + 0.02).min(1.0);
        c = hsl(h, s, l);
    }
    c
}

/// Solid per-column glyph colour for the keyboard letters.
pub fn key_glyph_color(theme: i32, position: f32, level: i32) -> i32 {
    let h = hue_at(theme, position);
    let s = if level == 0 {
        0.92
    } else if level == 2 {
        1.00
    } else {
        0.97
    };
    let l = if level == 0 {
        0.66
    } else if level == 2 {
        0.76
    } else {
        0.71
    };
    vivid(h, s, l)
}

/// Darker, readable per-column colour for candidate chips on the pale strip.
pub fn candidate_glyph_color(theme: i32, position: f32, level: i32) -> i32 {
    let h = hue_at(theme, position);
    let s = if level == 0 {
        0.90
    } else if level == 2 {
        0.98
    } else {
        0.94
    };
    let l = if level == 0 {
        0.36
    } else if level == 2 {
        0.48
    } else {
        0.42
    };
    vivid(h, s, l)
}

/// Light -> dark 3-stop ramp for ONE glyph (optional shader on the key face).
pub fn gradient_ramp(theme: i32, position: f32, level: i32) -> [i32; 3] {
    let l0 = if level == 0 {
        0.58
    } else if level == 2 {
        0.70
    } else {
        0.64
    };
    let l2 = if level == 0 {
        0.30
    } else if level == 2 {
        0.50
    } else {
        0.38
    };
    [
        glyph_color(theme, position, level, 0.70, l0),
        glyph_color(theme, position + 0.008, level, 0.80, (l0 + l2) * 0.5),
        glyph_color(theme, position + 0.016, level, 0.90, l2),
    ]
}

/// Multiply RGB channels by `factor`, keep alpha, clamp to [0, 255].
pub fn manipulate(color: i32, factor: f32) -> i32 {
    let a = (color >> 24) & 0xFF;
    let r = clamp255(jround(((color >> 16) & 0xFF) as f32 * factor));
    let g = clamp255(jround(((color >> 8) & 0xFF) as f32 * factor));
    let b = clamp255(jround((color & 0xFF) as f32 * factor));
    argb(a, r, g, b)
}

/// Linear blend of two opaque ARGB colours, result opaque (`Color.rgb`).
pub fn blend(a: i32, b: i32, k: f32) -> i32 {
    let ra = ((a >> 16) & 0xFF) as f32;
    let ga = ((a >> 8) & 0xFF) as f32;
    let ba = (a & 0xFF) as f32;
    let rb = ((b >> 16) & 0xFF) as f32;
    let gb = ((b >> 8) & 0xFF) as f32;
    let bb = (b & 0xFF) as f32;
    rgb(
        clamp255(jround(ra + (rb - ra) * k)),
        clamp255(jround(ga + (gb - ga) * k)),
        clamp255(jround(ba + (bb - ba) * k)),
    )
}

/// v6.6.899: `KeySkin.skeuoBaseColor` — cold-metal keycap base colour from
/// the column position, brightness level and gradient/function flags.
pub fn skeuo_base_color(level: i32, gradient_enabled: bool, position: f32,
                        function: bool) -> i32 {
    let ice_silver: i32 = 0xFFCF_D9E2u32 as i32;
    let blue_steel: i32 = match level {
        0 => 0xFFA8_B9C8u32 as i32,
        2 => 0xFF7C_91A6u32 as i32,
        _ => 0xFF8F_A3B5u32 as i32,
    };
    let gunmetal: i32 = 0xFF64_788Cu32 as i32;
    let p = if position < 0.0 { 0.0 } else if position > 1.0 { 1.0 } else { position };
    let metal = blend(ice_silver, blue_steel, p);
    if !gradient_enabled {
        return if function { 0xFF94_A6B7u32 as i32 } else { 0xFFB8_C6D3u32 as i32 };
    }
    if function {
        blend(metal, gunmetal, 0.45)
    } else {
        metal
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Cast a hex ARGB literal to i32 without triggering range lints.
    const fn a(v: u32) -> i32 {
        v as i32
    }

    #[test]
    fn hue_ramp_wraps_and_guards_theme() {
        assert_eq!(hue_at(0, 0.0), 188.0);
        assert_eq!(hue_at(0, 0.5), 272.0);
        assert_eq!(hue_at(3, 1.0), 45.0); // 405 wraps to 45
        assert_eq!(hue_at(3, 1.5), 72.5); // 350 + 55 * 1.5 = 432.5 -> 72.5
        assert_eq!(hue_at(99, 0.0), 188.0); // out-of-range theme -> ramp 0
        assert_eq!(hue_at(-1, 0.0), 188.0);
        assert_eq!(hue_at(4, 0.0), 140.0);
    }

    #[test]
    fn wash_factor_bands() {
        assert_eq!(wash_factor(50.0), 0.78);
        assert_eq!(wash_factor(100.0), 0.88);
        assert_eq!(wash_factor(180.0), 0.94);
        assert_eq!(wash_factor(200.0), 1.0);
        assert_eq!(wash_factor(20.0), 1.0);
        assert_eq!(wash_factor(38.0), 1.0);
        assert_eq!(wash_factor(80.0), 0.88);
        assert_eq!(wash_factor(165.0), 0.94);
    }

    #[test]
    fn hsl_golden_vectors_from_java() {
        assert_eq!(hsl(188.0, 0.92, 0.66), a(0xFF59E3F8));
        assert_eq!(hsl(-30.0, 1.0, 0.5), a(0xFFFF0080));
        assert_eq!(hsl(405.0, 0.97, 0.71), a(0xFFFDD96D));
        assert_eq!(hsl(0.0, 1.0, 0.5), a(0xFFFF0000));
    }

    #[test]
    fn key_glyph_color_golden_vectors_from_java() {
        assert_eq!(key_glyph_color(0, 0.0, 0), a(0xFF59E3F8));
        assert_eq!(key_glyph_color(0, 0.5, 1), a(0xFFBA6DFD));
        assert_eq!(key_glyph_color(0, 1.0, 2), a(0xFFFF858D));
        assert_eq!(key_glyph_color(1, 0.5, 1), a(0xFF796DFD));
        assert_eq!(key_glyph_color(2, 1.0, 0), a(0xFFF859D0));
        // position 1.5 pushes hue to 80 with l=0.76 -> exercises the vivid loop
        assert_eq!(key_glyph_color(0, 1.5, 2), a(0xFFD6FF85));
        assert_eq!(key_glyph_color(3, 1.5, 1), a(0xFFDFFD6D));
        assert_eq!(key_glyph_color(4, 1.0, 0), a(0xFF5980F8));
    }

    #[test]
    fn candidate_glyph_color_golden_vectors_from_java() {
        assert_eq!(candidate_glyph_color(0, 0.0, 0), a(0xFF0998AE));
        assert_eq!(candidate_glyph_color(0, 0.5, 1), a(0xFF7206D0));
        assert_eq!(candidate_glyph_color(0, 1.0, 2), a(0xFFF20212));
        assert_eq!(candidate_glyph_color(2, 0.5, 1), a(0xFF0F06D0));
        assert_eq!(candidate_glyph_color(3, 1.0, 2), a(0xFFF2B602));
        assert_eq!(candidate_glyph_color(4, 1.0, 2), a(0xFF023EF2));
    }

    #[test]
    fn gradient_ramp_golden_vectors_from_java() {
        assert_eq!(
            gradient_ramp(0, 0.5, 0),
            [a(0xFF7923C4), a(0xFF5F129E), a(0xFF440671)]
        );
        assert_eq!(
            gradient_ramp(0, 0.0, 1),
            [a(0xFF52CEE1), a(0xFF18BEDC), a(0xFF0990AD)]
        );
        assert_eq!(
            gradient_ramp(4, 1.0, 2),
            [a(0xFF819CEF), a(0xFF567CF4), a(0xFF164AFE)]
        );
        assert_eq!(
            gradient_ramp(2, 0.0, 0),
            [a(0xFF21B89F), a(0xFF109481), a(0xFF066B5E)]
        );
        // every stop stays opaque ARGB
        for c in gradient_ramp(3, 0.25, 1) {
            assert_eq!((c >> 24) & 0xFF, 0xFF);
        }
    }

    #[test]
    fn manipulate_golden_vectors_from_java() {
        assert_eq!(manipulate(a(0xFFF3F7FC), 1.07), a(0xFFFFFFFF));
        assert_eq!(manipulate(a(0xFFD3DDEB), 0.86), a(0xFFB5BECA));
        assert_eq!(manipulate(a(0xFFF3F7FC), 1.08), a(0xFFFFFFFF));
        assert_eq!(manipulate(a(0xFFF3F7FC), 0.87 * 0.90), a(0xFFBEC1C5));
        assert_eq!(manipulate(a(0x801F2A3A), 2.0), a(0x803E5474)); // alpha preserved
        assert_eq!(manipulate(a(0xFFFFFFFF), 0.0), a(0xFF000000));
    }

    #[test]
    fn blend_golden_vectors_from_java() {
        assert_eq!(blend(a(0xFFF3F7FC), a(0xFFFFFFFF), 0.55), a(0xFFFAFBFE));
        assert_eq!(blend(a(0xFFF3F7FC), a(0xFFD3DDEB), 0.82), a(0xFFD9E2EE));
        assert_eq!(blend(a(0xFFD3DDEB), a(0xFFFFFFFF), 0.20), a(0xFFDCE4EF));
        assert_eq!(blend(a(0xFF010203), a(0xFFFEFCFB), 0.5), a(0xFF807F7F));
        // opaque output even when inputs carry alpha bits
        assert_eq!((blend(a(0x001F2A3A), a(0x00FFFFFF), 0.5) >> 24) & 0xFF, 0xFF);
    }

    #[test]
    fn skeuo_base_color_matches_java_golden() {
        // p=0 -> ice silver, p=1 -> blue steel; function blends gunmetal 0.45.
        assert_eq!(skeuo_base_color(1, true, 0.0, false), a(0xFFCFD9E2));
        assert_eq!(skeuo_base_color(1, true, 1.0, false), a(0xFF8FA3B5));
        assert_eq!(skeuo_base_color(0, true, 1.0, false), a(0xFFA8B9C8));
        assert_eq!(skeuo_base_color(2, true, 1.0, false), a(0xFF7C91A6));
        assert_eq!(skeuo_base_color(1, false, 0.0, false), a(0xFFB8C6D3));
        assert_eq!(skeuo_base_color(1, false, 0.0, true), a(0xFF94A6B7));
        assert_eq!(skeuo_base_color(1, true, 0.0, true), blend(a(0xFFCFD9E2), a(0xFF64788C), 0.45));
    }
}

/// v6.6.913: `KeySkin.gradientColorAt(theme, level, position)` — fixed 10
/// slots (slot = round(position*9), exact when |position*9 - slot| < 0.001).
/// Returns `Some(slot)` for a memoised slot, `None` for off-grid positions.
pub fn gradient_slot(position: f32) -> Option<usize> {
    let f = position * 9.0f32;
    let slot = (f + 0.5f32).floor() as i32;
    if (0..=9).contains(&slot) && (f - slot as f32).abs() < 0.001f32 {
        Some(slot as usize)
    } else {
        None
    }
}

/// v6.6.913: 10-slot gradient colour memo keyed by (theme, level), the
/// state `KeySkin.gradientColorAt` used to hand-roll with static arrays.
/// A 0 entry means "not computed yet" (impossible for an opaque colour).
pub struct GradientSlots {
    theme: i32,
    level: i32,
    colors: [i32; 10],
}

impl GradientSlots {
    pub const fn new() -> Self {
        GradientSlots {
            theme: i32::MIN,
            level: i32::MIN,
            colors: [0; 10],
        }
    }

    /// Look up (or compute and memoise) the colour for `position` on the
    /// fixed slot grid. Off-grid positions are computed directly, never cached.
    pub fn color(&mut self, theme: i32, level: i32, position: f32) -> i32 {
        if let Some(slot) = gradient_slot(position) {
            if theme != self.theme || level != self.level {
                self.theme = theme;
                self.level = level;
                self.colors = [0; 10];
            }
            let c = self.colors[slot];
            if c == 0 {
                let v = key_glyph_color(theme, position, level);
                self.colors[slot] = v;
                return v;
            }
            return c;
        }
        key_glyph_color(theme, position, level)
    }
}

impl Default for GradientSlots {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod gradient_slot_tests {
    use super::*;

    #[test]
    fn gradient_slot_grid_and_memo() {
        assert_eq!(gradient_slot(0.0), Some(0));
        assert_eq!(gradient_slot(1.0), Some(9));
        assert_eq!(gradient_slot(1.0 / 9.0), Some(1));
        assert_eq!(gradient_slot(0.5), None);
        assert_eq!(gradient_slot(-0.5), None);
        assert_eq!(gradient_slot(1.5), None);

        let mut m = GradientSlots::new();
        let c0 = m.color(0, 1, 0.0);
        assert_eq!(c0, key_glyph_color(0, 0.0, 1));
        let c9 = m.color(0, 1, 1.0);
        assert_eq!(c9, key_glyph_color(0, 1.0, 1));
        // same key -> memoised (same value)
        assert_eq!(m.color(0, 1, 0.0), c0);
        // theme change drops the whole table
        let other = m.color(3, 1, 0.0);
        assert_eq!(other, key_glyph_color(3, 0.0, 1));
        assert_ne!(other, c0);
        // level change also resets
        let lvl = m.color(3, 2, 0.0);
        assert_eq!(lvl, key_glyph_color(3, 0.0, 2));
        // off-grid falls through, not cached
        let off = m.color(3, 2, 0.5);
        assert_eq!(off, key_glyph_color(3, 0.5, 2));
        assert_eq!(m.color(3, 2, 0.5), off);
    }
}
