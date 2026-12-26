#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Gate #91 (v6.6.673): weasel-rs hardenings.

Borrowed engineering discipline from ksqf/weasel-rs:
  * Predict persistence: one serial writer thread, coalesced snapshots,
    fsync + atomic rename (never delete-then-rename);
  * NativeJobQueue: bounded pending set + per-job deadline watchdog (the
    Running idea: no heartbeat queued behind the work being timed);
  * heavy dictionary ops: ImportGuard single-instance + background worker +
    bounded completion status (deploy_job SingleInstance / bounded preview);
  * log privacy: logs must never carry user input text (Debug hides content);
  * key pairing: Ctrl/Alt/Meta pass-through intact, key-up never swallowed,
    synthesized keys are DOWN/UP pairs with no modifier replay (KeyPair/Combo).

Every rule is fail-first: a defective fixture must be rejected by the same
checker function that judges the real source, otherwise the rule has rotted
into a rubber stamp.
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from rust_gate_common import Gate, version_ok

G = Gate(91, "weasel-rs-borrow")

# ---------------------------------------------------------------- checkers
def predict_problems(src):
    bad = []
    for marker in ("private static final Object WRITE_LOCK",
                   "private static void writerLoop()",
                   "WRITE_LOCK.wait()",
                   "out.getFD().sync()",
                   "if (!tmp.renameTo(f))",
                   "NativeCore.predictExport()",
                   "static void scheduleSave()",
                   "static void flushNow()"):
        if marker not in src:
            bad.append("missing " + marker)
    if src.count("new Thread(") != 1:
        bad.append("must create exactly one dedicated writer thread")
    if re.search(r"\bf\.delete\s*\(\s*\)", src):
        bad.append("must not delete the old snapshot before rename")
    i = src.find("private static void flush()")
    j = src.find("private static void writerLoop()")
    seg = src[i:j] if i >= 0 and j > i else ""
    if "writePending = true;" not in seg or "new Thread(" not in seg:
        bad.append("flush() must coalesce into the single writer")
    return bad


OLD_PREDICT = """
private static void flush() {
    final File f = file;
    final String data = NativeCore.predictExport();
    Thread t = new Thread(new Runnable() {
        public void run() {
            File tmp = new File(f.getParentFile(), f.getName() + ".part");
            FileOutputStream out = new FileOutputStream(tmp);
            if (f.exists()) f.delete();
            tmp.renameTo(f);
        }
    }, "predict-save");
    t.start();
}
"""


def jobqueue_problems(src):
    bad = []
    for marker in ("static final int MAX_PENDING = 16;",
                   "static final long DEFAULT_LIMIT_MS = 30_000L;",
                   "WATCH_INTERVAL_MS",
                   "AtomicInteger pending",
                   "AtomicLong runningSince",
                   "AtomicLong runningDeadline",
                   "NativeCore.uiJobAdmit(pending.get(), MAX_PENDING)",
                   "pending.decrementAndGet();",
                   "runningDeadline.set(start + limit);",
                   "runningDeadline.set(0L);",
                   "timeouts.incrementAndGet();",
                   "rejected.incrementAndGet();",
                   "boolean post(Runnable job)",
                   "boolean post(final Runnable job, final String name, final long limitMs)",
                   "private void watchLoop()",
                   "int pendingCount()",
                   "int timeoutCount()",
                   "int rejectedCount()"):
        if marker not in src:
            bad.append("missing " + marker)
    # Project privacy/offline policy forbids logcat entirely; overruns and
    # rejections are observable through the counters only.
    if "Log." in src or "android.util.Log" in src:
        bad.append("must not write logcat (counters only)")
    if "public void post(Runnable job)" in src:
        bad.append("post(Runnable) must expose the bounded return value")
    return bad


OLD_QUEUE = """
final class NativeJobQueue {
    private final HandlerThread thread;
    private final Handler handler;
    void post(Runnable job) {
        handler.post(job);
    }
}
"""


