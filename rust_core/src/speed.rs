//! v4.1.13 (Rust 化): `SpeedMeter` typing-speed state machine.
//!
//! Mirrors `SpeedMeter.java` unit-for-unit:
//!   * `note(n, now)`: n <= 0 ignored; first sample seeds first_at; every
//!     char appends a timestamp; `prune` drops entries older than 10 s and
//!     caps the deque at 2000;
//!   * `idle_for(now)`: last_at == 0 -> i64::MAX else now - last_at;
//!   * `brief_both(now)`: "cur/avg 字/分" (cur = hits*60000/10000 rounded,
//!     avg = chars*60000/span rounded, span = max(3000, last-first));
//!   * `detail(now)`: the long Chinese readout (same numbers + the brief).
//!
//! Privacy boundary kept: only counts and timestamps live in RAM, nothing is
//! persisted or leaves the process. Java keeps its own fields only for the
//! frozen fallback path (used when the native library is unavailable).

use std::collections::VecDeque;
use std::sync::{Mutex, MutexGuard, OnceLock};

const WINDOW_MS: i64 = 10_000;
const MIN_SPAN_MS: i64 = 3_000;
const MAX_HITS: usize = 2000;

#[derive(Default)]
struct State {
    hits: VecDeque<i64>,
    chars: i64,
    first_at: i64,
    last_at: i64,
}

static STATE: OnceLock<Mutex<State>> = OnceLock::new();

fn lock() -> MutexGuard<'static, State> {
    match STATE.get_or_init(|| Mutex::new(State::default())).lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    }
}

fn prune(st: &mut State, now: i64) {
    while let Some(&front) = st.hits.front() {
        if now - front > WINDOW_MS {
            st.hits.pop_front();
        } else {
            break;
        }
    }
    while st.hits.len() > MAX_HITS {
        st.hits.pop_front();
    }
}

pub fn note(n: i32, now: i64) {
    if n <= 0 {
        return;
    }
    let mut st = lock();
    if st.first_at == 0 {
        st.first_at = now;
    }
    st.last_at = now;
    st.chars += n as i64;
    for _ in 0..n {
        st.hits.push_back(now);
    }
    prune(&mut st, now);
}

pub fn reset() {
    *lock() = State::default();
}

pub fn idle_for(now: i64) -> i64 {
    let st = lock();
    if st.last_at == 0 {
        i64::MAX
    } else {
        now - st.last_at
    }
}

fn brief_locked(st: &mut State, now: i64) -> String {
    prune(st, now);
    if st.chars == 0 {
        return "0/0 字/分".to_string();
    }
    let cur = (st.hits.len() as f64 * 60000.0 / WINDOW_MS as f64).round() as i64;
    let span = std::cmp::max(MIN_SPAN_MS, st.last_at - st.first_at);
    let avg = (st.chars as f64 * 60000.0 / span as f64).round() as i64;
    format!("{}/{} 字/分", cur, avg)
}

pub fn brief_both(now: i64) -> String {
    let mut st = lock();
    brief_locked(&mut st, now)
}

pub fn detail(now: i64) -> String {
    let mut st = lock();
    prune(&mut st, now);
    if st.chars == 0 {
        return "本次会话还没有上屏文字".to_string();
    }
    let span = std::cmp::max(MIN_SPAN_MS, st.last_at - st.first_at);
    let avg = (st.chars as f64 * 60000.0 / span as f64).round() as i64;
    let cur = (st.hits.len() as f64 * 60000.0 / WINDOW_MS as f64).round() as i64;
    let brief = brief_locked(&mut st, now);
    let sec = span / 1000;
    format!(
        "本次会话共 {} 字，用时 {} 分 {} 秒\n候选栏左侧显示「当前/平均 字/分」：{}\n平均 {} 字/分 · 最近 10 秒 {} 字/分\n（仅内存计数，不保存任何输入内容，关掉键盘即清零）",
        st.chars,
        sec / 60,
        sec % 60,
        brief,
        avg,
        cur
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    // Tests mutate the process-wide slot, so serialise them on one mutex.
    static TEST_LOCK: Mutex<()> = Mutex::new(());

    #[test]
    fn empty_state_readouts() {
        let _g = TEST_LOCK.lock().unwrap();
        reset();
        assert_eq!(idle_for(12345), i64::MAX);
        assert_eq!(brief_both(12345), "0/0 字/分");
        assert_eq!(detail(12345), "本次会话还没有上屏文字");
        // Non-positive counts are ignored.
        note(0, 1000);
        note(-3, 1000);
        assert_eq!(idle_for(12345), i64::MAX);
        assert_eq!(brief_both(12345), "0/0 字/分");
    }

    #[test]
    fn brief_and_detail_numbers() {
        let _g = TEST_LOCK.lock().unwrap();
        reset();
        note(3, 1000);
        assert_eq!(idle_for(1500), 500);
        // cur = round(3*60000/10000)=18; span=max(3000,0)=3000; avg=60
        assert_eq!(brief_both(1000), "18/60 字/分");
        let d = detail(1000);
        assert!(d.starts_with("本次会话共 3 字，用时 0 分 3 秒\n"), "{}", d);
        assert!(d.contains("「当前/平均 字/分」：18/60 字/分"), "{}", d);
        assert!(d.contains("平均 60 字/分 · 最近 10 秒 18 字/分"), "{}", d);
        assert!(d.ends_with("（仅内存计数，不保存任何输入内容，关掉键盘即清零）"));
    }

    #[test]
    fn window_prune_and_span() {
        let _g = TEST_LOCK.lock().unwrap();
        reset();
        note(2, 1000);
        note(5, 12000);
        // 1000-hit timestamps are 11000 ms old -> pruned; hits=5.
        // cur = round(5*60000/10000)=30; span=max(3000,11000)=11000; avg=round(7*60000/11000)=38
        assert_eq!(brief_both(12000), "30/38 字/分");
        let d = detail(12000);
        assert!(d.starts_with("本次会话共 7 字，用时 0 分 11 秒\n"), "{}", d);
        assert!(d.contains("平均 38 字/分 · 最近 10 秒 30 字/分"), "{}", d);
        // Full prune after the window: cur drops to 0, chars/avg stay.
        assert_eq!(brief_both(30000), "0/38 字/分");
    }

    #[test]
    fn hit_cap_and_reset() {
        let _g = TEST_LOCK.lock().unwrap();
        reset();
        note(2500, 1000);
        // Hits are capped at 2000 -> cur = 2000*60000/10000 = 12000.
        let b = brief_both(1000);
        assert_eq!(b, "12000/50000 字/分");
        reset();
        assert_eq!(idle_for(2000), i64::MAX);
        assert_eq!(brief_both(2000), "0/0 字/分");
    }
}
