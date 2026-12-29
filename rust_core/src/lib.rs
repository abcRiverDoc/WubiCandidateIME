//! Native 五笔 candidate core (JNI bridge).
//!
//! Three levels of take-over, all deliberately narrow and fully reversible:
//!   * `nativeExact`      -- exact-code rows only (legacy fallback).
//!   * `nativeBase`       -- exact rows + prefix completion in one call.
//!   * `nativeCandidates` -- the FULL pipeline (`pipeline::assemble`), including
//!     user overrides, learned phrases, common/extended filtering and final
//!     ordering. Needs `nativeSetUserState` first; returns null until the
//!     Java-side snapshot has been synchronized successfully.
//!
//! Degradation is two-tier (v6.6.667): the candidate pipeline still falls
//! back to `nativeBase` / SQLite when the library, index, prefix table or
//! user state is missing; pure-logic helpers migrated since v4.1.19 are
//! native-only and fail closed in Java with neutral defaults (no Java
//! reimplementation is kept).

// v6.6.922: the 16 bench/verify/check binaries include library modules via
// `#[path = ".."]`, so helpers used only by the lib/JNI path look dead there.
// Binaries and tests are developer tooling; production (cdylib/lib) code is
// unaffected. Removes the remaining dead_code/clippy noise from `--tests`.
#![allow(dead_code, clippy::too_many_arguments, clippy::needless_range_loop,
          clippy::doc_overindented_list_items, clippy::doc_lazy_continuation)]

pub mod query;
pub mod gb2312_l1;
// v66.1: zero-dependency FNV hasher for the candidate hot path.
pub mod fnv;
pub mod pipeline;
pub mod state;
pub mod cache;
// v4.0.56: the single stable façade. The JNI bridge below depends on THIS
// module only; reorganising query/pipeline/state/cache cannot change its API.
pub mod facade;
// v4.0.141: pure-logic modules migrated from Java (CalcEngine /
// AmountCandidates). Zero Android dependency; also compiled by the host
// verifier with no third-party crates.
pub mod decimal;
pub mod calc;
pub mod amount;
// v4.0.666: table-driven Traditional -> Simplified, from Java SimpConverter.
// The table is compiled in via include_str! (static authoritative asset), so
// this module is pure logic with no Android Context and no JNI table transfer.
pub mod simp;
pub mod sci;
// v4.1.2 (Rust 化 P1): pure-Rust AI policy + 五笔98整句 decoder shared with
// the desktop engine. Zero Android dependency; host tests cover the same
// vectors as tools/AiPolicyTest.java and tools/SentenceCoreTest.java.
pub mod sentence_hint;
pub mod ai_policy;
pub mod sentence;
// v4.1.6: pure-Rust pinyin reverse-lookup flat index (PinyinEngine).
pub mod pinyin;
// v4.1.8 (Rust 化 P1 余项): Rime symbol preset parser (Symbols) and the
// UTF-16 StickyNotes.sanitize filter. Pure logic, zero Android dependency.
pub mod symbols;
pub mod sticky;
// v4.1.9: pure-Rust English prefix dictionary (EnglishEngine).
pub mod english;
// v4.1.10: ClipVault plaintext byte format (serialize/deserialize).
pub mod clipvault;
// v4.1.11: remaining pure-logic modules — WubiSplit report assembly,
// WubiEncoder phrase rule and the DrawQuality adaptive controller.
pub mod wubisplit;
pub mod wubiencoder;
pub mod drawquality;
// v4.1.12: Rime schema / dict-header text parsing (RimeSchema).
pub mod rimeschema;
// v4.1.13: DictManager YAML import parsing, DictLookup name helpers and the
// SpeedMeter typing-speed state machine.
pub mod dictimport;
pub mod dictnames;
pub mod speed;
// v4.1.14: native index rebuild image builders (NativeIndexRebuilder) and
// SwipeConfig pure gesture helpers.
pub mod nativeindex;
pub mod swipe;
// v4.1.15: WubiInputMethod pure text helpers + the "/xx" symbol guide match.
pub mod textutil;
pub mod symbolcand;
// v4.1.16: DictEngine state blob encoder (mirror of state::parse_blob).
pub mod stateblob;
// v4.1.17: SchemaStore registry.json reader (strict minimal JSON parser).
pub mod registry;
// v4.1.18: GlyphFit pure float helpers (glyph-box fitting / baseline).
pub mod glyphfit;
// v4.1.20: KeySkin colour maths (hue ramp -> HSL -> ARGB, vivid loop,
// glyph colours, 3-stop ramp, channel multiply / blend).
pub mod keyskin;
// v4.1.21: scattered remaining pure helpers (visual width / badge number /
// row column ratio / 64-bit mix & hash / SQLite prefix bound / FNV code hash).
pub mod uipure;
// v4.1.22: render-side pure maths (sphere ball / shadow textures, radical
// PUA span scan, candidate size cache key).
pub mod renderutil;
// v6.6.666: keyboard page grids (KeyLayouts data) + ASR text normalisation.
pub mod keylayout;
pub mod asrtext;
pub mod candstyle;
pub mod candlayout;
pub mod followlayout;
pub mod uiutil;
pub mod predict;
pub mod zhuyin;
/// v6.6.907: shared Java-semantics helpers (java_trim / java_lines / is_cjk).
pub mod java_compat;
/// v6.6.907: shared poison-tolerant global Option<T> slot.
pub mod slot;

// ------------------------------------------------------------------
// P3: one-shot UTF-8 byte[] transport for the full candidate list.
//
// `nativeCandidates` used to return a FLAT String[] of
// `[text, code, comment, "1"/"0", ...]` -- 4 Java Strings per candidate, i.e.
// ~44 NewStringUTF calls + an object array per keystroke. That marshalling
// cost more than the Rust speed-up bought. Shipping ONE byte[] and decoding
// once on the Java side collapses the JNI allocation to a single array copy.
//
// Wire format (pure UTF-8, all separators are ASCII control chars that can
// never appear in well-formed UTF-8 continuation/lead bytes, so no escaping is
// needed for normal text -- only the three control separators themselves are
// escaped):
//   * FIELD_SEP  (0x02) separates the 4 fields of a candidate
//   * REC_SEP    (0x03) separates candidates
//   * ESC        (0x01) is the escape char: a literal 0x01/0x02/0x03 is written
//     as ESC + that byte in the output, and decoded back on the Java side.
// ------------------------------------------------------------------

const ESC: u8 = 0x01;
const FIELD_SEP: u8 = 0x02;
const REC_SEP: u8 = 0x03;

/// Serialize the assembled rows into the compact UTF-8 byte buffer described
/// above. `comment` is `&'static str` because it comes from the dictionary
/// metadata; callers with owned comments pass them as `&str` coerced.
pub fn encode_candidates(rows: &[(String, String, &str, bool)]) -> Vec<u8> {
    // Rough pre-size: a candidate is usually < 16 bytes (Chinese chars are 3
    // bytes each in UTF-8). One REC_SEP + 3 FIELD_SEPs per row.
    let mut out = Vec::with_capacity(rows.len() * 16 + 8);
    for (i, (text, code, comment, added)) in rows.iter().enumerate() {
        if i > 0 {
            out.push(REC_SEP);
        }
        push_field(&mut out, text.as_bytes());
        out.push(FIELD_SEP);
        push_field(&mut out, code.as_bytes());
        out.push(FIELD_SEP);
        push_field(&mut out, comment.as_bytes());
        out.push(FIELD_SEP);
        push_field(&mut out, if *added { b"1" } else { b"0" });
    }
    out
}

#[inline]
fn push_field(out: &mut Vec<u8>, bytes: &[u8]) {
    for &b in bytes {
        if b == ESC || b == FIELD_SEP || b == REC_SEP {
            out.push(ESC);
            out.push(b);
        } else {
            out.push(b);
        }
    }
}

/// P5 / v3.8.4: encode the assembled rows straight from their borrowed
/// `&str` fields, with ZERO intermediate allocations.
///
/// The old JNI bridge first built `Vec<(String, String, &str, bool)>` (two
/// owned String allocations per candidate, i.e. ~72 mallocs on a 36-row
/// list), then copied every byte a second time into `encode_candidates`.
/// `Cand` already borrows its text/code from the index buffer or the user
/// snapshot, so one pass over the rows fills the single output buffer.
/// Output is byte-for-byte identical (see `encode_cands_matches_*` test).
///
/// Method borrowed from the PC project's "五笔大猫性能实验": keep values
/// borrowed until the very last boundary crossing instead of materialising
/// owned copies at every stage.
pub fn encode_cands(rows: &[crate::pipeline::Cand<'_>]) -> Vec<u8> {
    let mut out = Vec::with_capacity(rows.len() * 16 + 8);
    for (i, r) in rows.iter().enumerate() {
        if i > 0 {
            out.push(REC_SEP);
        }
        push_field(&mut out, r.text.as_bytes());
        out.push(FIELD_SEP);
        push_field(&mut out, r.code.as_bytes());
        out.push(FIELD_SEP);
        push_field(&mut out, r.comment.as_bytes());
        out.push(FIELD_SEP);
        push_field(&mut out, if r.user_added { b"1" } else { b"0" });
    }
    out
}

#[cfg(test)]
mod p3_tests {
    use super::*;

    #[test]
    fn encode_decode_roundtrip() {
        // Mirror of the Java-side decoder (tools/TestP3.java) so the wire
        // format is validated end-to-end in the host test runner.
        fn decode(buf: &[u8]) -> Vec<(String, String, String, bool)> {
            let mut recs: Vec<(String, String, String, bool)> = Vec::new();
            let mut field: Vec<u8> = Vec::new();
            let mut rec: Vec<String> = Vec::new();
            let mut esc = false;
            let mut i = 0usize;
            while i < buf.len() {
                let b = buf[i];
                if esc {
                    field.push(b);          // unescaped 0x01/0x02/0x03 literal
                    esc = false;
                } else if b == ESC {
                    esc = true;
                } else if b == FIELD_SEP {
                    rec.push(String::from_utf8_lossy(&field).into_owned());
                    field.clear();
                } else if b == REC_SEP {
                    rec.push(String::from_utf8_lossy(&field).into_owned());
                    field.clear();
                    recs.push((rec[0].clone(), rec[1].clone(),
                               rec[2].clone(), rec[3] == "1"));
                    rec.clear();
                } else {
                    field.push(b);
                }
                i += 1;
            }
            if !field.is_empty() || !rec.is_empty() {
                rec.push(String::from_utf8_lossy(&field).into_owned());
                recs.push((rec[0].clone(), rec[1].clone(),
                           rec[2].clone(), rec[3] == "1"));
            }
            recs
        }

        let rows: Vec<(String, String, &str, bool)> = vec![
            ("你好".to_string(), "qvfb".to_string(), "常用", false),
            ("我们".to_string(), "trwu".to_string(), "", true),
            // Control-char torture: literal separators inside user text must
            // survive the round-trip.
            ("a\u{1}b\u{2}c\u{3}d".to_string(), "x".to_string(), "", false),
            ("🎯emoji".to_string(), "xx".to_string(), "〔自建〕", true),
        ];
        let buf = encode_candidates(&rows);
        let back = decode(&buf);
        assert_eq!(rows.len(), back.len(), "row count mismatch");
        for (a, b) in rows.iter().zip(back.iter()) {
            assert_eq!(a.0, b.0, "text mismatch");
            assert_eq!(a.1, b.1, "code mismatch");
            assert_eq!(a.2, b.2, "comment mismatch");
            assert_eq!(a.3, b.3, "flag mismatch");
        }
        // Empty list must encode to an empty buffer, not a lone REC_SEP.
        assert!(encode_candidates(&[]).is_empty());
    }

    /// The v3.8.4 zero-copy encoder MUST be byte-identical to the old one;
    /// the Java decoder is shared, so any difference would corrupt candidates.
    #[test]
    fn encode_cands_matches_encode_candidates() {
        use crate::pipeline::Cand;

        let rows: Vec<(String, String, &str, bool)> = vec![
            ("你好".to_string(), "qvfb".to_string(), "常用", false),
            ("我们".to_string(), "trwu".to_string(), "", true),
            // Control-char torture: escaped separators must survive both paths.
            ("a\u{1}b\u{2}c\u{3}d".to_string(), "x".to_string(), "", false),
            ("🎯emoji".to_string(), "xx".to_string(), "〔自建〕", true),
            ("".to_string(), "".to_string(), "", false),
        ];
        let borrowed: Vec<Cand<'static>> = vec![
            Cand { text: "你好", code: "qvfb", comment: "常用", user_added: false },
            Cand { text: "我们", code: "trwu", comment: "", user_added: true },
            Cand { text: "a\u{1}b\u{2}c\u{3}d", code: "x", comment: "", user_added: false },
            Cand { text: "🎯emoji", code: "xx", comment: "〔自建〕", user_added: true },
            Cand { text: "", code: "", comment: "", user_added: false },
        ];
        assert_eq!(encode_candidates(&rows), encode_cands(&borrowed));
        assert!(encode_cands(&[]).is_empty());
    }
}

