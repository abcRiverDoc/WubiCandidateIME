//! Zero-allocation exact-code lookup over the prebuilt code-table index.
//!
//! Rust memory playbook applied here:
//!   * one `Vec` allocation for the whole index, held for the process lifetime
//!     (`OnceLock`), instead of per-keystroke Cursor / String allocations;
//!   * binary search + a bounded sequential read, no sorting, no HashMap build
//!     on the hot path;
//!   * `Vec<&str>` borrowing straight out of the index buffer -- zero copies
//!     of candidate text until JNI converts the few results to Java strings.
//!
//! The index is built offline by `tools/make_native_index.py` from the same
//! SQLite table, in exactly the same (code, -weight, ord) order, so results
//! are byte-for-byte identical to the Java SQL path.

use std::sync::{Arc, RwLock};

const MAGIC: &[u8; 8] = b"CYIMEIDX";
const VERSION: u32 = 1;
const HEADER: usize = 32;

// v6.6.683: hot-swappable slots. A device-rebuilt index (after the user
// deletes / reorders / adds words) must take effect IN THIS PROCESS without
// switching input methods. OnceLock could only ever be set once, so the new
// image needed a restart; an RwLock<Option<Arc<..>>> lets `reload(path)`
// atomically swap the Arc while every reader keeps its own cheap snapshot.
#[allow(dead_code)] // only the lib + Android JNI use these; bin harnesses include this file directly
static INDEX: RwLock<Option<Arc<Index>>> = RwLock::new(None);
#[allow(dead_code)] // only the lib + Android JNI use these; bin harnesses include this file directly
static PREFIX: RwLock<Option<Arc<PrefixTable>>> = RwLock::new(None);

// ---------------------------------------------------------------------------
// v4.0.95: read-only backing store for the binary index / prefix table.
//
// Host verifiers (cargo test / verify / bench) compile with ZERO dependencies
// and keep the original `Vec<u8>` path -- the `libc` crate is target-scoped to
// Android only. On-device, `Mapped` maps the file read-only via mmap: the
// 12MB index + 1.7MB prefix are no longer copied into a heap Vec at warm-up,
// so we save ~14MB of resident heap plus one full memcpy per cold start.
// Pages are faulted in on demand by the kernel, which is a good fit for the
// sparse random access of a binary-search index.
// ---------------------------------------------------------------------------

#[cfg(target_os = "android")]
struct Mmap {
    ptr: *mut std::ffi::c_void,
    len: usize,
}

// SAFETY: the mapping is PROT_READ + MAP_PRIVATE and never mutated after
// creation. Sharing `&Mmap` across threads is exactly like sharing `&[u8]`;
// moving the owning `Mmap` between threads is safe because `munmap` in Drop
// only touches this process's address space. This is the same contract
// `memmap2::Mmap` fulfils with its own unsafe impls.
#[cfg(target_os = "android")]
unsafe impl Send for Mmap {}
#[cfg(target_os = "android")]
unsafe impl Sync for Mmap {}

#[cfg(target_os = "android")]
impl Mmap {
    /// SAFETY: the caller must keep the File alive until the mapping is made
    /// and must never hand out a mutable slice. We map PROT_READ/MAP_PRIVATE
    /// only, so no writes to the underlying file are possible.
    unsafe fn open(path: &str) -> Option<Mmap> {
        let cpath = std::ffi::CString::new(path.as_bytes()).ok()?;
        let fd = libc::open(cpath.as_ptr(), libc::O_RDONLY);
        if fd < 0 { return None; }
        let len = libc::lseek(fd, 0, libc::SEEK_END);
        if len <= 0 {
            libc::close(fd);
            return None;
        }
        let ptr = libc::mmap(
            std::ptr::null_mut(), len as usize,
            libc::PROT_READ, libc::MAP_PRIVATE, fd, 0);
        libc::close(fd);  // mapping survives the fd close
        if ptr == libc::MAP_FAILED { return None; }
        Some(Mmap { ptr, len: len as usize })
    }

