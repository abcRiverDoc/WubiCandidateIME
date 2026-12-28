//! v4.1.22: render-side pure maths moved out of the Android classes.
//!
//! Four helpers that used to run in Java, now Rust-only:
//!
//!   * `ball_pixels(n)`   — `KeySkin.SphereChip.ballTexture`: per-pixel grey
//!     ball texture (Lambert 0.40 + 0.78*lam, small 0.05 specular, inner 1.6px
//!     bright rim, cool-steel arc at t≈0.27, Fresnel 0.12), ARGB ints;
//!   * `shadow_pixels(n)` — `KeySkin.SphereChip.shadowTexture`: soft drop
//!     shadow via three box-blur passes on a disc mask, (n+20)^2 pixels;
//!   * `pua_spans(text)`  — `RootFont.render`: UTF-16 index pairs of the
//!     U+F0000..=U+F0FFF radical runs that need the 98WB-0 typeface;
//!   * `size_cache_key`   — `FlexCandidateView.sizeCacheKey`: 64-bit cache
//!     key hash (31*h + value recurrence, Java long wrapping).
//!
//! Float ops mirror the Java float/double mix op-for-op (`Math.pow`/`Math.exp`
//! in f64 then cast to f32; `Math.sqrt` in f64 then cast) so the golden pixel
//! checksums generated from the Java implementation match bit-for-bit.

/// Java `Color.argb` (masks channels to 8 bits).
#[inline]
fn argb(a: i32, r: i32, g: i32, b: i32) -> i32 {
    ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF)
}

/// `KeySkin.SphereChip.ballTexture(n)`: n*n ARGB pixels (0 = outside circle).
pub fn ball_pixels(n: i32) -> Vec<i32> {
    if n <= 0 {
        return Vec::new();
    }
    let n = n as usize;
    let nf = n as f32;
    let mut px = vec![0i32; n * n];
    for y in 0..n {
        let py = y as f32 + 0.5;
        let ny = py / nf * 2.0 - 1.0;
        for x in 0..n {
            let px0 = x as f32 + 0.5;
            let nx = px0 / nf * 2.0 - 1.0;
            let d2 = nx * nx + ny * ny;
            if d2 > 1.0 {
                continue; // outside the disc: stays 0x00000000
            }
            let t = py / nf;
            // Lambert point light (top-left 36%, 30%), contrast 0.40 + 0.78
            let sx = (px0 / nf - 0.36) / 0.62;
            let sy = (py / nf - 0.30) / 0.72;
            let ld2 = sx * sx + sy * sy;
            let mut lam = 1.0 - ld2;
            if lam < 0.0 {
                lam = 0.0;
            }
            lam = (lam as f64).powf(1.15f32 as f64) as f32;
            let mut l = 0.40 + lam * 0.78;
            // shrunken specular highlight at 0.05
            let mut spec = 1.0 - ((ld2 as f64).sqrt() as f32) * 2.6;
            if spec > 0.0 {
                spec = spec * spec * spec * 0.05;
                l += (1.0 - l) * spec;
            }
            // inner bright rim: 1.6px inside the edge
            let edge = (d2 as f64).sqrt() as f32;
            let dist = (edge - 1.0) * (nf * 0.5);
            if dist > -1.6 && dist <= 0.0 {
                let k = (1.0 + dist / 1.6) * 0.52;
                l += (1.0 - l) * k;
            }
            // cool-steel arc at t≈0.27
            let arc_d = (t - 0.27) / 0.10;
            let arc = ((((-arc_d) * arc_d) * 2.6f32) as f64).exp() as f32 * 0.60;
            if arc > 0.002 {
                l += (1.0 - l) * arc * 0.19;
            }
            // Fresnel: grazing light, fading towards the bottom
            let nz = ((if 1.0 - d2 > 0.0 { 1.0 - d2 } else { 0.0 }) as f64).sqrt() as f32;
            let fres = ((1.0 - nz) as f64).powf(2.4f32 as f64) as f32
                * 0.12
                * (1.0 - t * 0.80);
            l += (1.0 - l) * fres;
            l = l.max(0.0).min(1.0);
            let g = (l * 255.0 + 0.5) as i32;
            px[y * n + x] = argb(255, g, g, g);
        }
    }
    px
}

