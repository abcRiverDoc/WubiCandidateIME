//! v6.6.893: ChenQiao-style "语句提示" (sentence hint) policy.
//!
//! Inspired by 智能陈桥 (CN1304077A / CN102193642A) and modern two-channel
//! IME design (LeanType / TinyRime / Pinyin-flighter):
//!   * FAST path: an in-memory dynamic sentence bank learned from this
//!     session's committed text, ranked by frequency + recency, matched by
//!     prefix -> suffix hint (0 ms, no disk, no network, cleared on private
//!     input);
//!   * SLOW path: the existing on-device AI completion, converted into a
//!     suffix hint by stripping the leading current candidate, so the hint
//!     generalises beyond sentences the user has typed before.
//!
//! Pure Rust, std only; every rule is unit-tested on the host and reached
//! from Java through PolicyNative.

/// Maximum characters shown in a single hint suffix.
pub const HINT_MAX_LEN: usize = 16;
/// Maximum characters of committed text used as a bank lookup prefix.
pub const PREFIX_MAX_LEN: usize = 12;
/// Minimum characters of a committed segment worth learning.
pub const SEGMENT_MIN_LEN: usize = 2;
/// Maximum characters of a committed segment stored.
pub const SEGMENT_MAX_LEN: usize = 24;

#[inline]
fn is_cjk(c: char) -> bool {
    ('\u{4e00}'..='\u{9fff}').contains(&c)
}

#[inline]
fn is_content(c: char) -> bool {
    is_cjk(c) || c.is_alphanumeric()
}

/// Split committed text into sentence segments on any non-content char and
/// return the trailing 2..=24 chars of each segment as learnable units.
/// Short / purely numeric fragments are ignored so the bank stays useful.
pub fn commit_segments(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    for c in text.chars().chain(std::iter::once('\n')) {
        if is_content(c) {
            cur.push(c);
            continue;
        }
        let chars: Vec<char> = cur.chars().collect();
        if chars.len() >= SEGMENT_MIN_LEN {
            let tail: Vec<char> = if chars.len() > SEGMENT_MAX_LEN {
                chars[chars.len() - SEGMENT_MAX_LEN..].to_vec()
            } else {
                chars
            };
            let s: String = tail.into_iter().collect();
            let cjk = s.chars().filter(|&c| is_cjk(c)).count();
            if cjk >= SEGMENT_MIN_LEN {
                out.push(s);
            }
        }
        cur.clear();
    }
    out
}

/// Last 1..=12 content characters of committed text, used as the bank key.
pub fn lookup_prefix(text: &str) -> String {
    let chars: Vec<char> = text.chars().filter(|&c| is_content(c)).collect();
    let take = chars.len().min(PREFIX_MAX_LEN);
    if take == 0 {
        return String::new();
    }
    chars[chars.len() - take..].iter().collect()
}

/// Pick the best suffix from `entries` (each formatted as `"hits\ttext"`,
/// ordered most-recent-first). Rank: hits descending, then longer matched
/// text, then recency (stable order). Returns ONLY the suffix after `prefix`,
/// capped at `max_len`, or None when there is no useful continuation.
pub fn best_suffix(entries: &[String], prefix: &str, max_len: usize) -> Option<String> {
    if prefix.is_empty() {
        return None;
    }
    let cap = max_len.max(2).min(HINT_MAX_LEN);
    let mut best: Option<(u32, usize, usize, String)> = None;
    for (order, row) in entries.iter().enumerate() {
        let mut parts = row.splitn(2, '\t');
        let hits = parts.next()?.parse::<u32>().unwrap_or(1);
        let text = match parts.next() {
            Some(t) => t,
            None => continue,
        };
        if text.len() <= prefix.len() || !text.starts_with(prefix) {
            continue;
        }
        let suffix: String = text[prefix.len()..].chars().take(cap).collect();
        if suffix.chars().filter(|&c| is_cjk(c)).count() < 2 {
            continue;
        }
        let len = suffix.chars().count();
        let replace = match best {
            None => true,
            Some((bh, bl, _, _)) => hits > bh || (hits == bh && len > bl),
        };
        if replace {
            best = Some((hits, len, order, suffix));
        }
    }
    best.map(|(_, _, _, s)| s)
}

/// Convert an AI continuation line into a suffix hint. The model is asked to
/// start from the current candidate, so stripping that leading candidate (or
/// the committed prefix) yields ChenQiao's "浅红色剩余部分".
pub fn strip_leading(line: &str, candidate: &str) -> Option<String> {
    let trimmed = line.trim_matches(|c: char| (c as u32) <= 0x20);
    if trimmed.is_empty() {
        return None;
    }
    let rest = if !candidate.is_empty() && trimmed.starts_with(candidate) {
        &trimmed[candidate.len()..]
    } else {
        trimmed
    };
    // Drop leading punctuation the model may have inserted before the suffix.
    let rest = rest.trim_start_matches(|c: char| !(is_content(c)));
    let suffix: String = rest.chars().take(HINT_MAX_LEN).collect();
    if suffix.chars().filter(|&c| is_cjk(c)).count() < 2 {
        return None;
    }
    Some(suffix)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn segments_and_prefix() {
        assert_eq!(commit_segments("今天下午开会，明天上午提交方案。"),
                   vec!["今天下午开会", "明天上午提交方案"]);
        assert!(commit_segments("123").is_empty());
        assert_eq!(lookup_prefix("我们明天下午开会"), "我们明天下午开会");
        let long: String = "字".chars().cycle().take(30).collect();
        assert_eq!(lookup_prefix(&long).chars().count(), PREFIX_MAX_LEN);
    }

    #[test]
    fn best_suffix_ranks_frequency_and_recency() {
        let rows = vec![
            "1\t我爱我的祖国".to_string(),
            "3\t我爱我的祖国山河".to_string(),
            "3\t我爱我的家人".to_string(),
        ];
        assert_eq!(best_suffix(&rows, "我爱", 16), Some("我的祖国山河".to_string()));
        assert_eq!(best_suffix(&rows, "你爱", 16), None);
        assert_eq!(best_suffix(&rows, "", 16), None);
    }

    #[test]
    fn strip_leading_ai_completion() {
        assert_eq!(strip_leading("我是学生，今天下午开会", "我是"),
                   Some("学生，今天下午开会".to_string()));
        assert_eq!(strip_leading("我是", "我是"), None);
        assert_eq!(strip_leading("、今天下午开会", "我是"),
                   Some("今天下午开会".to_string()));
    }
}
