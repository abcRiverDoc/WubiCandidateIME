package com.ergou.wubiime;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/**
 * v4.0.674: native 12-slot sticky notes.
 *
 * The Foxy attachment was a JavaScript plugin for a different host; no JS is
 * executed here. Only its product behaviour is kept: twelve slots, a visible
 * order, "new notes on top", and quick-save of the current editor selection.
 *
 * Storage is private SharedPreferences with three fixed keys. Note text is
 * JSON-escaped, length-capped, and stripped of control characters and lone
 * surrogates before it is persisted. No network, no external storage, no
 * service, no clipboard mirror.
 */
public final class StickyNotes {
    public static final int COUNT = 12;
    public static final int LIMIT = 4096;

    private static final String KEY_SLOTS = "sticky_notes_v1";
    private static final String KEY_ORDER = "sticky_order_v1";
    private static final String KEY_PIN_NEW = "sticky_pin_new_v1";

    private final SharedPreferences sp;

    public StickyNotes(Context ctx) {
        sp = PreferenceManager.getDefaultSharedPreferences(ctx);
    }

    public boolean pinNewNotes() {
        return sp.getBoolean(KEY_PIN_NEW, true);
    }

    public void setPinNewNotes(boolean value) {
        sp.edit().putBoolean(KEY_PIN_NEW, value).apply();
    }

    /** Returns slot ids in display order, always 0..11 exactly once. */
    public List<Integer> order() {
        JSONArray raw = parseArray(sp.getString(KEY_ORDER, ""));
        int[] in = new int[raw.length()];
        for (int i = 0; i < raw.length(); i++) in[i] = raw.optInt(i, -1);
        // v6.6.899: order normalisation lives in rust_core/src/sticky.rs.
        int[] out = NativeCore.stickySlotOrder(in);
        List<Integer> ids = new ArrayList<Integer>(COUNT);
        if (out != null) {
            for (int i = 0; i < out.length; i++) ids.add(Integer.valueOf(out[i]));
        } else {
            for (int i = 0; i < COUNT; i++) ids.add(Integer.valueOf(i));
        }
        return ids;
    }

    public String get(int slot) {
        checkSlot(slot);
        return sanitize(slots().optString(slot, ""));
    }

    public void save(int slot, String text) {
        checkSlot(slot);
        JSONArray a = slots();
        try {
            a.put(slot, sanitize(text));
        } catch (Exception ignored) {
            return;
        }
        sp.edit().putString(KEY_SLOTS, a.toString()).apply();
    }

    public void clear(int slot) {
        save(slot, "");
    }

    /**
     * Saves into the first empty slot, or reuses the least prominent slot when
     * all twelve are full. Returns the slot actually written.
     */
    public int add(String text) {
        String value = sanitize(text);
        List<Integer> ids = order();
        int[] cur = new int[ids.size()];
        for (int i = 0; i < cur.length; i++) cur[i] = ids.get(i).intValue();
        String[] curSlots = new String[COUNT];
        for (int i = 0; i < COUNT; i++) curSlots[i] = valueOf(Integer.valueOf(i));
        // v6.6.899: target selection lives in rust_core/src/sticky.rs.
        int target = NativeCore.stickyAddTarget(cur, curSlots);
        if (target < 0) target = ids.get(ids.size() - 1).intValue();
        save(target, value);
        touch(target);
        return target;
    }

    /** Moves a slot to the head (or the tail when pin-new is disabled). */
    public void touch(int slot) {
        checkSlot(slot);
        List<Integer> ids = order();
        int[] cur = new int[ids.size()];
        for (int i = 0; i < cur.length; i++) cur[i] = ids.get(i).intValue();
        // v6.6.899: reorder lives in rust_core/src/sticky.rs.
        int[] next = NativeCore.stickyTouchOrder(cur, slot, pinNewNotes());
        JSONArray a = new JSONArray();
        if (next != null) {
            for (int i = 0; i < next.length; i++) a.put(next[i]);
        } else {
            for (Integer id : ids) a.put(id.intValue());
        }
        sp.edit().putString(KEY_ORDER, a.toString()).apply();
    }

    private String valueOf(Integer slot) {
        return sanitize(slots().optString(slot.intValue(), ""));
    }

    private JSONArray slots() {
        JSONArray raw = parseArray(sp.getString(KEY_SLOTS, ""));
        JSONArray out = new JSONArray();
        for (int i = 0; i < COUNT; i++) {
            Object v = raw.opt(i);
            out.put(v instanceof String ? sanitize((String) v) : "");
        }
        return out;
    }

    private static JSONArray parseArray(String raw) {
        if (raw == null || raw.length() == 0) return new JSONArray();
        try {
            return new JSONArray(raw);
        } catch (Exception ignored) {
            return new JSONArray();
        }
    }

    private static void checkSlot(int slot) {
        if (slot < 0 || slot >= COUNT) {
            throw new IllegalArgumentException("sticky note slot out of range");
        }
    }

    /**
     * Keeps newlines/tabs (useful in notes) but removes every other ISO control
     * char, lone surrogates, and anything beyond the 4096-char Foxy limit.
     * v4.1.8: Rust module rust_core/src/sticky.rs is the only implementation;
     * v4.1.19: Java fallback removed (native failure -> empty string).
     */
    public static String sanitize(String input) {
        if (input == null) return "";
        String nativeOut = NativeCore.stickySanitize(input);
        return nativeOut == null ? "" : nativeOut;
    }
}
