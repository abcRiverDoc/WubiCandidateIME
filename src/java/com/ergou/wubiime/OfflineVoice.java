package com.ergou.wubiime;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.HomophoneReplacerConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig;

/**
 * Fully on-device speech recognition. No SpeechRecognizer, no system service,
 * no network. Audio is captured with AudioRecord, fed directly into the
 * bundled sherpa-onnx ONNX model and never written to disk or logged.
 */
public final class OfflineVoice {
    public interface Listener {
        void onState(String label, boolean sticky);
        void onText(String text);
        /** Live partial text while listening; called on the UI thread. */
        void onPartial(String text);
    }

    private static final int SAMPLE_RATE = 16000;
    private static final int MAX_SAMPLES = SAMPLE_RATE * 12;
    // v4.0.999: the Paraformer recognizer keeps ~237MB of weights in the IME
    // process. After this much silence it is released so an idle keyboard does
    // not sit on that memory; the next tap transparently reloads it.
    private static final long IDLE_RELEASE_MS = 5 * 60 * 1000L;
    // v4.0.999: streaming Paraformer bilingual zh-en. Explicitly supports
    // Mandarin plus 河南话 / Tianjin / Sichuan dialects and English letters.
    private static final String ENCODER = "asr/encoder.int8.onnx";
    private static final String DECODER = "asr/decoder.int8.onnx";
    private static final String TOKENS = "asr/tokens.txt";
    // v4.0.999: homophone replacer corrects names / proper nouns using the
    // same vocabulary the user already trains through Wubi typing. The FST is
    // built offline by tools/build_hr_fst.py; sherpa-onnx loads it once when
    // the recognizer is created and does not support changing it at runtime.
    private static final String HR_LEXICON = "asr/hr/lexicon.txt";
    private static final String HR_RULE_FSTS = "asr/hr/replace.fst";

    private final Context context;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private AudioRecord record;
    private Thread worker;
    private OnlineRecognizer recognizer;
    private volatile boolean running = false;
    // v4.0.999: capture PCM into memory while the recognizer loads so the
    // first words are never lost on the first tap or after idle release.
    private volatile boolean capturing = false;
    private static final int CAPTURE_CHUNK = 1600;          // 0.1s @ 16kHz
    private static final int CAPTURE_QUEUE_CHUNKS = 40;     // about 4s look-ahead
    private String lastPartial = "";
    private final Runnable idleRelease = new Runnable() {
        public void run() {
            releaseIfIdle();
        }
    };

