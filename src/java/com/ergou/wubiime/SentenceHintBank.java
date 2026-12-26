package com.ergou.wubiime;

/**
 * v6.6.893: in-memory dynamic sentence bank for ChenQiao-style 语句提示.
 *
 * v6.6.899: the frequency+recency container (was a Java LinkedHashMap) now
 * lives in rust_core/src/sentence_hint.rs (`bank_observe` / `bank_suggest` /
 * `bank_clear` / `bank_size`); this class is only the Java-facing facade so
 * call sites keep reading naturally.
 */
final class SentenceHintBank {

    /** Learn one committed string. */
    void observe(String text) {
        if (text == null || text.isEmpty()) return;
        PolicyNative.nativeSentenceBankObserve(text);
    }

    /** Best suffix continuing `prefix`, or "" when the bank has no hit. */
    String suggest(String prefix) {
        if (prefix == null || prefix.isEmpty()) return "";
        String r = PolicyNative.nativeSentenceBankSuggest(prefix);
        return r == null ? "" : r;
    }

    void clear() {
        PolicyNative.nativeSentenceBankClear();
    }

    int size() {
        return PolicyNative.nativeSentenceBankSize();
    }
}
