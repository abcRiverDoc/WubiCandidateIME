package com.ergou.wubiime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Rules for the on-device AI completer.
 *
 * v4.1.2: the rules live in the shared Rust module `rust_core/src/ai_policy.rs`
 * and are reached through {@link PolicyNative}. v4.1.19 (全盘 Rust 化): the
 * Java fallback bodies were removed — Rust is the only implementation. When
 * the native library is unavailable every method returns its neutral default
 * (empty / null / false / empty list) and never throws.
 *
 * Nothing here touches Android, the network or the filesystem.
 */
public final class AiPolicy {
    private AiPolicy() {}

    public static final String COMMENT = "AI补全";
    public static final String DISPLAY_PREFIX = "AI·";
    public static final int MAX_CANDIDATES = 3;
    public static final int MAX_CHARS = 16;
    public static final int MAX_TOKENS = 48;
    public static final float TEMPERATURE = 0.5f;
    public static final int RESULT_TTL_MS = 30 * 1000;
    public static final int FAIL_COOLDOWN_MS = 15 * 1000;
    public static final int DEBOUNCE_MS = 150;
    /**
     * v6.6.670 (borrowed from laoshi's SpellChecker INFERENCE_TIMEOUT_MS):
     * a candidate generation that exceeds this budget is cancelled
     * cooperatively and enters the normal fail cooldown, so one slow request
     * can never wedge the AI candidate pipeline.
     */
    public static final int CANDIDATE_TIMEOUT_MS = 4000;
    /**
     * v4.0.999: how many already-committed characters from the current round
     * (text after the last punctuation/symbol) are passed to the model.
     */
    public static final int CONTEXT_MAX_CHARS = 24;

    // v6.6.893: scene / date consistency constraints borrowed from
    // TinyRime, chinese-ime-lm and rime-llm-rerank (rather abstain than
    // hallucinate; never contradict the current input scene).
    public static final String SYSTEM_PROMPT =
            "你是输入法整句补全器。前文是用户已经上屏的文字，当前候选是这次要上屏的词，"
            + "时间/场景信息只用于保证措辞与语境一致，不要凭空编造未提及的具体日期、时间、人名或数字。"
            + "给出3条不同措辞的简体中文续写，每条单独一行，每条不超过12个汉字；"
            + "每条从当前候选开始，但不要重复前文；不要编号、不要解释、不要引号、"
            + "不要输出AI字样。";

    /** v4.0.999: voice-result correction prompt (same shared local model). */
    public static final int VOICE_MAX_TOKENS = 96;
    public static final int VOICE_TIMEOUT_MS = 8000;

    public static final String VOICE_SYSTEM_PROMPT =
            "你是输入法语音识别纠错器。把用户的口语识别结果改写成通顺、准确的简体中文："
            + "纠正同音字、错别字、人名和专有名词，去掉口头禅和重复的词（连续说两遍的同一短语只保留一遍），补上合适标点；"
            + "保留英文和数字；只输出修正后的一行文本，不要解释、不要编号、不要引号、"
            + "不要输出AI字样；如果无需修改就原样输出。";