    #[inline]
    fn as_slice(&self) -> &[u8] {
        // SAFETY: `ptr` came from a successful mmap of `len` bytes and the
        // mapping is immutable for its whole lifetime.
        unsafe { std::slice::from_raw_parts(self.ptr as *const u8, self.len) }
    }
}

#[cfg(target_os = "android")]
impl Drop for Mmap {
    fn drop(&mut self) {
        unsafe { libc::munmap(self.ptr, self.len); }
    }
}

#[cfg(not(target_os = "android"))]
enum ByteSource {
    Owned(Vec<u8>),
}

#[cfg(target_os = "android")]
enum ByteSource {
    Owned(Vec<u8>),
    Mapped(Mmap),
}

impl ByteSource {
    #[inline]
    fn as_slice(&self) -> &[u8] {
        match self {
            ByteSource::Owned(v) => v.as_slice(),
            #[cfg(target_os = "android")]
            ByteSource::Mapped(m) => m.as_slice(),
        }
    }
}

pub struct Index {
    data: ByteSource,
    count: usize,
    pool_off: usize,
    rec_size: usize,
}

#[inline]
fn u32le(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}

#[inline]
fn u16le(b: &[u8], o: usize) -> u16 {
    u16::from_le_bytes([b[o], b[o + 1]])
}

impl Index {
    /// Host path: keep the original owned-`Vec` behaviour (zero dependencies).
    /// Android's mmap path constructs `Index` directly through `validate()`
    /// so the two routes share exactly the same header checks.
    pub fn from_bytes(data: Vec<u8>) -> Option<Index> {
        let (count, pool_off, rec_size) = Self::validate(data.as_slice())?;
        Some(Index {
            data: ByteSource::Owned(data),
            count, pool_off, rec_size,
        })
    }

    /// Shared header validation -- both the owned and mapped routes must pass
    /// the exact same checks, so a corrupt file can never behave differently.
    #[inline]
    fn validate(data: &[u8]) -> Option<(usize, usize, usize)> {
        if data.len() < HEADER || &data[..8] != MAGIC || u32le(data, 8) != VERSION {
            return None;
        }
        let count = u32le(data, 12) as usize;
        let pool_off = u32le(data, 16) as usize;
        let rec_size = u32le(data, 20) as usize;
        if rec_size < 20 || pool_off > data.len() || HEADER + count * rec_size != pool_off {
            return None;
        }
        Some((count, pool_off, rec_size))
    }

    /// Load once from the app-private file. Idempotent: a second open is a no-op.
    #[allow(dead_code)]
    pub fn open(path: &str) -> bool {
        if read_index().is_some() {
            return true;
        }
        match Self::load(path) {
            Some(idx) => install_index(idx),
            None => false,
        }
    }

    /// v6.6.683: load the image from `path` (mmap on Android, owned Vec
    /// otherwise) without touching the global slot. `None` = bad file.
    #[allow(dead_code)]
    fn load(path: &str) -> Option<Index> {
        #[cfg(target_os = "android")]
        {
            // On-device: read-only mmap, no 12MB heap copy. If mmap is
            // unavailable for any reason, fall back to the owned-Vec path so
            // behaviour is identical -- only the memory/latency profile changes.
            if let Some(m) = unsafe { Mmap::open(path) } {
                if let Some((count, pool_off, rec_size)) = Self::validate(m.as_slice()) {
                    return Some(Index {
                        data: ByteSource::Mapped(m), count, pool_off, rec_size,
                    });
                }
            }
        }
        let data = match std::fs::read(path) {
            Ok(d) => d,
            Err(_) => return None,
        };
        Index::from_bytes(data)
    }

    /// v6.6.683: hot reload. Atomically replaces the live index with the
    /// image currently on disk. On any read/validate failure the previous
    /// good index stays installed and `false` is returned.
    #[allow(dead_code)]
    pub fn reload(path: &str) -> bool {
        match Self::load(path) {
            Some(idx) => install_index(idx),
            None => false,
        }
    }

