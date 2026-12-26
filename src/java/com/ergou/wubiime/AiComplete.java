package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * v4.0.999: global (process-wide) on-device AI completer, shared by every
 * input mode and by SettingsActivity. One bundled Qwen3.5-2B-Q4_K_M model,
 * one llama.cpp handle, one cache/cooldown pipeline. No network, no server.
 *
 * Model policy (2026-12-20): assets/ai/model.properties records sha256/bytes
 * and whether this APK actually contains the GGUF. A full/update-model APK
 * bundles assets/ai/Qwen3.5-2B-Q4_K_M.gguf and extracts it once to
 * filesDir/ai/model.gguf (llama.cpp needs a real path for mmap). A lightweight
 * update APK (model unchanged) omits the 1.28GB GGUF and reuses the already
 * extracted private file. After 5 minutes idle or on TRIM_MEMORY_BACKGROUND
 * the ~1.5GB native context is freed; the next request reloads it from disk.
 */
public final class AiComplete {
    public interface Listener {
        void onAiUpdated();
    }

    /** v4.0.999: callback for the shared-model voice correction (UI thread). */
    public interface VoiceCallback {
        /** @param corrected cleaned correction, or null to fall back to raw ASR text. */
        void onVoiceCorrected(String corrected);
    }

    private static final String ASSET_PROPS = "ai/model.properties";
    private static final String DEFAULT_ASSET = "ai/Qwen3.5-2B-Q4_K_M.gguf";
    private static final String MODEL_DIR = "ai";
    private static final String MODEL_NAME = "model.gguf";
    private static final String MARKER_NAME = "model.sha256";
    public static final long DEFAULT_BYTES = 1280835840L;
    public static final String DEFAULT_SHA =
            "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223";
    private static final long IDLE_RELEASE_MS = 2 * 60 * 1000L;
    /**
     * v6.6.681: grace after a cooperative cancel before the in-flight
     * generation is declared wedged. If the native loop never unwinds, the
     * generation is retired (see the stall guard in request()) instead of
     * leaving inFlight=true forever and blocking every later AI request.
     */
    private static final long STALL_GRACE_MS = 2 * 1000L;

    private static final int STATE_OFF = 0;
    private static final int STATE_LOADING = 1;
    private static final int STATE_READY = 2;
    private static final int STATE_ERROR = 3;

    private static AiComplete shared;

    private final Context app;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private long handle = 0;
    private int state = STATE_OFF;
    private String status = "未加载";
    private String lastSig = null;
    private List<String> lastResult = null;
    private long lastResultAt = 0;
    private String failSig = null;
    private long failAt = 0;
    private boolean inFlight = false;
    /** v6.6.681: seq of the generation that currently owns inFlight. */
    private int inFlightSeq = 0;
    /** v6.6.681: number of generations retired by the stall guard. */
    private int stallCount = 0;
    private boolean voiceInFlight = false;
    private int voiceSeq = 0;
    private int candSeq = 0;
    private final List<Runnable> warmWaiters = new ArrayList<Runnable>();
    private volatile Listener listener;
    // v6.6.893: context envelope for the parse stage (Top-K echoes, date and
    // weekday hallucination guards). Set by the IME before requesting.
    private volatile String parseTop = "";
    private volatile String parseDate = "";
    private volatile String parseWeekday = "";

    /** v6.6.893: supply the parse-time context envelope. */
    public void setRichParseMeta(String topCandidates, String date, String weekday) {
        parseTop = topCandidates == null ? "" : topCandidates;
        parseDate = date == null ? "" : date;
        parseWeekday = weekday == null ? "" : weekday;
    }

    private final Runnable idleRelease = new Runnable() {
        public void run() {
            releaseIfIdle();
        }
    };

    private AiComplete(Context ctx) {
        this.app = ctx.getApplicationContext();
    }

    public static synchronized AiComplete get(Context ctx) {
        if (shared == null) shared = new AiComplete(ctx);
        return shared;
    }

    /** v4.1.24: 大模型默认常开，不再需要用户手动启用开关（内部保留守卫方法）。 */
    public static boolean isEnabled(Context ctx) {
        return true;
    }

    public void setListener(Listener l) {
        listener = l;
    }

