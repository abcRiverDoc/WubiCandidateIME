package com.ergou.wubiime;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * v6.6.902: tone-marked pinyin annotation for `\` guided 以形查音.
 *
 * Desktop 0.17.106 decided: `\` + digits stays 大写金额, `\` + letters triggers
 * 以形查音 (wubi code -> candidates with tone-marked pinyin comments). The
 * compact `assets/rime/zhuyin_pinyin.txt` table (`字\t带调拼音`) is generated
 * from the desktop `wb_spelling.dict.yaml`; the Rust `zhuyin` module owns the
 * index and phrase pinyin join, this class only reads the asset once and
 * batches annotations in one JNI call per candidate refresh.
 */
public final class ZhuyinPinyin {

    private static volatile boolean loaded;

    private ZhuyinPinyin() {}

    public static synchronized boolean load(Context ctx) {
        if (loaded) return true;
        try {
            InputStream in = ctx.getAssets().open("rime/zhuyin_pinyin.txt");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            String text = new String(bos.toByteArray(), "UTF-8");
            loaded = NativeCore.zhuyinLoad(text) > 0;
        } catch (Throwable ignored) {
            loaded = false;
        }
        return loaded;
    }

    /** One batched JNI call; returns "" for any word without a full reading. */
    public static String[] annotate(List<DictEngine.Cand> cands) {
        int n = cands == null ? 0 : cands.size();
        if (n == 0) return new String[0];
        String[] words = new String[n];
        for (int i = 0; i < n; i++) words[i] = cands.get(i).text;
        String[] out = NativeCore.zhuyinAnnotate(words);
        return out == null ? new String[n] : out;
    }
}