def import_op_problems(sa, guard):
    bad = []
    for marker in ("static final int MAX_STATUS_CHARS = 600;",
                   "AtomicReference<String> RUNNING",
                   "static boolean tryEnter(String op)",
                   "static void leave()",
                   "static String bounded(String msg, int max)"):
        if marker not in guard:
            bad.append("ImportGuard missing " + marker)
    for marker in ('ImportGuard.tryEnter("schema-op")',
                   'ImportGuard.tryEnter("native-rebuild")',
                   'ImportGuard.tryEnter("yaml-import")',
                   'ImportGuard.tryEnter("dict-lib")',
                   "ImportGuard.bounded(",
                   "importDictLibAsync(uri)",
                   '"dict-import-yaml"',
                   '"native-rebuild"',
                   '"dict-lib-import"',
                   '"schema-op"',
                   "正在处理其他导入或重建任务"):
        if marker not in sa:
            bad.append("SettingsActivity missing " + marker)
    if sa.count("ImportGuard.leave();") < 4:
        bad.append("every guarded op must release the slot in finally")
    i = sa.find("private void importYamlDict(final Uri uri)")
    j = sa.find("private void importDictLibAsync", i)
    seg = sa[i:j] if i >= 0 and j > i else ""
    if ("new Thread(" not in seg or "ImportGuard.tryEnter" not in seg
            or "preflightImport(uri)" not in seg or "finally" not in seg):
        bad.append("importYamlDict must preflight + guard + run on a worker")
    return bad


OLD_IMPORT = """
private void importYamlDict(Uri uri) {
    DictEngine e = null;
    InputStream in = null;
    try {
        in = getContentResolver().openInputStream(uri);
        e = DictEngine.open(this);
        DictManager.BatchResult r = DictManager.importYaml(e, in);
        dictMgrStatus.setText(r.summary());
        toast(r.summary());
    } catch (Exception ex) {
        toast("导入失败：" + ex.getMessage());
    } finally {
        if (e != null) e.close();
    }
}
"""

# ------------------------------------------------------------ log privacy
USER_TEXT = re.compile(
    r"\b(composing|candidates?|preedit|commitText|predictLast|rawText|"
    r"inputText|clipHistory|clipVault|wordText|userText|keyText|rawInput)\b")
LOG_CALL = re.compile(r"Log\.[dviwe]\((.*?)\);", re.S)
PRINT_CALL = re.compile(r"System\.(?:out|err)\.print(?:ln)?\((.*?)\);", re.S)


def log_privacy_problems(sources):
    bad = []
    for path, src in sources.items():
        for m in LOG_CALL.finditer(src):
            if USER_TEXT.search(m.group(1)):
                bad.append("%s logs user text: %s"
                           % (path, m.group(1).strip()[:60]))
        for m in PRINT_CALL.finditer(src):
            if USER_TEXT.search(m.group(1)):
                bad.append("%s prints user text: %s"
                           % (path, m.group(1).strip()[:60]))
    return bad


# ------------------------------------------------------------ key pairing
def key_pairing_problems(wi):
    bad = []
    for marker in ("public boolean onKeyDown(int keyCode, KeyEvent event)",
                   "event.isCtrlPressed() || event.isAltPressed()",
                   "return super.onKeyDown(keyCode, event);"):
        if marker not in wi:
            bad.append("missing pass-through marker " + marker)
    # If onKeyUp is ever overridden it must delegate to super, otherwise a key
    # whose down reached the host could have its release swallowed (stuck key).
    for m in re.finditer(r"public boolean onKeyUp\s*\([^)]*\)\s*\{", wi):
        k = m.end()
        depth = 1
        while k < len(wi) and depth:
            if wi[k] == "{":
                depth += 1
            elif wi[k] == "}":
                depth -= 1
            k += 1
        body = wi[m.end():k]
        if "super.onKeyUp(" not in body:
            bad.append("onKeyUp must delegate to super.onKeyUp")
    downs = re.findall(
        r"new KeyEvent\(\s*KeyEvent\.ACTION_DOWN\s*,\s*([^)]+)\)", wi)
    ups = re.findall(
        r"new KeyEvent\(\s*KeyEvent\.ACTION_UP\s*,\s*([^)]+)\)", wi)
    if len(downs) != len(ups):
        bad.append("synthesized KeyEvents must be DOWN/UP pairs")
    if sorted(c.strip() for c in downs) != sorted(c.strip() for c in ups):
        bad.append("synthesized DOWN/UP must use the same key code")
    for code in downs + ups:
        if "," in code or "META_" in code:
            bad.append("synthesized key must not replay modifiers: " + code.strip())
    return bad