// ---------------------------------------------------------------------------
// v4.0.73: three-layer JNI panic defence (Rust + NDK on Android Part 8 /
// fcitx5-android crash-isolation pattern).
//
//   1. panic hook -> logcat. Android discards stderr, so a tombstone only
//      says WHERE the process died, never WHY.
//   2. catch_unwind firewall at every JNI entry: a core bug costs one failed
//      call, not the process. NativeCore.java already wraps every call in
//      try/catch and returns null -> DictEngine falls back to SQLite / nativeBase.
//   3. The existing Result channel (JNI marshalling) stays OUTSIDE the closure.
//
// HARD PREREQUISITE: [profile.release] panic = "unwind". With panic = "abort"
// catch_unwind is dead code (panic aborts in place) and Rust 1.81+ aborts any
// panic escaping an extern "system" frame; Java can never catch that.
// ---------------------------------------------------------------------------
#[cfg(target_os = "android")]
mod jni_panic {
    use std::os::raw::{c_char, c_int};
    use std::sync::Once;

    #[link(name = "log")]
    extern "C" {
        fn __android_log_write(prio: c_int, tag: *const c_char,
                              text: *const c_char) -> c_int;
    }

    const TAG: &[u8] = b"cyime_core\0";
    static INSTALL: Once = Once::new();

    /// Idempotent. Installed on the first JNI entry so every core panic,
    /// caught or not, leaves a logcat line before control returns to ART.
    pub fn install() {
        INSTALL.call_once(|| {
            let previous = std::panic::take_hook();
            std::panic::set_hook(Box::new(move |info| {
                // No unwrap / no fallible CString inside a hook: a second
                // panic here would abort the process we are trying to save.
                let mut buf = Vec::with_capacity(192);
                buf.extend_from_slice(b"cyime rust panic: ");
                buf.extend_from_slice(info.to_string().as_bytes());
                buf.retain(|&b| b != 0);
                buf.push(0);
                unsafe {
                    __android_log_write(6, TAG.as_ptr() as *const c_char,
                                        buf.as_ptr() as *const c_char);
                }
                previous(info);
            }));
        });
    }
}

#[cfg(target_os = "android")]
mod bridge {
    // v4.0.56: the ONLY core import is the stable façade. No query / pipeline
    // / state / cache types are visible here any more — JNI just marshals
    // Java values in/out of `crate::facade`.
    use jni::objects::{JByteArray, JClass, JObject, JObjectArray, JPrimitiveArray, JString};
    use jni::sys::{jboolean, jbyteArray, jchar, jfloat, jint, jintArray, jlong, jobjectArray, jsize, jstring, JNI_FALSE, JNI_TRUE};
    use jni::JNIEnv;

    #[inline]
    fn clear(env: &mut JNIEnv) {
        let _ = env.exception_clear();
    }

