package com.ergou.wubiime;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rime "symbol quick input" preset reader.
 *
 * Parses the bundled assets/rime/symbols.yaml and returns the
 * {@code punctuator / symbols} block as an ordered map from a "/xx" code to
 * the list of symbols it expands to. This is the Weasel feature where typing
 * "/xl" offers the Greek letters, "/fh" the computer/misc glyphs, "/1" the
 * number-one variants and so on (recognizer pattern
 * {@code ^/([0-9]0?|[A-Za-z]+)$}).
 *
 * v4.0.126: both presets are read. symbols.yaml holds "/xx" codes and
 * mysymbols.yaml holds the backslash-guided "\xx" punctuation sets; the latter
 * are normalised to "/xx" and appended to the same category so the visible
 * "/" key reaches ALL guided symbols. No external YAML library is needed:
 * the block is just "key: [ a, b, c ]" lines.
 */
public final class Symbols {

    private Symbols() {}

    /**
     * Process-lifetime cache. The asset is bundled and immutable, so there is
     * no file-identity check to do; callers only read the returned map.
     */
    private static volatile LinkedHashMap<String, List<String>> cached;

    /** Load order matters: "/xx" first, then backslash sets appended to it. */
    private static final String[] SYMBOL_ASSETS = {
            "rime/symbols.yaml", "rime/mysymbols.yaml"
    };

    /** Ordered map of "/xx" code -> symbols, in load order. */
    public static synchronized LinkedHashMap<String, List<String>> load(Context ctx) {
        if (cached != null) return cached;
        LinkedHashMap<String, List<String>> map = parse(ctx);
        // msime #6756 lesson: a failed / empty parse must stay retryable.
        if (!map.isEmpty()) cached = map;
        if (!map.isEmpty()) symbolsSetNative(map);
        return map;
    }

    /**
     * v4.1.15: mirror the merged table into the Rust slot used by the
     * WubiInputMethod "/xx" guide lookup (flat [key, count, sym...]).
     */
    private static void symbolsSetNative(LinkedHashMap<String, List<String>> map) {
        try {
            int total = 0;
            for (List<String> v : map.values()) total += v.size();
            String[] flat = new String[map.size() * 2 + total];
            int p = 0;
            for (Map.Entry<String, List<String>> e : map.entrySet()) {
                List<String> v = e.getValue();
                flat[p++] = e.getKey();
                flat[p++] = String.valueOf(v.size());
                for (String s : v) flat[p++] = s;
            }
            NativeCore.symbolsSet(flat);
        } catch (Throwable ignored) {
        }
    }

    private static LinkedHashMap<String, List<String>> parse(Context ctx) {
        LinkedHashMap<String, List<String>> map =
                new LinkedHashMap<String, List<String>>();
        for (String asset : SYMBOL_ASSETS) parseAsset(ctx, asset, map);
        return map;
    }

    private static void parseAsset(Context ctx, String asset,
                                   LinkedHashMap<String, List<String>> map) {
        String text = readAsset(ctx, asset);
        if (text == null) return;
        // v4.1.8: preset line parsing lives in rust_core/src/symbols.rs.
        // v4.1.19: Java fallback removed; native failure leaves the map empty.
        parseAssetNative(text, map);
    }

    /**
     * v4.1.8: Rust preset parser. Accepts flat [key, count, sym...] rows and
     * merges them in order; false means "fall back to the Java parser".
     */
    private static boolean parseAssetNative(String text,
                                            LinkedHashMap<String, List<String>> map) {
        String[] flat = NativeCore.symbolsParse(text);
        if (flat == null) return false;
        // v6.6.899: merging a parsed preset into the ordered table lives in
        // rust_core/src/symbols.rs (`merge_flat`); Java only keeps the map
        // view for lookups.
        String[] cur = flattenMap(map);
        String[] merged = NativeCore.symbolsMerge(cur, flat);
        if (merged == null) return false;
        map.clear();
        int i = 0;
        while (i + 1 < merged.length) {
            String key = merged[i];
            int n;
            try {
                n = Integer.parseInt(merged[i + 1]);
            } catch (Exception e) {
                return false;
            }
            i += 2;
            if (key == null || n < 0 || i + n > merged.length) return false;
            List<String> syms = new ArrayList<String>(n);
            for (int k = 0; k < n; k++) syms.add(merged[i + k]);
            i += n;
            map.put(key, syms);
        }
        return i == merged.length;
    }

    /** Flat `[key, count, sym...]` view of the ordered map. */
    private static String[] flattenMap(LinkedHashMap<String, List<String>> map) {
        int total = 0;
        for (List<String> v : map.values()) total += v.size();
        String[] flat = new String[map.size() * 2 + total];
        int p = 0;
        for (Map.Entry<String, List<String>> e : map.entrySet()) {
            flat[p++] = e.getKey();
            flat[p++] = String.valueOf(e.getValue().size());
            for (String s : e.getValue()) flat[p++] = s;
        }
        return flat;
    }

    /** Read one bundled preset as UTF-8; null when the asset cannot be read. */
    private static String readAsset(Context ctx, String asset) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(asset);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception ignored) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

}
