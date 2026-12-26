package com.ergou.wubiime;

/**
 * Keyboard page definitions.
 *
 * Structure follows CyIME's KeyboardPage / KeyboardMode split (letters,
 * number pad, symbol pages). The Chinese punctuation comes from the bundled
 * Weasel/Rime presets (symbols.yaml, punctuation.yaml, mysymbols.yaml) and
 * key_bindings.yaml's "commit directly" behaviour, i.e. tapping a symbol on
 * the symbol page commits it to the editor instead of pushing it through the
 * candidate engine. No duplicate symbol strip sits above the keys.
 */
public final class KeyLayouts {

    public static final int PAGE_LETTERS = 0;
    public static final int PAGE_NUMBER = 1;
    public static final int PAGE_SYMBOLS = 2;
    public static final int PAGE_MORE = 3;
    /** v4.0.668: full scientific calculator page (trig / log / power / factorial). */
    public static final int PAGE_SCI = 4;
    /** v4.0.669: equation / variable symbol page (x y z, = ≠ ≈ ≤ ≥ ± …). */
    public static final int PAGE_EQ = 5;
    public static final int PAGE_COUNT = 6;

    /** Special keys are prefixed with '@'; everything else is committed as-is. */
    public static final String DEL = "@del";
    public static final String SPACE = "@space";
    public static final String ENTER = "@enter";
    public static final String MODE = "@mode";
    public static final String SETTINGS = "@settings";
    public static final String NEXT = "@next";
    /** One-tap way back to the main (letter) keyboard from any sub page. */
    public static final String HOME = "@home";
    /** One-shot shift: the next letter is committed as uppercase, then reset. */
    public static final String SHIFT = "@shift";
    /** v4.0.124: visible bottom-row key next to "/" -> amount mode. */
    public static final String BACKSLASH = "@backslash";
    /** v4.0.18: candidate cursor / editor caret left-right keys. */
    public static final String CURSOR_LEFT = "@cursor_left";
    public static final String CURSOR_RIGHT = "@cursor_right";
    /** v4.0.668: switch to / from the scientific calculator page. */
    public static final String TO_SCI = "@sci";
    /** v4.0.669: switch to / from the equation symbol page. */
    public static final String TO_EQ = "@eq";
    /** v4.0.668: toggle DEG <-> RAD on the scientific page. */
    public static final String DEG = "@deg";
    /** v4.0.668: clear the whole editor expression (calculator C key). */
    public static final String CALC_CLEAR = "@calcclear";
    /**
     * v4.0.668: a scientific function token. The suffix after "@fn:" is
     * committed verbatim to the editor, e.g. "@fn:sin(" -> text "sin(".
     */
    public static final String FN_PREFIX = "@fn:";

    private KeyLayouts() {}

    // Compact layout: there is intentionally NO tool/symbol row above the
    // keys. Punctuation is on PAGE_SYMBOLS, delete is on the letter rows and
    // the only shortcut above the keyboard is the status-strip page button
    // ("123" on letters, "主键盘" on every sub page). Every sub page also has
    // its own HOME key. Removing the duplicated strip keeps the input field
    // visible.

    /**
     * Bottom strip only covers candidate slots 4..9, i.e. the 5th..10th
     * candidates ("0" stands for 10). An unfolded foldable used to stretch
     * this strip to 14 keys; cap it everywhere so it never goes past 10.
     */
    public static final int NUMBER_STRIP_COUNT = 6;

    /** Bottom number strip: picks candidates 5..10 (1-4 use space/，/。/ /). */
    public static final String[] NUMBER_PICK = {
            "@pick4", "@pick5", "@pick6", "@pick7", "@pick8", "@pick9",
            "@pick10", "@pick11", "@pick12", "@pick13"
    };

    public static final String[] DIGITS = {
            "5", "6", "7", "8", "9", "0", "11", "12", "13", "14"
    };

    public static String[][] rows(int page) {
        return rowsForPage(page, false);
    }

    /**
     * v4.0.668: the number page is the "simple calculator" on the folded
     * cover ("," kept) and gains a scientific-page entry when unfolded. The
     * scientific page itself is only reachable on the unfolded inner screen.
     */
    public static String[][] rowsForPage(int page, boolean expanded) {
        // v6.6.666: grids come from rust_core/src/keylayout.rs; null (failed
        // native call) degrades to an empty grid so no key is drawn.
        String[][] r = NativeCore.keyLayoutRows(page, expanded);
        return r != null ? r : new String[0][];
    }

    public static String pageName(int page) {
        // v6.6.666: labels come from rust_core/src/keylayout.rs.
        String n = NativeCore.keyLayoutPageName(page);
        return n != null ? n : "字母";
    }
}
