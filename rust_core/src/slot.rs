//! v6.6.907: one process-wide `Option<T>` slot behind a poison-tolerant mutex.
//!
//! `english`, `pinyin`, `sentence`, `symbolcand` and `zhuyin` each hand-wrote
//! `OnceLock<Mutex<Option<T>>>` + `match lock() { Ok(g) => g, Err(e) =>
//! e.into_inner() }` boilerplate. The poisoned-mutex fallback matters: a panic
//! inside one loader must never wedge the IME input loop for everyone else.

use std::sync::{Mutex, MutexGuard, OnceLock};

/// A lazily-initialised, poison-tolerant `Option<T>` slot.
/// `T` is typically an `XxxIndex` / `Dictionary` / `SymbolTable`.
pub struct GlobalSlot<T> {
    cell: OnceLock<Mutex<Option<T>>>,
}

impl<T> GlobalSlot<T> {
    pub const fn new() -> Self {
        GlobalSlot {
            cell: OnceLock::new(),
        }
    }

    fn mutex(&self) -> &Mutex<Option<T>> {
        self.cell.get_or_init(|| Mutex::new(None))
    }

    /// Lock and return the guard; a poisoned mutex is recovered rather than
    /// propagating the panic into a JNI call.
    pub fn lock(&self) -> MutexGuard<'_, Option<T>> {
        match self.mutex().lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        }
    }

    /// Replace the stored value (accepts `None`, e.g. to unload).
    pub fn store(&self, value: Option<T>) {
        *self.lock() = value;
    }

    /// Run `f` against the stored value, returning `None` when empty.
    pub fn with<R>(&self, f: impl FnOnce(&T) -> R) -> Option<R> {
        let guard = self.lock();
        guard.as_ref().map(f)
    }
}

impl<T> Default for GlobalSlot<T> {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn store_then_read() {
        static SLOT: GlobalSlot<u32> = GlobalSlot::new();
        assert_eq!(SLOT.with(|v| *v), None);
        SLOT.store(Some(7));
        assert_eq!(SLOT.with(|v| *v), Some(7));
        SLOT.store(None);
        assert_eq!(SLOT.with(|v| *v), None);
    }
}
