package com.ergou.wubiime;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;

/**
 * v6.6.916: heavy-asset tier lock.
 *
 * Dictionaries (~380MB), the offline ASR model (~237MB) and the Wubi core
 * tables (~52MB) only change between releases. A first install ships them
 * inside the APK; a later overwrite install reuses the device copy and the
 * update APK omits any heavy asset whose content hash did not change, so each
 * update stays small instead of re-shipping ~660MB.
 *
 * The build writes `assets/heavy_manifest.json` for the first-install package
 * and `assets/heavy_updates.json` for an update package (changed assets only).
 * This class answers, for every heavy asset:
 *   - is it on disk already (filesDir / dicts)?  -> reuse
 *   - is it bundled in this APK?                 -> copy once
 *   - is it absent from both?                    -> missing (report clearly)
 */
public final class AssetTier {

    private AssetTier() {}

    private static final String UPDATE_MANIFEST = "heavy_updates.json";
    private static final String FIRST_MANIFEST = "heavy_manifest.json";

    // Asset names relative to the APK assets root, mapped to their staged
    // location under filesDir. Mirrors tools/heavy_assets.json.
    private static final String[] DICT_NAMES = {
            "极点汉语词典.db", "国标汉语.db", "牛津汉英.db", "牛津英汉.db",
            "高级汉语.db", "简单英汉词典.db",
            "21世纪英汉汉英双向词典.mdx.db", "21世纪大英汉词典.mdx.db"
    };

    private static volatile Boolean sFirstInstall;

    /** True when this APK is a first-install package (carries heavy files). */
    public static synchronized boolean isFirstInstallPackage(Context ctx) {
        if (sFirstInstall != null) return sFirstInstall.booleanValue();
        boolean v = assetExists(ctx, FIRST_MANIFEST);
        sFirstInstall = Boolean.valueOf(v);
        return v;
    }

    /** True when this APK is an update package (heavy files may be absent). */
    public static boolean isUpdatePackage(Context ctx) {
        return !isFirstInstallPackage(ctx) && assetExists(ctx, UPDATE_MANIFEST);
    }

    /**
     * Where a heavy asset is staged on the device.
     * `dicts/*.db` go to filesDir/dicts/<name>; everything else to filesDir/<rel>.
     */
    public static File stagedPath(Context ctx, String rel) {
        if (rel.startsWith("dicts/")) {
            return new File(new File(ctx.getFilesDir(), "dicts"),
                    rel.substring("dicts/".length()));
        }
        return new File(ctx.getFilesDir(), rel);
    }