    /// v4.0.73: firewall around the PURE-RUST façade call only. JNI marshalling
    /// stays outside: it reports failure through Result and already clears
    /// pending exceptions. On panic we return exactly the "call failed" value
    /// the Java side already treats as "fall back to SQLite / nativeBase", so
    /// functionality never depends on native code surviving a bug.
    #[inline]
    fn guarded<T, F: FnOnce() -> T>(f: F, fallback: T) -> T {
        crate::jni_panic::install();
        match std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)) {
            Ok(v) => v,
            Err(_) => fallback,
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeOpen<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        path: JString<'local>,
    ) -> jboolean {
        let p: String = match env.get_string(&path) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return JNI_FALSE;
            }
        };
        if guarded(|| crate::facade::open_index(&p), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// Load the offline prefix-completion table. Optional: failure simply
    /// disables the fast path (nativeBase then returns null).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeOpenPrefix<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        path: JString<'local>,
    ) -> jboolean {
        let p: String = match env.get_string(&path) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return JNI_FALSE;
            }
        };
        if guarded(|| crate::facade::open_prefix(&p), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// v6.6.683: hot reload of the code-table index in THIS process. A
    /// rebuilt index (after candidate delete/reorder/add) takes effect on the
    /// next keystroke, no input-method switch required. `false` = the file
    /// could not be read/validated; the previous good index stays live.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeReload<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        path: JString<'local>,
    ) -> jboolean {
        let p: String = match env.get_string(&path) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return JNI_FALSE;
            }
        };
        if guarded(|| crate::facade::reload_index(&p), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// v6.6.683: hot reload of the optional prefix-completion table.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeReloadPrefix<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        path: JString<'local>,
    ) -> jboolean {
        let p: String = match env.get_string(&path) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return JNI_FALSE;
            }
        };
        if guarded(|| crate::facade::reload_prefix(&p), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// One call replaces both SQLite queries. Returns a FLAT String[] of
    /// `[text0, code0, text1, code1, ...]`; `code == input` marks an exact
    /// hit, anything else is a prefix completion. null = caller must use SQL.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeBase<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        code: JString<'local>,
    ) -> jobjectArray {
        let c: String = match env.get_string(&code) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let rows = match guarded(|| crate::facade::base(&c), None) {
            Some(r) => r,
            None => return std::ptr::null_mut(),
        };
        let cls = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let arr: JObjectArray = match env.new_object_array(
            (rows.len() * 2) as jsize, cls, JObject::null()) {
            Ok(a) => a,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        for (i, (text, row_code)) in rows.iter().enumerate() {
            for (j, s) in [text, row_code].iter().enumerate() {
                let js = match env.new_string(s) {
                    Ok(v) => v,
                    Err(_) => {
                        clear(&mut env);
                        return std::ptr::null_mut();
                    }
                };
                if env.set_object_array_element(
                    &arr, (i * 2 + j) as jsize, &js).is_err() {
                    clear(&mut env);
                    return std::ptr::null_mut();
                }
            }
        }
        arr.into_raw() as jobjectArray
    }

    /// Explicitly disable the full-pipeline fast path (e.g. when the Java
    /// snapshot could not be serialized). Idempotent.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDisableState<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
    ) {
        guarded(|| crate::facade::disable_state(), ());
    }

    /// Refresh the native user-state snapshot. Called only when the Java
    /// snapshot changes (user-DB write or the 2s TTL), NEVER per keystroke.
    /// ANY failure disables the full-pipeline fast path until the next success,
    /// so a stale snapshot can never serve wrong candidates.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSetUserState<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        blob: JByteArray<'local>,
    ) -> jboolean {
        let bytes: Vec<u8> = match env.convert_byte_array(&blob) {
            Ok(b) => b,
            Err(_) => {
                clear(&mut env);
                return JNI_FALSE;
            }
        };
        if guarded(|| crate::facade::set_user_state(&bytes), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// Full candidate list in ONE call: exact + completion + user overrides +
    /// learned phrases + common/extended filtering + final ordering.
    ///
    /// Returns a SINGLE UTF-8 byte[] encoding the flat list
    /// `[text, code, comment, "1"/"0", ...]` (see `encode_candidates` for the
    /// wire format); the Java side decodes it once instead of allocating ~44
    /// Strings per keystroke. null => caller MUST fall back to nativeBase /
    /// SQLite.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidates<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        code: JString<'local>,
        common_only: jboolean,
        show_extended: jboolean,
    ) -> jbyteArray {
        if !guarded(|| crate::facade::candidates_ready(), false) {
            return std::ptr::null_mut();
        }
        let c: String = match env.get_string(&code) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        // The façade owns state + generation + cache and returns ONE Arc:
        // either a cached hit or a freshly encoded buffer. JNI only marshals.
        let shared = match guarded(
                || crate::facade::candidates(
                    &c, common_only != 0, show_extended != 0), None) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        match env.byte_array_from_slice(shared.as_slice()) {
            Ok(a) => a.into_raw(),
            Err(_) => {
                clear(&mut env);
                std::ptr::null_mut()
            }
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeExact<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        code: JString<'local>,
        limit: jint,
    ) -> jobjectArray {
        let c: String = match env.get_string(&code) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let texts = guarded(|| crate::facade::exact(&c, limit), Vec::new());

        let cls = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let arr: JObjectArray = match env.new_object_array(
            texts.len() as jsize, cls, JObject::null()) {
            Ok(a) => a,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        for (i, text) in texts.iter().enumerate() {
            let s = match env.new_string(text) {
                Ok(s) => s,
                Err(_) => {
                    clear(&mut env);
                    return std::ptr::null_mut();
                }
            };
            if env.set_object_array_element(&arr, i as jsize, &s).is_err() {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        }
        arr.into_raw() as jobjectArray
    }

    // ---- v4.0.141: pure-logic JNI (migrated CalcEngine / AmountCandidates) --
    // Every call is wrapped in `guarded` around a façade-only closure, so a
    // panic in the decimal parser costs one keystroke, never the IME process.
    // A null / empty return is the Java side's signal to degrade gracefully.

    /// Java `CalcEngine.evaluateTail`: {"expr", "value"} or null.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCalcEvalTail<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        before: JString<'local>,
    ) -> jobjectArray {
        let b: String = match env.get_string(&before) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let pair = match guarded(|| crate::facade::calc_tail(&b), None) {
            Some(p) => p,
            None => return std::ptr::null_mut(),
        };
        let cls = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let arr: JObjectArray = match env.new_object_array(2, cls, JObject::null()) {
            Ok(a) => a,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        for (i, s) in [pair.0, pair.1].iter().enumerate() {
            let js = match env.new_string(s) {
                Ok(v) => v,
                Err(_) => {
                    clear(&mut env);
                    return std::ptr::null_mut();
                }
            };
            if env.set_object_array_element(&arr, i as jsize, &js).is_err() {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        }
        arr.into_raw() as jobjectArray
    }

    /// v6.6.907: Java `CalcEngine.evaluateTail(before, deg)` — the whole
    /// scan + evaluate decision now lives in Rust (`calc::evaluate_tail_deg`).
    /// Returns {"expr", "value"} or null, same shape as nativeCalcEvalTail.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCalcEvalTailDeg<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        before: JString<'local>,
        deg: jboolean,
    ) -> jobjectArray {
        let b: String = match env.get_string(&before) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let pair = match guarded(|| crate::facade::calc_tail_deg(&b, deg != JNI_FALSE), None) {
            Some(p) => p,
            None => return std::ptr::null_mut(),
        };
        let cls = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let arr: JObjectArray = match env.new_object_array(2, cls, JObject::null()) {
            Ok(a) => a,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        for (i, s) in [pair.0, pair.1].iter().enumerate() {
            let js = match env.new_string(s) {
                Ok(v) => v,
                Err(_) => {
                    clear(&mut env);
                    return std::ptr::null_mut();
                }
            };
            if env.set_object_array_element(&arr, i as jsize, &js).is_err() {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        }
        arr.into_raw() as jobjectArray
    }

    /// v6.6.907: Java `SciEngine.needsSci` (pure-Rust scan).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSciNeeds<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        expr: JString<'local>,
    ) -> jboolean {
        let e: String = match env.get_string(&expr) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return JNI_FALSE;
            }
        };
        if guarded(|| crate::facade::sci_needs(&e), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// v6.6.907: Java `SciEngine.isSciExprChar` (single UTF-16 unit).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSciIsExprChar<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        c: jchar,
    ) -> jboolean {
        let ch = match char::from_u32(c as u32) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        if guarded(|| crate::facade::sci_is_expr_char(ch), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// Java `CalcEngine.evaluate`: result string or null.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCalcEval<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        expr: JString<'local>,
    ) -> jstring {
        let e: String = match env.get_string(&expr) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        match guarded(|| crate::facade::calc_eval(&e), None) {
            Some(v) => match env.new_string(v) {
                Ok(s) => s.into_raw(),
                Err(_) => {
                    clear(&mut env);
                    std::ptr::null_mut()
                }
            },
            None => std::ptr::null_mut(),
        }
    }

    /// v4.0.668: scientific evaluator. deg != 0 => degrees, else radians.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSciEval<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        expr: JString<'local>,
        deg: jboolean,
    ) -> jstring {
        let e: String = match env.get_string(&expr) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        match guarded(|| crate::facade::sci_eval(&e, deg != 0), None) {
            Some(v) => match env.new_string(v) {
                Ok(s) => s.into_raw(),
                Err(_) => {
                    clear(&mut env);
                    std::ptr::null_mut()
                }
            },
            None => std::ptr::null_mut(),
        }
    }

    /// Java `AmountCandidates.candidates`: String[] (never null, maybe empty).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeAmountCandidates<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        digits: JString<'local>,
    ) -> jobjectArray {
        let d: String = match env.get_string(&digits) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let rows = guarded(|| crate::facade::amount_candidates(&d), Vec::new());
        let cls = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let arr: JObjectArray = match env.new_object_array(
            rows.len() as jsize, cls, JObject::null()) {
            Ok(a) => a,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        for (i, s) in rows.iter().enumerate() {
            let js = match env.new_string(s) {
                Ok(v) => v,
                Err(_) => {
                    clear(&mut env);
                    return std::ptr::null_mut();
                }
            };
            if env.set_object_array_element(&arr, i as jsize, &js).is_err() {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        }
        arr.into_raw() as jobjectArray
    }

    /// Java `AmountCandidates.toChinese`: spelling string or null.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeAmountChinese<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        digits: JString<'local>,
        upper: jboolean,
    ) -> jstring {
        let d: String = match env.get_string(&digits) {
            Ok(s) => s.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        match guarded(|| crate::facade::amount_to_chinese(&d, upper != 0), None) {
            Some(v) => match env.new_string(v) {
                Ok(s) => s.into_raw(),
                Err(_) => {
                    clear(&mut env);
                    std::ptr::null_mut()
                }
            },
            None => std::ptr::null_mut(),
        }
    }

    /// v4.0.666: Java `SimpConverter.convert`: converted string or null.
    /// The table lives inside the .so (include_str!), so no Context/table
    /// transfer is needed; a null return is the Java side's degrade signal.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSimpConvert<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jstring {
        let s: String = match env.get_string(&text) {
            Ok(v) => v.into(),
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        match guarded(|| crate::facade::simp_convert(&s), String::new()) {
            v if v.is_empty() && !s.is_empty() => std::ptr::null_mut(),
            v => match env.new_string(v) {
                Ok(out) => out.into_raw(),
                Err(_) => {
                    clear(&mut env);
                    std::ptr::null_mut()
                }
            },
        }
    }

    // ---- v4.1.2 (Rust 化 P1): PolicyNative bridge -----------------------
    // Rules shared with the desktop engine: AiPolicy (prompt / parser /
    // voice guardrails) and the 五笔98整句 decoder. Every entry routes through
    // `crate::facade` inside the panic firewall; Java `PolicyNative` falls
    // back to the frozen Java implementation when the library is missing.

    fn arg_string(env: &mut JNIEnv, s: &JString) -> Option<String> {
        match env.get_string(s) {
            Ok(v) => Some(v.into()),
            Err(_) => {
                clear(env);
                None
            }
        }
    }

    fn to_jstring(env: &mut JNIEnv, v: String) -> jstring {
        match env.new_string(v) {
            Ok(s) => s.into_raw(),
            Err(_) => {
                clear(env);
                std::ptr::null_mut()
            }
        }
    }

    fn opt_jstring(env: &mut JNIEnv, v: Option<String>) -> jstring {
        match v {
            Some(s) => to_jstring(env, s),
            None => std::ptr::null_mut(),
        }
    }

    fn to_string_array(env: &mut JNIEnv, rows: &[String]) -> jobjectArray {
        let cls = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => {
                clear(env);
                return std::ptr::null_mut();
            }
        };
        let arr: JObjectArray = match env.new_object_array(
            rows.len() as jsize, cls, JObject::null()) {
            Ok(a) => a,
            Err(_) => {
                clear(env);
                return std::ptr::null_mut();
            }
        };
        for (i, s) in rows.iter().enumerate() {
            let js = match env.new_string(s) {
                Ok(v) => v,
                Err(_) => {
                    clear(env);
                    return std::ptr::null_mut();
                }
            };
            if env.set_object_array_element(&arr, i as jsize, &js).is_err() {
                clear(env);
                return std::ptr::null_mut();
            }
        }
        arr.into_raw() as jobjectArray
    }

    /// v6.6.666: build a Java String[][] (each row is a String[]).
    fn to_string_2d_array(env: &mut JNIEnv, rows: &[Vec<String>]) -> jobjectArray {
        let arr_cls = match env.find_class("[Ljava/lang/String;") {
            Ok(c) => c,
            Err(_) => {
                clear(env);
                return std::ptr::null_mut();
            }
        };
        let outer: JObjectArray = match env.new_object_array(
            rows.len() as jsize, arr_cls, JObject::null()) {
            Ok(a) => a,
            Err(_) => {
                clear(env);
                return std::ptr::null_mut();
            }
        };
        for (i, row) in rows.iter().enumerate() {
            let str_cls = match env.find_class("java/lang/String") {
                Ok(c) => c,
                Err(_) => {
                    clear(env);
                    return std::ptr::null_mut();
                }
            };
            let inner: JObjectArray = match env.new_object_array(
                row.len() as jsize, str_cls, JObject::null()) {
                Ok(a) => a,
                Err(_) => {
                    clear(env);
                    return std::ptr::null_mut();
                }
            };
            for (j, v) in row.iter().enumerate() {
                let js = match env.new_string(v) {
                    Ok(s) => s,
                    Err(_) => {
                        clear(env);
                        return std::ptr::null_mut();
                    }
                };
                if env.set_object_array_element(&inner, j as jsize, &js).is_err() {
                    clear(env);
                    return std::ptr::null_mut();
                }
            }
            if env.set_object_array_element(&outer, i as jsize, &inner).is_err() {
                clear(env);
                return std::ptr::null_mut();
            }
        }
        outer.into_raw() as jobjectArray
    }

    /// v4.1.10: read a Java String[] as owned Rust strings. Null elements
    /// become empty strings; any JNI error clears the exception and fails.
    fn arg_string_array(env: &mut JNIEnv, arr: &JObjectArray) -> Option<Vec<String>> {
        let len = match env.get_array_length(arr) {
            Ok(n) if n >= 0 => n as usize,
            _ => {
                clear(env);
                return None;
            }
        };
        let mut out: Vec<String> = Vec::with_capacity(len);
        for i in 0..len {
            let obj = match env.get_object_array_element(arr, i as jsize) {
                Ok(o) => o,
                Err(_) => {
                    clear(env);
                    return None;
                }
            };
            if obj.as_raw().is_null() {
                out.push(String::new());
                continue;
            }
            let js = JString::from(obj);
            match arg_string(env, &js) {
                Some(s) => out.push(s),
                None => return None,
            }
        }
        Some(out)
    }
    fn arg_int_array<'a>(env: &mut JNIEnv, arr: &JPrimitiveArray<'a, jint>) -> Option<Vec<i32>> {
        let len = match env.get_array_length(arr) {
            Ok(n) if n >= 0 => n as usize,
            _ => { clear(env); return None; }
        };
        let mut out: Vec<i32> = vec![0; len];
        if len > 0 && env.get_int_array_region(arr, 0, &mut out).is_err() {
            clear(env);
            return None;
        }
        Some(out)
    }


    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiContextTail<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jstring {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ai_context_tail(&s), String::new());
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiHasSymbolBoundary<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jboolean {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        if guarded(|| crate::facade::ai_has_symbol_boundary(&s), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiUserPrompt<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        preedit: JString<'local>,
        first: JString<'local>,
        context: JString<'local>,
    ) -> jstring {
        let p = match arg_string(&mut env, &preedit) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let f = match arg_string(&mut env, &first) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let c = match arg_string(&mut env, &context) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ai_user_prompt(&p, &f, &c), String::new());
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiSignature<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        preedit: JString<'local>,
        first: JString<'local>,
        context: JString<'local>,
    ) -> jstring {
        let p = match arg_string(&mut env, &preedit) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let f = match arg_string(&mut env, &first) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let c = match arg_string(&mut env, &context) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ai_signature(&p, &f, &c), String::new());
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceHintSegments<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jobjectArray {
        let t = match arg_string(&mut env, &text) { Some(v) => v, None => return std::ptr::null_mut() };
        let rows = guarded(|| crate::facade::sentence_hint_segments(&t), Vec::new());
        to_string_array(&mut env, &rows)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceHintPrefix<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jstring {
        let t = match arg_string(&mut env, &text) { Some(v) => v, None => return std::ptr::null_mut() };
        let out = guarded(|| crate::facade::sentence_hint_prefix(&t), String::new());
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceHintBestSuffix<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        entries: JObjectArray<'local>,
        prefix: JString<'local>,
        max_len: jint,
    ) -> jstring {
        let rows = match arg_string_array(&mut env, &entries) { Some(v) => v, None => return std::ptr::null_mut() };
        let p = match arg_string(&mut env, &prefix) { Some(v) => v, None => return std::ptr::null_mut() };
        let out = guarded(
            || crate::facade::sentence_hint_best_suffix(&rows, &p, max_len as usize),
            String::new(),
        );
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceHintStrip<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        line: JString<'local>,
        candidate: JString<'local>,
    ) -> jstring {
        let l = match arg_string(&mut env, &line) { Some(v) => v, None => return std::ptr::null_mut() };
        let c = match arg_string(&mut env, &candidate) { Some(v) => v, None => return std::ptr::null_mut() };
        let out = guarded(
            || crate::facade::sentence_hint_strip(&l, &c),
            String::new(),
        );
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiSceneLabel(
        mut env: JNIEnv<'_>,
        _class: JClass<'_>,
        input_type: jint,
    ) -> jstring {
        let out = guarded(
            || crate::facade::ai_scene_label(input_type),
            String::new(),
        );
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiUserPromptRich<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        preedit: JString<'local>,
        first: JString<'local>,
        context: JString<'local>,
        top: JString<'local>,
        date: JString<'local>,
        weekday: JString<'local>,
        hour: jint,
        scene: JString<'local>,
    ) -> jstring {
        let p = match arg_string(&mut env, &preedit) { Some(v) => v, None => return std::ptr::null_mut() };
        let f = match arg_string(&mut env, &first) { Some(v) => v, None => return std::ptr::null_mut() };
        let c = match arg_string(&mut env, &context) { Some(v) => v, None => return std::ptr::null_mut() };
        let t = match arg_string(&mut env, &top) { Some(v) => v, None => return std::ptr::null_mut() };
        let d = match arg_string(&mut env, &date) { Some(v) => v, None => return std::ptr::null_mut() };
        let w = match arg_string(&mut env, &weekday) { Some(v) => v, None => return std::ptr::null_mut() };
        let sc = match arg_string(&mut env, &scene) { Some(v) => v, None => return std::ptr::null_mut() };
        let out = guarded(
            || crate::facade::ai_user_prompt_rich(&p, &f, &c, &t, &d, &w, hour, &sc),
            String::new(),
        );
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiSignatureRich<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        preedit: JString<'local>,
        first: JString<'local>,
        context: JString<'local>,
        meta_key: JString<'local>,
    ) -> jstring {
        let p = match arg_string(&mut env, &preedit) { Some(v) => v, None => return std::ptr::null_mut() };
        let f = match arg_string(&mut env, &first) { Some(v) => v, None => return std::ptr::null_mut() };
        let c = match arg_string(&mut env, &context) { Some(v) => v, None => return std::ptr::null_mut() };
        let m = match arg_string(&mut env, &meta_key) { Some(v) => v, None => return std::ptr::null_mut() };
        let out = guarded(
            || crate::facade::ai_signature_rich(&p, &f, &c, &m),
            String::new(),
        );
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiParseCompletionsRich<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: JString<'local>,
        context: JString<'local>,
        first: JString<'local>,
        top: JString<'local>,
        date: JString<'local>,
        weekday: JString<'local>,
    ) -> jobjectArray {
        let r = match arg_string(&mut env, &raw) { Some(v) => v, None => return std::ptr::null_mut() };
        let c = match arg_string(&mut env, &context) { Some(v) => v, None => return std::ptr::null_mut() };
        let f = match arg_string(&mut env, &first) { Some(v) => v, None => return std::ptr::null_mut() };
        let t = match arg_string(&mut env, &top) { Some(v) => v, None => return std::ptr::null_mut() };
        let d = match arg_string(&mut env, &date) { Some(v) => v, None => return std::ptr::null_mut() };
        let w = match arg_string(&mut env, &weekday) { Some(v) => v, None => return std::ptr::null_mut() };
        let rows = guarded(
            || crate::facade::ai_parse_completions_rich(&r, &c, &f, &t, &d, &w),
            Vec::new(),
        );
        to_string_array(&mut env, &rows)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiSanitize<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: JString<'local>,
    ) -> jstring {
        let s = match arg_string(&mut env, &raw) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ai_sanitize(&s), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiDedupeCompletion<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
        context: JString<'local>,
        first: JString<'local>,
    ) -> jstring {
        let t = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let c = match arg_string(&mut env, &context) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let f = match arg_string(&mut env, &first) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ai_dedupe_completion(&t, &c, &f), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiCollapseRepeats<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jstring {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ai_collapse_repeats(&s), String::new());
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiParseCompletions<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: JString<'local>,
        context: JString<'local>,
        first: JString<'local>,
    ) -> jobjectArray {
        let r = match arg_string(&mut env, &raw) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let c = match arg_string(&mut env, &context) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let f = match arg_string(&mut env, &first) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::ai_parse_completions(&r, &c, &f), Vec::new());
        to_string_array(&mut env, &rows)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiVoiceUserPrompt<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jstring {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ai_voice_user_prompt(&s), String::new());
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiSanitizeVoice<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: JString<'local>,
        original: JString<'local>,
    ) -> jstring {
        let r = match arg_string(&mut env, &raw) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let o = match arg_string(&mut env, &original) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ai_sanitize_voice(&r, &o), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeAiPreservesAnchors<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        original: JString<'local>,
        corrected: JString<'local>,
    ) -> jboolean {
        let o = match arg_string(&mut env, &original) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        let c = match arg_string(&mut env, &corrected) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        if guarded(|| crate::facade::ai_preserves_anchors(&o, &c), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceBankObserve<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) {
        let t = match arg_string(&mut env, &text) { Some(v) => v, None => return };
        let _ = guarded(|| crate::facade::sentence_bank_observe(&t), ());
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceBankSuggest<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        prefix: JString<'local>,
    ) -> jstring {
        let p = match arg_string(&mut env, &prefix) { Some(v) => v, None => return std::ptr::null_mut() };
        let out = guarded(|| crate::facade::sentence_bank_suggest(&p), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceBankClear<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
    ) {
        let _ = guarded(|| crate::facade::sentence_bank_clear(), ());
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceBankSize<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
    ) -> jint {
        guarded(|| crate::facade::sentence_bank_size(), 0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceLoad<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        data: JByteArray<'local>,
    ) -> jboolean {
        let bytes: Vec<u8> = match env.convert_byte_array(&data) {
            Ok(v) => v,
            Err(_) => {
                clear(&mut env);
                return JNI_FALSE;
            }
        };
        if guarded(|| crate::facade::sentence_load(&bytes), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceDecode<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        code: JString<'local>,
    ) -> jstring {
        let s = match arg_string(&mut env, &code) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::sentence_decode(&s), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_PolicyNative_nativeSentenceSize<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
    ) -> jint {
        let _ = &mut env;
        guarded(|| crate::facade::sentence_size() as jint, 0)
    }

    // ---- v4.1.6: pinyin flat-index engine (PinyinEngine) -----------------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativePinyinLoad<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        data: JByteArray<'local>,
    ) -> jboolean {
        let bytes: Vec<u8> = match env.convert_byte_array(&data) {
            Ok(v) => v,
            Err(_) => {
                clear(&mut env);
                return JNI_FALSE;
            }
        };
        if guarded(|| crate::facade::pinyin_load(bytes), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativePinyinQuery<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        input: JString<'local>,
        scheme: JString<'local>,
    ) -> jobjectArray {
        let i = match arg_string(&mut env, &input) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let s = match arg_string(&mut env, &scheme) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::pinyin_query_flat(&i, &s), Vec::new());
        to_string_array(&mut env, &rows)
    }

    // ---- v4.1.8: pure-text P1 remainder (Symbols / StickyNotes) ----------
    // Both return null on a panic so the Java wrapper falls back to its frozen
    // Java implementation instead of mistaking "failed" for "empty result".
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSymbolsParse<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jobjectArray {
        let t = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::symbols_parse_flat(&t), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeStickySanitize<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        input: JString<'local>,
    ) -> jstring {
        let s = match arg_string(&mut env, &input) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::sticky_sanitize(&s), None);
        opt_jstring(&mut env, out)
    }

    // ---- v4.1.9: English prefix dictionary (EnglishEngine) ---------------
    /// v6.6.899: `StickyNotes.order` — slot ids in display order.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeStickySlotOrder<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: JPrimitiveArray<'local, i32>,
    ) -> jintArray {
        let vals = match arg_int_array(&mut env, &raw) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::sticky_slot_order(&vals), Vec::new());
        to_int_array(&mut env, &out)
    }

    /// v6.6.899: `StickyNotes.add` target slot.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeStickyAddTarget<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        order: JPrimitiveArray<'local, i32>,
        slots: JObjectArray<'local>,
    ) -> jint {
        let vals = match arg_int_array(&mut env, &order) {
            Some(v) => v,
            None => return -1,
        };
        let texts = arg_string_array(&mut env, &slots).unwrap_or_default();
        guarded(|| crate::facade::sticky_add_target(&vals, &texts), -1)
    }

    /// v6.6.899: `StickyNotes.touch` reorder.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeStickyTouchOrder<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        order: JPrimitiveArray<'local, i32>,
        slot: jint,
        pin_new: jboolean,
    ) -> jintArray {
        let vals = match arg_int_array(&mut env, &order) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(
            || crate::facade::sticky_touch_order(&vals, slot as i32, pin_new != 0),
            Vec::new(),
        );
        to_int_array(&mut env, &out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeEnglishLoad<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: JByteArray<'local>,
    ) -> jint {
        let bytes: Vec<u8> = match env.convert_byte_array(&raw) {
            Ok(v) => v,
            Err(_) => {
                clear(&mut env);
                return 0;
            }
        };
        guarded(|| crate::facade::english_load(bytes), 0) as jint
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeEnglishQuery<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        prefix: JString<'local>,
        limit: jint,
    ) -> jobjectArray {
        let p = match arg_string(&mut env, &prefix) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let lim = if limit < 0 { 0usize } else { limit as usize };
        let rows = guarded(|| crate::facade::english_query_flat(&p, lim), Vec::new());
        to_string_array(&mut env, &rows)
    }

    // ---- v4.1.10: ClipVault plaintext codec (serialize/deserialize) ------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeClipVaultEncode<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        recent: JObjectArray<'local>,
        pinned: JObjectArray<'local>,
    ) -> jbyteArray {
        let r = match arg_string_array(&mut env, &recent) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let p = match arg_string_array(&mut env, &pinned) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::clipvault_encode(&r, &p), None);
        match out {
            Some(bytes) => match env.byte_array_from_slice(&bytes) {
                Ok(a) => a.into_raw(),
                Err(_) => {
                    clear(&mut env);
                    std::ptr::null_mut()
                }
            },
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeClipVaultDecode<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        plain: JByteArray<'local>,
    ) -> jobjectArray {
        let bytes: Vec<u8> = match env.convert_byte_array(&plain) {
            Ok(v) => v,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let rows = guarded(|| crate::facade::clipvault_decode_flat(&bytes), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    // ---- v4.1.11: WubiSplit report / WubiEncoder / DrawQuality -----------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeWubiDescribe<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        word: JString<'local>,
        rows: JObjectArray<'local>,
        codes: JObjectArray<'local>,
        auto_code: JString<'local>,
    ) -> jstring {
        let w = match arg_string(&mut env, &word) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rflat = match arg_string_array(&mut env, &rows) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let ac = match arg_string_array(&mut env, &codes) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let auto = match arg_string(&mut env, &auto_code) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::wubi_describe(&w, &rflat, &ac, &auto), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeWubiEncode<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        codes: JObjectArray<'local>,
    ) -> jstring {
        let c = match arg_string_array(&mut env, &codes) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::wubi_encode(&c), None);
        opt_jstring(&mut env, out)
    }

    /// v6.6.910: Java `WubiEncoder.diagnose` — reason text when encode fails.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeWubiDiagnose<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        word: JString<'local>,
        codes: JObjectArray<'local>,
    ) -> jstring {
        let w = match arg_string(&mut env, &word) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let c = match arg_string_array(&mut env, &codes) {
            Some(v) => v,
            None => Vec::new(),
        };
        let out = guarded(|| crate::facade::wubi_diagnose(&w, &c), String::new());
        opt_jstring(&mut env, Some(out))
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDrawQualityNote<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        nanos: jlong,
    ) -> jint {
        guarded(|| crate::facade::draw_quality_note(nanos), -1)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDrawQualityEma<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
    ) -> jfloat {
        guarded(|| crate::facade::draw_quality_ema(), f32::NAN)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDrawQualityReset<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
    ) {
        guarded(|| crate::facade::draw_quality_reset(), ());
    }

    // ---- v4.1.12: Rime schema / header text parser (RimeSchema) ----------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeRimeHeader<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jobjectArray {
        let t = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::rime_header_flat(&t), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeRimeSchemaDicts<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jobjectArray {
        let t = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::rime_schema_dicts(&t), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeRimeSchemaId<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jstring {
        let t = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::rime_schema_id(&t), None);
        opt_jstring(&mut env, out)
    }

    // ---- v4.1.13: DictManager import / DictLookup names / SpeedMeter ------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDictImportParse<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jobjectArray {
        let t = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::dict_import_flat(&t), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDictSplitNames<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: JString<'local>,
    ) -> jobjectArray {
        let t = match arg_string(&mut env, &raw) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::dict_split_names(&t), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDictJoinNames<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        names: JObjectArray<'local>,
    ) -> jstring {
        let n = match arg_string_array(&mut env, &names) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::dict_join_names(&n), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDictOrderNames<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        all: JObjectArray<'local>,
        order: JObjectArray<'local>,
    ) -> jobjectArray {
        let a = match arg_string_array(&mut env, &all) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let o = match arg_string_array(&mut env, &order) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::dict_order_names(&a, &o), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDictSetDisabled<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        cur: JObjectArray<'local>,
        name: JString<'local>,
        disabled: jboolean,
    ) -> jobjectArray {
        let c = match arg_string_array(&mut env, &cur) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let n = match arg_string(&mut env, &name) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let dis = disabled != 0;
        let rows = guarded(|| crate::facade::dict_set_disabled(&c, &n, dis), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDictMove<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        names: JObjectArray<'local>,
        name: JString<'local>,
        delta: jint,
    ) -> jobjectArray {
        let arr = match arg_string_array(&mut env, &names) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let n = match arg_string(&mut env, &name) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::dict_move(&arr, &n, delta), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    /// v6.6.908: `DictLookup.decodeFreewb` — Freewb Dict 2.0 BLOB to text
    /// (UTF-16LE XOR 0x18, drop CR, strip first-line header, flatten NL).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDecodeFreewb<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        data: JByteArray<'local>,
    ) -> jstring {
        let bytes: Vec<u8> = match env.convert_byte_array(&data) {
            Ok(b) => b,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let out = guarded(|| crate::facade::decode_freewb(&bytes), String::new());
        match env.new_string(out) {
            Ok(s) => s.into_raw(),
            Err(_) => {
                clear(&mut env);
                std::ptr::null_mut()
            }
        }
    }

    /// v6.6.910: `DictLookup.looksLikeWordColumn`.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDictLooksLikeWordColumn<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        col: JString<'local>,
    ) -> jboolean {
        let c = match arg_string(&mut env, &col) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        if guarded(|| crate::facade::dict_looks_like_word_column(&c), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSpeedNote<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        n: jint,
        now: jlong,
    ) -> jboolean {
        if guarded(|| crate::facade::speed_note(n, now), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSpeedReset<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
    ) {
        guarded(|| crate::facade::speed_reset(), ());
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSpeedIdleFor<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        now: jlong,
    ) -> jlong {
        guarded(|| crate::facade::speed_idle_for(now), i64::MIN)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSpeedBrief<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        now: jlong,
    ) -> jstring {
        let out = guarded(|| crate::facade::speed_brief(now), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSpeedDetail<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        now: jlong,
    ) -> jstring {
        let out = guarded(|| crate::facade::speed_detail(now), None);
        opt_jstring(&mut env, out)
    }

    // ---- v4.1.14: native index images + SwipeConfig pure helpers --------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeIndexBuild<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        pack: JByteArray<'local>,
    ) -> jbyteArray {
        let bytes: Vec<u8> = match env.convert_byte_array(&pack) {
            Ok(v) => v,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let out = guarded(|| crate::facade::index_build(&bytes), None);
        match out {
            Some(bytes) => match env.byte_array_from_slice(&bytes) {
                Ok(a) => a.into_raw(),
                Err(_) => {
                    clear(&mut env);
                    std::ptr::null_mut()
                }
            },
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeIndexExact<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        blob: JByteArray<'local>,
        code: JString<'local>,
        limit: jint,
    ) -> jobjectArray {
        let bytes: Vec<u8> = match env.convert_byte_array(&blob) {
            Ok(v) => v,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        let c = match arg_string(&mut env, &code) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let lim = if limit < 0 { 0usize } else { limit as usize };
        let rows = guarded(|| crate::facade::index_exact(&bytes, &c, lim), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSwipeGroupOf<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        key: JString<'local>,
        page: jint,
    ) -> jint {
        let k = match arg_string(&mut env, &key) {
            Some(v) => v,
            None => return -1,
        };
        guarded(|| crate::facade::swipe_group_of(&k, page as i32), None).unwrap_or(-1)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSwipeDefaults<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        group: jint,
        key: JString<'local>,
    ) -> jobjectArray {
        let k = match arg_string(&mut env, &key) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::swipe_defaults(group as i32, &k), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSwipeShortName<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        action: JString<'local>,
        dir: jint,
        key: JString<'local>,
        pages: jboolean,
    ) -> jstring {
        let a = match arg_string(&mut env, &action) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let k = match arg_string(&mut env, &key) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(
            || crate::facade::swipe_short_name(&a, dir as i32, &k, pages != 0),
            None,
        );
        opt_jstring(&mut env, out)
    }

    /// v6.6.899: `SwipeConfig.actionsFor` override resolution.
    /// `builtin`: 4 defaults; `overrides`: flat [slot, value, ...].
    /// v6.6.899: `DictEngine` common/extended filter loop. `sets` is a flat
    /// transport of five string arrays separated by a marker in this order:
    /// deleted, forceCommon, forceExt, commonSet — passed as 4 arrays.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFilterCommon<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        texts: JObjectArray<'local>,
        user_added: JObjectArray<'local>,
        deleted: JObjectArray<'local>,
        force_common: JObjectArray<'local>,
        force_ext: JObjectArray<'local>,
        common_set: JObjectArray<'local>,
        common_only: jboolean,
        show_extended: jboolean,
    ) -> jintArray {
        let t = match arg_string_array(&mut env, &texts) { Some(v) => v, None => return std::ptr::null_mut() };
        let a = match arg_string_array(&mut env, &user_added) { Some(v) => v, None => return std::ptr::null_mut() };
        let flags: Vec<bool> = a.iter().map(|s| s == "1" || s == "true").collect();
        let del = arg_string_array(&mut env, &deleted).unwrap_or_default();
        let fc = arg_string_array(&mut env, &force_common).unwrap_or_default();
        let fe = arg_string_array(&mut env, &force_ext).unwrap_or_default();
        let cs = arg_string_array(&mut env, &common_set).unwrap_or_default();
        let out = guarded(
            || crate::facade::filter_common_flat(
                &t, &flags, &del, &fc, &fe, &cs,
                common_only != 0, show_extended != 0,
            ),
            Vec::new(),
        );
        match env.new_int_array(out.len() as jsize) {
            Ok(arr) => {
                if env.set_int_array_region(&arr, 0, &out).is_err() {
                    clear(&mut env);
                    return std::ptr::null_mut();
                }
                arr.into_raw()
            }
            Err(_) => { clear(&mut env); std::ptr::null_mut() }
        }
    }

    /// v6.6.899: `DictEngine.sinkLearnedWords` stable partition.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSinkLearned<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        texts: JObjectArray<'local>,
        user_added: JObjectArray<'local>,
        learned: JObjectArray<'local>,
    ) -> jintArray {
        let t = match arg_string_array(&mut env, &texts) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let a = match arg_string_array(&mut env, &user_added) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let flags: Vec<bool> = a.iter().map(|s| s == "1" || s == "true").collect();
        let l = match arg_string_array(&mut env, &learned) {
            Some(v) => v,
            None => Vec::new(),
        };
        let order = guarded(|| crate::facade::sink_learned_order(&t, &flags, &l), Vec::new());
        match env.new_int_array(order.len() as jsize) {
            Ok(arr) => {
                if env.set_int_array_region(&arr, 0, &order).is_err() {
                    clear(&mut env);
                    return std::ptr::null_mut();
                }
                arr.into_raw()
            }
            Err(_) => {
                clear(&mut env);
                std::ptr::null_mut()
            }
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSwipeResolveActions<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        builtin: JObjectArray<'local>,
        group: jint,
        key: JString<'local>,
        per_key: jboolean,
        overrides: JObjectArray<'local>,
    ) -> jobjectArray {
        let b = match arg_string_array(&mut env, &builtin) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let k = match arg_string(&mut env, &key) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let ov = match arg_string_array(&mut env, &overrides) {
            Some(v) => v,
            None => Vec::new(),
        };
        let out = guarded(
            || crate::facade::swipe_resolve_actions(&b, group as i32, &k, per_key != 0, &ov)
                .map(|v| v.to_vec()),
            None,
        );
        match out {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSwipeGroupName<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        group: jint,
    ) -> jstring {
        let out = guarded(|| crate::facade::swipe_group_name(group as i32), None);
        opt_jstring(&mut env, out)
    }

    /// v6.6.910: `SwipeConfig.allKeys` — unique glyph keys across all pages.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSwipeAllKeys<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        pages: jint,
        expanded: jboolean,
    ) -> jobjectArray {
        let rows = guarded(
            || crate::facade::swipe_all_keys(pages as i32, expanded != 0),
            Vec::new(),
        );
        to_string_array(&mut env, &rows)
    }

    // ---- v4.1.15: WubiInputMethod text helpers + /xx symbol guide --------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeAsciiPunct<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        s: JString<'local>,
    ) -> jstring {
        let v = match arg_string(&mut env, &s) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::ascii_punct(&v), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeLongPressAction<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        label: JString<'local>,
    ) -> jstring {
        let v = match arg_string(&mut env, &label) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::long_press_action(&v), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeNotePreview<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        value: JString<'local>,
    ) -> jstring {
        let v = match arg_string(&mut env, &value) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::note_preview(&v), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCountChars<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        s: JString<'local>,
    ) -> jint {
        let v = match arg_string(&mut env, &s) {
            Some(v) => v,
            None => return -1,
        };
        guarded(|| crate::facade::count_chars(&v), None).unwrap_or(-1)
    }

    /// v6.6.899: merge two flat symbol tables (`Symbols.merge`).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSymbolsMerge<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        dst: JObjectArray<'local>,
        add: JObjectArray<'local>,
    ) -> jobjectArray {
        let a = match arg_string_array(&mut env, &dst) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let b = match arg_string_array(&mut env, &add) {
            Some(v) => v,
            None => Vec::new(),
        };
        match guarded(|| crate::facade::symbols_merge_flat(&a, &b), None) {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSymbolsSet<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        flat: JObjectArray<'local>,
    ) -> jboolean {
        let rows = match arg_string_array(&mut env, &flat) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        if guarded(|| crate::facade::symbols_set_flat(&rows), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSymbolsCandidates<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        code: JString<'local>,
    ) -> jobjectArray {
        let c = match arg_string(&mut env, &code) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::symbols_candidates_flat(&c), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    /// v6.6.902: load the compact `字\t带调拼音` table for `\` guided 以形查音.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeZhuyinLoad<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: JString<'local>,
    ) -> jint {
        let t = match arg_string(&mut env, &raw) {
            Some(v) => v,
            None => return 0,
        };
        guarded(|| crate::facade::zhuyin_load(&t), 0) as jint
    }

    /// v6.6.902: batch tone-marked pinyin annotations for candidate words.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeZhuyinAnnotate<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        words: JObjectArray<'local>,
    ) -> jobjectArray {
        let w = match arg_string_array(&mut env, &words) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::zhuyin_annotate(&w), Vec::new());
        to_string_array(&mut env, &out)
    }

    // ---- v4.1.16: DictEngine state blob encoder --------------------------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeStateEncode<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        common: JString<'local>,
        deleted: JObjectArray<'local>,
        force_common: JObjectArray<'local>,
        force_ext: JObjectArray<'local>,
        adds: JObjectArray<'local>,
        perm: JObjectArray<'local>,
        learned: JObjectArray<'local>,
        pos: JObjectArray<'local>,
    ) -> jbyteArray {
        let c = match arg_string(&mut env, &common) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let d = match arg_string_array(&mut env, &deleted) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let f = match arg_string_array(&mut env, &force_common) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let e = match arg_string_array(&mut env, &force_ext) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let a = match arg_string_array(&mut env, &adds) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let p = match arg_string_array(&mut env, &perm) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let l = match arg_string_array(&mut env, &learned) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let q = match arg_string_array(&mut env, &pos) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(
            || crate::facade::state_encode(&c, &d, &f, &e, &a, &p, &l, &q),
            None,
        );
        match out {
            Some(bytes) => match env.byte_array_from_slice(&bytes) {
                Ok(arr) => arr.into_raw(),
                Err(_) => {
                    clear(&mut env);
                    std::ptr::null_mut()
                }
            },
            None => std::ptr::null_mut(),
        }
    }

    // ---- v4.1.17: SchemaStore registry.json reader -----------------------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeRegistryItems<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jobjectArray {
        let t = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::registry_items_flat(&t), None);
        match rows {
            Some(rows) => to_string_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    // ---- v4.1.18: GlyphFit pure float helpers ----------------------------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeGlyphFitSize<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        ascent: jfloat,
        descent: jfloat,
        avail_dp: jint,
        wanted_sp: jfloat,
    ) -> jfloat {
        guarded(
            || crate::facade::glyph_fit_size(ascent, descent, avail_dp as i32, wanted_sp),
            None,
        )
        .unwrap_or(f32::NAN)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeGlyphFitBaseline<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        centre_y: jfloat,
        ascent: jfloat,
        descent: jfloat,
    ) -> jfloat {
        guarded(
            || crate::facade::glyph_fit_baseline(centre_y, ascent, descent),
            None,
        )
        .unwrap_or(f32::NAN)
    }

    // ---- v4.1.20: KeySkin colour maths -----------------------------------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeySkinKeyGlyph<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        theme: jint,
        position: jfloat,
        level: jint,
    ) -> jint {
        guarded(
            || crate::facade::keyskin_key_glyph(theme, position, level),
            None,
        )
        .unwrap_or(0)
    }

    /// v6.6.915: `FlexCandidateView.applyCell` badge style (bg, fg, sizeSp).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandBadgeStyle<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        state: jint,
    ) -> jintArray {
        let vals = guarded(|| crate::facade::cand_badge_style(state as i32), vec![0, 0, 11]);
        to_int_array(&mut env, &vals)
    }

    /// v6.6.915: `FlexCandidateView.applyCell` glow (color, radiusDp).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandGlow<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        highlighted: jboolean,
    ) -> jintArray {
        let vals = guarded(
            || crate::facade::cand_glow(highlighted != JNI_FALSE),
            vec![0xCCF2F8, 1],
        );
        to_int_array(&mut env, &vals)
    }

    /// v6.6.915: `KeySkin.skeuoStack` face colours (top, bottom).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSkuoFacePair<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        base: jint,
        face_factor: jfloat,
        function: jboolean,
    ) -> jintArray {
        let vals = guarded(
            || crate::facade::skuo_face_pair(base, face_factor, function != JNI_FALSE),
            vec![base, base],
        );
        to_int_array(&mut env, &vals)
    }

    /// v6.6.915: `KeySkin.skeuoStack` layer insets (shadow, light, face, sheenTop, sheenBottom).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSkuoStackInsets<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        e: jint,
    ) -> jintArray {
        let vals = guarded(|| crate::facade::skuo_stack_insets(e), vec![0, 0, 1, 2, 2]);
        to_int_array(&mut env, &vals)
    }

    /// v6.6.915: `KeySkin.skeuoStack` layer colours (shadow, light, stroke, sheen).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSkuoStackColors<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        shadow_a: jint,
        light_a: jint,
        base: jint,
        face_factor: jfloat,
        function: jboolean,
    ) -> jintArray {
        let vals = guarded(
            || crate::facade::skuo_stack_colors(
                shadow_a, light_a, base, face_factor, function != JNI_FALSE),
            vec![0, 0, base, 0],
        );
        to_int_array(&mut env, &vals)
    }

    /// v6.6.913: `KeySkin.gradientColorAt` — fixed 10-slot memo colour lookup.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeySkinGradientColor<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        theme: jint,
        level: jint,
        position: jfloat,
    ) -> jint {
        guarded(
            || crate::facade::keyskin_gradient_color(theme as i32, level as i32, position),
            0,
        ) as jint
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeySkinCandidateGlyph<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        theme: jint,
        position: jfloat,
        level: jint,
    ) -> jint {
        guarded(
            || crate::facade::keyskin_candidate_glyph(theme, position, level),
            None,
        )
        .unwrap_or(0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeySkinGradientRamp<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        theme: jint,
        position: jfloat,
        level: jint,
    ) -> jintArray {
        let ramp = match guarded(
            || crate::facade::keyskin_gradient_ramp(theme, position, level),
            None,
        ) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let arr = match env.new_int_array(ramp.len() as jsize) {
            Ok(a) => a,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        if env.set_int_array_region(&arr, 0, &ramp).is_err() {
            clear(&mut env);
            return std::ptr::null_mut();
        }
        arr.into_raw()
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeySkinManipulate<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        color: jint,
        factor: jfloat,
    ) -> jint {
        guarded(|| crate::facade::keyskin_manipulate(color, factor), None).unwrap_or(0)
    }

    /// v6.6.899: `KeySkin.skeuoBaseColor` cold-metal tint.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeySkinSkeuoBase<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        level: jint,
        gradient_enabled: jboolean,
        position: jfloat,
        function: jboolean,
    ) -> jint {
        guarded(
            || crate::facade::keyskin_skeuo_base_color(
                level as i32, gradient_enabled != 0, position, function != 0,
            ),
            None,
        )
        .unwrap_or(0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeySkinBlend<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        color_a: jint,
        color_b: jint,
        k: jfloat,
    ) -> jint {
        guarded(
            || crate::facade::keyskin_blend(color_a, color_b, k),
            None,
        )
        .unwrap_or(0)
    }

    /// v4.1.22: copy a Vec<i32> into a Java int[]; null on any JNI failure.
    fn to_int_array(env: &mut JNIEnv, vals: &[i32]) -> jintArray {
        let arr = match env.new_int_array(vals.len() as jsize) {
            Ok(a) => a,
            Err(_) => {
                clear(env);
                return std::ptr::null_mut();
            }
        };
        if env.set_int_array_region(&arr, 0, vals).is_err() {
            clear(env);
            return std::ptr::null_mut();
        }
        arr.into_raw()
    }

    // ---- v4.1.21: scattered pure helpers ---------------------------------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeVisualWidth<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jfloat {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return f32::NAN,
        };
        guarded(|| crate::facade::visual_width(&s), None).unwrap_or(f32::NAN)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeBadgeNum<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        n: jint,
    ) -> jstring {
        match guarded(|| crate::facade::badge_num(n as i32), None) {
            Some(v) => to_jstring(&mut env, v),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeColumnRatio<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        index: jint,
        count: jint,
    ) -> jfloat {
        guarded(
            || crate::facade::column_ratio(index as i32, count as i32),
            None,
        )
        .unwrap_or(f32::NAN)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeMix64<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        h: jlong,
        v: jlong,
    ) -> jlong {
        guarded(|| crate::facade::mix64(h, v), None).unwrap_or(h)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeHashOf<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jlong {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return 0,
        };
        guarded(|| crate::facade::hash_of(&s), None).unwrap_or(0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativePrefixUpper<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        code: JString<'local>,
    ) -> jstring {
        let s = match arg_string(&mut env, &code) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        match guarded(|| crate::facade::prefix_upper(&s), None) {
            Some(v) => to_jstring(&mut env, v),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeResultCodeHash<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        code: JString<'local>,
    ) -> jint {
        let s = match arg_string(&mut env, &code) {
            Some(v) => v,
            None => return 0,
        };
        guarded(|| crate::facade::result_code_hash(&s), None).unwrap_or(0)
    }

    // ---- v4.1.22: render-side pure maths ---------------------------------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeBallTexture<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        n: jint,
    ) -> jintArray {
        match guarded(|| crate::facade::ball_pixels(n as i32), None) {
            Some(v) => to_int_array(&mut env, &v),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeShadowTexture<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        n: jint,
    ) -> jintArray {
        match guarded(|| crate::facade::shadow_pixels(n as i32), None) {
            Some(v) => to_int_array(&mut env, &v),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativePuaSpans<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jintArray {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        match guarded(|| crate::facade::pua_spans(&s), None) {
            Some(v) => to_int_array(&mut env, &v),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidateSizeKey<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
        tf_id: jint,
        base_bits: jint,
        sd_bits: jint,
        max_text_w: jint,
    ) -> jlong {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return 0,
        };
        guarded(
            || crate::facade::size_cache_key(&s, tf_id, base_bits, sd_bits, max_text_w),
            None,
        )
        .unwrap_or(0)
    }

    // ---- v6.6.666: key layouts + ASR text --------------------------------
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeyLayoutRows<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        page: jint,
        expanded: jboolean,
    ) -> jobjectArray {
        match guarded(
            || crate::facade::keylayout_rows(page as i32, expanded != 0),
            None,
        ) {
            Some(rows) => to_string_2d_array(&mut env, &rows),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    /// v6.6.899: keycap label (`WubiInputMethod.displayLabel`) as a pure fn.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeDisplayLabel<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        k: JString<'local>,
        chinese_mode: jboolean,
        page: jint,
        sci_deg: jboolean,
    ) -> jstring {
        let key = match arg_string(&mut env, &k) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(
            || crate::facade::display_label(&key, chinese_mode != 0, page as i32, sci_deg != 0),
            None,
        );
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeKeyLayoutPageName<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        page: jint,
    ) -> jstring {
        match guarded(|| crate::facade::keylayout_page_name(page as i32), None) {
            Some(v) => to_jstring(&mut env, v),
            None => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeNormalizeAsrText<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        text: JString<'local>,
    ) -> jstring {
        let s = match arg_string(&mut env, &text) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        match guarded(|| crate::facade::normalize_asr_text(&s), None) {
            Some(v) => to_jstring(&mut env, v),
            None => std::ptr::null_mut(),
        }
    }

    // v6.6.667 (P2): CandidateStyle pure numeric helpers.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidateDisplayScale<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        w_dp: jint,
        sw_dp: jint,
    ) -> jfloat {
        guarded(|| crate::facade::candidate_display_scale(w_dp, sw_dp), 1.0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidateTextSize<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        raw: jint,
        scale: jfloat,
    ) -> jfloat {
        guarded(|| crate::facade::candidate_text_size(raw, scale), 26.0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidateFontIndex<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        v: jint,
    ) -> jint {
        guarded(|| crate::facade::candidate_font_index(v), 0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidateGroupSize<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        v: jint,
    ) -> jint {
        guarded(|| crate::facade::candidate_group_size(v), 20)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidateColumns<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        v: jint,
    ) -> jint {
        guarded(|| crate::facade::candidate_columns(v), 3)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidateRows<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        v: jint,
    ) -> jint {
        guarded(|| crate::facade::candidate_rows(v), 6)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandidateCustomStamp<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        last_modified: jlong,
        length: jlong,
    ) -> jlong {
        guarded(|| crate::facade::candidate_custom_stamp(last_modified, length), i64::MIN)
    }

    // v6.6.670 (P1-2/P1-3): local N-gram next-word prediction + persistence.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativePredictLearn<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        prev: JString<'local>,
        next: JString<'local>,
        now_ms: jlong,
    ) {
        let a = match arg_string(&mut env, &prev) {
            Some(v) => v,
            None => return,
        };
        let b = match arg_string(&mut env, &next) {
            Some(v) => v,
            None => return,
        };
        let _ = guarded(|| crate::facade::predict_learn(&a, &b, now_ms), false);
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativePredictQuery<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        context: JString<'local>,
        now_ms: jlong,
        limit: jint,
    ) -> jobjectArray {
        let ctx = match arg_string(&mut env, &context) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let rows = guarded(|| crate::facade::predict_query(&ctx, now_ms, limit), Vec::new());
        to_string_array(&mut env, &rows)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativePredictExport<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
    ) -> jstring {
        let out = guarded(|| crate::facade::predict_export(), String::new());
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativePredictImport<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        data: JString<'local>,
    ) -> jboolean {
        let d = match arg_string(&mut env, &data) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        if guarded(|| crate::facade::predict_import(&d), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeBoundedStatus<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        msg: JString<'local>,
        max: jint,
    ) -> jstring {
        let m = match arg_string(&mut env, &msg) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::bounded_status(&m, max as i32), None);
        opt_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeLooksSensitiveClip<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        s: JString<'local>,
    ) -> jboolean {
        let v = match arg_string(&mut env, &s) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        if guarded(|| crate::facade::looks_sensitive_clip(&v), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeClipDigest<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        s: JString<'local>,
    ) -> jstring {
        let v = match arg_string(&mut env, &s) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let out = guarded(|| crate::facade::clip_digest(&v), None);
        opt_jstring(&mut env, out)
    }

    // ---- v6.6.899 (batch 4): floating-card geometry + candidate grid ----
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFarFieldEditor<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        cursor_valid: jboolean,
        screen_h_px: jint,
        keyboard_h_px: jint,
        editor_bottom: jfloat,
        cursor_screen_y: jfloat,
        dp36: jint,
        dp180: jint,
    ) -> jboolean {
        guarded(
            || crate::facade::follow_far_field_editor(
                cursor_valid != 0, screen_h_px as i32, keyboard_h_px as i32,
                editor_bottom, cursor_screen_y, dp36 as i32, dp180 as i32,
            ) as jboolean,
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFarFieldReachPct<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        v: jint,
    ) -> jint {
        guarded(|| crate::facade::follow_far_field_reach_pct(v as i32), 45)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeAutoHeadroomNeeded<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        screen_h_px: jint,
        keyboard_h_px: jint,
        cursor_screen_y: jfloat,
        card_budget_px: jint,
        gap_px: jint,
        min_px: jint,
        max_px: jint,
    ) -> jint {
        guarded(
            || crate::facade::follow_auto_headroom_needed(
                screen_h_px as i32, keyboard_h_px as i32, cursor_screen_y,
                card_budget_px as i32, gap_px as i32, min_px as i32, max_px as i32,
            ),
            min_px as i32,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFarFieldCeiling<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        physical_cap: jint,
        screen_h_px: jint,
        reach_pct: jint,
    ) -> jint {
        guarded(
            || crate::facade::follow_far_field_ceiling(
                physical_cap as i32, screen_h_px as i32, reach_pct as i32,
            ),
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFarFieldTarget<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        screen_h_px: jint,
        keyboard_h_px: jint,
        editor_bottom: jfloat,
        cursor_valid: jboolean,
        cursor_screen_y: jfloat,
        dp36: jint,
        field_gap_px: jint,
        ceiling: jint,
        fixed_px: jint,
    ) -> jint {
        guarded(
            || crate::facade::follow_far_field_target(
                screen_h_px as i32, keyboard_h_px as i32, editor_bottom, cursor_valid != 0,
                cursor_screen_y, dp36 as i32, field_gap_px as i32, ceiling as i32,
                fixed_px as i32,
            ),
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFarFieldAuto<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        screen_h_px: jint,
        keyboard_h_px: jint,
        editor_bottom: jfloat,
        no_cursor_field_px: jint,
        field_gap_px: jint,
        fixed_px: jint,
        physical_cap: jint,
    ) -> jint {
        guarded(
            || crate::facade::follow_far_field_auto(
                screen_h_px as i32, keyboard_h_px as i32, editor_bottom,
                no_cursor_field_px as i32, field_gap_px as i32, fixed_px as i32,
                physical_cap as i32,
            ),
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFollowPhysicalCap<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        screen_h_px: jint,
        screen_h_live: jint,
        keyboard_h_px: jint,
        dp24: jint,
        compact: jboolean,
        dp72: jint,
        fixed_px: jint,
    ) -> jint {
        guarded(
            || crate::facade::follow_physical_cap(
                screen_h_px as i32, screen_h_live as i32, keyboard_h_px as i32, dp24 as i32,
                compact != 0, dp72 as i32, fixed_px as i32,
            ),
            0,
        )
    }

    /// v6.6.913: `WubiInputMethod.fixedHeadroomPx` — 60% cap, 80dp floor.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFollowFixedHeadroom<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        preset_dp: jint,
        screen_h_live: jint,
        dp80: jint,
    ) -> jint {
        guarded(
            || crate::facade::follow_fixed_headroom(
                preset_dp as i32, screen_h_live as i32, dp80 as i32),
            dp80 as i32,
        ) as jint
    }

    /// v6.6.913: `WubiInputMethod.panelHeadroomPx` — panel + raise, capped at
    /// the physical headroom, floored at 16dp.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFollowPanelHeadroom<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        panel_h: jint,
        raise_px: jint,
        physical_cap_px: jint,
        dp16: jint,
    ) -> jint {
        guarded(
            || crate::facade::follow_panel_headroom(
                panel_h as i32, raise_px as i32, physical_cap_px as i32, dp16 as i32),
            dp16 as i32,
        ) as jint
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFollowCompactDisplay<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        screen_h_px: jint,
        keyboard_h_px: jint,
        dp700: jint,
    ) -> jboolean {
        guarded(
            || crate::facade::follow_compact_display(
                screen_h_px as i32, keyboard_h_px as i32, dp700 as i32,
            ) as jboolean,
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFollowCardAlpha<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        top: jfloat,
        safe_top: jfloat,
        h: jfloat,
        kb_top: jfloat,
    ) -> jint {
        guarded(|| crate::facade::follow_card_alpha(top, safe_top, h, kb_top), 0xFF)
    }




    /// v6.6.913: `FlexCandidateView.vpadDp` — folded vpad with 12dp floor.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandCellVpadDp<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        base_vpad_dp: jint,
        display_scale: jfloat,
    ) -> jint {
        guarded(
            || crate::facade::cand_cell_vpad_dp(base_vpad_dp as i32, display_scale),
            12,
        ) as jint
    }

    /// v6.6.913: `FlexCandidateView.lineHeightDp` — size*1.4 floor vs measured.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandLineHeightDp<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        size_sp: jfloat,
        measured_dp: jint,
    ) -> jint {
        guarded(
            || crate::facade::cand_line_height_dp(size_sp, measured_dp as i32),
            measured_dp as i32,
        ) as jint
    }

    /// v6.6.913: `FlexCandidateView.rowHeightDp` — row total, 24dp floor.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandRowHeightDp<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        line_dp: jint,
        vpad_dp: jint,
        margin_dp: jint,
        dp24: jint,
    ) -> jint {
        guarded(
            || crate::facade::cand_row_height_dp(line_dp as i32, vpad_dp as i32,
                                                 margin_dp as i32, dp24 as i32),
            dp24 as i32,
        ) as jint
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandFitFactor<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        vw: jfloat,
    ) -> jfloat {
        guarded(|| crate::facade::cand_fit_factor(vw), 1.0)
    }

    /// v6.6.899 (batch 6): badge label + dim flag for a whole candidate
    /// strip in ONE render pass. Output is
    /// `[u32 count][u8 dim, u16 len, text bytes]*` (see facade).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandChipBatch<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        texts: JObjectArray<'local>,
    ) -> jbyteArray {
        let texts = match arg_string_array(&mut env, &texts) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        let n = texts.len();
        let slots: Vec<i32> = (0..n as i32).collect();
        let bytes = guarded(|| crate::facade::cand_chip_batch(&slots, &texts), Vec::new());
        if bytes.is_empty() {
            return std::ptr::null_mut();
        }
        match env.byte_array_from_slice(&bytes) {
            Ok(a) => a.into_raw(),
            Err(_) => {
                clear(&mut env);
                std::ptr::null_mut()
            }
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeCandFlowGrid<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        cells: JPrimitiveArray<'local, jint>,
        padding_left: jint,
        padding_top: jint,
        padding_right: jint,
        padding_bottom: jint,
        width: jint,
        max_columns: jint,
        top_tight: jboolean,
        min_content_height: jint,
    ) -> jintArray {
        let cells = match arg_int_array(&mut env, &cells) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        // Six ints per cell (w, h, l, t, r, b); drop a trailing partial cell.
        let cells = &cells[..cells.len() - cells.len() % 6];
        let grid = guarded(
            || crate::facade::cand_flow_grid(
                cells, padding_left as i32, padding_top as i32, padding_right as i32,
                padding_bottom as i32, width as i32, max_columns as i32, top_tight != 0,
                min_content_height as i32,
            ),
            Vec::new(),
        );
        if grid.is_empty() {
            return std::ptr::null_mut();
        }
        to_int_array(&mut env, &grid)
    }

    // ---- v6.6.899 (batch 5): remaining UI/editor pure decisions (uiutil.rs) ----
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiIsPrivateEditor<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        info_present: jboolean,
        ime_options: jint,
        input_type: jint,
    ) -> jboolean {
        guarded(
            || crate::facade::ui_is_private_editor(info_present != 0, ime_options as i32,
                    input_type as i32) as jboolean,
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiComputeSplit<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        mode: jint,
        screen_w_dp: jint,
        smallest_w_dp: jint,
        live_w_dp: jint,
    ) -> jboolean {
        guarded(
            || crate::facade::ui_compute_split(
                mode as i32, screen_w_dp as i32, smallest_w_dp as i32, live_w_dp as i32,
            ) as jboolean,
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiSplitGapPx<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        split_mode: jboolean,
        live_w_px: jint,
        dp70: jint,
        dp240: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_split_gap_px(
                split_mode != 0, live_w_px as i32, dp70 as i32, dp240 as i32,
            ),
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiAutoHeightCapDp<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        screen_h_dp: jint,
        min_kb_dp: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_auto_height_cap_dp(screen_h_dp as i32, min_kb_dp as i32),
            320,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiSavedHeightDp<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        has_pref: jboolean,
        pref_dp: jint,
        screen_h_dp: jint,
        smallest_w_dp: jint,
        min_kb_dp: jint,
        default_kb_dp: jint,
        cap_dp: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_saved_height_dp(
                has_pref != 0, pref_dp as i32, screen_h_dp as i32, smallest_w_dp as i32,
                min_kb_dp as i32, default_kb_dp as i32, cap_dp as i32,
            ),
            default_kb_dp as i32,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiGlyphTextSize<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        height_dp: jint,
        rows: jint,
        scale_pct: jint,
        folded: jboolean,
        letter_page: jboolean,
        w_dp: jint,
        cols: jint,
    ) -> jfloat {
        guarded(
            || crate::facade::ui_glyph_text_size(
                height_dp as i32, rows as i32, scale_pct as i32, folded != 0,
                letter_page != 0, w_dp as i32, cols as i32,
            ),
            18.0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiLabelTextSize<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        len: jint,
        glyph: jfloat,
        folded: jboolean,
        page: jint,
        w_dp: jint,
        cols: jint,
        height_dp: jint,
        rows: jint,
    ) -> jfloat {
        guarded(
            || crate::facade::ui_label_text_size(
                len as i32, glyph, folded != 0, page as i32, w_dp as i32, cols as i32,
                height_dp as i32, rows as i32,
            ),
            18.0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiPanelRestore<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        parent_w: jint,
        parent_h: jint,
        w: jint,
        x: jint,
        y: jint,
        h: jint,
        dp220: jint,
        dp16: jint,
        dp4: jint,
        dp60: jint,
        dp150: jint,
        dp620: jint,
    ) -> jintArray {
        let out = guarded(
            || crate::facade::ui_panel_restore(
                parent_w as i32, parent_h as i32, w as i32, x as i32, y as i32, h as i32,
                dp220 as i32, dp16 as i32, dp4 as i32, dp60 as i32, dp150 as i32, dp620 as i32,
            ),
            Vec::new(),
        );
        if out.is_empty() {
            return std::ptr::null_mut();
        }
        to_int_array(&mut env, &out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiPanelDragX<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        start_left: jint,
        dx: jint,
        panel_w: jint,
        parent_w: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_panel_drag_x(
                start_left as i32, dx as i32, panel_w as i32, parent_w as i32,
            ),
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiPanelDragY<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        start_top: jint,
        dy: jint,
        parent_h: jint,
        dp60: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_panel_drag_y(
                start_top as i32, dy as i32, parent_h as i32, dp60 as i32,
            ),
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiPanelResizeW<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        start_w: jint,
        dx: jint,
        left: jint,
        parent_w: jint,
        dp220: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_panel_resize_w(
                start_w as i32, dx as i32, left as i32, parent_w as i32, dp220 as i32,
            ),
            dp220 as i32,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiPanelResizeH<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        start_h: jint,
        dy: jint,
        dp180: jint,
        dp620: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_panel_resize_h(
                start_h as i32, dy as i32, dp180 as i32, dp620 as i32,
            ),
            dp180 as i32,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiDelSwipe<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        dx: jfloat,
        dy: jfloat,
        dp40: jint,
    ) -> jboolean {
        guarded(
            || crate::facade::ui_del_swipe_recognized(dx, dy, dp40 as i32) as jboolean,
            0,
        )
    }

    /// v6.6.912: FollowCardMetrics geometry+digest equality check.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFollowCardMatches<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        a_sig: jlong,
        a_w: jint,
        a_h: jint,
        a_chips: jint,
        sig: jlong,
        width_cap: jint,
        height_cap: jint,
        chips: jint,
    ) -> jboolean {
        if guarded(
            || crate::facade::follow_card_matches(
                a_sig as i64, a_w as i32, a_h as i32, a_chips as i32,
                sig as i64, width_cap as i32, height_cap as i32, chips as i32),
            false,
        ) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// v6.6.912: SkinSnapshot 14-field equality check (`int[]` ints).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeSkinSnapshotSame<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        a: JPrimitiveArray<'local, jint>,
        b: JPrimitiveArray<'local, jint>,
    ) -> jboolean {
        let av = match arg_int_array(&mut env, &a) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        let bv = match arg_int_array(&mut env, &b) {
            Some(v) => v,
            None => return JNI_FALSE,
        };
        if guarded(|| crate::facade::skin_snapshot_same(&av, &bv), false) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    /// v6.6.911: candidate highlight wrap-around + page re-anchor.
    /// Returns `[highlighted, groupStart]`; null on panic (caller keeps old).
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiCandCursorMove<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        highlighted: jint,
        group_start: jint,
        n: jint,
        visible_group: jint,
        delta: jint,
    ) -> jintArray {
        let (h, g) = guarded(
            || crate::facade::ui_cand_cursor_move(
                highlighted as i32, group_start as i32, n as i32,
                visible_group as i32, delta as i32),
            (highlighted as i32, group_start as i32),
        );
        match env.new_int_array(2) {
            Ok(arr) => {
                if env.set_int_array_region(&arr, 0, &[h, g]).is_err() {
                    clear(&mut env);
                    return std::ptr::null_mut();
                }
                arr.into_raw()
            }
            Err(_) => {
                clear(&mut env);
                std::ptr::null_mut()
            }
        }
    }

    /// v6.6.911: candidate whole-group paging clamp.
    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiCandPageStart<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        group_start: jint,
        n: jint,
        visible_group: jint,
        delta: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_cand_page_start(
                group_start as i32, n as i32, visible_group as i32, delta as i32),
            group_start as i32,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiClockFormatTime<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        hour24: jint,
        minute: jint,
        is_24h: jboolean,
    ) -> jstring {
        let out = guarded(
            || crate::facade::ui_clock_format_time(hour24 as i32, minute as i32, is_24h != 0),
            String::new(),
        );
        if out.is_empty() {
            return std::ptr::null_mut();
        }
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiClockMinuteDelay<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        now_ms: jlong,
    ) -> jlong {
        guarded(|| crate::facade::ui_clock_next_minute_delay(now_ms), 60_000)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiClockTap<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        taps: jint,
        last_tap_at: jlong,
        up_ms: jlong,
        hold_ms: jlong,
        max_hold_ms: jlong,
        gap_ms: jlong,
    ) -> jni::sys::jlongArray {
        let out_v = guarded(
            || crate::facade::ui_clock_tap(
                taps as i32, last_tap_at, up_ms, hold_ms, max_hold_ms, gap_ms,
            ),
            vec![taps as i64, last_tap_at, 0],
        );
        let out: [jlong; 3] = [out_v[0], out_v[1], out_v[2]];
        let arr = match env.new_long_array(3) {
            Ok(a) => a,
            Err(_) => {
                clear(&mut env);
                return std::ptr::null_mut();
            }
        };
        if env.set_long_array_region(&arr, 0, &out).is_err() {
            clear(&mut env);
            return std::ptr::null_mut();
        }
        arr.into_raw()
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiAutoDebounce<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        edit_seq: jlong,
        rebuilt_seq: jlong,
        now_ms: jlong,
        first_pending_at: jlong,
        debounce_ms: jlong,
        max_coalesce_ms: jlong,
    ) -> jboolean {
        guarded(
            || crate::facade::ui_auto_debounce(
                edit_seq, rebuilt_seq, now_ms, first_pending_at, debounce_ms, max_coalesce_ms,
            ) as jboolean,
            1,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiJobAdmit<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        pending: jint,
        max_pending: jint,
    ) -> jboolean {
        guarded(
            || crate::facade::ui_job_admit(pending as i32, max_pending as i32) as jboolean,
            1,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiClipAccept<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        text_len: jint,
        min_len: jint,
        max_len: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_clip_accept(text_len as i32, min_len as i32, max_len as i32),
            -1,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiRimeCodeLike<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        s: JString<'local>,
    ) -> jboolean {
        let s = match arg_string(&mut env, &s) {
            Some(v) => v,
            None => return 0,
        };
        guarded(|| crate::facade::ui_rime_code_like(&s) as jboolean, 0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiRimeHasNonAscii<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        s: JString<'local>,
    ) -> jboolean {
        let s = match arg_string(&mut env, &s) {
            Some(v) => v,
            None => return 0,
        };
        guarded(|| crate::facade::ui_rime_has_non_ascii(&s) as jboolean, 0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeUiClipEvictCount<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        len_before: jint,
        capacity: jint,
    ) -> jint {
        guarded(
            || crate::facade::ui_clip_evict_count(len_before as i32, capacity as i32),
            0,
        )
    }

    #[no_mangle]
    pub extern "system" fn Java_com_ergou_wubiime_NativeCore_nativeFollowCardSignature<'local>(
        _env: JNIEnv<'local>,
        _class: JClass<'local>,
        content_sig: jlong,
        width_cap_px: jint,
        height_cap_px: jint,
        style_gen: jint,
        chips_max_h: jint,
    ) -> jlong {
        guarded(
            || crate::facade::follow_card_signature(
                content_sig,
                width_cap_px as i32,
                height_cap_px as i32,
                style_gen as i32,
                chips_max_h as i32,
            ),
            0i64,
        )
    }
}