/// `KeySkin.SphereChip.shadowTexture(n)`: (n+20)^2 ARGB pixels (alpha only).
pub fn shadow_pixels(n: i32) -> Vec<i32> {
    if n <= 0 {
        return Vec::new();
    }
    let n = n as usize;
    let blur_r: usize = 4;
    let pad: usize = blur_r * 2 + 2; // 10
    let w = n + pad * 2;
    let mut mask = vec![0f32; w * w];
    let mut tmp = vec![0f32; w * w];
    let c = w as f32 * 0.5;
    let rr = n as f32 * 0.48;
    for y in 0..w {
        for x in 0..w {
            let dx = x as f32 + 0.5 - c;
            let dy = y as f32 + 0.5 - c;
            if dx * dx + dy * dy < rr * rr {
                mask[y * w + x] = 1.0;
            }
        }
    }
    let win = (2 * blur_r + 1) as f32; // 9
    for _pass in 0..3 {
        // horizontal pass: mask -> tmp
        for y in 0..w {
            let mut acc = 0f32;
            let row = y * w;
            for i in 0..=blur_r {
                if i < w {
                    acc += mask[row + i];
                }
            }
            for x in 0..w {
                tmp[row + x] = acc / win;
                let out = if x >= blur_r { x - blur_r } else { 0 };
                let in_i = (x + blur_r + 1).min(w - 1);
                if x + blur_r + 1 < w {
                    acc += mask[row + in_i] - mask[row + out];
                } else {
                    acc -= mask[row + out];
                }
            }
        }
        // vertical pass: tmp -> mask
        for x in 0..w {
            let mut acc = 0f32;
            for i in 0..=blur_r {
                if i < w {
                    acc += tmp[i * w + x];
                }
            }
            for y in 0..w {
                mask[y * w + x] = acc / win;
                let out = if y >= blur_r { y - blur_r } else { 0 };
                let in_i = (y + blur_r + 1).min(w - 1);
                if y + blur_r + 1 < w {
                    acc += tmp[in_i * w + x] - tmp[out * w + x];
                } else {
                    acc -= tmp[out * w + x];
                }
            }
        }
    }
    let mut px = vec![0i32; w * w];
    for i in 0..w * w {
        let a = (mask[i] * 120.0 + 0.5) as i32;
        px[i] = argb(a, 0, 0, 0);
    }
    px
}

/// `RootFont.render`: flat [start, end, ...] UTF-16 index pairs of runs of
/// U+F0000..=U+F0FFF (the 98WB-0 radical glyphs).
pub fn pua_spans(text: &str) -> Vec<i32> {
    let mut out: Vec<i32> = Vec::new();
    let mut pos: i32 = 0;
    let mut run_start: Option<i32> = None;
    for ch in text.chars() {
        let cp = ch as u32;
        let in_pua = (0xF0000..=0xF0FFF).contains(&cp);
        if in_pua {
            if run_start.is_none() {
                run_start = Some(pos);
            }
        } else if let Some(st) = run_start.take() {
            out.push(st);
            out.push(pos);
        }
        pos += ch.len_utf16() as i32;
    }
    if let Some(st) = run_start {
        out.push(st);
        out.push(pos);
    }
    out
}

/// `FlexCandidateView.sizeCacheKey`: 64-bit cache key.
/// `tf_id` is `System.identityHashCode(Typeface)` (0 for null); the float
/// arguments arrive as `Float.floatToIntBits` values.
pub fn size_cache_key(
    s: &str,
    tf_id: i32,
    base_bits: i32,
    sd_bits: i32,
    max_text_w: i32,
) -> i64 {
    let mut h: i64 = 0x9E37_79B9_7F4A_7C15u64 as i64;
    let mut len: i64 = 0;
    for c in s.encode_utf16() {
        h = h.wrapping_mul(31).wrapping_add(c as i64);
        len += 1;
    }
    h = h.wrapping_mul(31).wrapping_add(len);
    h = h.wrapping_mul(31).wrapping_add(tf_id as i64);
    h = h.wrapping_mul(31).wrapping_add(base_bits as i64);
    h = h.wrapping_mul(31).wrapping_add(sd_bits as i64);
    h = h.wrapping_mul(31).wrapping_add(max_text_w as i64);
    h
}

#[cfg(test)]
mod tests {
    use super::*;

    const fn a(v: u32) -> i32 {
        v as i32
    }

    /// FNV-1a 64 over the little-endian bytes of an int array (same loop as
    /// the Java golden harness).
    fn fnv(vals: &[i32]) -> u64 {
        let mut h: u64 = 0xcbf2_9ce4_8422_2325;
        for &v in vals {
            let u = v as u32;
            for sh in (0..32).step_by(8) {
                h ^= ((u >> sh) & 0xFF) as u64;
                h = h.wrapping_mul(0x100_0000_01b3);
            }
        }
        h
    }