    private void notifyUpdated() {
        final Listener l = listener;
        if (l == null) return;
        ui.post(new Runnable() {
            public void run() {
                l.onAiUpdated();
            }
        });
    }

    public String status() {
        synchronized (lock) {
            return status;
        }
    }

    /** v6.6.681: observable wedge-isolation counter, zero logcat. */
    public int stallCount() {
        synchronized (lock) {
            return stallCount;
        }
    }

    /** Extract (first run) and load the model off the UI thread. */
    public void warmAsync(final Runnable done) {
        if (!isEnabled(app)) {
            synchronized (lock) {
                status = "已关闭";
            }
            if (done != null) ui.post(done);
            return;
        }
        synchronized (lock) {
            if (state == STATE_READY && handle != 0) {
                if (done != null) ui.post(done);
                return;
            }
            if (done != null) warmWaiters.add(done);
            if (state == STATE_LOADING) return;
            state = STATE_LOADING;
            status = "AI 准备中（首次需解压约 1.28GB 模型）";
        }
        Thread t = new Thread(new Runnable() {
            public void run() {
                doWarm();
                flushWarmWaiters();
                notifyUpdated();
            }
        }, "ai-warm");
        t.setDaemon(true);
        t.start();
    }

    /** Runs callbacks queued while a warm-up was already in progress. */
    private void flushWarmWaiters() {
        List<Runnable> waiters;
        synchronized (lock) {
            if (warmWaiters.isEmpty()) return;
            waiters = new ArrayList<Runnable>(warmWaiters);
            warmWaiters.clear();
        }
        for (int i = 0; i < waiters.size(); i++) ui.post(waiters.get(i));
    }

    private void setError(String s) {
        synchronized (lock) {
            state = STATE_ERROR;
            status = s;
        }
    }