    public OfflineVoice(Context context) {
        this.context = context;
        // v6.6.916: first-install packages stage the ASR model once on a
        // background daemon; overwrite installs skip (staged copy exists).
        if (AssetTier.isFirstInstallPackage(context)) {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try { stageAssets(OfflineVoice.this.context); } catch (Throwable ignored) {}
                }
            }, "asr-stage");
            t.setDaemon(true);
            t.start();
        }
    }

    /**
     * v6.6.916: first-install packages stage the ASR model files into
     * filesDir/asr once; update packages omit unchanged bytes, so the
     * recognizer reads the staged copies via {@link #stageDir}.
     * Returns the directory holding encoder/decoder/tokens (or null when
     * nothing is available yet).
     */
    public static java.io.File stageAssets(Context ctx) {
        java.io.File dir = new java.io.File(ctx.getFilesDir(), "asr");
        java.io.File hr = new java.io.File(dir, "hr");
        if (dir.isDirectory() && hr.isDirectory()
                && new java.io.File(dir, "tokens.txt").isFile()
                && new java.io.File(dir, "encoder.int8.onnx").isFile()) {
            return dir;
        }
        String[] names = {"encoder.int8.onnx", "decoder.int8.onnx",
                "tokens.txt", "hr/lexicon.txt", "hr/replace.fst"};
        if (!AssetTier.isFirstInstallPackage(ctx)) return null;
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        if (!hr.isDirectory() && !hr.mkdirs()) return null;
        for (String rel : names) {
            java.io.File dest = new java.io.File(dir, rel);
            if (dest.isFile() && dest.length() > 0) continue;
            java.io.File parent = dest.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) continue;
            java.io.File tmp = new java.io.File(parent, dest.getName() + ".tmp");
            java.io.InputStream in = null;
            java.io.OutputStream os = null;
            try {
                in = ctx.getAssets().open("asr/" + rel);
                os = new java.io.FileOutputStream(tmp);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
            } catch (Throwable ignored) {
            } finally {
                if (in != null) try { in.close(); } catch (Throwable ignored) {}
                if (os != null) try { os.close(); } catch (Throwable ignored) {}
            }
            if (tmp.isFile() && tmp.length() > 0) {
                if (!tmp.renameTo(dest)) {
                    if (!(dest.exists() && dest.delete() && tmp.renameTo(dest))) {
                        tmp.delete();
                    }
                }
            }
        }
        return dir;
    }

    /**
     * v6.6.916: absolute path of a staged ASR file when present, else the
     * APK-relative asset path sherpa-onnx expects ("asr/<rel>").
     */
    private String resolveAsr(String rel, String assetRel) {
        java.io.File staged = new java.io.File(
                new java.io.File(context.getFilesDir(), "asr"), rel);
        if (staged.isFile() && staged.length() > 0) {
            return staged.getAbsolutePath();
        }
        return assetRel;
    }

    /** Read one ASR asset: filesDir/asr copy first, APK assets as fallback. */
    private java.io.InputStream openAsset(String rel) throws java.io.IOException {
        java.io.File staged = new java.io.File(
                new java.io.File(context.getFilesDir(), "asr"), rel);
        if (staged.isFile() && staged.length() > 0) {
            return new java.io.FileInputStream(staged);
        }
        return context.getAssets().open("asr/" + rel);
    }

    /** Cheap pre-check used to give an immediate, visible reason on unsupported devices. */
    public static boolean supported() {
        try {
            Class.forName("com.k2fsa.sherpa.onnx.OnlineRecognizer");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean isRunning() {
        return running;
    }

    /** First tap starts listening; second tap stops and commits the final text. */
    public synchronized void toggle(final Listener listener) {
        if (running) {
            stop();
            return;
        }
        start(listener);
    }

    private synchronized void start(final Listener listener) {
        ui.removeCallbacks(idleRelease);
        running = true;
        listener.onState("准备中", true);
        worker = new Thread(new Runnable() {
            public void run() {
                String failure = null;
                String text = "";
                try {
                    text = recognize(listener);
                } catch (UnsatisfiedLinkError e) {
                    failure = "此设备不支持内置语音引擎";
                } catch (Throwable t) {
                    String m = t.getMessage();
                    failure = m == null || m.length() == 0
                            ? t.getClass().getSimpleName() : m;
                    if (failure.length() > 60) failure = failure.substring(0, 60);
                }
                final String finalFailure = failure;
                final String finalText = text;
                ui.post(new Runnable() {
                    public void run() {
                        if (finalFailure != null) {
                            listener.onState("失败", false);
                            listener.onText("");
                        } else if (finalText.length() == 0) {
                            listener.onState("无文字", false);
                        } else {
                            listener.onText(finalText);
                        }
                        release();
                        scheduleIdleRelease();
                    }
                });
            }
        }, "offline-voice");
        worker.setDaemon(true);
        worker.start();
    }

    public synchronized void stop() {
        running = false;
    }

    /**
     * HomophoneReplacer separates ASCII letters with a space when it converts
     * Chinese runs to pinyin ("香港wtt总决赛" -> "香港 w t t 总决赛"). This removes
     * only those artificial spaces: between single-letter tokens and at
     * CJK/ASCII-letter boundaries; real multi-letter English spaces stay.
     * v6.6.666: the whole normalisation lives in rust_core/src/asrtext.rs;
     * null (failed native call) keeps the raw text untouched.
     */
    private static String normalizeAsrText(String text) {
        String r = NativeCore.normalizeAsrText(text);
        return r != null ? r : (text == null ? "" : text);
    }

    /** Runs on the worker thread. Returns the recognized text (possibly empty). */
    private String recognize(final Listener listener) {
        lastPartial = "";
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            throw new IllegalStateException("麦克风缓冲区不可用");
        }
        final int chunkSamples = CAPTURE_CHUNK;
        final AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, min * 2 + chunkSamples * 4);
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            throw new IllegalStateException("麦克风初始化失败");
        }
        record = rec;
        // v4.0.999: capture starts before the recognizer is created (first
        // tap, or after an idle release). A reader thread buffers PCM in
        // memory so leading words are never lost while the ~237MB model
        // loads; the worker feeds those chunks once it is ready.
        final ArrayBlockingQueue<short[]> queue =
                new ArrayBlockingQueue<short[]>(CAPTURE_QUEUE_CHUNKS);
        capturing = true;
        rec.startRecording();
        Thread reader = new Thread(new Runnable() {
            public void run() {
                short[] buf = new short[chunkSamples];
                try {
                    while (running && capturing) {
                        int n = rec.read(buf, 0, buf.length);
                        if (n <= 0) {
                            if (n < 0) break;
                            continue;
                        }
                        short[] chunk = new short[n];
                        System.arraycopy(buf, 0, chunk, 0, n);
                        boolean queued = false;
                        while (running && capturing) {
                            try {
                                if (queue.offer(chunk, 50, TimeUnit.MILLISECONDS)) {
                                    queued = true;
                                    break;
                                }
                            } catch (InterruptedException e) {
                                break;
                            }
                        }
                        if (!queued) break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "offline-voice-reader");
        reader.setDaemon(true);
        reader.start();
        OnlineStream stream = null;
        try {
            if (recognizer == null) {
                FeatureConfig feat = new FeatureConfig();
                feat.setSampleRate(SAMPLE_RATE);
                feat.setFeatureDim(80);

                // v6.6.916: prefer the staged copies (first-install package
                // extracts them; update packages omit unchanged ASR bytes).
                String enc = resolveAsr("encoder.int8.onnx", ENCODER);
                String dec = resolveAsr("decoder.int8.onnx", DECODER);
                String tok = resolveAsr("tokens.txt", TOKENS);
                String lex = resolveAsr("hr/lexicon.txt", HR_LEXICON);
                String fst = resolveAsr("hr/replace.fst", HR_RULE_FSTS);
                OnlineParaformerModelConfig paraformer = new OnlineParaformerModelConfig();
                paraformer.setEncoder(enc);
                paraformer.setDecoder(dec);

                OnlineModelConfig model = new OnlineModelConfig();
                model.setParaformer(paraformer);
                model.setTokens(tok);
                model.setNumThreads(2);

                HomophoneReplacerConfig hr = new HomophoneReplacerConfig();
                hr.setLexicon(lex);
                hr.setRuleFsts(fst);

                OnlineRecognizerConfig config = new OnlineRecognizerConfig();
                config.setFeatConfig(feat);
                config.setModelConfig(model);
                config.setHr(hr);
                config.setEnableEndpoint(true);
                // v6.6.916: the ASR model only ships in the first-install
                // package. An update package that omits it (unchanged) would
                // fail inside the native loader on Assets; detect the missing
                // asset and give an honest message instead.
                try {
                    java.io.InputStream probe = openAsset("encoder.int8.onnx");
                    probe.close();
                } catch (Throwable missing) {
                    throw new IllegalStateException(
                            "语音模型缺失：更新包未包含未改动的语音文件，请安装完整包");
                }
                recognizer = new OnlineRecognizer(context.getAssets(), config);
            }
            stream = recognizer.createStream("");
            int total = 0;
            StringBuilder result = new StringBuilder();
            while (total < MAX_SAMPLES) {
                short[] pcm = null;
                try {
                    if (running) pcm = queue.poll(60, TimeUnit.MILLISECONDS);
                    else pcm = queue.poll();
                } catch (InterruptedException e) {
                    break;
                }
                if (pcm == null) {
                    if (!running) break;
                    if (!reader.isAlive() && queue.isEmpty()) break;
                    continue;
                }
                int n = pcm.length;
                float[] samples = new float[n];
                for (int i = 0; i < n; i++) samples[i] = pcm[i] / 32768.0f;
                stream.acceptWaveform(samples, SAMPLE_RATE);
                while (recognizer.isReady(stream)) {
                    recognizer.decode(stream);
                }
                String partial = recognizer.getResult(stream).getText();
                result.setLength(0);
                result.append(normalizeAsrText(partial));
                final String live = result.toString();
                if (!live.equals(lastPartial)) {
                    lastPartial = live;
                    ui.post(new Runnable() {
                        public void run() {
                            if (running) listener.onPartial(live);
                        }
                    });
                }
                if (recognizer.isEndpoint(stream) && result.length() > 0) {
                    break;
                }
                total += n;
            }
            capturing = false;
            try { rec.stop(); } catch (Throwable ignored) { }
            stream.inputFinished();
            while (recognizer.isReady(stream)) {
                recognizer.decode(stream);
            }
            String finalText = recognizer.getResult(stream).getText();
            return normalizeAsrText(finalText);
        } finally {
            capturing = false;
            try { rec.stop(); } catch (Throwable ignored) { }
            try { rec.release(); } catch (Throwable ignored) { }
            record = null;
            try { reader.join(300); } catch (Throwable ignored) { }
            if (stream != null) {
                try { stream.release(); } catch (Throwable ignored) { }
            }
        }
    }

    /** Called on the UI thread after each recognition completes. */
    public synchronized void release() {
        running = false;
        if (record != null) {
            try { record.stop(); } catch (Throwable ignored) { }
            record.release();
            record = null;
        }
        worker = null;
        // Keep the recognizer warm while the user is actively dictating; the
        // idle timer and the system's background trim signal release it later.
    }

    /** Must be called on the UI thread. */
    private void scheduleIdleRelease() {
        ui.removeCallbacks(idleRelease);
        ui.postDelayed(idleRelease, IDLE_RELEASE_MS);
    }

    /**
     * Release the ~237MB recognizer when no dictation is active. Called both by
     * the idle timer and by the IME's onTrimMemory(TRIM_MEMORY_BACKGROUND).
     * Returns true only when a recognizer was actually released.
     */
    public synchronized boolean releaseIfIdle() {
        if (running || worker != null) return false;
        ui.removeCallbacks(idleRelease);
        boolean had = false;
        if (record != null) {
            try { record.stop(); } catch (Throwable ignored) { }
            try { record.release(); } catch (Throwable ignored) { }
            record = null;
        }
        if (recognizer != null) {
            try { recognizer.release(); } catch (Throwable ignored) { }
            recognizer = null;
            had = true;
        }
        return had;
    }

    public synchronized void destroy() {
        ui.removeCallbacks(idleRelease);
        running = false;
        if (record != null) {
            try { record.stop(); } catch (Throwable ignored) { }
            record.release();
            record = null;
        }
        if (recognizer != null) {
            try { recognizer.release(); } catch (Throwable ignored) { }
            recognizer = null;
        }
        worker = null;
    }
}
