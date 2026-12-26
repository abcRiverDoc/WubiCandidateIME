package com.ergou.wubiime;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * v4.0.999: fixed-name JNI bridge to the bundled llama.cpp wrapper.
 *
 * Two native libraries ship in the APK:
 *   libllama_jni_i8mm.so  - armv8.6-a+fp16+dotprod+i8mm, preferred on CPUs
 *                           whose /proc/cpuinfo lists "i8mm" (Snapdragon 8
 *                           Elite Gen 5 etc.);
 *   libllama_jni.so       - armv8.2-a+dotprod fallback for every other arm64
 *                           CPU with asimddp.
 * Exactly one library is loaded; both export the same JNI symbols.
 */
final class AiNative {
    private static boolean tried = false;
    private static boolean loaded = false;
    private static boolean i8mm = false;

    private AiNative() {}

    static synchronized boolean available() {
        if (!tried) {
            tried = true;
            try {
                // Both libraries need at least armv8.2 dotprod. Refuse to load
                // on CPUs without asimddp so unsupported arm64 devices degrade
                // visibly instead of dying with SIGILL.
                String info = cpuInfo();
                if (info == null || !info.contains("asimddp")) {
                    loaded = false;
                    return false;
                }
                if (info.contains("i8mm")) {
                    try {
                        NativeLoader.load("llama_jni_i8mm");
                        loaded = true;
                        i8mm = true;
                        return true;
                    } catch (Throwable t) {
                        // i8mm library missing/unusable: fall through to the
                        // dotprod-only library below.
                        i8mm = false;
                    }
                }
                NativeLoader.load("llama_jni");
                loaded = true;
            } catch (Throwable t) {
                loaded = false;
            }
        }
        return loaded;
    }

    /** True when the i8mm-optimised library is the one loaded. */
    static synchronized boolean usingI8mm() {
        return loaded && i8mm;
    }

    private static String cpuInfo() {
        try {
            InputStream in = new FileInputStream("/proc/cpuinfo");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 65536) {
                out.write(buf, 0, n);
            }
            in.close();
            return new String(out.toByteArray(), "ISO-8859-1");
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean hasArmDotProd() {
        String info = cpuInfo();
        return info != null && info.contains("asimddp");
    }

    static boolean hasArmI8mm() {
        String info = cpuInfo();
        return info != null && info.contains("i8mm");
    }

    static native long nativeLoad(String modelPath);

    /**
     * @param mode 1 = completion (few-shot prefix), 0 = voice correction
     * @return UTF-8 bytes of the generated reply (may be empty), or null
     */
    static native byte[] nativeGenerate(long handle, String system, String user,
                                        int maxTokens, int mode);

    /**
     * v4.1.23: pre-decode + snapshot the fixed prompt prefix so the first
     * nativeGenerate call only pays suffix prefill + generation. mode 1 =
     * completion few-shot prefix, 0 = voice correction prefix.
     */
    static native boolean nativeWarmPrefix(long handle, String system, int mode);

    /**
     * v6.6.670: cooperative cancel used by AiComplete's timeout watchdog. Safe
     * to call while nativeGenerate is running (never blocks on the model lock).
     */
    static native void nativeCancel(long handle);

    static native void nativeFree(long handle);
}
