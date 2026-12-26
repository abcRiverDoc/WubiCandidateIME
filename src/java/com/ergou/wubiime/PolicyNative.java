package com.ergou.wubiime;

/**
 * v4.1.2 (Rust 化 P1): JNI bridge for the pure-logic rules shared with the
 * desktop engine — {@link AiPolicy} (prompt / parser / voice guardrails) and
 * {@link SentenceCore} (五笔98整句 WBS1 table + DP).
 *
 * <p>This class imports ONLY {@code java.*} so the host test harness in gate
 * #66 can compile it without android.jar. Library loading is centralised in
 * {@link NativeLoader}. When {@code libcyime_core.so} is missing (unsupported
 * ABI / host JVM), {@link #available()} stays false and callers fail closed
 * (no Java fallback has existed since v4.1.19). Native null results mean
 * "rule rejected the input".
 */
final class PolicyNative {
    private PolicyNative() {}

    private static final boolean AVAILABLE = NativeLoader.cyimeCore();

    static boolean available() {
        return AVAILABLE;
    }

    static native String nativeAiContextTail(String text);

    static native boolean nativeAiHasSymbolBoundary(String text);

    static native String nativeAiUserPrompt(String preedit, String first,
                                            String context);

    static native String nativeAiSignature(String preedit, String first,
                                           String context);

    // v6.6.893: context-enriched completion policy (date/time, scene, Top-K).
    static native String nativeAiSceneLabel(int inputType);

    static native String nativeAiUserPromptRich(String preedit, String first,
                                                String context, String top,
                                                String date, String weekday,
                                                int hour, String scene);

    static native String nativeAiSignatureRich(String preedit, String first,
                                               String context, String metaKey);

    static native String[] nativeAiParseCompletionsRich(String raw,
                                                        String context,
                                                        String first,
                                                        String top,
                                                        String date,
                                                        String weekday);

    static native String nativeAiSanitize(String raw);

    static native String nativeAiDedupeCompletion(String text, String context,
                                                  String first);

    static native String nativeAiCollapseRepeats(String text);

    static native String[] nativeAiParseCompletions(String raw, String context,
                                                    String first);

    static native String nativeAiVoiceUserPrompt(String text);

    static native String nativeAiSanitizeVoice(String raw, String original);

    static native boolean nativeAiPreservesAnchors(String original,
                                                   String corrected);

    // v6.6.893: ChenQiao-style sentence hint policy.
    static native String[] nativeSentenceHintSegments(String text);

    static native String nativeSentenceHintPrefix(String text);

    static native String nativeSentenceHintBestSuffix(String[] entries,
                                                      String prefix, int maxLen);

    static native String nativeSentenceHintStrip(String line, String candidate);
    // v6.6.899: in-memory sentence bank state (was SentenceHintBank.java).
    static native void nativeSentenceBankObserve(String text);

    static native String nativeSentenceBankSuggest(String prefix);

    static native void nativeSentenceBankClear();

    static native int nativeSentenceBankSize();


    static native boolean nativeSentenceLoad(byte[] data);

    static native String nativeSentenceDecode(String code);

    static native int nativeSentenceSize();
}
