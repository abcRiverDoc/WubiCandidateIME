package com.ergou.wubiime;

import android.database.Cursor;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Dictionary manager: permanent code-table operations, orchestrated on top of
 * DictEngine. Covers 批量无码加词（98 五笔自动编码）、yaml 批量导入、导出全部到
 * yaml、以及加词/导入时的去重。
 */
public class DictManager {

    /** One batch operation's outcome. */
    public static class BatchResult {
        public int added;
        public int skipped;
        public int failed;
        public final List<String> failedWords = new ArrayList<String>();

        public String summary() {
            return "新增 " + added + " 条 · 去重跳过 " + skipped
                    + (failed > 0 ? " · 编码失败 " + failed : "");
        }
    }

    // ------------------------------------------------------------------
    // 批量无码加词（需求 3 + 5）
    // ------------------------------------------------------------------

    /**
     * Encode every word with the 98-Wubi rules and write into the permanent
     * dictionary. Words already in the table (builtin / permanent / added) are
     * skipped; words whose code cannot be derived are reported as failed.
     */
    public static BatchResult batchAutoAdd(DictEngine e, List<String> words) {
        BatchResult r = new BatchResult();
        for (String raw : words) {
            String w = raw == null ? "" : raw.trim();
            if (w.isEmpty()) continue;
            String code = e.autoCode(w);
            if (code == null || code.isEmpty()) {
                r.failed++;
                r.failedWords.add(w + "（" + e.diagnose(w) + "）");
                continue;
            }
            if (e.permanentAdd(w, code, 0)) r.added++;
            else r.skipped++;
        }
        return r;
    }

    // ------------------------------------------------------------------
    // yaml 批量导入（需求 4 + 5）
    // ------------------------------------------------------------------

    public static BatchResult importYaml(DictEngine e, InputStream in) throws IOException {
        BatchResult r = new BatchResult();
        List<String> lines = readLines(in);
        // v4.1.13: the YAML import parser lives in rust_core/src/dictimport.rs.
        // v4.1.19: Java fallback removed; native failure -> empty result.
        String[] flat = NativeCore.dictImportParse(joinLines(lines));
        if (flat == null) return r;
        for (int i = 0; i + 2 < flat.length; i += 3) {
            int weight = 0;
            try { weight = Integer.parseInt(flat[i + 2]); } catch (Exception ignored) {}
            if (e.permanentAdd(flat[i], flat[i + 1], weight)) r.added++;
            else r.skipped++;
        }
        return r;
    }

    private static String joinLines(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(line == null ? "" : line);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 导出全部到 yaml（需求 6）
    // ------------------------------------------------------------------

    /** Write every in-use word (builtin + permanent + added) as a .dict.yaml. */
    public static int exportAll(DictEngine e, OutputStream out) throws IOException {
        BufferedWriter w = new BufferedWriter(new OutputStreamWriter(out, "UTF-8"));
        w.write("# Rime dictionary - exported by WubiCandidateIME\n");
        w.write("# encoding: utf-8\n---\n");
        w.write("name: wubi_export\nversion: \"1.0\"\nsort: by_weight\n");
        w.write("columns:\n  - text\n  - code\n  - weight\n...\n");
        int n = 0;

        Set<String> permDel = new HashSet<String>(e.permanentDeletedWords());

        // 1. builtin (streamed; skip permanently-deleted words)
        Cursor c = e.builtinAll();
        try {
            while (c.moveToNext()) {
                String text = c.getString(0);
                if (permDel.contains(text)) continue;
                w.write(text + "\t" + c.getString(1) + "\t" + c.getInt(2) + "\n");
                n++;
            }
        } finally {
            c.close();
        }

        // 2. permanent words (permanentAdd already de-dups against builtin)
        for (String[] pw : e.permanentWords()) {
            w.write(pw[0] + "\t" + pw[1] + "\t" + pw[2] + "\n");
            n++;
        }

        // 3. override-added words (de-dup against builtin)
        for (String[] uw : e.userAddedWords()) {
            if (e.builtinContains(uw[0])) continue;
            w.write(uw[0] + "\t" + uw[1] + "\t" + uw[2] + "\n");
            n++;
        }
        w.flush();
        return n;
    }

    // ------------------------------------------------------------------
    // tiny helpers
    // ------------------------------------------------------------------

    private static List<String> readLines(InputStream in) throws IOException {
        List<String> out = new ArrayList<String>();
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        String line;
        boolean first = true;
        while ((line = br.readLine()) != null) {
            if (first) {
                first = false;
                if (line.length() > 0 && line.charAt(0) == '\uFEFF') line = line.substring(1);
            }
            out.add(line);
        }
        return out;
    }

}