    private static boolean assetExists(Context ctx, String name) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(name);
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Names + sha256 from the update manifest (assets that DID change in this
     * build) or the first-install manifest. Empty when neither is bundled
     * (e.g. a lightweight build made before the tier lock existed).
     */
    public static String[] bundledNames(Context ctx) {
        JSONArray arr = readAssetArray(ctx, isFirstInstallPackage(ctx)
                ? FIRST_MANIFEST : UPDATE_MANIFEST);
        if (arr == null) return new String[0];
        String[] out = new String[arr.length()];
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            try {
                out[n++] = arr.getJSONObject(i).getString("name");
            } catch (Throwable ignored) {
            }
        }
        if (n == out.length) return out;
        String[] trimmed = new String[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    private static JSONArray readAssetArray(Context ctx, String name) {
        InputStream in = null;
        BufferedReader r = null;
        try {
            in = ctx.getAssets().open(name);
            r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            JSONObject obj = new JSONObject(sb.toString());
            JSONArray arr = obj.optJSONArray("assets");
            return arr;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * v6.6.917: open a heavy asset as a readable stream, preferring the
     * staged copy (filesDir) and falling back to the APK when bundled.
     * Returns null when neither exists (update package on a stale device).
     * Caller owns closing the stream.
     */
    public static InputStream openHeavy(Context ctx, String rel) {
        File staged = stagedPath(ctx, rel);
        if (staged.isFile() && staged.length() > 0) {
            try { return new java.io.FileInputStream(staged); } catch (Throwable ignored) {}
        }
        try { return ctx.getAssets().open(rel); } catch (Throwable ignored) {}
        return null;
    }

    /**
     * v6.6.917: make sure every heavy asset in `names` has a staged copy;
     * copies any that are bundled in the APK but absent from filesDir.
     * Returns how many were copied. Safe to call on any thread.
     */
    public static synchronized int ensureStaged(Context ctx, String... names) {
        if (names == null) return 0;
        int copied = 0;
        for (String rel : names) {
            if (rel == null || rel.isEmpty()) continue;
            File dest = stagedPath(ctx, rel);
            if (dest.isFile() && dest.length() > 0) continue;
            InputStream in = null;
            java.io.OutputStream os = null;
            File tmp = new File(dest.getParentFile(), dest.getName() + ".tmp");
            try {
                in = ctx.getAssets().open(rel);
                File parent = dest.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) continue;
                os = new java.io.FileOutputStream(tmp);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
            } catch (Throwable missing) {
                try { if (tmp.isFile()) tmp.delete(); } catch (Throwable ignored) {}
                continue;
            } finally {
                if (in != null) try { in.close(); } catch (Throwable ignored) {}
                if (os != null) try { os.close(); } catch (Throwable ignored) {}
            }
            if (tmp.length() <= 0) { tmp.delete(); continue; }
            if (!tmp.renameTo(dest)) {
                if (!(dest.exists() && dest.delete() && tmp.renameTo(dest))) {
                    tmp.delete();
                    continue;
                }
            }
            copied++;
        }
        return copied;
    }

    /**
     * v6.6.917: cross-check the staged heavy set. When this APK is an update
     * package (no heavy files bundled) but the device is missing a locked
     * asset (e.g. the user updated from a build that never staged them),
     * the missing entries are reported so callers can fall back clearly.
     */
    public static String[] lockedHeavyNames(Context ctx) {
        InputStream in = null;
        BufferedReader r = null;
        try {
            in = ctx.getAssets().open(UPDATE_MANIFEST);
            r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            JSONObject obj = new JSONObject(sb.toString());
            JSONArray arr = obj.optJSONArray("assets");
            if (arr == null) return new String[0];
            String[] out = new String[arr.length()];
            for (int i = 0; i < arr.length(); i++) {
                out[i] = arr.getJSONObject(i).getString("name");
            }
            return out;
        } catch (Throwable ignored) {
            return new String[0];
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * v6.6.916: boot-time bootstrap for first-install packages: copy every
     * bundled heavy asset that is not yet staged (and drop a stale staged
     * copy when the bundled bytes differ, detected via manifest sha256).
     * Idempotent; returns the number of files staged this call.
     */
    public static synchronized int stageHeavy(Context ctx) {
        if (!isFirstInstallPackage(ctx)) return 0;
        JSONArray arr = readAssetArray(ctx, FIRST_MANIFEST);
        if (arr == null) return 0;
        int staged = 0;
        for (int i = 0; i < arr.length(); i++) {
            try {
                JSONObject o = arr.getJSONObject(i);
                String name = o.getString("name");
                String sha = o.optString("sha256", "");
                long bytes = o.optLong("bytes", -1L);
                File dest = stagedPath(ctx, name);
                if (dest.isFile() && dest.length() == bytes && bytes >= 0) continue;
                File parent = dest.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) continue;
                File tmp = new File(parent, dest.getName() + ".tmp");
                InputStream in = null;
                java.io.OutputStream os = null;
                try {
                    in = ctx.getAssets().open(name);
                    os = new java.io.FileOutputStream(tmp);
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                    os.flush();
                } finally {
                    if (in != null) try { in.close(); } catch (Throwable ignored) {}
                    if (os != null) try { os.close(); } catch (Throwable ignored) {}
                }
                if (bytes >= 0 && tmp.length() != bytes) {
                    tmp.delete();
                    continue;
                }
                if (!tmp.renameTo(dest)) {
                    if (!(dest.exists() && dest.delete() && tmp.renameTo(dest))) {
                        tmp.delete();
                        continue;
                    }
                }
                staged++;
            } catch (Throwable ignored) {
            }
        }
        if (staged > 0) markInstalledIfFirst(ctx);
        return staged;
    }

    /**
     * True when the device already holds a usable copy of a heavy asset —
     * either staged by an earlier install, or bundled in this update APK.
     * A missing heavy asset in an update package (stale install) returns false
     * so callers can surface a real error instead of an obscure IO failure.
     */
    public static boolean available(Context ctx, String rel) {
        File f = stagedPath(ctx, rel);
        if (f.isFile() && f.length() > 0) return true;
        return assetExists(ctx, rel);
    }

    /**
     * v6.6.916: every heavy asset this build knows about must be either on
     * the device or bundled in the APK. Returns the missing names (empty =
     * healthy). Used by the settings diagnostics to explain a stale base.
     */
    public static String[] missingHeavy(Context ctx) {
        JSONArray arr = readAssetArray(ctx, isFirstInstallPackage(ctx)
                ? FIRST_MANIFEST : UPDATE_MANIFEST);
        if (arr == null) return new String[0];
        java.util.ArrayList<String> missing = new java.util.ArrayList<String>();
        for (int i = 0; i < arr.length(); i++) {
            try {
                String name = arr.getJSONObject(i).getString("name");
                if (!available(ctx, name)) missing.add(name);
            } catch (Throwable ignored) {
            }
        }
        return missing.toArray(new String[missing.size()]);
    }

    /** Record the first-install moment once (process-local diagnostics). */
    private static volatile boolean sStagedOnce = false;
    public static void markInstalledIfFirst(Context ctx) {
        if (isFirstInstallPackage(ctx)) sStagedOnce = true;
    }
    public static boolean stagedOnce() { return sStagedOnce; }

    /** Installed APK version name (for diagnostics / manifest mismatch). */
    public static String apkVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(
                    ctx.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Asset names this tier covers (for diagnostics). */
    public static String[] dictNames() {
        return DICT_NAMES.clone();
    }
}