    #[test]
    fn ball_texture_golden_pixels_and_checksums() {
        assert_eq!(
            ball_pixels(4),
            vec![
                a(0x0), a(0xFFFFFFFF), a(0xFFFAFAFA), a(0x0),
                a(0xFFFFFFFF), a(0xFFFFFFFF), a(0xFFFFFFFF), a(0xFFC0C0C0),
                a(0xFFECECEC), a(0xFFFFFFFF), a(0xFFDBDBDB), a(0xFFABABAB),
                a(0x0), a(0xFFC7C7C7), a(0xFFB2B2B2), a(0x0),
            ]
        );
        assert_eq!(ball_pixels(0).len(), 0);
        assert_eq!(ball_pixels(-3).len(), 0);
        let b8 = ball_pixels(8);
        assert_eq!((b8.len(), fnv(&b8)), (64, 0x4675_93B5_4B36_0163));
        let b48 = ball_pixels(48);
        assert_eq!((b48.len(), fnv(&b48)), (2304, 0x6B14_423A_7BC0_A031));
        let b96 = ball_pixels(96);
        assert_eq!((b96.len(), fnv(&b96)), (9216, 0x7D67_51E8_B6DE_27B8));
        assert_eq!(b96[0], 0);
        assert_eq!(b96[48 * 96 + 48], a(0xFFFFFFFF));
        assert_eq!(b96[9215], 0);
    }

    #[test]
    fn shadow_texture_golden_checksums_and_samples() {
        let s4 = shadow_pixels(4);
        assert_eq!((s4.len(), fnv(&s4)), (576, 0xDC97_7CCA_7AC5_D745));
        assert_eq!(s4[12 * 24 + 12], a(0x0A000000));
        let s48 = shadow_pixels(48);
        assert_eq!((s48.len(), fnv(&s48)), (4624, 0x2C6D_809A_5D89_E2A5));
        let s96 = shadow_pixels(96);
        assert_eq!((s96.len(), fnv(&s96)), (13456, 0x31B4_E698_701A_5C25));
        let w = 116usize;
        assert_eq!(s96[0], 0);
        assert_eq!(s96[(w / 2) * w + w / 2], a(0x78000000));
        assert_eq!(s96[(w / 2 + 10) * w + w / 2], a(0x78000000));
        assert_eq!(shadow_pixels(0).len(), 0);
    }

    #[test]
    fn pua_spans_golden_cases_from_java() {
        let cp = |v: u32| char::from_u32(v).unwrap();
        assert_eq!(pua_spans(""), Vec::<i32>::new());
        assert_eq!(pua_spans("abc"), Vec::<i32>::new());
        assert_eq!(pua_spans("中文"), Vec::<i32>::new());
        assert_eq!(pua_spans(&cp(0xF0000).to_string()), vec![0, 2]);
        let c4 = format!("a{}{}b", cp(0xF0001), cp(0xF0002));
        assert_eq!(pua_spans(&c4), vec![1, 5]);
        let c5 = format!("中{}a", cp(0xF0010));
        assert_eq!(pua_spans(&c5), vec![1, 3]);
        let c6 = format!("{}a{}", cp(0xF0000), cp(0xF0FFF));
        assert_eq!(pua_spans(&c6), vec![0, 2, 3, 5]);
        let c7 = format!("{}{}", cp(0xF0FFF), cp(0xF1000));
        assert_eq!(pua_spans(&c7), vec![0, 2]);
        let c8 = format!("{}{}x", cp(0xEFFFF), cp(0xF0000));
        assert_eq!(pua_spans(&c8), vec![2, 4]);
    }

    #[test]
    fn size_cache_key_golden_vectors_from_java() {
        assert_eq!(
            size_cache_key("", 0, 26.0f32.to_bits() as i32, 2.75f32.to_bits() as i32, 400) as u64,
            0x6315_E977_0F58_CA9B
        );
        assert_eq!(
            size_cache_key("中国", 123456, 28.0f32.to_bits() as i32, 3.0f32.to_bits() as i32, 300) as u64,
            0xF53D_BD14_00A4_8FC9
        );
        assert_eq!(
            size_cache_key("abc", -7, 13.5f32.to_bits() as i32, 1.0f32.to_bits() as i32, 100) as u64,
            0xB277_C32D_260F_2441
        );
        assert_eq!(
            size_cache_key("汉字abc123", -1, 0.1f32.to_bits() as i32, 2.5f32.to_bits() as i32, 1234) as u64,
            0x3749_FA0E_C085_2E95
        );
        // Float.floatToIntBits(Float.NaN) canonical bit pattern
        assert_eq!(
            size_cache_key("x", i32::MIN, 0, 0x7FC0_0000u32 as i32, 0) as u64,
            0xFFA6_EC70_0073_FA5E
        );
    }
}

