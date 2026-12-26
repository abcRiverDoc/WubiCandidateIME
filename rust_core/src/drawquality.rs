//! v4.1.11 (Rust 化): adaptive candidate draw-quality controller.
//!
//! Mirrors `DrawQuality.java` (desktop `d2d.cpp` quality controller):
//!   * EMA 0.8/0.2 over draw time in ms; samples outside 0..=250 ms ignored;
//!   * inert for the first 12 frames (WARMUP);
//!   * drop to reduced quality when ema > 12 ms with a 45-frame cooldown;
//!   * return to full quality when ema < 6 ms with a 20-frame cooldown;
//!   * a cooldown frame still updates the EMA, then resets `frames`.
//!
//! The process-wide background flag (`enabled`) and the `KeySkin` callback
//! stay in Java; this module owns only the controller numbers.

use std::sync::{Mutex, MutexGuard, OnceLock};

const ALPHA: f32 = 0.2;
const WARMUP: i32 = 12;
const DOWN_MS: f32 = 12.0;
const UP_MS: f32 = 6.0;
const DOWN_COOL: i32 = 45;
const UP_COOL: i32 = 20;
const MAX_MS: f32 = 250.0;

#[derive(Clone, Copy)]
struct State {
    ema_ms: f32,
    frames: i32,
    cool: i32,
    level: i32,
}

impl Default for State {
    fn default() -> Self {
        State {
            ema_ms: -1.0,
            frames: 0,
            cool: 0,
            level: 0,
        }
    }
}

static STATE: OnceLock<Mutex<State>> = OnceLock::new();

fn lock() -> MutexGuard<'static, State> {
    match STATE.get_or_init(|| Mutex::new(State::default())).lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    }
}

/// Feed one candidate draw duration in nanoseconds; returns the new level.
pub fn note(nanos: i64) -> i32 {
    let mut st = lock();
    let ms = nanos as f32 / 1_000_000.0;
    if ms < 0.0 || ms > MAX_MS {
        return st.level;
    }
    if st.ema_ms < 0.0 {
        st.ema_ms = ms;
    } else {
        st.ema_ms = st.ema_ms * (1.0 - ALPHA) + ms * ALPHA;
    }
    st.frames += 1;
    if st.cool > 0 {
        st.cool -= 1;
        st.frames = 0;
        return st.level;
    }
    if st.frames < WARMUP {
        return st.level;
    }
    if st.level == 0 && st.ema_ms > DOWN_MS {
        st.level = 1;
        st.cool = DOWN_COOL;
        st.frames = 0;
    } else if st.level == 1 && st.ema_ms < UP_MS {
        st.level = 0;
        st.cool = UP_COOL;
        st.frames = 0;
    }
    st.level
}

pub fn ema() -> f32 {
    lock().ema_ms
}

pub fn level() -> i32 {
    lock().level
}

pub fn reset() {
    *lock() = State::default();
}

#[cfg(test)]
mod tests {
    use super::*;

    // Tests mutate the process-wide slot, so serialise them on one mutex.
    static TEST_LOCK: Mutex<()> = Mutex::new(());

    fn ms(v: f64) -> i64 {
        (v * 1_000_000.0) as i64
    }

    #[test]
    fn ema_alpha_and_ignored_samples() {
        let _g = TEST_LOCK.lock().unwrap();
        reset();
        assert_eq!(ema(), -1.0);
        // First valid sample initialises the EMA directly.
        assert_eq!(note(ms(10.0)), 0);
        assert!((ema() - 10.0).abs() < 1e-4);
        // 0.8 * 10 + 0.2 * 20 = 12.0
        note(ms(20.0));
        assert!((ema() - 12.0).abs() < 1e-4);
        // Out-of-range samples are ignored (negative / > 250 ms).
        note(ms(-1.0));
        note(ms(300.0));
        assert!((ema() - 12.0).abs() < 1e-4);
        // Boundary 250 ms is accepted; 250.001 is not.
        note(ms(250.0));
        let e1 = ema();
        assert!(e1 > 12.0);
        note(250_000_000 + 1_000);
        assert_eq!(ema(), e1);
    }

    #[test]
    fn warmup_is_inert_then_drops_level_with_cooldown() {
        let _g = TEST_LOCK.lock().unwrap();
        reset();
        // 11 slow frames: still 0.
        for _ in 0..11 {
            assert_eq!(note(ms(50.0)), 0);
        }
        // 12th frame crosses WARMUP with ema ~ 50 ms > 12 -> level 1.
        assert_eq!(note(ms(50.0)), 1);
        assert_eq!(level(), 1);

        // Cooldown: 45 frames still report level 1 (frames reset each time),
        // then 12 warm frames of 1 ms bring ema < 6 -> level 0.
        for i in 0..45 {
            assert_eq!(note(ms(1.0)), 1, "cooldown frame {}", i);
        }
        let mut flipped = false;
        for i in 0..12 {
            let lv = note(ms(1.0));
            if lv == 0 {
                flipped = true;
                assert!(i >= 10, "flipped too early at warm frame {}", i);
                break;
            }
        }
        assert!(flipped, "level should return to 0 after cooldown + warmup");
        assert_eq!(level(), 0);
    }

    #[test]
    fn reset_clears_all_state() {
        let _g = TEST_LOCK.lock().unwrap();
        reset();
        for _ in 0..13 {
            note(ms(80.0));
        }
        assert_eq!(level(), 1);
        reset();
        assert_eq!(level(), 0);
        assert_eq!(ema(), -1.0);
        // After reset the controller is inert again for the first 11 frames.
        for _ in 0..11 {
            assert_eq!(note(ms(80.0)), 0);
        }
        assert_eq!(note(ms(80.0)), 1);
    }
}