    private static String readText(File f) {
        try {
            InputStream in = new FileInputStream(f);
            byte[] buf = new byte[256];
            int n = in.read(buf);
            in.close();
            if (n <= 0) return "";
            return new String(buf, 0, n, "ISO-8859-1").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void writeMarker(File f, String sha) {
        try {
            OutputStream out = new FileOutputStream(f);
            out.write(sha.getBytes("ISO-8859-1"));
            out.flush();
            out.close();
        } catch (Throwable ignored) {
        }
    }

    private boolean doWarm() {
        try {
            if (!AiNative.available()) {
                setError("此设备不支持 AI 引擎（需 arm64 dotprod）");
                return false;
            }
            long expectedBytes = DEFAULT_BYTES;
            String expectedSha = DEFAULT_SHA;
            boolean bundled = true;
            String assetPath = DEFAULT_ASSET;
            try {
                InputStream pin = app.getAssets().open(ASSET_PROPS);
                Properties props = new Properties();
                props.load(pin);
                pin.close();
                expectedBytes = Long.parseLong(props.getProperty("bytes",
                        String.valueOf(DEFAULT_BYTES)));
                expectedSha = props.getProperty("sha256", DEFAULT_SHA);
                bundled = "1".equals(props.getProperty("bundled", "0"));
                assetPath = props.getProperty("asset", DEFAULT_ASSET);
            } catch (Throwable ignored) {
                // Older full APK without model.properties: model is bundled.
            }
            File dir = new File(app.getFilesDir(), MODEL_DIR);
            if (!dir.isDirectory() && !dir.mkdirs()) {
                setError("无法创建模型目录");
                return false;
            }
            File model = new File(dir, MODEL_NAME);
            File marker = new File(dir, MARKER_NAME);
            File tmp = new File(dir, MODEL_NAME + ".part");
            String mark = readText(marker);
            boolean modelOk = model.isFile() && model.length() == expectedBytes
                    && (mark.length() == 0 || expectedSha.equals(mark));
            // v6.6.675: a previous extraction that crashed after the full temp
            // file was written can be promoted instead of re-extracting 1.28GB.
            if (!modelOk && tmp.isFile() && tmp.length() == expectedBytes) {
                if (tmp.renameTo(model)) {
                    modelOk = model.isFile() && model.length() == expectedBytes;
                }
            }
            if (!modelOk) {
                if (!bundled) {
                    setError("缺少 AI 模型：本次轻量更新包不含模型，请保留旧版数据或安装完整包");
                    return false;
                }
                long usable = dir.getUsableSpace();
                if (usable > 0 && usable < expectedBytes + 64L * 1024 * 1024) {
                    setError("存储空间不足（需约 1.3GB）");
                    return false;
                }
                if (tmp.exists()) tmp.delete();
                InputStream in = app.getAssets().open(assetPath);
                OutputStream out = new FileOutputStream(tmp);
                byte[] buf = new byte[4 << 20];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
                out.flush();
                out.close();
                in.close();
                if (total != expectedBytes) {
                    tmp.delete();
                    setError("模型解压不完整");
                    return false;
                }
                // rename(2) replaces atomically on Android; never delete the
                // old model first (crash window with no model + no bundle).
                if (!tmp.renameTo(model)) {
                    if (!(model.exists() && model.delete() && tmp.renameTo(model))) {
                        setError("模型文件写入失败");
                        return false;
                    }
                }
                writeMarker(marker, expectedSha);
            } else if (!expectedSha.equals(mark)) {
                // Upgrade from a full APK that had no marker: remember the
                // verified expected hash so future model swaps are detected.
                writeMarker(marker, expectedSha);
            }
            if (!isEnabled(app)) {
                synchronized (lock) {
                    state = STATE_OFF;
                    status = "已关闭";
                }
                return false;
            }
            long h = AiNative.nativeLoad(model.getAbsolutePath());
            if (h == 0) {
                setError("AI 模型加载失败（内存不足？）");
                return false;
            }
            // v4.1.23: decode + snapshot the fixed completion prefix INSIDE the
            // warm-up thread, so the first AI candidate only pays the short
            // suffix prefill + generation instead of the whole few-shot prefix.
            try {
                AiNative.nativeWarmPrefix(h, AiPolicy.SYSTEM_PROMPT, 1);
            } catch (Throwable ignored) {
            }
            final boolean reused = !bundled && modelOk;
            synchronized (lock) {
                handle = h;
                state = STATE_READY;
                status = reused ? "AI 已就绪（Qwen3.5-2B · 离线 · 复用本地模型）"
                        : "AI 已就绪（Qwen3.5-2B · 离线）";
                ui.removeCallbacks(idleRelease);
                ui.postDelayed(idleRelease, IDLE_RELEASE_MS);
            }
            return true;
        } catch (Throwable t) {
            setError("AI 初始化失败");
            return false;
        }
    }

    /** Cached result for this exact context key, or null (30s TTL). */
    public List<String> take(String sig) {
        if (sig == null) return null;
        synchronized (lock) {
            if (lastResult == null || !sig.equals(lastSig)) return null;
            if (SystemClock.elapsedRealtime() - lastResultAt > AiPolicy.RESULT_TTL_MS) return null;
            return new ArrayList<String>(lastResult);
        }
    }

    /** True when the IME should keep the 350ms debounce timer armed for this sig. */
    public boolean wants(String sig) {
        if (!isEnabled(app) || sig == null || sig.isEmpty() || sig.equals("|")) return false;
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            if (inFlight || voiceInFlight || state == STATE_LOADING) return false;
            if (lastResult != null && sig.equals(lastSig)
                    && now - lastResultAt < AiPolicy.RESULT_TTL_MS) return false;
            if (sig.equals(failSig) && now - failAt < AiPolicy.FAIL_COOLDOWN_MS) return false;
            return true;
        }
    }

    /** Start one asynchronous generation; later calls while busy are dropped. */
    public void request(final String sig, final String userPrompt) {
        request(sig, userPrompt, null, null);
    }

    /**
     * v4.0.999: context-aware completion request. The reply is parsed against
     * the current round context and candidate so a completion never repeats
     * text that is already on screen.
     */
    public void request(final String sig, final String userPrompt,
                        final String context, final String firstCandidate) {
        if (!isEnabled(app) || sig == null || userPrompt == null) return;
        final long h;
        final int seq;
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            if (inFlight || voiceInFlight || state == STATE_LOADING) return;
            if (state != STATE_READY || handle == 0) {
                // Not loaded yet: warm up; the IME's listener will refresh when done.
                // Release the lock before spawning the loader.
                h = 0;
                seq = 0;
            } else {
                if (lastResult != null && sig.equals(lastSig)
                        && now - lastResultAt < AiPolicy.RESULT_TTL_MS) return;
                if (sig.equals(failSig) && now - failAt < AiPolicy.FAIL_COOLDOWN_MS) return;
                inFlight = true;
                inFlightSeq = ++candSeq;
                seq = candSeq;
                h = handle;
                ui.removeCallbacks(idleRelease);
            }
        }
        if (h == 0) {
            warmAsync(null);
            return;
        }
        // v6.6.670: timeout watchdog (laoshi SpellChecker pattern). On timeout
        // the native loop is cancelled cooperatively and the signature enters
        // the normal fail cooldown; inFlight clears when the thread unwinds, so
        // two generations can never run on the same handle concurrently.
        // v6.6.681 (residual risk (1) of the self-stabilization audit): a
        // cooperative cancel is not a guarantee -- a wedged native loop may
        // never unwind, which used to leave inFlight=true forever and block
        // every later AI request until the process restarted. The stall guard
        // retires that whole generation instead.
        final Runnable stallGuard = new Runnable() {
            public void run() {
                boolean isolated = false;
                synchronized (lock) {
                    // The watchdog already advanced candSeq by one when it
                    // fired, so the wedged generation is identified by
                    // candSeq == seq + 1 (and inFlight still true).
                    if (candSeq == seq + 1 && inFlight) {
                        // Retire the generation: the old thread's reply is now
                        // stale by seq, so it can never overwrite a new reply.
                        candSeq++;
                        inFlight = false;
                        inFlightSeq = 0;
                        // Never free the wedged handle: the native thread may
                        // still be inside nativeGenerate(h). Dropping the Java
                        // reference lets a later warm() load a fresh handle;
                        // the old native context stays until process exit.
                        handle = 0;
                        state = STATE_OFF;
                        status = "AI 已隔离（原生响应超时，下次使用自动重载）";
                        failSig = sig;
                        failAt = SystemClock.elapsedRealtime();
                        lastSig = null;
                        lastResult = null;
                        if (stallCount < Integer.MAX_VALUE) stallCount++;
                        isolated = true;
                    }
                }
                if (isolated) notifyUpdated();
            }
        };
        final Runnable watchdog = new Runnable() {
            public void run() {
                boolean fire = false;
                synchronized (lock) {
                    if (seq == candSeq && inFlight) {
                        candSeq++;
                        fire = true;
                        failSig = sig;
                        failAt = SystemClock.elapsedRealtime();
                        lastSig = null;
                        lastResult = null;
                    }
                }
                if (fire) {
                    try {
                        AiNative.nativeCancel(h);
                    } catch (Throwable ignored) {
                    }
                    ui.postDelayed(stallGuard, STALL_GRACE_MS);
                    notifyUpdated();
                }
            }
        };
        ui.postDelayed(watchdog, AiPolicy.CANDIDATE_TIMEOUT_MS);
        Thread t = new Thread(new Runnable() {
            public void run() {
                String raw = null;
                try {
                    byte[] out = AiNative.nativeGenerate(h, AiPolicy.SYSTEM_PROMPT, userPrompt,
                            AiPolicy.MAX_TOKENS, 1);
                    if (out != null) raw = new String(out, StandardCharsets.UTF_8);
                } catch (Throwable ignored) {
                }
                ui.removeCallbacks(watchdog);
                ui.removeCallbacks(stallGuard);
                boolean stale;
                synchronized (lock) {
                    stale = (seq != candSeq);
                    // v6.6.681: only the generation owning the in-flight slot
                    // may release it. A retired generation (stall guard fired)
                    // has inFlightSeq=0 and must not clear a newer request;
                    // a cancelled-but-unwound generation still owns it.
                    if (inFlightSeq == seq) {
                        inFlight = false;
                        inFlightSeq = 0;
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (!stale) {
                        List<String> parsed = AiPolicy.parseCompletionsRich(
                                raw, context, firstCandidate,
                                parseTop, parseDate, parseWeekday);
                        if (!parsed.isEmpty()) {
                            lastSig = sig;
                            lastResult = parsed;
                            lastResultAt = now;
                            failSig = null;
                        } else {
                            failSig = sig;
                            failAt = now;
                            lastSig = null;
                            lastResult = null;
                        }
                    }
                    if (!stale && state == STATE_READY) {
                        ui.removeCallbacks(idleRelease);
                        ui.postDelayed(idleRelease, IDLE_RELEASE_MS);
                    }
                }
                if (!stale) notifyUpdated();
            }
        }, "ai-gen");
        t.setDaemon(true);
        t.start();
    }

    /**
     * v4.0.999: correct a final speech-recognition result with the same shared
     * local Qwen model used for completion. Runs off the UI thread; exactly one
     * callback is delivered on the UI thread. Returns false when the request
     * cannot start (disabled / busy / empty) and the caller should commit the
     * raw text immediately. If the model is still loading, waits for the
     * in-progress warm-up and then corrects (or falls back on failure).
     */
    public boolean requestVoiceCorrection(final String text, final VoiceCallback cb) {
        if (!isEnabled(app) || text == null || text.trim().length() == 0) return false;
        long h = 0;
        synchronized (lock) {
            if (voiceInFlight) return false;
            if (state == STATE_READY && handle != 0) {
                voiceInFlight = true;
                h = handle;
                ui.removeCallbacks(idleRelease);
            }
        }
        if (h == 0) {
            synchronized (lock) {
                if (voiceInFlight) return false;
                voiceInFlight = true;
            }
            warmAsync(new Runnable() {
                public void run() {
                    long hh = 0;
                    synchronized (lock) {
                        if (state == STATE_READY && handle != 0) {
                            hh = handle;
                            ui.removeCallbacks(idleRelease);
                        } else {
                            voiceInFlight = false;
                        }
                    }
                    if (hh != 0) startVoiceGenerate(hh, text, cb);
                    else if (cb != null) cb.onVoiceCorrected(null);
                }
            });
            return true;
        }
        startVoiceGenerate(h, text, cb);
        return true;
    }

    private void startVoiceGenerate(final long h, final String original,
                                    final VoiceCallback cb) {
        final int seq;
        synchronized (lock) {
            seq = ++voiceSeq;
        }
        final Runnable timeout = new Runnable() {
            public void run() {
                boolean fire = false;
                synchronized (lock) {
                    if (voiceSeq == seq && voiceInFlight) {
                        voiceSeq++;
                        fire = true;
                    }
                }
                if (fire && cb != null) cb.onVoiceCorrected(null);
            }
        };
        ui.postDelayed(timeout, AiPolicy.VOICE_TIMEOUT_MS);
        Thread t = new Thread(new Runnable() {
            public void run() {
                String raw = null;
                int limit = Math.min(AiPolicy.VOICE_MAX_TOKENS,
                        Math.max(32, original.length() * 2 + 16));
                try {
                    byte[] out = AiNative.nativeGenerate(h, AiPolicy.VOICE_SYSTEM_PROMPT,
                            AiPolicy.voiceUserPrompt(original), limit, 0);
                    if (out != null) raw = new String(out, StandardCharsets.UTF_8);
                } catch (Throwable ignored) {
                }
                final String fixed = AiPolicy.sanitizeVoiceCorrection(raw, original);
                boolean fire = false;
                synchronized (lock) {
                    if (voiceSeq == seq && voiceInFlight) {
                        voiceSeq++;
                        fire = true;
                    }
                    voiceInFlight = false;
                    if (state == STATE_READY) {
                        ui.removeCallbacks(idleRelease);
                        ui.postDelayed(idleRelease, IDLE_RELEASE_MS);
                    }
                }
                ui.removeCallbacks(timeout);
                if (fire && cb != null) {
                    ui.post(new Runnable() {
                        public void run() {
                            cb.onVoiceCorrected(fixed);
                        }
                    });
                }
            }
        }, "ai-voice-fix");
        t.setDaemon(true);
        t.start();
    }

    /** Drop cached completions (any new input key calls this). */
    public void clearResult() {
        synchronized (lock) {
            lastSig = null;
            lastResult = null;
        }
    }

    public void releaseIfIdle() {
        synchronized (lock) {
            if (inFlight || voiceInFlight || state == STATE_LOADING) return;
            ui.removeCallbacks(idleRelease);
            if (handle != 0) {
                long h = handle;
                handle = 0;
                state = STATE_OFF;
                status = "已释放内存（下次使用自动重载）";
                lastResult = null;
                lastSig = null;
                try {
                    AiNative.nativeFree(h);
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
