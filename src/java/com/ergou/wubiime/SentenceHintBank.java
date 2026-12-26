package com.ergou.wubiime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v6.6.893: in-memory dynamic sentence bank for ChenQiao-style 语句提示.
 *
 * Learns only from this session's committed text (frequency + recency), never
 * touches disk or network, and is wiped on private-input sessions. All matching
 * / scoring rules live in `rust_core/src/sentence_hint.rs` via AiPolicy; this
 * class is only the bounded state holder.
 */
final class SentenceHintBank {
    private static final int CAP = 128;
    /** Insertion-ordered so recency is stable; value = usage count. */
    private final LinkedHashMap<String, Integer> entries =
            new LinkedHashMap<String, Integer>(CAP, 0.75f, true);

    /** Learn one committed string. */
    void observe(String text) {
        if (text == null || text.isEmpty()) return;
        List<String> segs = AiPolicy.sentenceHintSegments(text);
        for (int i = 0; i < segs.size(); i++) {
            String seg = segs.get(i);
            Integer prev = entries.get(seg);
            entries.put(seg, prev == null ? 1 : Math.min(9999, prev + 1));
        }
        while (entries.size() > CAP) {
            String oldest = entries.keySet().iterator().next();
            entries.remove(oldest);
        }
    }

    /** Best suffix continuing `prefix`, or "" when the bank has no hit. */
    String suggest(String prefix) {
        String p = AiPolicy.sentenceHintPrefix(prefix);
        if (p == null || p.isEmpty() || entries.isEmpty()) return "";
        String[] rows = new String[entries.size()];
        int i = 0;
        for (Map.Entry<String, Integer> e : entries.entrySet()) {
            rows[i++] = e.getValue() + "\t" + e.getKey();
        }
        String out = AiPolicy.sentenceHintBestSuffix(rows, p, 16);
        return out == null ? "" : out;
    }

    /** Privacy wipe (private field / session reset). */
    void clear() {
        entries.clear();
    }

    int size() {
        return entries.size();
    }
}
