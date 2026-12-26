package com.ergou.wubiime;

import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-key four-direction swipe actions.
 *
 * Old behaviour bound every plain glyph key to the SAME four actions
 * (up = symbols, down = hide, left/right = pager/cursor). This table lets
 * each key group -- and, optionally, each individual key -- own its own
 * four actions. Defaults follow the common mobile-keyboard convention:
 * swiping UP on a letter row commits the digit / symbol printed above it.
 *
 * An action is stored as a short string so it can live in SharedPreferences:
 *   none / hide / home / sym / lr / cursorL / cursorR / prev / next /
 *   space / enter / del / shift / upper / mode / pinyin / ext /
 *   settings / clear / char:<text> / @default
 * "@default" is only used as an override value: it restores the built-in
 * action for that slot.
 */
public final class SwipeConfig {

    /** Index into a 4-slot action array; also the alert-dialog direction order. */
    public static final int DIR_UP = 0, DIR_DOWN = 1, DIR_LEFT = 2, DIR_RIGHT = 3;
    /** v3.8.4: slot 0 is now the physical DOWN swipe, slot 1 the physical UP
     *  swipe. The gesture detector maps finger-up to SWIPE_DOWN (slot 1) and
     *  finger-down to SWIPE_UP (slot 0); swapping the labels here keeps the
     *  on-key legend, the settings dialog and every stored per-key override
     *  consistent with the physical direction, with no config migration. */
    public static final String[] DIR_NAMES = {"下", "上", "左", "右"};

    /** false = every key uses the legacy uniform mapping. */
    public static final String KEY_PER_KEY = "swipe_per_key";
    /** All per-group / per-key overrides live in ONE settings entry, so the
     *  offline-safety rule ("only named setting keys may be persisted") holds. */
    public static final String KEY_ACTIONS = "swipe_actions";

    public static final int G_UNIFORM = 0;
    public static final int G_LETTER_TOP = 1;
    public static final int G_LETTER_MID = 2;
    public static final int G_LETTER_BOT = 3;
    public static final int G_NUMBER = 4;
    public static final int G_SYMBOL = 5;
    public static final int G_MORE = 6;
    public static final int GROUP_COUNT = 7;

    private static final String RESET = "@default";

    private SwipeConfig() {}

    /**
     * v4.1.14: the pure gesture tables live in rust_core/src/swipe.rs.
     * v4.1.19: Java fallbacks/tables removed; native failure returns neutral
     * values (G_UNIFORM / none / 无 / 其它).
     */
    public static String groupName(int group) {
        String s = NativeCore.swipeGroupName(group);
        return s == null ? "其它" : s;
    }

    /** Which row/page a glyph key belongs to. */
    public static int groupOf(String key, int page) {
        int r = NativeCore.swipeGroupOf(key, page);
        return r < 0 ? G_UNIFORM : r;
    }

    /** Built-in four actions for a key before any user override. */
    public static String[] defaults(int group, String key) {
        String[] a = NativeCore.swipeDefaults(group, key);
        return a != null && a.length == 4
                ? a : new String[]{"none", "none", "none", "none"};
    }

    public static String groupPrefKey(int group, int dir) {
        return "swipe_g" + group + "_" + dir;
    }

    public static String keyPrefKey(String key, int dir) {
        return "swipe_k" + key + "_" + dir;
    }

    /** The whole override table: slot name -> action id, one settings entry. */
    private static JSONObject table(SharedPreferences sp) {
        String raw = sp.getString(KEY_ACTIONS, "");
        if (raw == null || raw.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    /** Current override for one slot, or null when the built-in action applies. */
    public static String override(SharedPreferences sp, String slot) {
        try {
            return table(sp).optString(slot, null);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static void save(SharedPreferences sp, String slot, String value) {
        JSONObject t = table(sp);
        try {
            t.put(slot, value);
        } catch (JSONException ignored) {
            return;
        }
        sp.edit().putString(KEY_ACTIONS, t.toString()).apply();
    }

    /**
     * Resolve the four actions actually bound to this key, applying
     * per-group and then per-key overrides. Per-key overrides are ignored
     * while the uniform switch is off, but stay stored so toggling back
     * restores the user's configuration.
     */
    public static String[] actionsFor(SharedPreferences sp, String key, int page) {
        boolean perKey = sp.getBoolean(KEY_PER_KEY, true);
        int group = perKey ? groupOf(key, page) : G_UNIFORM;
        String[] builtin = defaults(group, key);
        // v6.6.899: override resolution lives in rust_core/src/swipe.rs.
        JSONObject t = table(sp);
        List<String> flat = new ArrayList<String>();
        for (int d = 0; d < 4; d++) {
            String g = t.optString(groupPrefKey(group, d), null);
            if (g != null) { flat.add(groupPrefKey(group, d)); flat.add(g); }
            if (perKey) {
                String k = t.optString(keyPrefKey(key, d), null);
                if (k != null) { flat.add(keyPrefKey(key, d)); flat.add(k); }
            }
        }
        String[] r = NativeCore.swipeResolveActions(builtin, group, key, perKey,
                flat.toArray(new String[flat.size()]));
        return r != null && r.length == 4 ? r : builtin.clone();
    }

    /** Short label used in the on-key four-direction legend. */
    public static String shortName(String action, int dir, String key, boolean pages) {
        String s = NativeCore.swipeShortName(action, dir, key, pages);
        return s == null ? "无" : s;
    }

    private static final String[] ACTION_NAMES = {
            "无动作", "上屏指定字符…", "上屏该键大写", "切符号页 / 回主键盘", "回主键盘",
            "收起键盘", "智能左右（跟随左右滑用途）", "光标左", "光标右",
            "上一组候选", "下一组候选", "空格", "回车", "删除", "临时大写",
            "中英切换", "拼音 / 五笔切换", "常用 · 扩集切换", "打开设置",
            "清空当前编码", "恢复该项默认"
    };

    private static final String[] ACTION_VALUES = {
            "none", "char", "upper", "sym", "home",
            "hide", "lr", "cursorL", "cursorR",
            "prev", "next", "space", "enter", "del", "shift",
            "mode", "pinyin", "ext", "settings",
            "clear", RESET
    };

    public static String[] actionNames() { return ACTION_NAMES; }
    public static String[] actionValues() { return ACTION_VALUES; }

    /** All plain glyph keys that can own a swipe, for the per-key editor. */
    public static String[] allKeys() {
        List<String> out = new ArrayList<String>();
        for (int p = 0; p < KeyLayouts.PAGE_COUNT; p++) {
            String[][] rows = KeyLayouts.rows(p);
            for (String[] r : rows) {
                for (String k : r) {
                    if (k != null && !k.startsWith("@") && k.length() == 1
                            && !out.contains(k)) {
                        out.add(k);
                    }
                }
            }
        }
        return out.toArray(new String[out.size()]);
    }

    /** Remove every per-group / per-key override (does not touch the switches). */
    public static void resetAll(SharedPreferences sp) {
        sp.edit().remove(KEY_ACTIONS).apply();
    }
}
