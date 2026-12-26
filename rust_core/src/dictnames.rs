//! v4.1.13 (Rust 化): `DictLookup` name-list helpers.
//!
//! Mirrors `DictLookup.java` unit-for-unit:
//!   * `split_names`: split on `\n`, trim (Java trim), drop empties;
//!   * `join_names`: join with `\n`;
//!   * `order_names`: user's explicit order first (unknown names ignored,
//!     duplicates consumed once), then the remaining names sorted;
//!   * `set_disabled`: append when disabling and absent, remove first match
//!     when re-enabling;
//!   * `move_name`: swap with index + delta; out-of-range -> `None` (no-op).

fn trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

/// Java splitNames(raw): `raw.split("\n")`, trim each, drop empties.
pub fn split_names(raw: &str) -> Vec<String> {
    if raw.is_empty() {
        return Vec::new();
    }
    raw.split('\n')
        .map(trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
        .collect()
}

/// Java joinNames: names joined with '\n'.
pub fn join_names(names: &[String]) -> String {
    names.join("\n")
}

/// Lookup order: explicit order first, then remaining names sorted.
pub fn order_names(all: &[String], order: &[String]) -> Vec<String> {
    // LinkedHashMap-like uniqueness in first-seen order.
    let mut remaining: Vec<String> = Vec::new();
    for n in all {
        if !remaining.iter().any(|x| x == n) {
            remaining.push(n.clone());
        }
    }
    let mut out: Vec<String> = Vec::new();
    for n in order {
        if let Some(pos) = remaining.iter().position(|x| x == n) {
            out.push(remaining.remove(pos));
        }
    }
    remaining.sort();
    out.extend(remaining);
    out
}

/// Java setDisabled list update.
pub fn set_disabled(cur: &[String], name: &str, disabled: bool) -> Vec<String> {
    let mut out: Vec<String> = cur.to_vec();
    if disabled {
        if !out.iter().any(|x| x == name) {
            out.push(name.to_string());
        }
    } else if let Some(pos) = out.iter().position(|x| x == name) {
        out.remove(pos);
    }
    out
}

/// Java moveDict: swap `name` with `name + delta`; `None` = invalid move.
pub fn move_name(names: &[String], name: &str, delta: i32) -> Option<Vec<String>> {
    let i = names.iter().position(|x| x == name)? as i64;
    let j = i + delta as i64;
    if j < 0 || j >= names.len() as i64 {
        return None;
    }
    let mut out = names.to_vec();
    out.swap(i as usize, j as usize);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn split_and_join_names() {
        assert_eq!(split_names("a.db\n\n b.db \r\nc.db\n"), v(&["a.db", "b.db", "c.db"]));
        assert!(split_names("").is_empty());
        assert!(split_names("\n  \n").is_empty());
        assert_eq!(join_names(&v(&["a", "b"])), "a\nb");
        assert_eq!(join_names(&[]), "");
        assert_eq!(split_names(&join_names(&v(&["x", "y"]))), v(&["x", "y"]));
    }

    #[test]
    fn order_names_explicit_then_sorted_rest() {
        let all = v(&["c.db", "a.db", "b.db"]);
        assert_eq!(
            order_names(&all, &v(&["b.db", "missing.db", "b.db"])),
            v(&["b.db", "a.db", "c.db"])
        );
        // Empty order -> alphabetical.
        assert_eq!(order_names(&all, &[]), v(&["a.db", "b.db", "c.db"]));
        // Full explicit order is preserved as given.
        assert_eq!(
            order_names(&all, &v(&["c.db", "b.db", "a.db"])),
            v(&["c.db", "b.db", "a.db"])
        );
        // Duplicate entries in `all` collapse like a LinkedHashMap.
        let dup = v(&["b.db", "a.db", "b.db"]);
        assert_eq!(order_names(&dup, &[]), v(&["a.db", "b.db"]));
        assert!(order_names(&[], &v(&["a"])).is_empty());
    }

    #[test]
    fn set_disabled_adds_once_and_removes() {
        let cur = v(&["a.db"]);
        assert_eq!(set_disabled(&cur, "b.db", true), v(&["a.db", "b.db"]));
        assert_eq!(set_disabled(&cur, "a.db", true), v(&["a.db"]));
        assert_eq!(set_disabled(&cur, "a.db", false), Vec::<String>::new());
        assert_eq!(set_disabled(&cur, "missing.db", false), v(&["a.db"]));
        // Duplicate removal removes only the first occurrence (ArrayList.remove).
        let dup = v(&["x", "y", "x"]);
        assert_eq!(set_disabled(&dup, "x", false), v(&["y", "x"]));
    }

    #[test]
    fn move_name_swaps_or_declines() {
        let names = v(&["a", "b", "c"]);
        assert_eq!(move_name(&names, "b", -1), Some(v(&["b", "a", "c"])));
        assert_eq!(move_name(&names, "b", 1), Some(v(&["a", "c", "b"])));
        assert_eq!(move_name(&names, "a", -1), None);
        assert_eq!(move_name(&names, "c", 1), None);
        assert_eq!(move_name(&names, "missing", 1), None);
        assert_eq!(move_name(&names, "a", 0), Some(v(&["a", "b", "c"])));
    }
}