    #[inline]
    fn rec(&self, i: usize) -> &[u8] {
        let o = HEADER + i * self.rec_size;
        &self.data.as_slice()[o..o + self.rec_size]
    }

    #[inline]
    fn code_of<'a>(&self, r: &'a [u8]) -> &'a [u8] {
        let n = r[..8].iter().position(|&c| c == 0).unwrap_or(8);
        &r[..n]
    }

    /// First record whose code is >= target.
    fn lower_bound(&self, target: &[u8]) -> usize {
        let (mut lo, mut hi) = (0usize, self.count);
        while lo < hi {
            let mid = (lo + hi) / 2;
            if self.code_of(self.rec(mid)) < target {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        lo
    }

    /// Exact-code candidates, already in SQL order, capped at `limit`.
    pub fn exact(&self, code: &[u8], limit: usize) -> Vec<&str> {
        if code.is_empty() || code.len() > 8 || limit == 0 || self.count == 0 {
            return Vec::new();
        }
        let mut out: Vec<&str> = Vec::with_capacity(limit.min(64));
        let mut i = self.lower_bound(code);
        while i < self.count && out.len() < limit {
            let r = self.rec(i);
            if self.code_of(r) != code {
                break;
            }
            let off = self.pool_off + u32le(r, 8) as usize;
            let len = u16le(r, 12) as usize;
            let data = self.data.as_slice();
            if off + len <= data.len() {
                if let Ok(s) = std::str::from_utf8(&data[off..off + len]) {
                    out.push(s);
                }
            }
            i += 1;
        }
        out
    }

    /// One materialised index row, used by the native candidate pipeline.
    /// Borrows straight out of the index buffer -- no allocation for text.
    #[inline]
    fn row_at(&self, i: usize) -> Option<Row<'_>> {
        if i >= self.count { return None; }
        let r = self.rec(i);
        let off = self.pool_off + u32le(r, 8) as usize;
        let len = u16le(r, 12) as usize;
        let data = self.data.as_slice();
        if off + len > data.len() { return None; }
        Some(Row {
            text: std::str::from_utf8(&data[off..off + len]).ok()?,
            code: std::str::from_utf8(self.code_of(r)).ok()?,
        })
    }

    /// Exact-code rows in SQL order (weight DESC, ord ASC), capped at `limit`.
    pub fn exact_rows(&self, code: &[u8], limit: usize) -> Vec<Row<'_>> {
        let mut out = Vec::with_capacity(limit.min(64));
        let mut i = self.lower_bound(code);
        while i < self.count && out.len() < limit {
            if self.code_of(self.rec(i)) != code { break; }
            if let Some(row) = self.row_at(i) { out.push(row); }
            i += 1;
        }
        out
    }

    /// Prefix completion rows for the half-open range `(code, upper)`, sorted
    /// exactly like `ORDER BY LENGTH(code) ASC, weight DESC, ord ASC LIMIT n`.
    /// `upper` comes from `prefix_upper()` (same algorithm as Java's).
    pub fn prefix_rows(&self, code: &[u8], upper: &[u8], limit: usize) -> Vec<Row<'_>> {
        let cap = limit.min(64);
        if cap == 0 { return Vec::new(); }
        // Fast path: offline pre-computed top-24 table (one binary search).
        // If it is not loaded, fall through to the equivalent live scan, so a
        // missing/corrupt table can never change behaviour -- only latency.
        if let Some(pt) = get_prefix() {
            if let Some(ids) = pt.indices(code, cap, self.count) {
                return ids.iter().filter_map(|&i| self.row_at(i as usize)).collect();
            }
        }
        // Bounded top-K instead of "materialise the whole prefix range, then
        // sort". A one-letter prefix covers ~16k records; collecting + sorting
        // them cost ~900 us, which is *worse* than the SQLite query we are
        // replacing. Here we keep only the best `cap` rows in a sorted array:
        // one comparison per record, O(cap) insertions, zero per-row heap
        // growth. Stable ties (first row wins) match SQLite's index scan.
        let mut best: Vec<Slot> = Vec::with_capacity(cap + 1);
        let mut i = self.lower_bound(code);
        while i < self.count {
            let r = self.rec(i);
            let c = self.code_of(r);
            if c >= upper { break; }
            if c != code {
                // Compare the raw 24-byte record only. Building a `Row`
                // (UTF-8 validation + &str construction) for 16k records was
                // the remaining hot spot; materialise just the final <=24.
                let s = Slot {
                    len: c.len(),
                    weight: u32le(r, 16),
                    ord: u32le(r, 20),
                    idx: i,
                };
                let pos = best.partition_point(
                    |x| cmp_slot(x, &s) != std::cmp::Ordering::Greater);
                if best.len() < cap {
                    best.insert(pos, s);
                } else if pos < cap {
                    best.pop();
                    best.insert(pos, s);
                }
            }
            i += 1;
        }
        best.iter().filter_map(|s| self.row_at(s.idx)).collect()
    }

    pub fn count(&self) -> usize { self.count }
}

