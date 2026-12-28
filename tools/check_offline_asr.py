#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Gate #65: bundled sherpa-onnx offline ASR.

Pins every externally sourced binary and model byte-for-byte, and forbids any
route back to a system/network recognizer. All audio stays in memory.
"""
from version_contract import version_ok
import hashlib
import io
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
P = [0]
F = [0]


def ok(cond, label):
    if cond:
        P[0] += 1
    else:
        F[0] += 1
        print("FAIL " + label)


def sha(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1 << 20)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def read(rel):
    with io.open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


PINNED = {
    "third_party/sherpa-onnx/sherpa-onnx-2.0.4.aar":
        "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc",
    "third_party/sherpa-onnx/kotlin-stdlib.jar":
        "858b902696da9cf585ab9d98ffc1c2712269828354dfe9107e3711b084a36468",
    "third_party/sherpa-onnx/sherpa-classes.jar":
        "9a265f3a7f9e3c28aaa2f7922f4725d33b4b0b7e72f565851b841e0333dfd4b3",
    "third_party/sherpa-onnx/encoder.int8.onnx":
        "81a70226a8934e6ed92aa1d4fc486b428b5398e2f2619ed4897b7294cab90e9a",
    "third_party/sherpa-onnx/decoder.int8.onnx":
        "f3cca9f77bb9d93c8fcbfb63ae617b6b1ee96818df3aa3b151c40658fe38594f",
    "third_party/sherpa-onnx/tokens_paraformer.txt":
        "59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6",
    "assets/asr/encoder.int8.onnx":
        "81a70226a8934e6ed92aa1d4fc486b428b5398e2f2619ed4897b7294cab90e9a",
    "assets/asr/decoder.int8.onnx":
        "f3cca9f77bb9d93c8fcbfb63ae617b6b1ee96818df3aa3b151c40658fe38594f",
    "assets/asr/tokens.txt":
        "59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6",
    "jniLibs/arm64-v8a/libonnxruntime.so":
        "33847ad43bffe204699fd4a27f7f3603452a8cdaf2f9a44983a0bc31ffcf2da1",
    "jniLibs/arm64-v8a/libsherpa-onnx-jni.so":
        "1df70a2f964d0a5d0ecc91c68fb989c2d3e65a012da20d64e7118994dac49853",
    "jniLibs/armeabi-v7a/libonnxruntime.so":
        "7a8f17a707e52e0ac3a026be319272876d9eae61f4bb19585292772d785f7744",
    "jniLibs/armeabi-v7a/libsherpa-onnx-jni.so":
        "cbaec3cc0cf65544eac1975e5f8bca1683d35d9d713ee6318fe67f67f35310f3",
    # v4.0.999: offline homophone replacer (names / proper nouns). The rule
    # FST is generated once by tools/build_hr_fst.py and shipped read-only.
    "third_party/sherpa-onnx/hr/lexicon.txt":
        "978900e511bc481b8630cb6e4a573c12566fa092c366d5396e2c3823dec9dcb9",
    "tools/hr_hotwords.txt":
        "0791e60f492b9b7a4d78f2876f89ff43f74a980c4aa8cc22922aed83206760e9",
    "tools/build_hr_fst.py":
        "7659112c8dc3ce481b3a68351c37ca99cb1aa427e2062663402aebe133731f42",
    "assets/asr/hr/lexicon.txt":
        "978900e511bc481b8630cb6e4a573c12566fa092c366d5396e2c3823dec9dcb9",
    "assets/asr/hr/replace.fst":
        "c1dab55c6fc4071c4331bf6bd162b1032bf27a10df1841d9f075110e959bb20b",
}


def main():
    print("== pinned external binaries and models ==")
    for rel, expected in sorted(PINNED.items()):
        path = os.path.join(ROOT, rel)
        ok(os.path.isfile(path), "exists " + rel)
        if os.path.isfile(path):
            ok(sha(path) == expected, "sha256 " + rel)

    print("== manifest ==")
    man = read("src/AndroidManifest.xml")
    ok(version_ok(man), "manifest version follows the sequential rule")
    ok(man.count("android.permission.RECORD_AUDIO") == 1,
       "RECORD_AUDIO declared exactly once")
    ok("android.permission.INTERNET" not in man, "no INTERNET permission")
    ok('<action android:name="android.speech.RecognitionService" />' not in man,
       "no system RecognitionService query")
    ok("<queries>" not in man, "no package-visibility query block at all")
    ok("allowBackup=\"false\"" in man, "no backup of user data")

    print("== IME service: no system recognizer ==")
    ime = read("src/java/com/ergou/wubiime/WubiInputMethod.java")
    for banned in ("android.speech", "SpeechRecognizer", "RecognitionListener",
                   "RecognizerIntent", "createOnDeviceSpeechRecognizer",
                   "isOnDeviceRecognitionAvailable", "EXTRA_PREFER_OFFLINE",
                   "RESULTS_RECOGNITION", "startListening("):
        ok(banned not in ime, "removed " + banned)
    for marker in ("new OfflineVoice(this)", "offlineVoice.toggle(",
                   "offlineVoice.isRunning()", "private OfflineVoice offlineVoice",
                   "offlineVoice.destroy()"):
        ok(marker in ime, "bundled voice path contains " + marker)
    ok("if (privateInputSession)" in ime, "private input still rejects voice")
    ok("StickyNotes.sanitize(text)" in ime, "result sanitized before commit")
    ok("panelEditInsert(text)" in ime and "commitText(text, true)" in ime,
       "result goes only to the active editor")
    ok("requestVoiceCorrection(clean, new AiComplete.VoiceCallback()" in ime
       and "if (!started) commitVoiceText(token, clean, clean);" in ime,
       "final ASR text is AI-corrected with raw-text fallback")

    print("== bundled engine: in-memory only ==")
    ov = read("src/java/com/ergou/wubiime/OfflineVoice.java")
    for marker in ("AudioRecord", "MediaRecorder.AudioSource.MIC",
                   "CHANNEL_IN_MONO", "ENCODING_PCM_16BIT", "SAMPLE_RATE = 16000",
                   "OnlineRecognizer", "new OnlineRecognizer(context.getAssets()",
                   "acceptWaveform", "recognizer.decode(stream)",
                   "getResult(stream).getText()", "inputFinished()",
                   "ArrayBlockingQueue", "offline-voice-reader",
                   "rec.startRecording()", "capturing = true;",
                   "queue.offer(chunk, 50, TimeUnit.MILLISECONDS)"):
        ok(marker in ov, "OfflineVoice contains " + marker)
    ok(ov.find("ArrayBlockingQueue") < ov.find("new OnlineRecognizer(context.getAssets()"),
       "PCM capture starts before the recognizer model loads")
    # v6.6.916: first-install packages stage the ASR files once into
    # filesDir/asr; the only writable-IO helper allowed is AssetTier's staging.
    for banned in ("FileWriter", "RandomAccessFile",
                   "Environment.getExternalStorage", "openFileOutput",
                   "HttpURLConnection", "Socket", "Log.d", "Log.e", "Log.i",
                   "Toast", "fm.parse", "Recorder.java"):
        ok(banned not in ov, "OfflineVoice never uses " + banned)
    ok("AssetTier.stageHeavy" in ov or "stageAssets" in ov,
       "OfflineVoice stages heavy ASR assets through AssetTier (first install only)")
    ok("OnlineParaformerModelConfig" in ov and "setParaformer(paraformer)" in ov,
       "Paraformer bilingual config is used")
    ok("paraformer.setEncoder(enc)" in ov and "paraformer.setDecoder(dec)" in ov
       or ("setEncoder(ENCODER)" in ov and "setDecoder(DECODER)" in ov),
       "encoder + decoder both configured")
    ok("asr/encoder.int8.onnx" in ov and "asr/decoder.int8.onnx" in ov
       and "asr/tokens.txt" in ov, "only the three pinned model files are loaded")
    ok("OnlineZipformer2CtcModelConfig" not in ov and "bbpe" not in ov,
       "no Chinese-only Zipformer CTC / byte-BPE path remains")
    ok("河南话" in ov and "English" in ov,
       "bilingual + dialect capability documented in source")
    ok("MAX_SAMPLES = SAMPLE_RATE * 12" in ov,
       "recording is capped at 12 seconds")

    print("== idle / memory-pressure release of the large recognizer ==")
    for marker in ("IDLE_RELEASE_MS = 5 * 60 * 1000L",
                   "public synchronized boolean releaseIfIdle()",
                   "private void scheduleIdleRelease()",
                   "ui.postDelayed(idleRelease, IDLE_RELEASE_MS)",
                   "if (running || worker != null) return false",
                   "scheduleIdleRelease();"):
        ok(marker in ov, "OfflineVoice idle release contains " + marker)
    ok("offlineVoice.releaseIfIdle()" in ime
       and "TRIM_MEMORY_BACKGROUND" in ime,
       "IME releases the recognizer on background memory trim")
    ok("ui.removeCallbacks(idleRelease)" in ov,
       "idle release callback is always cancelled before destroy/start")

    print("== homophone replacer + live preview ==")
    for marker in ("HomophoneReplacerConfig", "setHr(hr)",
                   "HR_LEXICON = \"asr/hr/lexicon.txt\"",
                   "HR_RULE_FSTS = \"asr/hr/replace.fst\"",
                   "normalizeAsrText(", "void onPartial(String text)",
                   "listener.onPartial(live)"):
        ok(marker in ov, "OfflineVoice contains " + marker)
    ok("android.speech" not in ov and "createSpeechRecognizer(" not in ov
       and "HttpURLConnection" not in ov and "Socket(" not in ov,
       "homophone correction stays fully offline")
    ime_preview = ime
    for marker in ("private String voicePreview = \"\"",
                   "public void onPartial(String text)",
                   "if (voicePreview.length() > 0)",
                   "voicePreview = clean",
                   "voicePreview = \"\"",
                   "\"语音识别中\""):
        ok(marker in ime_preview, "IME live speech preview contains " + marker)

    print("== rule generation manifest ==")
    mf = os.path.join(ROOT, "tools", "hr_rules_manifest.json")
    ok(os.path.isfile(mf), "hr_rules_manifest.json exists")
    if os.path.isfile(mf):
        import json
        with io.open(mf, encoding="utf-8") as f:
            m = json.load(f)
        ok(m.get("version") == 1, "manifest version 1")
        ok(m.get("rules", {}).get("total", 0) >= 1000,
           "at least 1000 correction rules")
        ok(m.get("rules", {}).get("adopted", {}).get("wubi_learned", 0) > 0,
           "personal Wubi vocabulary is used")
        ok(m["outputs"]["assets/asr/hr/lexicon.txt"]
           == sha(os.path.join(ROOT, "assets/asr/hr/lexicon.txt")),
           "manifest lexicon hash matches shipped file")
        ok(m["outputs"]["assets/asr/hr/replace.fst"]
           == sha(os.path.join(ROOT, "assets/asr/hr/replace.fst")),
           "manifest FST hash matches shipped file")

    print("== build chain ==")
    build = read("tools/build_apk.py")
    for marker in ("check_offline_asr.py", "sherpa-classes.jar",
                   "kotlin-stdlib.jar", "RUNTIME_ASR", "RUNTIME_ASR_HR",
                   "--output\", dex,\n         jar] + asr_jars"):
        ok(marker in build, "build chain wires " + marker)
    ok("\"libonnxruntime.so\"" not in build,
       "native libs stay in jniLibs, not a new copy path")

    print("== audit ledger ==")
    ledger = read("docs/external_code_intake.jsonl")
    ok("v4.0.999-bundled-offline-asr" in ledger,
       "external intake record registered")
    ok("sherpa-onnx-2.0.4.aar" in ledger, "AAR recorded with provenance")
    ok("Apache-2.0" in ledger, "license recorded")
    ok("1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc"
       in ledger, "AAR sha256 recorded")

    status = "PASS" if F[0] == 0 else "FAIL"
    print("\nGATE65 %s  PASS=%d FAIL=%d" % (status, P[0], F[0]))
    return 1 if F[0] else 0


if __name__ == "__main__":
    sys.exit(main())