OLD_KEY = """
public boolean onKeyUp(int keyCode, KeyEvent event) {
    return true;
}
ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0,
        KeyEvent.META_CTRL_ON));
"""


def main():
    java_dir = os.path.join(ROOT, "src", "java", "com", "ergou", "wubiime")
    pred = G.read("src/java/com/ergou/wubiime/Predict.java")
    job = G.read("src/java/com/ergou/wubiime/NativeJobQueue.java")
    sa = G.read("src/java/com/ergou/wubiime/SettingsActivity.java")
    guard = G.read("src/java/com/ergou/wubiime/ImportGuard.java")
    wi = G.read("src/java/com/ergou/wubiime/WubiInputMethod.java")
    sources = {}
    if os.path.isdir(java_dir):
        for fn in sorted(os.listdir(java_dir)):
            if fn.endswith(".java"):
                sources[fn] = G.read("src/java/com/ergou/wubiime/" + fn)

    print("== Predict: single writer + atomic replace ==")
    for p in predict_problems(pred):
        print("  detail:", p)
    G.ok(not predict_problems(pred),
         "Predict uses one coalescing writer + fsync + rename replace")
    G.ok(bool(predict_problems(OLD_PREDICT)),
         "fail-first: old per-flush Thread + delete-then-rename is rejected")

    print("== NativeJobQueue: bounded + deadline watchdog ==")
    for p in jobqueue_problems(job):
        print("  detail:", p)
    G.ok(not jobqueue_problems(job),
         "NativeJobQueue is bounded with per-job deadline watchdog")
    G.ok(bool(jobqueue_problems(OLD_QUEUE)),
         "fail-first: old unbounded Handler.post queue is rejected")

    print("== ImportGuard: single instance + worker + bounded status ==")
    for p in import_op_problems(sa, guard):
        print("  detail:", p)
    G.ok(not import_op_problems(sa, guard),
         "all heavy dict ops are guarded, off-UI and bounded")
    G.ok(bool(import_op_problems(OLD_IMPORT, "")),
         "fail-first: old synchronous unguarded importYamlDict is rejected")

    print("== log privacy ==")
    for p in log_privacy_problems(sources):
        print("  detail:", p)
    G.ok(not log_privacy_problems(sources),
         "no log/print statement carries user input text")
    G.ok(bool(log_privacy_problems(
            {"X.java": 'Log.d(TAG, "composing=" + composing);'})),
         "fail-first: logging composing text is rejected")
    G.ok(not log_privacy_problems(
            {"X.java": 'Log.w(TAG, "rejected job=" + name + " pending=" + pending.get());'}),
         "control: state-only log with no user text is accepted")

    print("== key pairing / synthesized keys ==")
    for p in key_pairing_problems(wi):
        print("  detail:", p)
    G.ok(not key_pairing_problems(wi),
         "meta pass-through intact; key-up safe; synthesized keys paired")
    G.ok(bool(key_pairing_problems(OLD_KEY)),
         "fail-first: swallowed key-up + modifier replay key are rejected")

    print("== version + gate wiring ==")
    G.ok(version_ok(G.read("src/AndroidManifest.xml")),
         "manifest version is current (>= baseline)")
    G.ok("check_weasel_rs_borrow.py" in G.read("tools/build_apk.py"),
         "gate #91 wired into build_apk.py")
    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