#[derive(Clone, Copy, Debug)]
#[allow(dead_code)]
pub struct Row<'a> {
    pub text: &'a str,
    pub code: &'a str,
}

/// Sort keys read straight from the raw record, before any text is borrowed.
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct Slot {
    len: usize,
    weight: u32,
    ord: u32,
    idx: usize,
}

/// SQL order: `LENGTH(code) ASC, weight DESC, ord ASC`.
#[inline]
#[allow(dead_code)]
fn cmp_slot(a: &Slot, b: &Slot) -> std::cmp::Ordering {
    a.len.cmp(&b.len)
        .then(b.weight.cmp(&a.weight))
        .then(a.ord.cmp(&b.ord))
}

/// Shared, immutable view for the JNI bridge. v6.6.683: returns an owned
/// `Arc<Index>` snapshot taken under a read lock, so a concurrent `reload`
/// can swap the slot without disturbing in-flight candidates.
#[allow(dead_code)]
pub fn get() -> Option<Arc<Index>> {
    INDEX.read().ok().and_then(|g| g.clone())
}

/// v6.6.683: read-only slot probe used by `open` (idempotence check).
#[allow(dead_code)]
fn read_index() -> Option<Arc<Index>> {
    INDEX.read().ok().and_then(|g| g.clone())
}

/// v6.6.683: install a freshly loaded image. Returns true only when the
/// slot now holds it. The previous mapping is dropped by the caller's old
/// `Arc` going out of scope, never by `munmap` while a reader is using it.
#[allow(dead_code)]
fn install_index(idx: Index) -> bool {
    match INDEX.write() {
        Ok(mut g) => {
            *g = Some(Arc::new(idx));
            true
        }
        // A poisoned lock must never wedge input: keep whatever is there.
        Err(_) => false,
    }
}

// ---------------------------------------------------------------------------
// Offline prefix-completion table (tools/make_prefix_table.py).
// Loading it is OPTIONAL: `prefix_rows` falls back to the live top-K scan when
// `PREFIX` is empty, which is why both paths are A/B verified.
// ---------------------------------------------------------------------------

#[allow(dead_code)]
const PFX_MAGIC: &[u8; 8] = b"CYIMEPFX";
#[allow(dead_code)]
const PFX_HEADER: usize = 32;
#[allow(dead_code)]
const PFX_UNUSED: u32 = 0xFFFF_FFFF;

#[allow(dead_code)]
pub struct PrefixTable {
    data: ByteSource,
    count: usize,
    ent_size: usize,
}

