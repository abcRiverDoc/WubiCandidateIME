package com.ergou.wubiime;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * v4.0.999: fixed-name JNI bridge to the bundled llama.cpp wrapper.
 *
 * The APK carries a single libllama_jni.so built for armv8.2-a+dotprod, which
 * every arm64 device runs. Loading is refused on CPUs without the asimddp
 * capability so unsupported devices degrade visibly instead of dying with
 * SIGILL.
 */
final class AiNative {
    private static boolean tried = false;
    private static boolean loaded = false;

    private AiNative() {}

    static synchronized boolean available() {
        if (!tried) {
            tried = true;
            try {
                String info = cpuInfo();
                if (info == null || !info.contains("asimddp")) {
                    loaded = false;
                    return false;
                }
                NativeLoader.load("llama_jni");
                loaded = true;
            } catch (Throwable t) {
                loaded = false;
            }
        }
        return loaded;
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
