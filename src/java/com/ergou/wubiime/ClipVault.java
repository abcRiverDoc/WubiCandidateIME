package com.ergou.wubiime;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * v4.0.142: encrypted on-device vault for the clipboard panel's recent list.
 *
 * The user asked for clipboard history to survive app switches and restarts.
 * That deliberately reverses the old "session-only, never persisted" design,
 * so the privacy risk is contained here instead of trusting a plaintext file:
 *
 *   - key is generated inside Android Keystore and is NOT extractable
 *     (setIsStrongBoxBacked is avoided: not all devices / API levels have it);
 *   - AES-256-GCM authenticates every read — a tampered file fails closed;
 *   - ciphertext lives in MODE_PRIVATE app storage, never in SharedPreferences
 *     and never in a database (the safety gate forbids history tables/keys);
 *   - only the two clipboard lists are stored; no typing/lookup history;
 *   - the caller gates every write behind the privacy-field check and the
 *     user's switch, and erases the file on clear / switch-off.
 *
 * File layout: [4-byte IV length][IV][ciphertext+128-bit GCM tag].
 * Every public method swallows failures and degrades safely: a broken keystore
 * or file simply means "no saved history", never a keyboard crash.
 */
final class ClipVault {

    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "wubi_clip_vault_key_v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final String FILE_NAME = "clipvault.bin";
    /** v6.6.675: cap read size so a corrupt/huge file cannot OOM the IME. */
    private static final long MAX_FILE_BYTES = 4L << 20;

    private final Context ctx;

    ClipVault(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    /** True when a usable Keystore key exists; creates it on first call. */
    boolean available() {
        try {
            ensureKey();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void ensureKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) return;
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build();
        kg.init(spec);
        kg.generateKey();
    }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        return (SecretKey) ks.getKey(KEY_ALIAS, null);
    }

    private File file() {
        return new File(ctx.getFilesDir(), FILE_NAME);
    }

    /** Serialise + encrypt + atomically save both lists. Never throws. */
    void save(List<String> recent, List<String> pinned) {
        try {
            ensureKey();
            byte[] plain = serialize(recent, pinned);
            Cipher c = Cipher.getInstance(TRANSFORMATION);
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = c.getIV();
            byte[] enc = c.doFinal(plain);
            byte[] out = new byte[4 + iv.length + enc.length];
            out[0] = (byte) (iv.length >>> 24);
            out[1] = (byte) (iv.length >>> 16);
            out[2] = (byte) (iv.length >>> 8);
            out[3] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 4, iv.length);
            System.arraycopy(enc, 0, out, 4 + iv.length, enc.length);
            File target = file();
            File tmp = new File(target.getParentFile(), FILE_NAME + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(out);
                fos.flush();
            } finally {
                fos.close();
            }
            // renameTo is atomic on the same filesystem; a crash mid-write
            // leaves the previous good file intact. If replace somehow fails,
            // keep the previous good file and drop only the temp (v6.6.675:
            // never delete the old vault first).
            if (!tmp.renameTo(target)) {
                tmp.delete();
            }
        } catch (Throwable ignored) {
            // Storage is best-effort only; the in-memory lists still work.
        }
    }

    /** Decrypt + load into the two lists. Returns false when nothing usable. */
    boolean load(List<String> recent, List<String> pinned) {
        try {
            File f = file();
            if (!f.exists()) return false;
            long len = f.length();
            if (len <= 0 || len > MAX_FILE_BYTES) return false;
            byte[] raw = new byte[(int) len];
            FileInputStream fis = new FileInputStream(f);
            try {
                int off = 0;
                while (off < raw.length) {
                    int n = fis.read(raw, off, raw.length - off);
                    if (n < 0) break;
                    off += n;
                }
            } finally {
                fis.close();
            }
            if (raw.length < 20) return false;
            int ivLen = ((raw[0] & 0xFF) << 24) | ((raw[1] & 0xFF) << 16)
                    | ((raw[2] & 0xFF) << 8) | (raw[3] & 0xFF);
            if (ivLen <= 0 || raw.length < 4 + ivLen + 16) return false;
            byte[] iv = new byte[ivLen];
            System.arraycopy(raw, 4, iv, 0, ivLen);
            byte[] enc = new byte[raw.length - 4 - ivLen];
            System.arraycopy(raw, 4 + ivLen, enc, 0, enc.length);
            Cipher c = Cipher.getInstance(TRANSFORMATION);
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plain = c.doFinal(enc);
            // v4.1.10: Rust plaintext codec (rust_core/src/clipvault.rs).
            // v4.1.19: Java fallback removed; a malformed payload fails closed.
            if (!deserializeNative(plain, recent, pinned)) return false;
            return true;
        } catch (Throwable ignored) {
            // Tampered / unreadable file: fail closed, keep lists untouched.
            return false;
        }
    }

    /** Erase both the file and its temp sibling. Never throws. */
    void erase() {
        try {
            File f = file();
            if (f.exists()) f.delete();
            File tmp = new File(f.getParentFile(), FILE_NAME + ".tmp");
            if (tmp.exists()) tmp.delete();
        } catch (Throwable ignored) {
        }
    }

    /**
     * v4.1.10: the plaintext payload codec lives in rust_core/src/clipvault.rs.
     * v4.1.19: Java fallback removed; null native result -> exception (save()
     * catches it and keeps the in-memory lists working).
     */
    private static byte[] serialize(List<String> recent, List<String> pinned)
            throws Exception {
        byte[] nativeOut = NativeCore.clipVaultEncode(recent, pinned);
        if (nativeOut == null) throw new Exception("clipvault encode failed");
        return nativeOut;
    }

    /** Strict Rust decode (version 1, well-formed only). */
    private static boolean deserializeNative(byte[] plain, List<String> recent,
                                             List<String> pinned) {
        String[] flat = NativeCore.clipVaultDecode(plain);
        if (flat == null) return false;
        int i = 0;
        try {
            for (int k = 0; k < 2; k++) {
                if (i >= flat.length) return false;
                int n = Integer.parseInt(flat[i++]);
                if (n < 0 || i + n > flat.length) return false;
                List<String> dst = k == 0 ? recent : pinned;
                ArrayList<String> tmp = new ArrayList<String>(n);
                for (int j = 0; j < n; j++) tmp.add(flat[i++]);
                dst.clear();
                dst.addAll(tmp);
            }
            return i == flat.length;
        } catch (Exception e) {
            return false;
        }
    }
}