#[allow(dead_code)]
impl PrefixTable {
    pub fn from_bytes(data: Vec<u8>) -> Option<PrefixTable> {
        let (count, ent_size) = Self::validate(data.as_slice())?;
        Some(PrefixTable {
            data: ByteSource::Owned(data), count, ent_size,
        })
    }

    #[inline]
    fn validate(data: &[u8]) -> Option<(usize, usize)> {
        if data.len() < PFX_HEADER || &data[..8] != PFX_MAGIC || u32le(data, 8) != 1 {
            return None;
        }
        let count = u32le(data, 12) as usize;
        let ent_size = u32le(data, 16) as usize;
        if ent_size < 108 || PFX_HEADER + count * ent_size > data.len() {
            return None;
        }
        Some((count, ent_size))
    }

    pub fn open(path: &str) -> bool {
        if get_prefix().is_some() { return true; }
        match Self::load(path) {
            Some(t) => install_prefix(t),
            None => false,
        }
    }

    /// v6.6.683: load the prefix image without touching the global slot.
    fn load(path: &str) -> Option<PrefixTable> {
        #[cfg(target_os = "android")]
        {
            if let Some(m) = unsafe { Mmap::open(path) } {
                if let Some((count, ent_size)) = Self::validate(m.as_slice()) {
                    return Some(PrefixTable {
                        data: ByteSource::Mapped(m), count, ent_size,
                    });
                }
            }
        }
        let data = match std::fs::read(path) { Ok(d) => d, Err(_) => return None };
        PrefixTable::from_bytes(data)
    }

    /// v6.6.683: hot reload of the optional prefix table. A failed load
    /// leaves the previous table installed (never an empty/stale mix).
    #[allow(dead_code)]
    pub fn reload(path: &str) -> bool {
        match Self::load(path) {
            Some(t) => install_prefix(t),
            None => false,
        }
    }

    #[inline]
    fn entry(&self, i: usize) -> &[u8] {
        let o = PFX_HEADER + i * self.ent_size;
        &self.data.as_slice()[o..o + self.ent_size]
    }

    #[inline]
    fn key_of(e: &[u8]) -> &[u8] {
        let n = e[..8].iter().position(|&c| c == 0).unwrap_or(8);
        &e[..n]
    }

    /// `None` = table unusable for this shape (caller scans instead);
    /// `Some(empty)` = confirmed no completion exists for this prefix.
    pub fn indices(&self, code: &[u8], cap: usize, max_record: usize) -> Option<Vec<u32>> {
        if code.is_empty() || code.len() > 8 || cap == 0 { return None; }
        let (mut lo, mut hi) = (0usize, self.count);
        while lo < hi {
            let mid = (lo + hi) / 2;
            if Self::key_of(self.entry(mid)) < code { lo = mid + 1; } else { hi = mid; }
        }
        if lo >= self.count { return Some(Vec::new()); }
        let e = self.entry(lo);
        if Self::key_of(e) != code { return Some(Vec::new()); }
        // v4.0.72: a corrupt / future-format entry must never claim more
        // u32 slots than this record actually holds (u32le uses raw indexing).
        let n = (u16le(e, 8) as usize).min(cap).min((e.len() - 12) / 4);
        let mut out = Vec::with_capacity(n);
        for k in 0..n {
            let v = u32le(e, 12 + k * 4);
            if v != PFX_UNUSED && (v as usize) < max_record {
                out.push(v);
            }
        }
        Some(out)
    }

    pub fn count(&self) -> usize { self.count }
}

#[allow(dead_code)]
pub fn get_prefix() -> Option<Arc<PrefixTable>> {
    PREFIX.read().ok().and_then(|g| g.clone())
}

/// v6.6.683: install a freshly loaded prefix table (same atomic-swap rule as
/// `install_index`).
#[allow(dead_code)]
fn install_prefix(t: PrefixTable) -> bool {
    match PREFIX.write() {
        Ok(mut g) => {
            *g = Some(Arc::new(t));
            true
        }
        Err(_) => false,
    }
}
