package com.ergou.wubiime;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

/**
 * v4.0.81 — SQLite read-path tuning for the on-device dictionaries.
 *
 * Why: Android's SQLite defaults to {@code mmap_size = 0} and a ~2 MB page
 * cache, so every lookup against the 22 MB built-in word table (or the 7.8 MB
 * 极点汉语 reverse-lookup dictionary) is a {@code read()} into a heap page --
 * the file bytes are copied once on the way in and again into the cursor.
 *
 * This mirrors the "词库 mmap 加载 / 首屏迅速" note in WindInputAndroid's
 * README (same technical route: Rust core + Android shell, 五笔): their
 * equivalent win is an mmap'd dictionary, ours is letting SQLite mmap the page
 * cache instead of copying it. Idea migrated, no code copied.
 *
 * Safety:
 *  - The pragmas are read-path only; they cannot write pages, so applying them
 *    to an OPEN_READONLY database (the built-in table, the staged dictionaries)
 *    leaves those files untouched -- the read-only dictionary rule holds.
 *  - Every call is wrapped: a vendor SQLite build without a given pragma must
 *    never break the IME, it just keeps the old behaviour.
 *  - {@code mmap_size} is capped by the actual file size, so asking for 256 MB
 *    on a 2 MB user database costs nothing.
 */
final class SqliteTuning {

    private SqliteTuning() {}

    /** Apply the read-path pragmas to a freshly opened database. */
    static void apply(SQLiteDatabase db) {
        if (db == null) return;
        // Map the whole file on demand instead of read()-copying pages.
        pragma(db, "PRAGMA mmap_size = 268435456");
        // 8 MB page cache (negative = KiB), roughly 3x the SQLite default.
        pragma(db, "PRAGMA cache_size = -8000");
        // Sorts / temp b-trees stay off the disk.
        pragma(db, "PRAGMA temp_store = MEMORY");
    }

    /**
     * PRAGMA statements return a row, so {@code execSQL} is not the right call
     * on every Android version. {@code rawQuery} + a single {@code moveToFirst}
     * is the portable form.
     */
    private static void pragma(SQLiteDatabase db, String sql) {
        Cursor c = null;
        try {
            c = db.rawQuery(sql, null);
            if (c != null) c.moveToFirst();
        } catch (Throwable ignored) {
            // Older / vendor SQLite: keep the default behaviour.
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
    }
}