    public static String voiceUserPrompt(String text) {
        String s = text == null ? "" : text;
        if (!PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeAiVoiceUserPrompt(s);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    /**
     * Cleans a voice-correction reply. Returns null when the native call fails
     * (callers then keep the original recognition text).
     */
    public static String sanitizeVoiceCorrection(String raw, String original) {
        if (raw == null) return null;
        String orig = original == null ? "" : original;
        if (!PolicyNative.available()) return null;
        try {
            return PolicyNative.nativeAiSanitizeVoice(raw, orig);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * v4.0.999: numbers, times, amounts and ASCII terms found in the raw
     * recognition text must survive the correction (Latin compared without
     * case). Native failure returns false so the caller falls back to the raw
     * ASR text instead of losing a time or amount.
     */
    public static boolean preservesAnchors(String original, String corrected) {
        if (original == null || original.length() == 0) return true;
        if (corrected == null) return false;
        if (!PolicyNative.available()) return false;
        try {
            return PolicyNative.nativeAiPreservesAnchors(original, corrected);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String userPrompt(String preedit, String firstCandidate) {
        return userPrompt(preedit, firstCandidate, null);
    }

    /**
     * v4.0.999: completion prompt with the current round's already-committed
     * context ("前文").
     */
    public static String userPrompt(String preedit, String firstCandidate, String context) {
        String p = preedit == null ? "" : preedit;
        String f = firstCandidate == null ? "" : firstCandidate;
        String c = context == null ? "" : context;
        if (!PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeAiUserPrompt(p, f, c);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    /** v6.6.893: classify the EditorInfo.inputType into a stable scene label. */
    public static String sceneLabel(int inputType) {
        if (!PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeAiSceneLabel(inputType);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    /**
     * v6.6.893: context-enriched prompt. `topCandidates` / `date` / `weekday`
     * / `hour` / `scene` come from the live IME session; all policy logic is
     * pure Rust so this wrapper stays fallback-only.
     */
    public static String userPromptRich(String preedit, String firstCandidate,
                                        String context, String topCandidates,
                                        String date, String weekday, int hour,
                                        String scene) {
        String p = preedit == null ? "" : preedit;
        String f = firstCandidate == null ? "" : firstCandidate;
        String c = context == null ? "" : context;
        String t = topCandidates == null ? "" : topCandidates;
        String d = date == null ? "" : date;
        String w = weekday == null ? "" : weekday;
        String sc = scene == null ? "" : scene;
        if (!PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeAiUserPromptRich(p, f, c, t, d, w, hour, sc);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    /** v6.6.893: cache signature including the context envelope. */
    public static String signatureRich(String preedit, String firstCandidate,
                                       String context, String metaKey) {
        String p = preedit == null ? "" : preedit;
        String f = firstCandidate == null ? "" : firstCandidate;
        String c = context == null ? "" : context;
        String m = metaKey == null ? "" : metaKey;
        if (!PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeAiSignatureRich(p, f, c, m);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    /** v6.6.893: parse with Top-K echo and date/weekday hallucination guards. */
    public static List<String> parseCompletionsRich(String raw, String context,
                                                    String firstCandidate,
                                                    String topCandidates,
                                                    String date, String weekday) {
        if (raw == null) return new ArrayList<String>();
        String c = context == null ? "" : context;
        String f = firstCandidate == null ? "" : firstCandidate;
        String t = topCandidates == null ? "" : topCandidates;
        String d = date == null ? "" : date;
        String w = weekday == null ? "" : weekday;
        if (!PolicyNative.available()) return new ArrayList<String>();
        try {
            String[] arr = PolicyNative.nativeAiParseCompletionsRich(raw, c, f, t, d, w);
            if (arr != null) return new ArrayList<String>(Arrays.asList(arr));
        } catch (Throwable ignored) {
        }
        return new ArrayList<String>();
    }

    /** v6.6.893: sentence-hint policy wrappers (pure Rust, no Android). */
    public static List<String> sentenceHintSegments(String text) {
        if (text == null || !PolicyNative.available()) return new ArrayList<String>();
        try {
            String[] r = PolicyNative.nativeSentenceHintSegments(text);
            return r == null ? new ArrayList<String>() : new ArrayList<String>(Arrays.asList(r));
        } catch (Throwable ignored) { return new ArrayList<String>(); }
    }

    public static String sentenceHintPrefix(String text) {
        if (text == null || !PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeSentenceHintPrefix(text);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    public static String sentenceHintBestSuffix(String[] entries, String prefix, int maxLen) {
        if (entries == null || entries.length == 0 || prefix == null
                || !PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeSentenceHintBestSuffix(entries, prefix, maxLen);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    public static String sentenceHintStrip(String line, String candidate) {
        if (line == null || !PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeSentenceHintStrip(
                    line, candidate == null ? "" : candidate);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    /** Stable context key used for caching / single-flight / highlight safety. */
    public static String signature(String preedit, String firstCandidate) {
        return signature(preedit, firstCandidate, null);
    }

    public static String signature(String preedit, String firstCandidate, String context) {
        String p = preedit == null ? "" : preedit;
        String f = firstCandidate == null ? "" : firstCandidate;
        String c = context == null ? "" : context;
        if (!PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeAiSignature(p, f, c);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    /** True when text contains punctuation/whitespace/symbols (a round boundary). */
    public static boolean hasSymbolBoundary(String text) {
        if (text == null) return false;
        if (!PolicyNative.available()) return false;
        try {
            return PolicyNative.nativeAiHasSymbolBoundary(text);
        } catch (Throwable ignored) { return false; }
    }

    /**
     * v4.0.999: current-round context tail. Everything up to and including the
     * last punctuation/symbol/whitespace is dropped; only the last
     * CONTEXT_MAX_CHARS content characters (CJK / letters / digits) are kept.
     */
    public static String contextTail(String text) {
        if (text == null || text.length() == 0) return "";
        if (!PolicyNative.available()) return "";
        try {
            String r = PolicyNative.nativeAiContextTail(text);
            return r == null ? "" : r;
        } catch (Throwable ignored) { return ""; }
    }

    /** Whitelist filter; returns null when the line looks like teacher talk or noise. */
    public static String sanitize(String raw) {
        if (raw == null) return null;
        if (!PolicyNative.available()) return null;
        try {
            return PolicyNative.nativeAiSanitize(raw);
        } catch (Throwable ignored) { return null; }
    }

    /**
     * v4.0.999: removes text the model echoed from the already-committed round
     * context. Returns null when nothing new remains.
     */
    public static String dedupeCompletion(String text, String context,
                                          String firstCandidate) {
        if (text == null) return null;
        String c = context == null ? "" : context;
        String f = firstCandidate == null ? "" : firstCandidate;
        if (!PolicyNative.available()) return null;
        try {
            return PolicyNative.nativeAiDedupeCompletion(text, c, f);
        } catch (Throwable ignored) { return null; }
    }

    /**
     * v4.0.999: collapse an immediately repeated phrase of 3+ chars.
     */
    public static String collapseRepeats(String text) {
        if (text == null) return null;
        if (!PolicyNative.available()) return text;
        try {
            String r = PolicyNative.nativeAiCollapseRepeats(text);
            return r == null ? text : r;
        } catch (Throwable ignored) { return text; }
    }

    /** Parses up to 3 distinct valid lines (supports `1. ` / `- ` prefixes). */
    public static List<String> parseCompletions(String raw) {
        return parseCompletions(raw, null, null);
    }

    /**
     * v4.0.999: context-aware parse. Besides the whitelist it drops candidates
     * that repeat the already-committed 前文 and candidates identical to the
     * current candidate.
     */
    public static List<String> parseCompletions(String raw, String context,
                                                String firstCandidate) {
        if (raw == null) return new ArrayList<String>();
        String c = context == null ? "" : context;
        String f = firstCandidate == null ? "" : firstCandidate;
        if (!PolicyNative.available()) return new ArrayList<String>();
        try {
            String[] arr = PolicyNative.nativeAiParseCompletions(raw, c, f);
            if (arr != null) return new ArrayList<String>(Arrays.asList(arr));
        } catch (Throwable ignored) {
        }
        return new ArrayList<String>();
    }
}
