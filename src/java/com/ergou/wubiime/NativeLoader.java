package com.ergou.wubiime;

import java.util.HashMap;
import java.util.HashSet;

/**
 * v6.6.667: process-wide native library loader with one retry policy.
 *
 * <p>Before this class, cyime_core was loaded independently by NativeCore and
 * PolicyNative, and llama_jni was loaded directly by AiNative. Each site had
 * its own transient-failure handling. {@link #load(String)} centralises the
 * idempotent load + 30s retry window so an unsupported ABI or a late-extracted
 * .so behaves identically everywhere.
 *
 * <p>Imports only {@code java.*} so the host-side gate harness can compile
 * PolicyNative without android.jar.
 */
final class NativeLoader {
    private static final long RETRY_WINDOW_NS = 30000000000L;  // 30s

    private static final HashSet<String> LOADED = new HashSet<String>();
    private static final HashMap<String, Long> LAST_TRY =
            new HashMap<String, Long>();

    private NativeLoader() {}

    static synchronized boolean load(String name) {
        if (LOADED.contains(name)) return true;
        long now = System.nanoTime();
        Long prev = LAST_TRY.get(name);
        if (prev != null && now - prev < RETRY_WINDOW_NS) return false;
        LAST_TRY.put(name, now);
        try {
            System.loadLibrary(name);
            LOADED.add(name);
            return true;
        } catch (Throwable ignored) {
            // Transient failure or unsupported ABI: allow a later retry after
            // RETRY_WINDOW_NS instead of poisoning the process permanently.
            return false;
        }
    }

    static boolean cyimeCore() {
        return load("cyime_core");
    }
}