/// v6.6.915: `FlexCandidateView.applyCell` badge palette — state index
/// (0 normal, 1 highlighted, 2 dim) -> (chip background ARGB, text ARGB),
/// plus the badge font size (sp) for that state.
pub fn badge_style(state: i32) -> (i32, i32, i32) {
    match state {
        2 => (0xFF2A3240u32 as i32, 0xFF8A94A3u32 as i32, 10),
        1 => (0xFF3A72C8u32 as i32, 0xFFE8F0FFu32 as i32, 11),
        _ => (0xFF244B86u32 as i32, 0xFFC8D8EEu32 as i32, 11),
    }
}

/// v6.6.915: `FlexCandidateView.applyCell` glow — (color, radiusDp) pair for
/// the candidate text halo (highlighted = brighter + 2dp, else 1dp).
pub fn cand_glow(highlighted: bool) -> (i32, i32) {
    if highlighted { (0xE6F2F8u32 as i32, 2) } else { (0xCCF2F8u32 as i32, 1) }
}

/// v6.6.915: `KeySkin.skeuoStack` — the face cap colours: top = base lifted
/// 1.10*faceFactor, bottom = base darkened 0.80 (function) / 0.84 * faceFactor.
/// `base` is the skeuo base ARGB; returns (top, bottom).
pub fn skuo_face_pair(base: i32, face_factor: f32, function: bool) -> (i32, i32) {
    let top_f = 1.10f32 * face_factor;
    let bot_f = (if function { 0.80f32 } else { 0.84f32 }) * face_factor;
    (
        crate::keyskin::manipulate(base, top_f),
        crate::keyskin::manipulate(base, bot_f),
    )
}

/// v6.6.915: `KeySkin.skeuoStack` — element geometry for one key cap:
/// [shadowInset, lightInset, faceInset, sheenTop, sheenBottom] from the
/// elevation `e` (px). All values are px insets in layer order.
pub fn skuo_stack_insets(e: i32) -> [i32; 5] {
    let half = (e / 2).max(1);
    let sheen_bottom = ((e as f32) * 1.2f32) as i32;
    [e, e, half, half + 1, (half + 1).max(sheen_bottom)]
}

/// v6.6.915: `KeySkin.skeuoStack` — the four layer colours: shadow, light,
/// face stroke and sheen top, derived from (shadowA, lightA, base, e, density).
pub fn skuo_stack_colors(shadow_a: i32, light_a: i32, base: i32,
                         face_factor: f32, function: bool) -> (i32, i32, i32, i32) {
    let sh = shadow_a.clamp(0, 255);
    let li = light_a.clamp(0, 255);
    let (top, _bottom) = skuo_face_pair(base, face_factor, function);
    (
        argb(sh, 0x12, 0x1B, 0x26),
        argb(li, 0xDB, 0xE2, 0xE9),
        top,
        argb(140, 0xDB, 0xE2, 0xE9),
    )
}

#[cfg(test)]
mod badge_skuo_tests {
    use super::*;

    #[test]
    fn badge_style_states() {
        assert_eq!(badge_style(0), (0xFF244B86u32 as i32, 0xFFC8D8EEu32 as i32, 11));
        assert_eq!(badge_style(1), (0xFF3A72C8u32 as i32, 0xFFE8F0FFu32 as i32, 11));
        assert_eq!(badge_style(2), (0xFF2A3240u32 as i32, 0xFF8A94A3u32 as i32, 10));
        assert_eq!(cand_glow(true), (0xE6F2F8u32 as i32, 2));
        assert_eq!(cand_glow(false), (0xCCF2F8u32 as i32, 1));
    }

    #[test]
    fn skuo_stack_math() {
        assert_eq!(skuo_stack_insets(0), [0, 0, 1, 2, 2]);
        assert_eq!(skuo_stack_insets(4), [4, 4, 2, 3, 4]);
        assert_eq!(skuo_stack_insets(20), [20, 20, 10, 11, 24]);
        let (sh, li, stroke, sheen) = skuo_stack_colors(64, 36, 0xFFCFD9E2u32 as i32, 1.0, false);
        assert_eq!(sh, argb(64, 0x12, 0x1B, 0x26));
        assert_eq!(li, argb(36, 0xDB, 0xE2, 0xE9));
        assert_eq!(sheen, argb(140, 0xDB, 0xE2, 0xE9));
        assert_eq!(stroke, crate::keyskin::manipulate(0xFFCFD9E2u32 as i32, 1.10));
        // function cap darkens the bottom more
        let (t1, b1) = skuo_face_pair(0xFFCFD9E2u32 as i32, 1.0, false);
        let (t2, b2) = skuo_face_pair(0xFFCFD9E2u32 as i32, 1.0, true);
        assert_eq!(t1, t2);
        assert_ne!(b1, b2);
        assert_eq!(b1, crate::keyskin::manipulate(0xFFCFD9E2u32 as i32, 0.84));
        assert_eq!(b2, crate::keyskin::manipulate(0xFFCFD9E2u32 as i32, 0.80));
    }
}
