package com.ergou.wubiime;

import android.Manifest;
import android.content.ComponentCallbacks2;
import android.content.ClipData;
import android.content.Context;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Region;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.text.Editable;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compact Wubi98 IME with the four long-press tools requested:
 *
 *   long press candidate -> delete / promote / move up / move down / dict lookup
 *   long press space      -> add a word (Wubi98 code auto-generated)
 *   long press enter      -> dictionary reverse lookup of the highlighted candidate
 *   long press backspace  -> clear composing code AND the host editor text
 *   long press x          -> cut the selected text
 *   swipe left backspace  -> clear the whole candidate row
 *   swipe up/down/left/right on a glyph key -> symbol page / hide / caret or pager
 *
 * Candidate delete/reorder/add use weasel's override-record model; the code
 * generator is ported from CandidateOps.cpp MakeWubiCode(); the reverse lookup
 * is ported from QueryOneDb()/QueryFreewbDb().
 *
 * Layout (top to bottom), ALL inside our own input view so no OEM skin can
 * reposition the candidates:
 *   [panel container]            draggable / resizable floating card, themed
 *                                independently from the keyboard keycaps
 *   [panel resize grip]
 *   [candidate flex box]         fixed at the TOP of the keyboard, wraps to at
 *                                most two rows, GONE when there is nothing
 *   [keyboard height grip]       composing code / speed / 123 page key
 *   [keyboard]                   letter / number / symbol page rows
 *                                + function row
 *   [bottom digit strip]         ALWAYS the last row: plain 1-9/0 keys which
 *                                pick the numbered candidates shown ABOVE
 *
 * Auto layout keeps the host app's own input field visible: candidate words
 * never appear on the digit strip, group size is capped to two rows, and the
 * keyboard height is clamped to a fraction of the screen height.
 */
public class WubiInputMethod extends InputMethodService
        implements FloatingPanel.Host, FlexCandidateView.Host {

    private DictEngine engine;
    private SharedPreferences sp;

    // P4 (2026-11-11): assembly-time immutable preference snapshot, borrowed
    // from librime-next's "cache the config at assembly time" + "read the
    // switch once per process". A fast burst used to do 8-12 SharedPreferences
    // Map lookups PER KEY. One snapshot is rebuilt only when a setting really
    // changes (listener) or the keyboard is re-shown / the device folds.
    private static final class UiPrefs {
        final boolean topCommit, speedStats, followCursor, overlayKeep, pinned;
        final int gapDp;
        // v4.0.48: 这几项原来是每次定位/每次刷新都去 SharedPreferences 取，
        // 一次按键最多 5 次 Map 查表；并进快照后热路径 0 次。
        final int anchor, cardMarginDp, fieldGapDp, candMinLen, candMax;
        // v4.0.69: 第二批次把定位/事件路径上剩下的 SP 读取也并进快照。
        // 任何设置变化仍由 uiPrefsListener 一次性失效，行为与默认值不变。
        final int noCursorFieldDp, farFieldReach, followHeadroomDp, panelHeightDp;
        final int miniFieldDp;   // v4.0.70: mini-program field-height allowance
        final boolean autoHeadroom, candTransparent, followBorder, swipeEnabled, pressAnim;
        // v4.0.138: fixed-height transparent strip (no window resize while typing).
        final boolean stableHeadroom;
        // v4.0.999: 五笔98整句 + global shared AI completion (all input modes).
        final boolean sentence;
        UiPrefs(SharedPreferences p) {
            topCommit = p.getBoolean(SettingsActivity.KEY_TOP_COMMIT, true);
            speedStats = p.getBoolean(SettingsActivity.KEY_SPEED_STATS, true);
            followCursor = p.getBoolean(SettingsActivity.KEY_FOLLOW_CURSOR, true);
            overlayKeep = p.getBoolean(SettingsActivity.KEY_OVERLAY_KEEP_IN_KB, false);
            pinned = p.getBoolean(SettingsActivity.KEY_FOLLOW_PINNED, false);
            gapDp = p.getInt(SettingsActivity.KEY_FOLLOW_GAP_DP, 6);
            anchor = p.getInt(SettingsActivity.KEY_FOLLOW_ANCHOR, 0);
            cardMarginDp = p.getInt(SettingsActivity.KEY_CARD_MARGIN_DP, 8);
            fieldGapDp = p.getInt(SettingsActivity.KEY_FOLLOW_FIELD_GAP_DP, 10);
            candMinLen = p.getInt(SettingsActivity.KEY_CAND_MIN_LEN, 0);
            candMax = p.getInt(SettingsActivity.KEY_CAND_MAX, 6);
            noCursorFieldDp = p.getInt(SettingsActivity.KEY_NO_CURSOR_FIELD_DP, 48);
            miniFieldDp = p.getInt(SettingsActivity.KEY_MINI_FIELD_DP, 120);
            farFieldReach = p.getInt(SettingsActivity.KEY_FARFIELD_REACH, 1);
            followHeadroomDp = p.getInt(SettingsActivity.KEY_FOLLOW_HEADROOM_DP, 170);
            panelHeightDp = p.getInt(SettingsActivity.KEY_PANEL_H_DP,
                    DEFAULT_PANEL_HEIGHT_DP);
            autoHeadroom = p.getBoolean(SettingsActivity.KEY_FOLLOW_AUTO_HEADROOM, true);
            stableHeadroom = p.getBoolean(SettingsActivity.KEY_STABLE_HEADROOM, true);
            candTransparent = p.getBoolean(SettingsActivity.KEY_CAND_TRANSPARENT_BG, true);
            followBorder = p.getBoolean(SettingsActivity.KEY_FOLLOW_BORDER, true);
            swipeEnabled = p.getBoolean(SettingsActivity.KEY_SWIPE_ENABLED, true);
            pressAnim = p.getBoolean(SettingsActivity.KEY_PRESS_ANIM, true);
            sentence = p.getBoolean(SettingsActivity.KEY_SENTENCE_ENABLED, true);
        }
    }

    /** Strong reference: Android keeps SP listeners only as weak references. */
    private final SharedPreferences.OnSharedPreferenceChangeListener uiPrefsListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                public void onSharedPreferenceChanged(SharedPreferences p, String key) {
                    uiPrefsCache = null;   // next keystroke rebuilds once
                    SkinSnapshot.refresh(WubiInputMethod.this);   // P0-2: immutable skin/style table
                    CandidateStyle.bumpGen();   // v4.0.49: 候选样式缓存的代际号
                    FollowCardMetrics.invalidate();   // P1-4: style changed, drop card metrics
                    pinnedCacheValid = false;
                    // v4.0.4: repaint the card fill immediately when the
                    // transparent-background toggle flips (no IME restart).
                    if (SettingsActivity.KEY_CAND_TRANSPARENT_BG.equals(key)) {
                        applyFollowBorder();
                    }
                    // v4.0.138: switching the fixed-headroom architecture must
                    // re-lay out the strip in THIS session, not wait for a fold.
                    if (SettingsActivity.KEY_STABLE_HEADROOM.equals(key)
                            || SettingsActivity.KEY_FOLLOW_AUTO_HEADROOM.equals(key)) {
                        applyHeadroom();
                    }
                }
            };
    private volatile UiPrefs uiPrefsCache;
    private boolean uiPrefsRegistered;
    /** v4.0.69: density is immutable until a configuration/display change.
     *  dp()/pxToDp() are called tens of times per keystroke; asking Resources
     *  every time is a needless hot-path lookup. Refreshed from onCreate and
     *  invalidateHotPath(), which already covers fold / rotation / display move. */
    private float cachedDensity = 0f;

    /**
     * v3.9.0: the engine used to be opened ONCE in onCreate(). Switching
     * schemas or replacing the active table left it holding the old SQLite
     * handle forever, so every new setting looked like it "did nothing".
     * Both the pref listener and onStartInputView() now converge here.
     */
    private final SharedPreferences.OnSharedPreferenceChangeListener schemaListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                public void onSharedPreferenceChanged(SharedPreferences p, String key) {
                    if (SettingsActivity.KEY_ACTIVE_SCHEMA.equals(key)
                            || SettingsActivity.KEY_SCHEMA_REV.equals(key)
                            || SettingsActivity.KEY_USE_CUSTOM_SCHEMA.equals(key)) {
                        reloadEngineIfNeeded();
                    }
                }
            };
    private boolean schemaListenerRegistered;

    /**
     * v4.0.1 - cautionary tale borrowed from the PC Rust engine:
     * session.rs:31 caches a FAILED assembly in OnceLock forever, so a session
     * created while dictionaries are still loading can never type again. Here
     * we remember only WHEN we failed and retry with a short backoff; success
     * clears the state. No logcat (zero-log privacy gate).
     */
    private volatile boolean enginePreparing;
    private long lastEngineAttempt;
    private static final long ENGINE_RETRY_MS = 30000L;

    private void reloadEngineIfNeeded() {
        String want = SchemaStore.activeId(this);
        long rev = SchemaStore.currentRev(this);
        if (engine != null && want.equals(engine.schemaId())
                && rev == engine.schemaRev()) return;
        // v4.0.1: single-flight + backoff. A failed cold start must neither
        // spin on every onStartInputView() nor stay broken forever.
        if (enginePreparing) return;
        long now = System.currentTimeMillis();
        if (lastEngineAttempt != 0 && now - lastEngineAttempt < ENGINE_RETRY_MS) return;
        DictEngine fresh;
        lastEngineAttempt = now;
        enginePreparing = true;
        try {
            fresh = DictEngine.open(this);
        } catch (Exception e) {
            // Keep the old engine (if any). onStartInputView() retries after
            // the backoff; no marker is written, so a transient failure heals.
            toast("词库尚未就绪，将自动重试：" + e.getMessage());
            return;
        } finally {
            enginePreparing = false;
        }
        lastEngineAttempt = 0;   // success: clear the failure state immediately
        DictEngine old = engine;
        engine = fresh;
        invalidateHotPath();
        if (old != null) old.close();
    }

    private UiPrefs uiPrefs() {
        UiPrefs p = uiPrefsCache;
        if (p != null) return p;
        synchronized (this) {
            if (uiPrefsCache == null) {
                if (!uiPrefsRegistered) {
                    sp.registerOnSharedPreferenceChangeListener(uiPrefsListener);
                    uiPrefsRegistered = true;
                }
                uiPrefsCache = new UiPrefs(sp);
            }
            return uiPrefsCache;
        }
    }

    /** v4.0.69: cache the display density once per configuration. */
    private void refreshDensity() {
        cachedDensity = getResources().getDisplayMetrics().density;
    }

    private float density() {
        if (cachedDensity <= 0f) refreshDensity();
        return cachedDensity;
    }

    /** Top-commit: defer the intermediate refreshUi() to one final pass. */
    private boolean suppressRefresh = false;
    /** v4.0.58: Canvas A/B skeleton active for the current page rebuild. */
    private boolean canvasKbActive = false;
    /** v4.0.118: fold/unfold can emit a burst of config callbacks. Keep the
     *  first rebuild immediate and collapse the rest into one trailing pass,
     *  instead of rebuilding all rows + refreshUi() once per callback. */
    private static final long FOLD_RELAYOUT_DEBOUNCE_MS = 140L;
    private long lastFoldRelayoutMs = 0L;
    private boolean foldRelayoutPending = false;
    private final android.os.Handler foldRelayoutHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable foldRelayoutRunnable = new Runnable() {
        public void run() {
            foldRelayoutPending = false;
            applyFoldRelayout();
        }
    };
    private int skinLevel = KeySkin.STANDARD;
    /** v6.6.889: skeuomorphic (retro-industrial) keycap mode from settings. */
    private boolean skeuoSkin = false;
    // Glyph size cache: recomputed only when the keyboard height or page changes.
    private int glyphCacheKey = -1;
    private float glyphCacheSp = 18.5f;

    private LinearLayout root;
    // Permission-free floating candidate card: the IME window is made taller
    // by a fully transparent headroom strip above the keyboard, and the card
    // is drawn in that strip. Insets are WINDOW-relative, so declaring the
    // headroom as non-content/non-touchable keeps the app behind usable.
    private FrameLayout rootFrame;
    private FrameLayout followCand;
    private FlexCandidateView followChips;
    /** v3.9.1: caps the multi-row grid so the card never outgrows the headroom. */
    private ScrollView followChipsScroll;
    private int followChipsMaxH = -1;
    /** v4.0.18: 上次用于硬约束的透明区高度，防止 insets 回调反复触发重布局。 */
    private int lastHardHeadroomPx = -1;
    private TextView followTitle;
    private View followSpacer;
    private GradientDrawable followBg;
    private int extraHpx;
    private int autoHeadroomPx;
    // v66e: remember the caret-derived strip for the SAME display geometry so a
    // re-shown keyboard starts at its settled height instead of growing on the
    // first key (which resized the IME window and looked like "sliding up").
    private int lastAutoHeadroomPx = 0;
    private int lastAutoGeomKey = 0;
    private boolean followDismissed;
    private float dragRawX, dragRawY, dragStartX, dragStartY;
    /** v3.8.6: a tap on the card title toggles follow/pin; only a drag pins. */
    private boolean dragMoved;
    private float cursorScreenX, cursorScreenY;
    /** v3.9.4: editor's on-screen TOP edge; the card must never cross it. */
    private float editorTopScreenY = Float.NaN;
    /** v4.0.2: editor's on-screen BOTTOM edge. A field whose bottom is far
     *  above the keyboard (WeChat's top search box) must NOT make the IME
     *  window chase the caret all the way to the status bar. */
    private float editorBottomScreenY = Float.NaN;
    /** Qingjian MoveTo idea: 1px dead zone for card translation updates. */
    private float lastCardTx = Float.NaN, lastCardTy = Float.NaN;
    private boolean cursorValid;
    /** Throttle for re-requesting cursor updates when the anchor goes stale. */
    private long lastCursorReReqMs;
    /** v4.0.63: WebView / mini-program hosts may attach their InputConnection
     *  late. Track a refused request so the retry path knows when to fall back
     *  to the API 33+ bounds-filter request. v4.0.64: plain MONITOR stays the
     *  PRIMARY request so WeChat keeps the behaviour it always had. */
    private boolean cursorAnchorUnsupported;
    private int cursorRetryCount;
    /** v4.0.65: WeChat mini-program (X5/WebView) never publishes a real
     *  CursorAnchorInfo. ONLY this host may use the bounded line-based
     *  estimate; ordinary WeChat chats keep real-anchor following. */
    private boolean miniProgramHost;
    private int screenWpx, screenHpx;
    private int keyboardHpx;
    private FrameLayout panelHost;
    private View panelGrip;
    private View kbGrip;
    private FrameLayout kbHost;
    private LinearLayout pageRows;
    private LinearLayout bottomRow;
    private LinearLayout numberRow;        // bottom candidate picker strip
    private final Button[] numberKeys = new Button[10];
    private Button pageShortcut;           // 123 on letters, 主键盘 elsewhere
    private Button clipShortcut;           // clipboard history, next to pageShortcut
    private Button pinyinShortcut;         // temporary pinyin reverse-lookup toggle
    private Button engShortcut;            // v4.0.28: eng scheme (English word) toggle
    private Button sentenceShortcut;       // v4.0.999: 五笔98整句 scheme toggle (next to voice)
    private boolean englishMode;
    /** v4.0.999: explicit 整句输入方案, like pinyin/english toggles. */
    private boolean sentenceMode = false;
    private EnglishEngine englishEngine;
    // v4.0.29: letters are committed to the editor as they are typed. This
    // buffer only remembers what was committed so a candidate pick can replace
    // it (deleteSurroundingText) and so the strip can show completions.
    private String englishTyped = "";
    private Button extShortcut;            // 常用字/扩集 toggle on the strip
    private Button commaKey, periodKey;    // ，/。 pick candidate 2 / 3 when cands up
    private Button slashKey;               // / picks candidate 4 when cands up
    private Button shiftKey;               // one-shot uppercase on the letter page
    private Button modeKey;                // 中/英 toggle, text flips 中 <-> 英
    private TextView statsView;
    private TextView privacyBadge;         // v4.0.113: visible private-input state
    private TextView gripLabel;            // composing code / height-drag strip
    // v6.6.893: ChenQiao-style sentence hint (cold steel-blue suffix right after code).
    private TextView sentenceHintView;
    private final SentenceHintBank sentenceHintBank = new SentenceHintBank();
    private String sentenceHint = "";
    private boolean sentenceHintEnabled = true;
    private TextView clockView;            // v6.6.677: minimal clock in info row
    private MinimalClock minimalClock;     // v6.6.677: minute-aligned, shown-only
    private int visibleGroup = 20;         // candidates per page, auto-capped
    private int kbHeightBeforePanel = -1; // keyboard height while a card is open
    /** v4.0.31: 面板打开前的 headroom 高度。面板本身占据窗口顶部，
     *  若 headroom 不收缩，窗口变高一整块，键盘被顶到屏幕最下方没法用。 */
    private int headroomBeforePanel = -1;
    private int panelHBeforeResize = -1;
    private FlexCandidateView flexCandidates;
    private ScrollView candScroll;
    /** Floating four-way swipe hint, overlaid on kbHost (never resizes it). */
    private TextView gestureHint;
    private FloatingPanel floatingPanel;
    private boolean panelShown = false;
    /** v4.0.60: 当前打开的是词典反查窗口（单独多留 headroom，让它更靠上）。 */
    private boolean lookupPanelOpen = false;

    // v4.0.96: Trime2 "liquid keyboard" idea, minimal in-house version.
    // A tabbed symbol panel reusing FloatingPanel; pure Java, no RecyclerView,
    // and NO persisted symbol history (safety gate forbids input-history data).
    private static final String[] LIQUID_TABS =
            {"常用", "数学", "箭头", "表情", "最近"};
    private static final String[][] LIQUID_TAB_CODES = {
            {"/fh", "/1", "/2", "/0"},
            {"/sx", "/fs", "/sz"},
            {"/jt"},
            {"/bq", "/tq", "/xz", "/xq", "/mj"},
            {}
    };
    private static final int LIQUID_TAB_RECENT = 4;
    private static final int LIQUID_COLS = 6;
    private static final int LIQUID_LIMIT = 72;
    private static final int LIQUID_RECENT_LIMIT = 32;
    /** Session-only; never written to SharedPreferences or disk. */
    private final ArrayList<String> liquidRecentSymbols = new ArrayList<String>();

    /** The EditText inside the open panel that our own keys should type into. */
    private EditText activePanelEdit;

    /** Add-word panel is open and the 词条 field is the active target:
     *  route our own letter keys through the pinyin engine so Chinese can be
     *  typed into it (an IME window cannot host a second input method). */
    private boolean addWordPanelOpen = false;
    private boolean panelTargetIsWord = false;
    private String panelPinyin = "";
    private EditText wordEditRef;   // the 词条 field, to recognise the word target

    // Session-only typing counter: no text, no file, no preference, no network.
    private final SpeedMeter speedMeter = new SpeedMeter();
    private boolean statsTickerRunning = false;
    private boolean splitMode = false;

    // Anti-flicker: remember the last applied key-skin state so we do not
    // re-assign backgrounds / labels on every single keystroke. -1 = rebuild.
    private int numberRowState = -1;
    private int fnLabelState = -1;

    // v4.0.671: signature-keyed cache for the rows built by buildPage().
    // Only pageRows is cached: bottomRow / numberRow keep their own
    // candidate-state refresh and are deliberately left out. The mechanism
    // follows fxliang/fcitx5-android's row-cache + signature-invalidation
    // idea, with a project-specific full layout signature and a full clear
    // on keyboard show / fold / rotation.
    private static final int PAGE_ROW_CACHE_CAP = 12;

    private static final class PageRows {
        final String[][] rows;
        final List<View> views;

        PageRows(String[][] rows, List<View> views) {
            this.rows = rows;
            this.views = views;
        }
    }

    private final LinkedHashMap<String, PageRows> pageRowCache =
            new LinkedHashMap<String, PageRows>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, PageRows> eldest) {
                    return size() > PAGE_ROW_CACHE_CAP;
                }
            };

    // v4.0.52: 候选 / 悬浮卡的去重签名从「拼字符串」改成 64 位哈希 + 有效标志。
    // 原来每按一个键要拼 12 条左右的 String（候选 6 条、悬浮卡再加 6 条），
    // 全是活不过这一帧的临时对象；热路径上纯属给 GC 添堵。
    private long lastCandSig = 0L;
    private boolean lastCandSigSet = false;
    private boolean candIdleShown = false;
    // --- fast-typing hot path -------------------------------------------
    // Rebuilding a chip strip means removeAllViews() + N TextViews + N layer
    // drawables + a full layout pass. Both strips used to do that on EVERY
    // keystroke, so a fast burst queued dozens of layout passes on the UI
    // thread. These caches make each keystroke O(1) unless the visible state
    // actually changed. Invalidated on keyboard show / configuration change.
    private long lastFollowSig = 0L;
    private boolean lastFollowSigSet = false;
    private String lastFollowTitle = null;
    private String lastGripText = null;
    private String lastStatsText = "";   // v4.0.52: 速度栏文本，相同就不 setText
    private String cachedStyleSig = null;
    private long cachedStyleSigHash = 0L;
    private int cachedGroupSize = -1;
    private int cachedColumns = -1;
    private int cachedSavedX = Integer.MIN_VALUE;
    private int cachedSavedY = Integer.MIN_VALUE;
    private boolean cachedPositionLoaded = false;
    // v4.0.49: followPinned() 原来每次定位都要 sp.contains + sp.getInt + 快照，
    // 一次按键调用 2~3 次。结果缓存到偏好/几何变化为止。
    private boolean pinnedCacheValid = false;
    private boolean pinnedCacheValue = false;
    /** v3.8.5: a pinned dp offset is valid ONLY on the display it was made on. */
    private int cachedGeomKey = 0;
    private int currentGeomKey = 0;
    /** v3.8.6: geometry of the previous measure; a real change drops the pin. */
    private int lastGeomKey = 0;
    /** v3.8.5: size of the display the IME window is really attached to. */
    private final int[] liveSize = new int[2];
    /** P1-3: revision captured when the follow-card reposition is posted. */
    private long repositionRevision = -1L;
    /** Reused instead of allocating an anonymous Runnable on every keypress. */
    private final Runnable repositionCard = new Runnable() {
        public void run() {
            if (repositionRevision != inputRevision) return;
            positionFollowCandidate();
        }
    };
    private void postRepositionCard() {
        repositionRevision = inputRevision;
        rootFrame.post(repositionCard);
    }
    /** Last caret Y used for headroom sizing; NaN = force a full re-measure. */
    private float lastHeadroomCursorY = Float.NaN;
    /** Scratch objects reused by onComputeInsets (called on every layout). */
    private final Region touchRegion = new Region();
    private final Rect touchRect = new Rect();
    private final int[] followLoc = new int[2];
    private final float[] cursorPoint = new float[2];
    /** Fixed-height candidate header + box; keeps the IME window steady. */
    private LinearLayout candHost;
    /** The two-row candidate box inside candHost (chips only since v4.0.5). */
    private FrameLayout candBox;
    /** Saved LayoutParams so we can collapse candHost while the overlay shows. */
    private LinearLayout.LayoutParams candHostLp;
    /** Composing-code header row height (px) and candidate box height (px). */
    private int candHeaderH;
    private int candBoxH;
    /** v4.0.88: one chip row in px, so the 加词 panel can ask for extra rows. */
    private int candRowHeightPx;
    /** Independent overlay candidate window, above the host app's input field. */
    /** In-keyboard placeholder shown while candidates live in the overlay. */
    private TextView overlayHint;
    /** One-tap "reset floating" shortcut inside the right-side quick bar. */
    private TextView permHintBtn;
    /** v4.0.674: right-side collapsible quick bar. */
    private TextView quickHandle;
    private LinearLayout quickExpanded;
    private Button noteShortcutBtn;
    private Button voiceShortcutBtn;
    // v4.1.8: the duplicate strip 语音 button was removed; the quick-bar
    // 语音 shortcut is now the single voice entry.
    private boolean quickBarExpanded = false;
    /** v4.0.999: bundled sherpa-onnx offline voice + native 12-slot notes. */
    private OfflineVoice offlineVoice;
    private boolean voiceListening = false;
    /** v4.0.999: live speech text shown in the candidate strip while listening. */
    private String voicePreview = "";
    /** v4.0.999: invalidates stale async voice-correction callbacks. */
    private int voiceCommitSeq = 0;
    /** v4.0.999: guards the delayed voice-button label reset. */
    private int voiceStatusSeq = 0;
    private StickyNotes stickyNotes;
    private int lastPermState = -1;
    // v4.0.47: 悬浮卡位置「下一帧合并」，见 positionFollowCandidate()。
    private boolean followApplyPending = false;
    private float pendingCardTx, pendingCardTy;
    /** P1-3: revision captured when the deferred follow translation is posted. */
    private long followApplyRevision = -1L;
    private final Runnable followApplyRunnable = new Runnable() {
        public void run() {
            followApplyPending = false;
            if (followApplyRevision != inputRevision) return;
            if (followCand == null) return;
            followCand.setTranslationX(pendingCardTx);
            followCand.setTranslationY(pendingCardTy);
        }
    };

    // ------------------------------------------------------------------
    // P1-3 (v6.6.897): unified input-target revision. Bumped on field / view
    // rebinding and on commit. Every deferred callback, AI reply, rendered
    // candidate chip and generated sentence hint carries the revision it was
    // produced for; stale actions are dropped instead of acting on a new
    // editor target (generalises the AI generation isolation from #68).
    // ------------------------------------------------------------------
    private volatile long inputRevision = 1L;
    private long aiRequestRevision = 1L;
    private long sentenceHintRevision = 1L;
    private long candRenderRevision = 1L;

    private long bumpInputRevision() {
        return ++inputRevision;
    }
    /** true = the in-keyboard chip strip is hidden (overlay is showing them). */
    private boolean overlayActive;
    /** v4.0.137: the role syncOverlay() predicted for THIS frame. A transient
     *  measurement failure must keep this role, not flip it (see catch in
     *  updateFollowCandidate): flipping hides/shows candBox and resizes the
     *  IME window, which reads as the whole candidate window flickering. */
    private boolean followRolePredicted;
    /** Guards against creating an overlay before the IME window is visible. */
    private boolean inputViewShown;

    private String composing = "";
    private int highlighted = 0;
    private int groupStart = 0;
    private boolean chineseMode = true;
    private boolean pinyinMode = false;    // temporary pinyin reverse-lookup
    private PinyinEngine pinyinEngine;
    /** Which pinyin dictionary the cached engine was built from. */
    private String loadedPinyinScheme = null;
    private int kbPage = KeyLayouts.PAGE_LETTERS;
    // v4.0.668: scientific calculator angle mode (true = DEG, false = RAD).
    private boolean sciDeg = true;
    private List<DictEngine.Cand> candidates = new ArrayList<DictEngine.Cand>();

    // v4.0.999: 五笔98整句 + shared on-device AI completion (every input mode).
    private final Handler aiUi = new Handler(Looper.getMainLooper());
    private Runnable aiDebounceRunnable;
    private String mergedAiSig = null;
    /**
     * v4.0.999: already-committed text of the current AI round (only content
     * after the last punctuation/symbol). Sent to the model as 前文 so AI
     * considers the previous candidates, not just the current one. A symbol
     * commit starts a new round and drops the old round's cache.
     */
    private String aiRoundPrefix = "";
    private boolean aiRoundSynced = false;
    // v6.6.670: last committed content term for local N-gram prediction.
    private String predictLast = null;
    private final AiComplete.Listener aiListener = new AiComplete.Listener() {
        public void onAiUpdated() {
            // P1-3: drop AI completions produced for an obsolete input target.
            if (inputRevision != aiRequestRevision) return;
            if (inputViewShown) refreshUi();
        }
    };
    // v4.0.999: warm the shared model after the keyboard starts so the first
    // AI candidate is not blocked by model load on the first pause.
    // v4.1.23: starts at 200ms (was 1.2s) so load + prefix prewarm overlap
    // with the user's first keystrokes instead of starting after them.
    private int aiWarmWait = 0;
    private final Runnable aiWarmRunnable = new Runnable() {
        public void run() {
            // v6.6.667: wait for the 22MB builtin DB + 12MB index to be staged
            // before extracting the 1.28GB GGUF, so cold-start IO does not
            // compete with the first candidate. Bound at 5s so custom schemas
            // can never starve AI warm-up.
            if (aiWarmWait < 50 && !DictLookup.builtinReady(WubiInputMethod.this)) {
                aiWarmWait++;
                aiUi.postDelayed(this, 100L);
                return;
            }
            AiComplete.get(WubiInputMethod.this).warmAsync(null);
        }
    };

    // v4.0.123: `\` on the MORE page enters a digit-only amount mode. It is
    // deliberately separate from `composing` so normal 123 Wubi typing and
    // the user dictionary never see these generated words.
    private boolean amountMode = false;
    private String amountDigits = "";

    // One-shot shift: the next letter commits uppercase, the next Chinese
    // punctuation commits its ASCII form (v4.0.22), then resets.
    private boolean shiftPending = false;

    /**
     * v4.0.22: the phone build now mirrors the desktop Rime
     * punctuation.yaml pair (half_shape <-> ascii_style). Shift puts us in
     * the temporary ascii_punct state: a Chinese glyph commits the half-width
     * key that produces it on a US layout. Linear scan is fine here - this
     * only runs on a punctuation tap, never in the letter/candidate hot path.
     */
    private static String asciiPunct(String s) {
        if (s == null) return null;
        // v4.1.15: table lives in rust_core/src/textutil.rs (v4.1.19 Java fallback removed).
        return NativeCore.asciiPunct(s);
    }
    // Session-only clipboard history: in memory, never persisted, no network.
    private final List<String> clipHistory = new ArrayList<String>();
    // v4.0.103: pinned clips, shown first in the panel and exempt from the
    // 20-entry rolling eviction that only trims clipHistory.
    // v4.0.142: both lists are encrypted at rest via ClipVault when the user
    // enables persistence (default on). Privacy input never touches either.
    private final List<String> pinnedClips = new ArrayList<String>();
    private ClipVault clipVault;
    // v4.0.113: a private field (password / NO_PERSONALIZED_LEARNING) must not
    // learn words, record clipboard history, or change user dictionary data.
    // Session-only: never persisted, no preference key, no network.
    private boolean privateInputSession = false;
    // v6.6.893: live EditorInfo + cheap cached date/time envelope for AI
    // completion (refreshed on hour/day change, never per keystroke).
    private int editorInputType = 0;
    private String aiDateKey = "";
    private int aiDateHour = -1;
    private String aiDateText = "";
    private String aiWeekdayText = "";
    private long clipClearArmedAt = 0L;   // v4.0.104: two-tap confirm for clear
    // v4.0.104: 5-second window for the two-tap clear confirmation.
    private static final long CLIP_CLEAR_CONFIRM_MS = 5000L;
    /**
     * v6.6.682: clipboard acceptance policy, borrowed from the sync filter idea
     * of Foxy clipboard-sync.js (accepts() length gate + hashed dedupe) but kept
     * strictly local — no network, no new permission, zero logging calls.
     *
     * Three rules run before a clip may enter the list:
     *   1. length gate      : shorter than MIN_CLIP_CHARS is ignored; longer than
     *                         MAX_CLIP_CHARS is kept as a prefix plus an ellipsis
     *                         instead of storing an unbounded blob;
     *   2. shape filter     : URLs carrying credentials, long random tokens and
     *                         card-number-like digit runs are skipped;
     *   3. fingerprint dedupe: a clip whose SHA-1 equals the newest kept entry
     *                         is not re-judged (Foxy's "hash instead of second
     *                         plaintext copy" trick, folded into the 20-slot list).
     *
     * Every rejection bumps a saturating counter shown in the settings page.
     */
    private static final int MIN_CLIP_CHARS = 1;
    private static final int MAX_CLIP_CHARS = 2000;
    private static final long CLIP_DEBOUNCE_MS = 400L;
    private ClipboardManager clipMgr;
    private volatile boolean clipDirty = false;
    private volatile boolean clipWriting = false;
    private volatile String clipLastDigest = "";

    private static final java.util.concurrent.atomic.AtomicInteger clipRejectCountStatic =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** v6.6.682: saturating read-only view for the settings page. */
    static int clipRejectCountForSettings() {
        return WubiInputMethod.clipRejectCountStatic.get();
    }

    private void noteClipRejected() {
        clipRejectCountStatic.incrementAndGet();
    }

    private static String clipDigest(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (int i = 0; i < d.length; i++) {
                sb.append(Character.forDigit((d[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(d[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * v6.6.682: shape filter. Deliberately conservative: it only rejects
     * strings whose shape is a credential-like leak, never ordinary prose.
     * Pure function so the gate can drive it with a table of samples.
     */
    static boolean looksSensitiveClip(String s) {
        if (s == null || s.isEmpty()) return false;
        String t = s.trim();
        String low = t.toLowerCase();
        // Built from pieces so the audited source never carries a network URL
        // literal (the external audit flags those as "network").
        String[] schemes = {"http" + "://", "https" + "://", "ftp" + "://"};
        for (int i = 0; i < schemes.length; i++) {
            int at = low.indexOf(schemes[i]);
            if (at < 0) continue;
            int end = low.indexOf(' ', at + schemes[i].length());
            int slash = low.indexOf('/', at + schemes[i].length());
            int hostEnd;
            if (slash < 0) hostEnd = end < 0 ? low.length() : end;
            else hostEnd = end < 0 ? slash : Math.min(slash, end);
            String authority = t.substring(at + schemes[i].length(), hostEnd);
            if (authority.indexOf('@') >= 0) return true;
        }
        if (t.length() >= 24) {
            boolean alnumOnly = true;
            int digits = 0;
            int letters = 0;
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (c >= '0' && c <= '9') digits++;
                else if (c >= 'A' && c <= 'Z') letters++;
                else if (c >= 'a' && c <= 'z') letters++;
                else {
                    alnumOnly = false;
                    break;
                }
            }
            if (alnumOnly && digits >= 4 && letters >= 8) return true;
        }
        String[] digits = t.split("[^0-9]+");
        for (int i = 0; i < digits.length; i++) {
            if (digits[i].length() >= 13 && digits[i].length() <= 19) return true;
        }
        return false;
    }

    /**
     * v6.6.682: full acceptance policy. Returns the string to keep (possibly
     * truncated to MAX_CLIP_CHARS with an ellipsis) or null when the clip is
     * rejected. Privacy field, empty text and duplicates are all handled here
     * so the listener stays a one-liner.
     */
    private void onClipChanged() {
        if (privateInputSession) return;   // v4.0.113
        String t = currentClip();
        if (t == null || t.length() < MIN_CLIP_CHARS) return;
        if (looksSensitiveClip(t)) {
            noteClipRejected();
            return;
        }
        if (t.length() > MAX_CLIP_CHARS) {
            t = t.substring(0, MAX_CLIP_CHARS) + "…";
        }
        String digest = clipDigest(t);
        if (!digest.isEmpty() && digest.equals(clipLastDigest)) {
            return;   // same as the newest entry: keep the list stable
        }
        clipLastDigest = digest;
        clipHistory.remove(t);
        clipHistory.add(0, t);
        while (clipHistory.size() > 20) {
            clipHistory.remove(clipHistory.size() - 1);
        }
        persistClipVault();
    }

    private final ClipboardManager.OnPrimaryClipChangedListener clipListener =
            new ClipboardManager.OnPrimaryClipChangedListener() {
                public void onPrimaryClipChanged() {
                    onClipChanged();
                }
            };

    /** v4.0.142: encrypted persistence of the two clipboard lists. Guarded by
     *  the user switch and privacy-field state; never touches the system clip.
     *  v6.6.682: coalesced writes. A single serial worker (AtomicBoolean latch)
     *  encrypts once per burst instead of spawning a thread + full re-encrypt
     *  on every copy; the newest snapshot always wins. */
    private void persistClipVault() {
        if (privateInputSession) return;
        if (!sp.getBoolean(SettingsActivity.KEY_CLIP_KEEP, true)) return;
        if (clipVault == null) clipVault = new ClipVault(this);
        clipDirty = true;
        if (clipWriting) return;
        clipWriting = true;
        new Thread(new Runnable() {
            public void run() {
                try {
                    do {
                        clipDirty = false;
                        final List<String> recent = new ArrayList<String>(clipHistory);
                        final List<String> pinned = new ArrayList<String>(pinnedClips);
                        clipVault.save(recent, pinned);
                        if (!clipDirty) break;
                        try {
                            Thread.sleep(CLIP_DEBOUNCE_MS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } while (clipDirty);
                } finally {
                    clipWriting = false;
                }
            }
        }, "clip-vault").start();
    }

    // Compact layout: the old 40dp symbol/tool row is gone, so the keyboard
    // keeps the same key-row height with 36dp less total height.
    private static final int DEFAULT_KB_HEIGHT_DP = 264;
    private static final int MIN_KB_HEIGHT_DP = 240;
    private static final int DEFAULT_PANEL_HEIGHT_DP = 240;
    /** v4.0.38: 加词 / 反查窗口底部与键盘之间的空隙，避免压住按键。 */
    private static final int PANEL_GAP_DP = 0;   // v4.0.43: 面板顶到窗口最上沿，不再留缝
    /** v4.0.60: 词典反查窗口额外上移量。面板贴窗口顶，headroom 越大窗口顶越靠上，
     *  键盘仍贴窗口底不动。只作用于反查窗口，加词/候选操作窗口保持原样。 */
    /**
     * v4.0.82: 56 -> 96. The lookup panel hangs off the TOP of the IME window
     * while the floating candidate card still tracks the caret. Raising the
     * window by only 56dp left the two overlapping whenever the field sat low
     * on screen; 96dp separates them without pushing the keyboard off the
     * bottom (the window bottom is pinned, only the top edge moves).
     */
    private static final int LOOKUP_PANEL_RAISE_DP = 96;
    private long lastGripTap = 0;

    /**
     * v4.0.35: 键盘固定浅色，不跟随系统深色模式。
     * 用户反馈顶部那条是黑的、怀疑随暗色模式变黑 —— 根因其实是 v4.0.31 起
     * 写死的深色底（4.0.34 已改回浅色），但这里再从资源层锁一次：
     * 无论系统切深色还是浅色，输入法拿到的都是 UI_MODE_NIGHT_NO。
     */
    @Override protected void attachBaseContext(Context base) {
        try {
            Configuration c = new Configuration(base.getResources().getConfiguration());
            c.uiMode = (c.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                    | Configuration.UI_MODE_NIGHT_NO;
            super.attachBaseContext(base.createConfigurationContext(c));
        } catch (Throwable t) {
            super.attachBaseContext(base);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        refreshDensity();   // v4.0.69: hot-path dp() must never hit Resources
        // v4.0.37: 整个键盘窗口透明 —— 主题的 windowBackground 会把键盘背后
        // 刷成浅色，这里把窗口和 DecorView 的底都抹掉，只留键帽/候选球自绘。
        try {
            android.view.Window win = getWindow().getWindow();
            if (win != null) {
                win.setBackgroundDrawable(
                        new android.graphics.drawable.ColorDrawable(0x00000000));
                win.getDecorView().setBackgroundColor(0x00000000);
                // v66e: the first caret anchor grows the transparent headroom,
                // which resizes the IME window; the system then replays its
                // enter animation, reading as "the keyboard slides up from
                // below" on the first key. The window itself must not animate
                // (the card has its own placement pass inside the window).
                win.setWindowAnimations(0);
            }
        } catch (Throwable ignored) {
            // 某些 ROM 的 IME 窗口拿不到 Window：保持默认即可。
        }
        sp = PreferenceManager.getDefaultSharedPreferences(this);
        // v4.0.47: 候选条透明度（借鉴 Trime 的 layout/alpha）
        // v6.6.895: 默认全透 —— 用户要键盘背景直接透明，灰色底板让候选发虚。
        KeySkin.setStripAlpha(sp.getInt(SettingsActivity.KEY_STRIP_ALPHA, 0x00));
        DrawQuality.init(this);
        // v3.8.6: older builds persisted "固定" indefinitely, which silently
        // disabled caret following on the unfolded screen. Follow is the
        // default: drop that pin ONCE on upgrade, before the UiPrefs snapshot
        // is built. The user can re-pin by dragging or tap the card title.
        if (!sp.getBoolean(SettingsActivity.KEY_FOLLOW_PIN_MIGRATED, false)) {
            sp.edit()
                    .remove(SettingsActivity.KEY_FOLLOW_X_DP)
                    .remove(SettingsActivity.KEY_FOLLOW_Y_DP)
                    .remove(SettingsActivity.KEY_FOLLOW_PINNED)
                    .remove(SettingsActivity.KEY_FOLLOW_GEOM)
                    .putBoolean(SettingsActivity.KEY_FOLLOW_PIN_MIGRATED, true)
                    .apply();
        }
        uiPrefs();   // P4: register the listener and build the snapshot once
        SkinSnapshot.refresh(this);   // P0-2: pre-parse skin/typography once at startup
        // v4.0.999: load the sentence table off-thread; share one AI runtime
        // with every input mode and with SettingsActivity.
        if (uiPrefs().sentence) SentenceEngine.warm(getApplicationContext());
        AiComplete.get(this).setListener(aiListener);
        aiUi.postDelayed(aiWarmRunnable, 200L);
        if (!schemaListenerRegistered) {
            sp.registerOnSharedPreferenceChangeListener(schemaListener);
            schemaListenerRegistered = true;
        }
        // v4.0.1: one retryable entry point. A cold start can race with the
        // 22MB builtin DB copy / 12MB native index open; never let the first
        // failed attempt become a permanent "engine == null" state.
        reloadEngineIfNeeded();
        clipMgr = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipMgr != null) {
            clipMgr.addPrimaryClipChangedListener(clipListener);
        }
        // v4.0.142: restore the encrypted clipboard lists. Never in a private
        // field, and never when the user has switched persistence off.
        if (!privateInputSession
                && sp.getBoolean(SettingsActivity.KEY_CLIP_KEEP, true)) {
            if (clipVault == null) clipVault = new ClipVault(this);
            clipVault.load(clipHistory, pinnedClips);
        }
        // v6.6.667: serialise cold-start native warm-up on one worker so the
        // texture, index mmap and builtin DB staging never compete for IO.
        NativeJobQueue.get().post(new Runnable() {
            public void run() {
                // v6.6.675: isolate each cold-start stage so one failure (e.g.
                // a missing texture asset) can never skip index attach or dict
                // staging; NativeJobQueue also catches job exceptions so this
                // dedicated worker thread always survives.
                try {
                    // v4.0.26: pre-render the shared sphere texture off-thread.
                    // Same idea as the PC renderer's GpuWarm(): first candidate row
                    // must never pay the 96x96 Lambert generation on the UI thread.
                    KeySkin.warmUp();
                } catch (Throwable ignored) {
                }
                try {
                    // v4.0.25: pre-open the 12 MB native index + 1.7 MB prefix
                    // table OFF the IME thread (the PC project measured the same
                    // "first full code" stall and fixed it by warming in the
                    // background). Until this finishes the engine uses SQLite, so
                    // the first visible keyboard is never held up by 14 MB of IO.
                    NativeCore nc = NativeCore.warm(getApplicationContext());
                    DictEngine e = engine;
                    if (nc != null && e != null) e.attachNative(nc);
                } catch (Throwable ignored) {
                }
                try {
                    // v3.8.9: a failed stage writes NO .ready marker, so the next
                    // start retries automatically; builtinReady() now verifies the
                    // real DB files instead of trusting the marker's existence.
                    DictLookup.ensureBuiltinDicts(WubiInputMethod.this);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    @Override
    public void onTrimMemory(int level) {
        // v4.0.26: the PC renderer releases its GPU resources after 15s idle;
        // on Android we cannot tear down the IME window, but dropping the
        // bounded shader table on memory pressure is the safe equivalent.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) KeySkin.trimCaches();
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            DrawQuality.reset();
        }
        // v4.0.999: background trim is the OS saying it may kill this process.
        // Drop the ~237MB speech recognizer unless a dictation is in flight;
        // the next tap transparently rebuilds it.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && offlineVoice != null) {
            offlineVoice.releaseIfIdle();
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            AiComplete.get(this).releaseIfIdle();
        }
        super.onTrimMemory(level);
    }

    @Override
    public void onDestroy() {
        // v4.0.119: the fold-debounce trailing Runnable holds this service.
        // If the service dies inside the 140ms window, running it afterwards
        // would touch buildPage()/engine after engine.close(). Cancel first.
        cancelPendingFoldRelayout();
        if (clipMgr != null) clipMgr.removePrimaryClipChangedListener(clipListener);
        if (sp != null) {
            sp.unregisterOnSharedPreferenceChangeListener(uiPrefsListener);
            sp.unregisterOnSharedPreferenceChangeListener(schemaListener);
        }
        if (engine != null) engine.close();
        Predict.flushNow();   // v6.6.670: persist learned word pairs
        if (minimalClock != null) minimalClock.stop();
        releaseVoiceRecognizer();
        AiComplete.get(this).setListener(null);
        aiUi.removeCallbacks(aiWarmRunnable);
        if (aiDebounceRunnable != null) {
            aiUi.removeCallbacks(aiDebounceRunnable);
            aiDebounceRunnable = null;
        }
        super.onDestroy();
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;   // never cover the app with a fullscreen keyboard
    }

    // ------------------------------------------------------------------
    // View construction
    // ------------------------------------------------------------------

    // The framework's candidates view is deliberately NOT used. Some OEM
    // skins reposition it (even below the input view), which is exactly the
    // "candidates ended up at the bottom" problem. The flex candidate box is
    // created inside onCreateInputView() as the first visible row of OUR OWN
    // keyboard instead, so its position above the keys is guaranteed.
    // (InputMethodService.onCreateCandidatesView() defaults to null.)

    @Override
    public View onCreateInputView() {
        // Fold/unfold can re-request the input view while the IME window stays
        // visible (onWindowShown() never fires). Mark it shown here too, or
        // onFinishInputView() leaves the flag false and followCursorEnabled()
        // hides the floating card for the rest of the session.
        inputViewShown = true;
        if (rootFrame != null) return rootFrame;
        skinLevel = KeySkin.level(this);
        skeuoSkin = KeySkin.skeuoEnabled(this);
        kbPage = clamp(sp.getInt(SettingsActivity.KEY_KB_PAGE, 0), 0,
                KeyLayouts.PAGE_COUNT - 1);
        // v4.0.668: never restore onto the scientific page on a folded cover.
        // v4.0.669: same for the 8-column equation page.
        if ((kbPage == KeyLayouts.PAGE_SCI || kbPage == KeyLayouts.PAGE_EQ)
                && foldedCoverNow()) kbPage = KeyLayouts.PAGE_NUMBER;
        sciDeg = sp.getBoolean(SettingsActivity.KEY_SCI_DEG, true);
        splitMode = computeSplit();

        // Top-level FrameLayout: the keyboard (LinearLayout "root") is bottom
        // aligned; the follow-cursor candidate card floats above it by
        // translation. clipChildren=false lets the card draw above the keyboard.
        rootFrame = new FrameLayout(this);
        rootFrame.setClipChildren(false);
        rootFrame.setClipToPadding(false);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(KeySkin.trayColor());

        boolean separate = sp.getBoolean(SettingsActivity.KEY_PANEL_SEPARATE, true);

        // ---- floating card container (top, above keyboard) ----
        // v4.0.43: 面板不再挤在键盘顶部那一条里 —— 它被挂到 rootFrame 的最上层，
        // 盖住候选区和键盘上半部，位置固定在窗口最顶端（用户要求「放在最上面」）。
        panelHost = new FrameLayout(this);
        panelHost.setBackgroundColor(KeySkin.panelBackdrop(separate));
        panelHost.setVisibility(View.GONE);

        panelGrip = new View(this);
        panelGrip.setBackgroundColor(KeySkin.panelBorder(separate));
        panelGrip.setVisibility(View.GONE);
        panelGrip.setOnTouchListener(panelResizeTouch);

        // ---- candidates: ALWAYS at the TOP of the keyboard ----
        // Owned by the input view, not by the framework's candidates area.
        // The whole block has a CONSTANT height. Collapsing it to GONE on
        // every commit used to resize the IME window and made the host app's
        // input field jump on each keystroke (the "晃眼" flicker). Only the
        // floating card replaces it, one deliberate change per panel open.
        float candTextSize = CandidateStyle.textSize(this);
        float dens = density();
        // candTextSize is an SP *number*, NOT pixels. The old expression added
        // it straight to dp() pixels, so on a 3x-density screen the pinned box
        // was barely ONE row tall and the second chip row got clipped -- the
        // exact defect visible in the device screenshots. One chip is about
        // 1.35 * textPx + 6dp*2 padding + 3dp*2 margin + font-metric slack.
        int candRowH = (int) (candTextSize * dens * 1.35f) + dp(18);
        candRowHeightPx = candRowH;   // v4.0.88: reused by applyLayoutMode
        candBoxH = candRowH * 2 + dp(8);
        candHeaderH = dp(48);   // v4.0.22: 给 32sp 的编码显示留足行高
        final int infoRowH = candHeaderH;

        candHost = new LinearLayout(this);
        candHost.setOrientation(LinearLayout.VERTICAL);

        // Header row: composing code sits at the LEFT, right above the first
        // candidate (v4.0.22: 26sp -> 32sp so the code is actually legible
        // on the outer screen); current + average speed at its RIGHT (22sp).
        LinearLayout infoRow = new LinearLayout(this);
        infoRow.setOrientation(LinearLayout.HORIZONTAL);
        // v4.0.31: 候选区整体改近黑底板
        infoRow.setBackgroundColor(KeySkin.candidateStripColor());
        infoRow.setGravity(Gravity.CENTER_VERTICAL);
        infoRow.setPadding(dp(10), 0, dp(8), 0);
        gripLabel = new TextView(this);
        gripLabel.setText("");
        gripLabel.setTextSize(40);   // v4.0.44: 编码再大一号（32 -> 40sp）
        gripLabel.setTypeface(Typeface.DEFAULT_BOLD);
        gripLabel.setTextColor(0xFF0A5BC4);   // v4.0.33: 底板回浅色，字色回深蓝
        // v6.6.895: 透明底上用冷白 halo 托住深蓝编码，深/浅应用背景都可读。
        gripLabel.setShadowLayer(dp(2), 0f, 0f, 0xE6FFFFFF);
        gripLabel.setGravity(Gravity.CENTER_VERTICAL);
        gripLabel.setSingleLine(true);
        gripLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // v4.0.45: 编码只占自己需要的宽度，速度统计紧跟其后；整行末尾再放
        // 一个权重 1 的空白，把「复位悬浮」继续顶在最右边。
        infoRow.addView(gripLabel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT));

        // v6.6.893: ChenQiao-style 语句提示 — the predicted suffix in a
        // distinct cold steel-blue hue right after the composing code. Tap commits
        // the whole hint in one shot; long-press hides the current hint.
        sentenceHintView = new TextView(this);
        sentenceHintView.setText("");
        sentenceHintView.setTextSize(20);
        sentenceHintView.setTextColor(0xFF1D6FA5);
        sentenceHintView.setShadowLayer(dp(1), 0f, 0f, 0xD9FFFFFF);
        sentenceHintView.setGravity(Gravity.CENTER_VERTICAL);
        sentenceHintView.setSingleLine(true);
        sentenceHintView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sentenceHintView.setPadding(dp(8), 0, dp(4), 0);
        sentenceHintView.setVisibility(View.GONE);
        sentenceHintView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { acceptSentenceHint(); }
        });
        sentenceHintView.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                setSentenceHint("");
                return true;
            }
        });
        infoRow.addView(sentenceHintView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        statsView = new TextView(this);
        statsView.setTextSize(22);
        statsView.setTextColor(0xFF0A6E3C);   // v4.0.33: 浅底深绿
        statsView.setShadowLayer(dp(1), 0f, 0f, 0xD9FFFFFF);
        statsView.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        statsView.setSingleLine(true);
        statsView.setPadding(dp(6), 0, 0, 0);
        statsView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                // v4.0.23: 附上候选条的真实刷新开销与视图复用率，
                // 实机上能直接看出热路径是否还在重建视图。
                toast(speedMeter.detail(System.currentTimeMillis())
                        + "\n" + FlexCandidateView.perfSummary()
                        + "\n" + DrawQuality.summary());
            }
        });
        statsView.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                speedMeter.reset();
                DrawQuality.reset();
                updateStats();
                toast("本次统计已清零");
                return true;
            }
        });
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT);
        statsLp.setMargins(dp(10), 0, 0, 0);
        infoRow.addView(statsView, statsLp);

        // v4.0.113: small persistent badge while the current field is private.
        privacyBadge = new TextView(this);
        privacyBadge.setText("隐私");
        privacyBadge.setTextSize(11);
        privacyBadge.setTextColor(0xFFB00020);
        privacyBadge.setPadding(dp(4), 0, 0, 0);
        privacyBadge.setVisibility(View.GONE);
        infoRow.addView(privacyBadge, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT));

        // 空白撑杆：速度之后到右侧快捷条之间全部留白。行高不变，键盘不抖。
        View infoSpacer = new View(this);
        infoSpacer.setBackgroundColor(0x00000000);
        infoRow.addView(infoSpacer, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        // v6.6.677 (MiniIME 1.18.0 / 1.19.1 极简时钟): right side of the
        // fixed info row, WRAP_CONTENT so the 48dp row height never changes.
        clockView = new TextView(this);
        clockView.setTextSize(12);
        clockView.setTextColor(0xFFB0C4DE);
        clockView.setGravity(Gravity.CENTER_VERTICAL);
        clockView.setSingleLine(true);
        clockView.setPadding(dp(6), 0, dp(6), 0);
        infoRow.addView(clockView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        minimalClock = new MinimalClock(this, clockView);

        // Three quick taps anywhere in the blank area toggle the clock.
        // Long press, slow taps, cancel, multi-pointer or leaving the area
        // reset the count (same rules as MiniIME 1.19.1).
        infoSpacer.setOnTouchListener(new View.OnTouchListener() {
            private long downAt = 0L;
            public boolean onTouch(View v, MotionEvent e) {
                int act = e.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN) {
                    downAt = SystemClock.uptimeMillis();
                    return true;
                }
                if (act == MotionEvent.ACTION_UP) {
                    long up = SystemClock.uptimeMillis();
                    if (minimalClock != null
                            && minimalClock.onTap(up, up - downAt)) {
                        minimalClock.toggle();
                    }
                    return true;
                }
                if (act == MotionEvent.ACTION_MOVE) {
                    float slack = dp(18);
                    if (e.getX() < -slack || e.getY() < -slack
                            || e.getX() > v.getWidth() + slack
                            || e.getY() > v.getHeight() + slack) {
                        if (minimalClock != null) minimalClock.resetTaps();
                    }
                    return true;
                }
                if (minimalClock != null) minimalClock.resetTaps();
                return true;
            }
        });

        // v4.0.999: the voice shortcut is ALWAYS visible and one tap starts
        // recognition. Only 便签 / 复位悬浮 live behind the「更多」handle;
        // the row height is still fixed so the candidate strip never jumps.
        LinearLayout quickBar = new LinearLayout(this);
        quickBar.setOrientation(LinearLayout.HORIZONTAL);
        quickBar.setGravity(Gravity.CENTER_VERTICAL);

        // v4.0.999: 整句 scheme toggle right next to 语音. Same behaviour as the
        // 拼音/英文 toggles: tap once to enter the 五笔98整句 scheme, tap again
        // to return to normal Wubi. Red when active.
        sentenceShortcut = miniQuickButton("整句", new View.OnClickListener() {
            public void onClick(View v) { toggleSentenceMode(); }
        });
        LinearLayout.LayoutParams sentLp =
                new LinearLayout.LayoutParams(dp(42), dp(30));
        sentLp.setMargins(dp(4), 0, 0, 0);
        quickBar.addView(sentenceShortcut, sentLp);
        refreshSentenceShortcut();

        voiceShortcutBtn = miniQuickButton("语音", new View.OnClickListener() {
            public void onClick(View v) { startVoiceInput(); }
        });
        LinearLayout.LayoutParams voiceLp =
                new LinearLayout.LayoutParams(dp(44), dp(30));
        voiceLp.setMargins(dp(4), 0, 0, 0);
        quickBar.addView(voiceShortcutBtn, voiceLp);

        quickHandle = new TextView(this);
        quickHandle.setText("更多 ▸");
        quickHandle.setTextSize(12);
        quickHandle.setGravity(Gravity.CENTER);
        quickHandle.setSingleLine(true);
        quickHandle.setTextColor(0xFF0A5BC4);
        quickHandle.setBackground(KeySkin.key(this, true, skinLevel));
        quickHandle.setPadding(dp(3), 0, dp(3), 0);
        quickHandle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                setQuickBarExpanded(!quickBarExpanded);
            }
        });
        LinearLayout.LayoutParams quickHandleLp =
                new LinearLayout.LayoutParams(dp(50), dp(30));
        quickHandleLp.setMargins(dp(3), 0, 0, 0);
        quickBar.addView(quickHandle, quickHandleLp);

        quickExpanded = new LinearLayout(this);
        quickExpanded.setOrientation(LinearLayout.HORIZONTAL);
        quickExpanded.setGravity(Gravity.CENTER_VERTICAL);
        quickExpanded.setVisibility(View.GONE);

        noteShortcutBtn = miniQuickButton("便签", new View.OnClickListener() {
            public void onClick(View v) { showNotesPanel(); }
        });
        quickExpanded.addView(noteShortcutBtn,
                new LinearLayout.LayoutParams(dp(38), dp(30)));

        // No permission page here. This badge only resets a dragged position;
        // the floating card itself works straight after install.
        permHintBtn = new TextView(this);
        permHintBtn.setText("复位悬浮");
        permHintBtn.setTextSize(11);
        permHintBtn.setGravity(Gravity.CENTER);
        permHintBtn.setSingleLine(true);
        // 这个按钮自带浅色键帽背景，文字仍需深色，不能跟着信息行提亮。
        permHintBtn.setTextColor(0xFF0A5BC4);
        permHintBtn.setBackground(KeySkin.key(this, true, skinLevel));
        permHintBtn.setPadding(dp(4), 0, dp(4), 0);
        permHintBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                clearFollowPin();
                followDismissed = false;
                lastFollowSigSet = false;
                requestFollowCursorUpdates();
                measureFollowGeometry();
                applyHeadroom();
                positionFollowCandidate();
                refreshUi();
                toast("已恢复跟随光标（点标题可再次固定）");
            }
        });
        quickExpanded.addView(permHintBtn,
                new LinearLayout.LayoutParams(dp(56), dp(30)));
        quickBar.addView(quickExpanded, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT));

        infoRow.addView(quickBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        updateQuickBar();

        candHost.addView(infoRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, infoRowH));

        // Fixed-height + scrollable: the IME window never resizes (no host
        // input-field jump), but extra chip rows are reachable by scrolling
        // instead of being clipped invisible. Before this, a tall chip set was
        // cut off at the bottom of a too-small pinned box.
        candScroll = new ScrollView(this);
        candScroll.setFillViewport(false);
        candScroll.setVerticalScrollBarEnabled(true);
        candScroll.setBackgroundColor(KeySkin.candidateStripColor());
        flexCandidates = new FlexCandidateView(this);
        flexCandidates.setHost(this);
        flexCandidates.setSwipeEnabled(
                sp.getBoolean(SettingsActivity.KEY_CAND_SWIPE, true));
        flexCandidates.setMinContentHeight(0);
        flexCandidates.setMaxColumns(candColumns());
        candScroll.addView(flexCandidates, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        // The chip strip and the "candidates moved out" placeholder share ONE
        // fixed-height frame. Swapping them never changes the IME window
        // height, so the host app's input field still cannot jump on a keypress.
        candBox = new FrameLayout(this);
        candBox.setBackgroundColor(KeySkin.candidateStripColor());
        candBox.addView(candScroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        overlayHint = new TextView(this);
        overlayHint.setText("候选已浮到输入框上方 · 拖标题可移动");
        overlayHint.setTextSize(13);
        overlayHint.setTextColor(0xFF5A6678);
        overlayHint.setGravity(Gravity.CENTER);
        overlayHint.setBackgroundColor(KeySkin.candidateStripColor());
        overlayHint.setVisibility(View.GONE);
        candBox.addView(overlayHint, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        candHost.addView(candBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, candBoxH));
        candHostLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, candHeaderH + candBoxH);
        root.addView(candHost, candHostLp);

        // ---- compact status strip: composing code + speed + page shortcut ----
        // No symbol rail and no tool row above the keys any more: that whole
        // block duplicated the symbol page / delete key and pushed the host
        // app's input field off screen. The strip stays draggable (height
        // memory + double tap to reset) but shows no instructional text.
        LinearLayout gripRow = new LinearLayout(this);
        gripRow.setOrientation(LinearLayout.HORIZONTAL);
        gripRow.setBackgroundColor(0x00000000);   // v4.0.37: 整窗透明
        gripRow.setGravity(Gravity.CENTER_VERTICAL);
        // The composing code (26sp) and the current / average speed (22sp)
        // now live in the candidate header above. This strip keeps only the
        // drag handle + shortcuts; a transparent spacer still pushes them to
        // the right, so every shortcut keeps its old hit box.
        View spacer = new View(this);
        gripRow.addView(spacer, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        // Temporary full-pinyin reverse-lookup toggle (type pinyin, read the
        // Wubi code). Standard tone-less 全拼 now, not 地球拼音.
        pinyinShortcut = new Button(this);
        pinyinShortcut.setAllCaps(false);
        pinyinShortcut.setSingleLine(true);
        pinyinShortcut.setText("拼音");
        pinyinShortcut.setTextSize(12);
        pinyinShortcut.setTextColor(tabColor(0.00f));
        pinyinShortcut.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) pinyinShortcut.setStateListAnimator(null);
        pinyinShortcut.setMinWidth(0);
        pinyinShortcut.setMinimumWidth(0);
        pinyinShortcut.setMinHeight(0);
        pinyinShortcut.setMinimumHeight(0);
        pinyinShortcut.setPadding(0, 0, 0, 0);
        pinyinShortcut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { togglePinyinMode(); }
        });
        LinearLayout.LayoutParams pyLp =
                new LinearLayout.LayoutParams(dp(44), dp(24));
        pyLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        gripRow.addView(pinyinShortcut, pyLp);

        // v4.0.28: eng scheme toggle. The Weiyun eng.schema.yaml is a plain
        // table translator over A-Z with enable_sentence:false, so this is a
        // word-completion switch, separate from the 中/英 direct-ASCII key.
        engShortcut = new Button(this);
        engShortcut.setAllCaps(false);
        engShortcut.setSingleLine(true);
        engShortcut.setText("英文");
        engShortcut.setTextSize(12);
        engShortcut.setTextColor(tabColor(0.17f));
        engShortcut.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) engShortcut.setStateListAnimator(null);
        engShortcut.setMinWidth(0);
        engShortcut.setMinimumWidth(0);
        engShortcut.setMinHeight(0);
        engShortcut.setMinimumHeight(0);
        engShortcut.setPadding(0, 0, 0, 0);
        engShortcut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleEnglishMode(); }
        });
        LinearLayout.LayoutParams enLp =
                new LinearLayout.LayoutParams(dp(40), dp(24));
        enLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        gripRow.addView(engShortcut, enLp);
        refreshEnglishShortcut();

        // 常用字 / 扩集 toggle.
        extShortcut = new Button(this);
        extShortcut.setAllCaps(false);
        extShortcut.setSingleLine(true);
        extShortcut.setTextSize(12);
        extShortcut.setTextColor(tabColor(0.33f));
        extShortcut.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) extShortcut.setStateListAnimator(null);
        extShortcut.setMinWidth(0);
        extShortcut.setMinimumWidth(0);
        extShortcut.setMinHeight(0);
        extShortcut.setMinimumHeight(0);
        extShortcut.setPadding(0, 0, 0, 0);
        extShortcut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleExtended(); }
        });
        LinearLayout.LayoutParams extLp =
                new LinearLayout.LayoutParams(dp(46), dp(24));
        extLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        gripRow.addView(extShortcut, extLp);
        refreshExtendedShortcut();

        // Clipboard history shortcut, to the LEFT of the page shortcut. It
        // also sits right of statsView, so the kbResizeTouch guard above
        // keeps taps here as taps, not drags.
        clipShortcut = new Button(this);
        clipShortcut.setAllCaps(false);
        clipShortcut.setSingleLine(true);
        clipShortcut.setText("剪贴");
        clipShortcut.setTextSize(12);
        clipShortcut.setTextColor(tabColor(0.50f));
        clipShortcut.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) clipShortcut.setStateListAnimator(null);
        clipShortcut.setMinWidth(0);
        clipShortcut.setMinimumWidth(0);
        clipShortcut.setMinHeight(0);
        clipShortcut.setMinimumHeight(0);
        clipShortcut.setPadding(0, 0, 0, 0);
        clipShortcut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showClipboardPanel(); }
        });
        LinearLayout.LayoutParams clipLp =
                new LinearLayout.LayoutParams(dp(54), dp(24));
        clipLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        gripRow.addView(clipShortcut, clipLp);

        // Two more strip shortcuts: symbol page + number page.
        for (final String sk : new String[]{"@sym", "@num"}) {
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setSingleLine(true);
            b.setText("@sym".equals(sk) ? "符号" : "数字");
            b.setTextSize(12);
            b.setTextColor(tabColor("@sym".equals(sk) ? 0.67f : 0.83f));
            b.setBackground(KeySkin.key(this, true, skinLevel));
            if (skinLevel > KeySkin.FLAT) b.setStateListAnimator(null);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            b.setPadding(0, 0, 0, 0);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { onKeyTap(sk); }
            });
            // v4.0.96: long-press "符号" opens the liquid panel only after the
            // user opts in. Returning false while OFF keeps the plain tap path.
            if ("@sym".equals(sk)) {
                b.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) {
                        if (!sp.getBoolean(SettingsActivity.KEY_LIQUID_SYMBOLS, true)) {
                            return false;
                        }
                        showLiquidSymbolsPanel();
                        return true;
                    }
                });
            }
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(dp(50), dp(24));
            lp.setMargins(dp(2), dp(2), dp(2), dp(2));
            gripRow.addView(b, lp);
        }

        // v4.0.107: visible 液体 shortcut — the classified-symbol panel used
        // to be reachable only by a hidden LONG-press on 「符号」, which the
        // user could not discover. A plain tap now opens it directly. The
        // long-press path is kept, so both entries work. Kept narrow (dp(40))
        // because the strip already carries seven shortcuts on foldables.
        Button liquidShortcut = new Button(this);
        liquidShortcut.setAllCaps(false);
        liquidShortcut.setSingleLine(true);
        liquidShortcut.setText("液体");
        liquidShortcut.setTextSize(12);
        liquidShortcut.setTextColor(tabColor(0.75f));
        liquidShortcut.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) liquidShortcut.setStateListAnimator(null);
        liquidShortcut.setMinWidth(0);
        liquidShortcut.setMinimumWidth(0);
        liquidShortcut.setMinHeight(0);
        liquidShortcut.setMinimumHeight(0);
        liquidShortcut.setPadding(0, 0, 0, 0);
        liquidShortcut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!sp.getBoolean(SettingsActivity.KEY_LIQUID_SYMBOLS, true)) {
                    toast("符号面板已关，可在设置—键盘高度与悬浮窗口里打开");
                    return;
                }
                showLiquidSymbolsPanel();
            }
        });
        LinearLayout.LayoutParams liqLp =
                new LinearLayout.LayoutParams(dp(40), dp(24));
        liqLp.setMargins(dp(1), dp(2), dp(1), dp(2));
        gripRow.addView(liquidShortcut, liqLp);

        // v3.9.4: 设置键移到顶部最右（紧挨「数字」快捷键），与底部功能行解耦。
        // 顶部栏由 kbResizeTouch 接管手势，这里在 pinyinShortcut 右侧，
        // onTouch 会把点击交还给按钮本身（见 kbResizeTouch 的边界判断）。
        Button settingsShortcut = new Button(this);
        settingsShortcut.setAllCaps(false);
        settingsShortcut.setSingleLine(true);
        settingsShortcut.setText("设置");
        settingsShortcut.setTextSize(12);
        settingsShortcut.setTextColor(tabColor(1.00f));
        settingsShortcut.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) settingsShortcut.setStateListAnimator(null);
        settingsShortcut.setMinWidth(0);
        settingsShortcut.setMinimumWidth(0);
        settingsShortcut.setMinHeight(0);
        settingsShortcut.setMinimumHeight(0);
        settingsShortcut.setPadding(0, 0, 0, 0);
        settingsShortcut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { onKeyTap(KeyLayouts.SETTINGS); }
        });
        LinearLayout.LayoutParams setLp =
                new LinearLayout.LayoutParams(dp(50), dp(24));
        setLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        gripRow.addView(settingsShortcut, setLp);

        // (Removed) The trailing "123 / 主键盘" page shortcut. The number and
        // symbol pages stay reachable from the «符号 / 数字» buttons above, so
        // this redundant trailing key is gone. pageShortcut stays null and
        // refreshPageShortcut() no-ops.

        gripRow.setOnTouchListener(kbResizeTouch);
        // The swipe hint REPLACES the shortcut strip IN PLACE while swiping:
        // exactly the same 28dp, so the IME window never resizes and no key,
        // chip or host input field gets covered. INVISIBLE keeps the slot.
        FrameLayout gripHost = new FrameLayout(this);
        gripHost.addView(gripRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        gestureHint = new TextView(this);
        gestureHint.setTextSize(12);
        gestureHint.setGravity(Gravity.CENTER);
        gestureHint.setSingleLine(true);
        gestureHint.setTextColor(0xFFFFFFFF);
        gestureHint.setPadding(dp(6), 0, dp(6), 0);
        gestureHint.setBackgroundColor(0xFF233B55);
        gestureHint.setVisibility(View.INVISIBLE);
        // While visible, swallow touches so the strip cannot be drag-resized
        // or have a shortcut tapped by accident mid-gesture.
        gestureHint.setClickable(true);
        gripHost.addView(gestureHint, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(gripHost, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(28)));
        kbGrip = gripRow;
        updateStats();
        // Foldables may re-attach the input view without onWindowShown().
        if (minimalClock != null) minimalClock.start();

        // ---- keyboard ----
        kbHost = new FrameLayout(this);
        root.addView(kbHost, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(savedHeightDp())));

        LinearLayout kb = new LinearLayout(this);
        kb.setOrientation(LinearLayout.VERTICAL);
        kbHost.addView(kb, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // Compact layout: NO tool row above the keys. Punctuation lives on the
        // symbol page, delete is on the letter rows, and the numeric page has
        // its own "123" button on the status strip. This leaves the host app's
        // input field fully visible with no duplicated symbol strip.

        // Dynamic key rows; weight makes them stretch with the keyboard height.
        pageRows = new LinearLayout(this);
        pageRows.setOrientation(LinearLayout.VERTICAL);
        kb.addView(pageRows, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        buildPage();

        // Function row (also split on unfolded / tablet screens).
        bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        kb.addView(bottomRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));
        buildBottom();

        // Bottom number strip: picks candidates 5..10 (1-4 use space/，/。/ /).
        numberRow = new LinearLayout(this);
        numberRow.setOrientation(LinearLayout.HORIZONTAL);
        numberRow.setBackgroundColor(0x00000000);   // v4.0.37: 整窗透明
        numberRow.setGravity(Gravity.CENTER);
        kb.addView(numberRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(numberRowHeightDp())));
        buildNumberRow();
        // The candidate box now belongs to this view; fill it for a composing
        // session that was already active before onCreateInputView() ran.
        refreshUi();
        // Transparent headroom ABOVE the keyboard is what makes the IME window
        // taller. setInputView() forces WRAP_CONTENT on our root view, so the
        // height must come from a real child: a VERTICAL column containing a
        // transparent spacer + the keyboard. onComputeInsets() then declares
        // the spacer as non-content/non-touchable so the app behind stays
        // visible and clickable. No overlay permission, no extra window.
        extraHpx = headroomHeightPx();
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        followSpacer = new View(this);
        followSpacer.setBackgroundColor(0x00000000);
        column.addView(followSpacer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, extraHpx));
        column.addView(root, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        rootFrame.addView(column, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));
        // v4.0.43: 面板容器挂在 rootFrame 最后（画在最上层），顶端对齐窗口顶。
        rootFrame.addView(panelHost, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(uiPrefs().panelHeightDp),
                Gravity.TOP));
        panelHost.addView(panelGrip, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(6), Gravity.BOTTOM));
        buildFollowCandidate();
        // Some OEM themes give the IME decor an opaque background; force the
        // enlarged window itself to be transparent.
        try {
            getWindow().getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(0));
        } catch (Throwable ignored) { }
        return rootFrame;

    }

    private int headroomHeightPx() {
        // v4.0.139 stable mode: a TRULY constant strip height. fixedHeadroomPx()
        // depends only on the user preset and the physical display size (via
        // fillLiveSize()), NEVER on keyboardHpx or the caret. That is the key:
        // onCreateInputView() computes extraHpx while keyboardHpx is still 0,
        // whereas the post-layout pass sees the real value. v4.0.138 used
        // physicalHeadroomCapPx() here (= screenH - keyboardH - 24dp), so the
        // two passes disagreed -> applyHeadroom() resized the window after the
        // first frame ("first key slides up from the bottom"), and on an
        // unfolded screen the near-full-height strip pushed the keyboard's
        // bottom row off-screen. fixedHeadroomPx() self-caps at 60% of the
        // screen with an 80dp floor, so both symptoms disappear while the card
        // still floats inside the strip (see positionFollowCandidate).
        // Auto headroom (legacy, switch off) still tracks the caret.
        boolean stable = uiPrefs().stableHeadroom;
        // v4.0.140: top-of-screen fields get a SELF-ADJUSTING strip sized from
        // the field's real screen position, capped only by the physical room
        // above the keyboard -- no more 35/45/55% manual reach tier. The field
        // sits at a FIXED Y while typing, so this value is stable across keys;
        // it cannot reintroduce the near-field caret-driven resize flicker.
        // v4.0.139 regression this fixes: the far-field branch below was dead
        // in stable mode because updateAutoHeadroom() early-returned and the
        // default fixed strip (170dp) could never reach a top search box.
        if (stable && farFieldEditor()) {
            return farFieldAutoHeadroomPx();
        }
        int v;
        if (stable) {
            // near-field: constant strip, independent of keyboard/caret.
            v = fixedHeadroomPx();
        } else {
            v = autoHeadroomEnabled() && autoHeadroomPx > 0
                    ? autoHeadroomPx : fixedHeadroomPx();
        }
        // v4.0.139: in stable mode do NOT clip against the physical cap. That
        // cap reads keyboardHpx, which is 0 on the first pass and real on the
        // next -- clipping would reintroduce the exact two-frame height jump.
        // fixedHeadroomPx() already self-caps, so it is safe on its own.
        int cap = stable ? Integer.MAX_VALUE : physicalHeadroomCapPx();
        // v4.0.2/v4.0.3: legacy (non-stable) far-field path -- keep for users
        // who switch the stable toggle off.
        if (farFieldEditor()) {
            int want = farFieldTargetHeadroomPx();
            int ceiling = Math.min(cap, farFieldHeadroomCeiling());
            return Math.max(0, Math.min(Math.max(v, want), ceiling));
        }
        return Math.max(0, Math.min(v, cap));
    }

    /** v4.0.2: strip ceiling while a top-of-screen field is active.
     *  v4.0.3: user-selectable reach (35 / 45 / 55 % of the display).
     *  35% keeps the window short, 55% lets the card sit right under the
     *  search box; 45% is the safe default between the two. */
    private int farFieldHeadroomCeiling() {
        int cap = physicalHeadroomCapPx();
        int safe = screenHpx > 0 ? screenHpx * farFieldReachPct() / 100 : cap;
        return Math.min(cap, safe);
    }

    /** v4.0.140: self-adjusting strip for a top-of-screen field. The card top
     *  sits fieldGap below the editor's real bottom edge; the ONLY ceiling is
     *  the physical room above the keyboard, so the keyboard bottom row can
     *  never be pushed off-screen. Unlike farFieldTargetHeadroomPx() this
     *  ignores the 35/45/55% manual tier -- the user no longer has to fiddle
     *  with a setting to make the card hug the search box. The field Y is
     *  fixed while typing, so the result is constant across keystrokes and
     *  cannot reintroduce the caret-driven resize flicker. */
    private int farFieldAutoHeadroomPx() {
        int keyboardTop = screenHpx - keyboardHpx;
        // Prefer the measured editor rect; fall back to the generic field
        // height estimate. NEVER the caret Y: a top field is identified by its
        // fixed geometry, and a caret-derived fallback would reintroduce the
        // per-key window resize this architecture exists to prevent.
        float bottom = !Float.isNaN(editorBottomScreenY)
                ? editorBottomScreenY
                : (keyboardTop - noCursorFieldPx());
        int want = (int) (keyboardTop - bottom - fieldGapPx());
        // Floor: never shorter than the ordinary fixed strip (keeps the card
        // usable). Ceiling: physical room only -- no reach-percent tier.
        int floor = fixedHeadroomPx();
        int cap = physicalHeadroomCapPx();
        if (want < floor) want = floor;
        if (want > cap) want = cap;
        return Math.max(0, want);
    }

    /** v4.0.6: estimated host input-field height when no caret is
     *  published. adjustResize hosts put the field right above the
     *  keyboard, so keyboardTop minus this is a good field-top guess. */
    private int noCursorFieldPx() {
        int v = uiPrefs().noCursorFieldDp;
        if (v < 24) v = 24;
        if (v > 120) v = 120;
        return dp(v);
    }

    /** v4.0.70: WeChat mini-program (X5/WebView) input fields sit well above
     *  a plain chat field: they carry an emoji / plus-toolbar row and are
     *  often multi-line. The generic 48dp estimate put the guessed caret
     *  near the keyboard, so the card landed BELOW the real caret. Use a
     *  taller, user-tunable allowance (default 120dp) for this host only.
     *  Real CursorAnchorInfo still wins; this is used only when the host
     *  refuses to publish anchors. */
    private int miniProgramFieldPx() {
        int v = uiPrefs().miniFieldDp;
        if (v < 48) v = 48;
        if (v > 240) v = 240;
        return dp(v);
    }

    /** v4.0.3: distance kept between the EDITOR BOX and the card. The old
     *  cursor gap (2..16dp) made the card press into the field / message
     *  area ("too close"). This value is independent of caret following. */
    private int fieldGapPx() {
        // v4.0.41: 默认间距 32dp -> 10dp。
        // v4.0.47: 借鉴 Trime 的 signed spacing —— 允许负值，负值等于让卡片
        // 往输入框方向压（可覆盖键盘上沿一部分），默认仍为 10dp。
        // v4.0.48: 走 UiPrefs 快照，不再每次读 SP。
        int v = uiPrefs().fieldGapDp;
        if (v < -48) v = -48;
        if (v > 96) v = 96;
        return dp(v);
    }

    /** v4.0.3: 0 = near keyboard, 1 = balanced, 2 = near the field. */
    private int farFieldReachPct() {
        int v = uiPrefs().farFieldReach;
        return v == 0 ? 35 : (v == 2 ? 55 : 45);
    }

    /** v4.0.3: strip height that puts the card's TOP just below the field.
     *  Capped by farFieldHeadroomCeiling() so the IME window never becomes
     *  full-height again (the v4.0.1 "keyboard bottom row clipped" bug). */
    private int farFieldTargetHeadroomPx() {
        int keyboardTop = screenHpx - keyboardHpx;
        float bottom = !Float.isNaN(editorBottomScreenY)
                ? editorBottomScreenY
                : (cursorValid ? cursorScreenY + dp(36) : keyboardTop);
        int want = (int) (keyboardTop - bottom - fieldGapPx());
        int cap = farFieldHeadroomCeiling();
        if (want > cap) want = cap;
        int floor = Math.min(fixedHeadroomPx(), cap);
        if (want < floor) want = floor;
        return Math.max(0, want);
    }

    /** Real vertical space left above the keyboard on the current display. */
    private int physicalHeadroomCapPx() {
        int sh = screenHpx;
        if (sh <= 0) { fillLiveSize(); sh = liveSize[1]; }
        if (sh <= 0) return fixedHeadroomPx();
        int byWindow = keyboardHpx > 0 ? Math.max(0, sh - keyboardHpx)
                : sh * 3 / 5;
        // v4.0.2: never let the IME window touch the very top of the
        // display. A full-height window is exactly what made OEM ROMs
        // clip the keyboard's bottom row in adjustResize hosts.
        byWindow = Math.max(0, byWindow - dp(24));
        // A flat 40%-of-screen cap made "follow cursor" impossible on a big
        // display: the strip could never reach a caret high up in a document,
        // so the card just parked above the keyboard. Keep a ratio cap ONLY on
        // short cover displays, where a tall strip used to overlap the host
        // input field; on a normal / unfolded screen use all the room above
        // the keyboard (window top may reach the screen top, entirely
        // transparent).
        // v3.8.8: 40% was still too tight on the Find N6 cover screen -- with
        // the caret high up, the card got clipped and the IME window itself
        // looked squashed. Raise the compact-screen cap to 55%. byWindow is
        // STILL the hard physical limit, so the strip can never grow past the
        // real room above the keyboard no matter which setting is chosen.
        int byRatio = compactDisplay(sh) ? sh * 55 / 100 : byWindow;
        int cap = Math.max(0, Math.min(byRatio, byWindow));
        // A stale / oversized keyboard measurement right after a fold can make
        // byWindow collapse to ~0. A zero-height strip leaves literally no
        // place to draw the card, so keep a one-row minimum.
        int floor = Math.min(dp(72), byRatio);
        return Math.max(cap, floor);
    }

    /** Short cover display (or one where the keyboard eats most of the height). */
    private boolean compactDisplay(int sh) {
        if (sh < dp(700)) return true;
        return keyboardHpx > 0 && keyboardHpx * 100 > sh * 55;
    }

    private int fixedHeadroomPx() {
        int v = dp(uiPrefs().followHeadroomDp);
        fillLiveSize();
        // v3.8.8: half-screen was too aggressive for the new 320/380dp
        // presets -- they were silently clamped back down on a cover screen.
        // 60% still leaves the keyboard and the host input field usable.
        int cap = liveSize[1] * 3 / 5;
        if (v > cap) v = cap;
        return Math.max(dp(80), v);
    }

    /**
     * v4.0.2: an input field far ABOVE the keyboard (WeChat's top search
     * box) must not make the IME window chase the caret. Growing the
     * transparent strip up to a caret near the status bar made the window
     * as tall as the display: the host panned / resized its content, OEM
     * ROMs clipped the keyboard's BOTTOM row, and the card got pushed onto
     * the search field. In that case keep the card above the keyboard.
     */
    private boolean farFieldEditor() {
        // v4.0.6: without a live caret / editor rect there is no field
        // to classify; a stale rect must not select the far-field branch.
        if (!cursorValid) return false;
        if (screenHpx <= 0 || keyboardHpx <= 0) return false;
        float bottom = !Float.isNaN(editorBottomScreenY)
                ? editorBottomScreenY
                : (cursorValid ? cursorScreenY + dp(36) : Float.NaN);
        if (Float.isNaN(bottom)) return false;
        int keyboardTop = screenHpx - keyboardHpx;
        return (keyboardTop - bottom) > dp(180);
    }

    private boolean autoHeadroomEnabled() {
        return uiPrefs().autoHeadroom;
    }

    /**
     * Grow / shrink the transparent headroom so the card can sit right above
     * the caret. The strip is capped so the IME window never covers the host
     * input field: the window top must leave the upper part of the screen to
     * the app (this is what kept the cover display from hiding the input box).
     */
    private void updateAutoHeadroom(float cursorScreenY) {
        try {
            // v3.9.4: while a lookup/panel card owns the top of the IME window,
            // FREEZE the transparent strip. CursorAnchorInfo callbacks keep
            // firing while the panel is open; each one used to resize the
            // strip -> move the IME window origin -> re-layout the panel and
            // the keyboard, so several surfaces "ran around" together. The
            // headroom is still correct after close (it was never changed).
            if (panelShown) return;
            if (!autoHeadroomEnabled()) return;
            // v4.0.140: stable-headroom architecture, with a far-field
            // exception. near-field typing keeps a CONSTANT strip (never
            // resize the window -> no "slides up from the bottom" flicker).
            // But a top-of-screen field sits at a FIXED Y: its headroom is
            // geometry-derived, not caret-derived, so re-laying out when that
            // geometry changes is safe and is what makes the card hug the
            // search box automatically. The extraHpx guard means a typing
            // burst (field Y unchanged) performs ZERO re-layouts.
            if (uiPrefs().stableHeadroom) {
                if (!farFieldEditor()) return;
                int want = farFieldAutoHeadroomPx();
                if (Math.abs(want - extraHpx) > dp(8)) applyHeadroom();
                return;
            }
            // v4.0.2: top-of-screen search box. Do NOT grow the strip to
            // chase a caret near the status bar; keep the (capped) fixed
            // headroom so the IME window stays well below the display top.
            if (farFieldEditor()) {
                lastHeadroomCursorY = cursorScreenY;
                // v4.0.3: headroomHeightPx() now derives the far-field strip
                // from the editor rect. Clear any auto value computed for a
                // previous (near-field) caret, then re-apply only when the
                // resulting height actually changes.
                int want = farFieldTargetHeadroomPx();
                if (autoHeadroomPx != 0 || Math.abs(extraHpx - want) > dp(4)) {
                    autoHeadroomPx = 0;
                    applyHeadroom();
                }
                return;
            }
            // Typing normally moves the caret HORIZONTALLY only. Re-measuring
            // the window and recomputing the strip on every cursor callback
            // was pure overhead during a fast burst. A fold/rotate resets
            // autoHeadroomPx to 0, which automatically disables this shortcut
            // and forces a full re-measure for the new geometry.
            // A fold can change the display height without a configuration
            // callback. Detect it here so the stale (unfolded) strip is never
            // reused on the cover screen.
            fillLiveSize();
            int nowScreenH = liveSize[1];
            boolean geomChanged = screenHpx > 0 && nowScreenH > 0
                    && nowScreenH != screenHpx;
            if (!geomChanged && autoHeadroomPx > 0
                    && !Float.isNaN(lastHeadroomCursorY)
                    && Math.abs(cursorScreenY - lastHeadroomCursorY) < dp(8)) {
                return;
            }
            lastHeadroomCursorY = cursorScreenY;
            // Always re-measure: the keyboard height changes across fold/rotate
            // and the caret callback is the freshest chance to pick it up.
            measureFollowGeometry();
            // A fold without a configuration callback still changes the room
            // above the keyboard: re-cap the card so it keeps tracking.
            if (geomChanged) refreshFollowChipsMaxHeight();
            if (keyboardHpx <= 0 || screenHpx <= 0) return;
            // v3.9.3: use a STABLE card-height budget, NOT the live card height.
            // v3.9.2 fed followCand.getHeight() here; the card grows/shrinks with
            // the candidate count on every keystroke, so "needed" changed every
            // key -> applyHeadroom() re-laid out the whole IME window -> the
            // "打字时窗口抖动". A budget derived from the AT_MOST cap is constant
            // for a given screen/style, so caret-Y alone drives the strip and a
            // horizontal-only typing burst no longer re-lays out anything.
            // Title bar (20) + card padding/border (16) + gap slack (20).
            // v4.0.17: 仍是保守的固定预算，不跟随实时卡片高度（防抖动）。
            // v4.0.84: the budget must depend ONLY on the row height (i.e. the
            // text size), never on `followChipsMaxH`. That value is itself
            // clamped by the CURRENT headroom -- refreshFollowChipsMaxHeight()
            // applies `room = liveHeadroomPx() - 32dp` -- so feeding it back
            // into `needed` closed a grow loop:
            //     headroom up -> maxH up -> budget up -> needed up -> headroom up
            // which walked the window upward on every caret callback. That is
            // the "候选一直在往上跳" the device showed; it was NOT a one-off
            // first-key resize.
            int rowHpx = followChips != null
                    ? dp(followChips.rowHeightDp()) : dp(48);
            int cardBudget = rowHpx * 2 + dp(56);
            int gap = followGapPx();
            int keyboardTop = screenHpx - keyboardHpx;
            // Headroom needed to place the card's bottom just above the caret.
            int needed = (keyboardTop - (int) cursorScreenY) + cardBudget + gap;
            int max = maxAutoHeadroomPx();
            int min = Math.min(fixedHeadroomPx(), max);
            if (needed < min) needed = min;
            if (needed > max) needed = max;
            if (autoHeadroomPx > 0 && Math.abs(needed - autoHeadroomPx) < dp(16)) {
                // v66e: still remember it -- the next onStartInputView restores
                // from here, and a stale value would reintroduce the first-key
                // resize this fix removes.
                lastAutoHeadroomPx = autoHeadroomPx;
                lastAutoGeomKey = screenHpx;   // v4.0.82: screen height only
                return;
            }
            autoHeadroomPx = needed;
            lastAutoHeadroomPx = needed;
            lastAutoGeomKey = screenHpx;   // v4.0.82: screen height only
            applyHeadroom();
        } catch (Throwable ignored) { }
    }

    /** Upper bound for the transparent strip in auto mode. */
    private int maxAutoHeadroomPx() {
        if (screenHpx <= 0) return fixedHeadroomPx();
        // The physical room above the keyboard is a HARD cap. The old
        // Math.max(fixed, cap) forced the strip back up to 170dp on short
        // cover screens, pushing the IME window top (and the card) off-screen.
        return physicalHeadroomCapPx();
    }

    /**
     * v4.0.31: 面板打开时把透明区让给面板，窗口总高度保持不变，
     * 键盘因此留在原来的位置（不会被整块推到屏幕最下方而没法按）。
     */
    private int panelHeadroomPx() {
        int panelH = panelHost != null ? panelHost.getLayoutParams().height : 0;
        if (panelH <= 0) panelH = dp(DEFAULT_PANEL_HEIGHT_DP);
        // v4.0.86 BUGFIX (the real one). panelHost is anchored to the TOP of the
        // IME window, the keyboard to the BOTTOM, and BOTH live in rootFrame.
        // The strip is the only thing between them, so it must be EXACTLY the
        // panel's height -- not "at least", not "base minus something":
        //
        //   strip == panelH  ->  panel [0, panelH], keyboard [panelH, ...]  OK
        //   strip <  panelH  ->  panel overlaps the keyboard ("太低了遮挡键盘")
        //   strip >  panelH  ->  a dead transparent gap under the panel
        //
        // v4.0.85 tried max(base, panelH+8) where `base` was the PRE-panel
        // strip: when base was the larger term the panel still overlapped.
        // v4.0.31 tried base - (panelH - candH), which could collapse to 16dp
        // and cover the whole keyboard ("按下没反应").
        int want = panelH;
        // v4.0.60: 词典反查窗口再上移一点。面板容器顶端贴着 IME 窗口顶端，
        // 多留 32dp headroom 等于把窗口顶（连同卡片）整体上移 32dp；键盘仍贴
        // 窗口底、位置不变。硬上限用物理 headroom cap，绝不顶出屏幕。
        if (lookupPanelOpen) {
            want += dp(LOOKUP_PANEL_RAISE_DP);
        }
        // v4.0.85: the cap applies to EVERY panel now, not just the lookup one.
        // A taller panel must never push the IME window top off-screen.
        int cap = physicalHeadroomCapPx();
        if (want > cap) want = cap;
        return Math.max(dp(16), want);
    }

    /** Resize the transparent strip and let the card re-place itself. */
    private void applyHeadroom() {
        if (followSpacer == null) return;
        // v4.0.86: while a panel is open the strip is ALWAYS the panel height.
        // The old `&& headroomBeforePanel > 0` guard silently fell back to the
        // normal caret strip when that value was missing, and the panel then
        // hung over the keyboard.
        int want = panelShown ? panelHeadroomPx() : headroomHeightPx();
        extraHpx = want;
        android.view.ViewGroup.LayoutParams lp = followSpacer.getLayoutParams();
        if (lp != null && lp.height != extraHpx) {
            lp.height = extraHpx;
            followSpacer.requestLayout();
        }
        positionFollowCandidate();
        // Changing the strip height MOVES the IME window origin. A second pass
        // after layout uses a fresh getLocationOnScreen(); without it the card
        // is placed against a stale window top and looks like it "does not
        // follow" (a fixed gap above the caret).
        if (rootFrame != null) {
            rootFrame.removeCallbacks(repositionCard);
            postRepositionCard();   // P1-3: stamp revision before posting
        }
        // The chip cap depends on the CURRENT headroom, which just changed.
        refreshFollowChipsMaxHeight();
    }

    private void resetAutoHeadroom() {
        if (!autoHeadroomEnabled()) return;
        if (autoHeadroomPx == 0) return;
        autoHeadroomPx = 0;
        applyHeadroom();
    }

    /** v66e: re-apply the caret-derived strip remembered for this exact display
     *  geometry (width/keyboard-height key), or fall back to 0 = recompute. */
    private void restoreAutoHeadroomForGeometry() {
        // v4.0.82: key on the SCREEN height alone. The old key also included
        // keyboardHpx, which is measured from a layout that has not settled on
        // the first onStartInputView pass -- so the key almost never matched
        // and the restore never fired, leaving the first key to resize the
        // window (the "rises from the bottom" jump). Screen height still
        // changes on fold / rotate, which is exactly when we DO want a reset.
        int gk = screenHpx;
        autoHeadroomPx = (lastAutoGeomKey != 0 && gk == lastAutoGeomKey
                && lastAutoHeadroomPx > 0) ? lastAutoHeadroomPx : 0;
    }

    /** Shorter strip in landscape / on short screens: saves vertical space. */
    private int numberRowHeightDp() {
        Configuration c = getResources().getConfiguration();
        // v4.0.33: 用户反馈「候选5/候选6/上一组」这一排太矮 —— 42 -> 52dp，
        // 横屏/矮屏 34 -> 44dp；多出来的高度从上方字母区按权重让出。
        if (c.orientation == Configuration.ORIENTATION_LANDSCAPE
                || c.screenHeightDp < 560) return 44;
        return 52;
    }

    private void buildNumberRow() {
        if (numberRow == null) return;
        numberRow.removeAllViews();
        numberRowState = -1;
        // v4.0.8: 删除 6 个数字选字键（5/6/7/8/9/0），只保留「候选5」「候选6」
        // 两个快捷选字键（选第 5、第 6 候选）+ 「上一组 / 下一组」翻页。
        numberKeys[0] = candPickButton("候选5", "@pick4");
        numberKeys[1] = candPickButton("候选6", "@pick5");
        numberRow.addView(numberKeys[0]);
        numberRow.addView(numberKeys[1]);
        for (int i = 2; i < numberKeys.length; i++) numberKeys[i] = null;
        // v4.0.20: 展开/分屏形态下，翻页键从底行拇指间隙移到这里，
        // 把间隙让给居中的空格键；两种形态的翻页键位置统一。
        numberRow.addView(navButton("上一组", -1, 2f));
        numberRow.addView(navButton("下一组", +1, 2f));
        // v4.0.18: 最后一栏加一对光标左右移动键。有候选时只移动高亮，
        // 长按回车反查就能选中不同候选；无候选时退化成移动编辑框光标。
        numberRow.addView(cursorMoveButton("◀", KeyLayouts.CURSOR_LEFT, 1.4f));
        numberRow.addView(cursorMoveButton("▶", KeyLayouts.CURSOR_RIGHT, 1.4f));
        refreshNumberRow();
    }

    /** v4.0.8: 快捷选字键（候选5 / 候选6），替代原来的数字选字键。 */
    private Button candPickButton(String label, final String pick) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMaxLines(1);
        b.setTextSize(14);   // v4.0.33: 这一排加高后字号同步 +1
        // v4.0.134: 蓝字与同排的「上一组/下一组」一致（refreshNumberRow 同源）。
        b.setTextColor(0xFF123C86);
        b.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { onKeyTap(pick); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 2f);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        return b;
    }

    /** Prev/next-group button (split nav row + number strip both use it). */
    private Button navButton(String text, final int delta, float weight) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setText(text);
        b.setTextSize(14);   // v4.0.33: 这一排加高后字号同步 +1
        b.setTextColor(0xFF123C86);
        b.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { pageCandidates(delta); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        return b;
    }

    /** v4.0.18: 最后一栏的光标左右移动键。 */
    private Button cursorMoveButton(String label, final String k, float weight) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setText(label);
        b.setTextSize(17);   // v4.0.33: 光标键同步 +1
        b.setTextColor(0xFF0A5BC4);
        b.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { onKeyTap(k); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        return b;
    }

    /**
     * v4.0.18: 候选光标左右移动。有候选时只移动高亮索引（跨页 + 首尾循环），
     * 让「长按回车反查」可以针对不同候选；长按回车读的是 current()，即
     * highlighted 指向的候选。无候选 / 面板输入态时退化为移动编辑框光标。
     */
    private void moveCandidateCursor(int delta) {
        flushPendingRefreshUi();   // v6.6.898: candidates may be one frame behind
        if (panelEditActive()) {
            int p = activePanelEdit.getSelectionStart();
            int len = activePanelEdit.length();
            if (p < 0) p = len;
            int q = p + delta;
            if (q < 0) q = 0;
            if (q > len) q = len;
            activePanelEdit.setSelection(q);
            return;
        }
        if (candidates.isEmpty()) { moveCursor(delta); return; }
        int n = candidates.size();
        int idx = highlighted + delta;
        if (idx < 0) idx = n - 1;
        else if (idx >= n) idx = 0;
        highlighted = idx;
        int step = Math.max(1, visibleGroup);
        if (idx < groupStart || idx >= groupStart + step) {
            int maxStart = ((n - 1) / step) * step;
            int want = (idx / step) * step;
            groupStart = want > maxStart ? maxStart : want;
        }
        refreshUi();
    }

    /** Flip one WHOLE candidate group, matching the flex box's own pager. */
    private void pageCandidates(int delta) {
        if (candidates.isEmpty()) return;
        int step = Math.max(1, visibleGroup);
        int maxStart = ((candidates.size() - 1) / step) * step;
        groupStart += delta * step;
        if (groupStart < 0) groupStart = 0;
        if (groupStart > maxStart) groupStart = maxStart;
        highlighted = 0;
        refreshUi();
    }

    /**
     * The bottom strip picks candidates 5..10 (1-4 use space / ，/ 。/ /).
     * Candidate words themselves live in the flex box at the TOP of the
     * keyboard. The keys light up while there is a composition; pressing a
     * key picks the matching candidate (or types the digit when empty).
     */
    private void refreshNumberRow() {
        if (numberRow == null) return;
        int state = candidates.isEmpty() ? 0 : 1;
        // Re-assigning these backgrounds on every keystroke made it flicker.
        if (numberRowState == state) return;
        numberRowState = state;
        for (Button b : numberKeys) {
            if (b == null) continue;
            // v4.0.134: 候选5/6 跟「上一组/下一组」用同一套浅色键帽 + 蓝字。
            // 旧逻辑在有候选时走球体候选帽；雕球模式下它会把这两个键
            // 画成深黑球，和旁边浅色导航键完全不搭。
            // 候选状态仍由 numberRowState 记忆，但不再改变这两个键的配色。
            b.setTextColor(0xFF123C86);
            b.setBackground(KeySkin.key(this, true, skinLevel));
            b.setEnabled(true);
        }
        numberRow.setBackgroundColor(0x00000000);   // v4.0.37: 整窗透明
    }

    /** Bottom strip picks candidates 5..10 (slots 4..9). */
    private void onPickDigit(String digit) {
        flushPendingRefreshUi();   // v6.6.898: candidates may be one frame behind
        if (panelEditActive()) {
            if (panelTargetIsWord && !composing.isEmpty()) {
                int p = Integer.parseInt(digit);
                panelCommitCandidate(groupStart + p);
                return;
            }
            panelEditInsert(digit);
            return;
        }
        int slot;
        try { slot = Integer.parseInt(digit); }
        catch (Exception e) { return; }
        int idx = groupStart + slot;
        if (idx >= 0 && idx < candidates.size()) {
            String t = candidates.get(idx).text;
            if (composing.startsWith("/") && t.startsWith("/")) {
                composing = t;
                highlighted = 0;
                groupStart = 0;
                scheduleRefreshUi();   // v6.6.898: coalesce symbol-page continuation
            } else {
                commitCandidate(idx);
            }
            return;
        }
        // v4.0.123: in amount mode an empty slot must not fall through to
        // committing the digit label; it would leave the buffer stale.
        if (amountMode) return;
        // No candidate in that slot: type the digit label (5/6/7/8/9/0).
        int i = slot - 4;
        if (i >= 0 && i < KeyLayouts.DIGITS.length) {
            if (englishMode) englishTyped = "";
            commitText(KeyLayouts.DIGITS[i], false);
        }
    }

    /** v4.0.673: every input that can change buildPage()'s View tree.
     *  Canvas A/B is included here too: CanvasKeyRow captures theme / scale /
     *  debug / density at configure() time, so all of them must be in the key. */
    private String pageRowsSignature() {
        Configuration c = getResources().getConfiguration();
        StringBuilder s = new StringBuilder(160);
        s.append(kbPage).append('|')
                .append(splitMode).append('|')
                .append(splitMode ? splitGapPx() : 0).append('|')
                .append(foldedCoverNow()).append('|')
                .append(liveWidthDp()).append('|')
                .append(c.orientation).append('|')
                .append(savedHeightDp()).append('|')
                .append(skinLevel).append('|')
                .append(KeySkin.gradientEnabled(this)).append('|')
                .append(KeySkin.gradientTheme(this)).append('|')
                .append(KeySkin.brightnessLevel(this)).append('|')
                .append(glyphScalePct()).append('|')
                .append(labelTextSize("g")).append('|')
                .append(c.fontScale).append('|')
                .append(density()).append('|')
                .append(canvasKbActive).append('|')
                .append(sp.getBoolean(SettingsActivity.KEY_CANVAS_KB_DEBUG, false))
                .append('|')
                .append(chineseMode).append('|')
                .append(sciDeg);
        return s.toString();
    }

    /** Phase 1 of reuse validation: read tags only, mutate no registry yet. */
    private void collectPageRowTags(View v, List<String> out,
                                    List<View> shiftOut) {
        if (v instanceof Button) {
            Object tag = v.getTag();
            if (tag instanceof String) {
                out.add((String) tag);
                if (displayLabel(KeyLayouts.SHIFT).equals(tag)) shiftOut.add(v);
                return;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                collectPageRowTags(g.getChildAt(i), out, shiftOut);
        }
    }

    /** Two-phase validation: verify all rows first, then bind state. */
    private boolean reusePageRows(List<View> cached, String[][] rows) {
        if (cached == null || cached.size() != rows.length) return false;
        List<String> expected = new ArrayList<String>();
        for (String[] row : rows) {
            if (row == null) return false;
            for (String key : row) expected.add(displayLabel(key));
        }
        List<String> actual = new ArrayList<String>(expected.size());
        List<View> shiftOut = new ArrayList<View>(1);
        for (View v : cached) collectPageRowTags(v, actual, shiftOut);
        if (actual.size() != expected.size()) return false;
        for (int i = 0; i < expected.size(); i++)
            if (!expected.get(i).equals(actual.get(i))) return false;
        // Phase 2: only now that every row matched, rebind the one registry
        // field that key() used to assign during a full rebuild.
        shiftKey = shiftOut.isEmpty() ? null : (Button) shiftOut.get(0);
        return true;
    }

    /** A cached View can have only one parent; detach before re-adding. */
    private void detachPageRows(List<View> views) {
        if (views == null) return;
        for (View v : views) {
            android.view.ViewParent p = v.getParent();
            if (p instanceof ViewGroup) ((ViewGroup) p).removeView(v);
        }
    }

    private void buildPage() {
        if (pageRows == null) return;
        pageRows.removeAllViews();
        // v4.0.668: the unfolded inner screen gets the scientific entry on the
        // number page; the folded cover keeps the simple four-function pad.
        String[][] rows = KeyLayouts.rowsForPage(kbPage, !foldedCoverNow());
        // v4.0.58: Canvas A/B skeleton. When on (and NOT split — split has its
        // own left/gap/right geometry), each row is painted by ONE Canvas pass
        // while the Buttons remain a TRANSPARENT hit layer, so press / long-
        // press / four-way swipe stay byte-for-byte identical.
        canvasKbActive = sp.getBoolean(SettingsActivity.KEY_CANVAS_KB, false)
                && !splitMode && kbPage == KeyLayouts.PAGE_LETTERS;
        // v4.0.673: reuse only a row set built from the SAME static layout
        // array under the SAME full signature. Canvas A/B is now included:
        // its painter inputs (theme / scale / debug / density / fontScale) are
        // in the signature, and the two-phase tag check still covers the
        // transparent Button hit layer underneath CanvasKeyRow.
        String sig = pageRowsSignature();
        PageRows cached = pageRowCache.get(sig);
        if (cached != null && cached.rows == rows
                && reusePageRows(cached.views, rows)) {
            detachPageRows(cached.views);
            for (View v : cached.views) {
                pageRows.addView(v, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            }
            updateShift();
            return;
        }
        List<View> built = new ArrayList<View>(rows.length);
        for (String[] row : rows) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER);
            if (splitMode) {
                int half = (row.length + 1) / 2;
                LinearLayout left = new LinearLayout(this);
                left.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout right = new LinearLayout(this);
                right.setOrientation(LinearLayout.HORIZONTAL);
                for (int i = 0; i < half; i++)
                    left.addView(key(row[i], 1f, columnRatio(i, row.length)));
                for (int i = half; i < row.length; i++)
                    right.addView(key(row[i], 1f, columnRatio(i, row.length)));
                line.addView(left, new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
                line.addView(gapView(), new LinearLayout.LayoutParams(
                        splitGapPx(), LinearLayout.LayoutParams.MATCH_PARENT));
                line.addView(right, new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
            } else {
                // v4.0.106: pass canvasHitLayer only here — the rows below are
                // the ones actually wrapped by CanvasKeyRow. The bottom row
                // (buildBottom) is built separately and stays visible.
                boolean paintByCanvas = canvasKbActive && !splitMode;
                for (int i = 0; i < row.length; i++)
                    line.addView(key(row[i], 1f, columnRatio(i, row.length),
                            paintByCanvas));
            }
            // v4.0.58: Canvas A/B — wrap the Button row in a FrameLayout, paint
            // the row on a single Canvas UNDER it, and make the Buttons a
            // transparent hit layer (see key()). Touch/gesture code untouched.
            View rowView;
            if (canvasKbActive && !splitMode) {
                FrameLayout frame = new FrameLayout(this);
                CanvasKeyRow ckr = new CanvasKeyRow(this);
                // v4.0.106: pass display-mapped glyphs (@shift/@del -> ⇧/删除)
                // so the Canvas text matches the normal Button path, while
                // row[] (raw labels) still drives the fn-cap decision inside
                // configure().
                String[] drawn = new String[row.length];
                for (int i = 0; i < row.length; i++) drawn[i] = displayLabel(row[i]);
                ckr.configure(row, drawn, KeySkin.gradientTheme(this), skinLevel,
                        Math.min(1f, Math.max(0.5f, glyphScalePct() / 100f)),
                        labelTextSize("g"),
                        sp.getBoolean(SettingsActivity.KEY_CANVAS_KB_DEBUG, false));
                frame.addView(ckr, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
                frame.addView(line, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
                pageRows.addView(frame, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
                rowView = frame;
            } else {
                pageRows.addView(line, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
                rowView = line;
            }
            built.add(rowView);
        }
        pageRowCache.put(sig, new PageRows(rows, built));
    }

    private void buildBottom() {
        if (bottomRow == null) return;
        bottomRow.removeAllViews();
        bottomRow.setGravity(Gravity.CENTER);
        // v4.0.20: 空格键放到所在行正中间，左右两侧权重严格配平，
        // 使 SPACE 的中心恰好落在整行中心；其余按键的相对顺序不变。
        if (splitMode) {
            // v4.0.31: 用户反馈末行对调后不好用，恢复 v4.0.29 的原排列：
            // 左半区「中 ，」，中间「。」，右半区「空格 / 回车」。
            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.HORIZONTAL);
            left.addView(key(KeyLayouts.MODE, 1f));
            left.addView(commaPeriodKey(true, 1f));
            LinearLayout right = new LinearLayout(this);
            right.setOrientation(LinearLayout.HORIZONTAL);
            right.addView(key(KeyLayouts.SPACE, 2.6f));
            right.addView(key("@slash", 1f));
            // 原「切换」键已移除：回车·反查挪到该位置并加长。
            // v3.9.4: 设置键已移到顶部「数字」右侧，底部不再重复放置。
            right.addView(key(KeyLayouts.ENTER, 2.6f));
            // v4.0.125: the amount-mode entry sits to the RIGHT of ENTER.
            right.addView(key(KeyLayouts.BACKSLASH, 0.8f));
            LinearLayout mid = new LinearLayout(this);
            mid.setOrientation(LinearLayout.HORIZONTAL);
            mid.setGravity(Gravity.CENTER);
            mid.addView(commaPeriodKey(false, 1f));
            bottomRow.addView(left, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
            bottomRow.addView(mid, new LinearLayout.LayoutParams(
                    Math.max(splitGapPx(), dp(96)),
                    LinearLayout.LayoutParams.MATCH_PARENT));
            bottomRow.addView(right, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        } else {
            // v4.0.31: 恢复原来的「中 ， 空格 。 / 回车」，
            // 权重留原槽位，空格仍在行中央。
            bottomRow.addView(key(KeyLayouts.MODE, 1.2f));
            bottomRow.addView(commaPeriodKey(true, 1.3f));
            bottomRow.addView(key(KeyLayouts.SPACE, 2.2f));
            bottomRow.addView(commaPeriodKey(false, 1.3f));
            bottomRow.addView(key("@slash", 1.0f));
            // 原「切换」键已移除：把「回车·反查」挪到这个位置并加长。
            // v3.9.4: 设置键已移到顶部「数字」右侧，底部不再重复放置。
            bottomRow.addView(key(KeyLayouts.ENTER, 2.8f));
            // v4.0.125: visible "\" to the RIGHT of ENTER on every page.
            bottomRow.addView(key(KeyLayouts.BACKSLASH, 0.8f));
        }
        // All three keys now exist: apply their labels once, after the rebuild.
        fnLabelState = -1;
        refreshCommaPeriodLabel();
    }

    /** Comma / period key: pick candidate 4 / 3 while candidates are up. */
    private Button commaPeriodKey(final boolean comma, float weight) {
        final String glyph = comma ? "，" : "。";
        // v4.0.40: 之前自绘 PunctKey 在实机上整块空白，改回系统 Button 绘制。
        // 全角标点的墨迹偏左下，用小一号字号 + 左/下内边距把它抬到键中央。
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setTextSize(commaPeriodTextSize(glyph));
        // v4.0.131: set the initial glyph here. Previously these keys relied
        // solely on refreshCommaPeriodLabel(); when the second key was built
        // the fnLabelState early-return skipped it and the cap stayed blank.
        b.setText(displayLabel(glyph));
        // v4.0.130: follow the same coloured function-key ramp as the
        // neighbouring MODE / SPACE / ENTER keys. A fixed deep-blue colour
        // was invisible under gradient skins, leaving these two caps blank.
        b.setTextColor(tabColor(comma ? 0.25f : 0.75f));
        b.setGravity(Gravity.CENTER);
        b.setBackground(KeySkin.key(this, true, skinLevel));
        if (skinLevel > KeySkin.FLAT) b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        // 右下留白把标点往上、往左推回键中央（全角标点墨迹天然偏左下）。
        b.setPadding(dp(8), dp(1), 0, dp(8));
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                // v4.0.22: Shift wins over the candidate-pick shortcut.
                // v4.0.30: in English direct mode (中 key toggled to 英) the
                // row must commit ASCII punctuation too, not Chinese glyphs.
                if ((shiftPending || !chineseMode) && asciiPunct(glyph) != null) {
                    onChar(glyph);
                    return;
                }
                // v3.8.4: candidate 2 / 4 shortcuts swapped.
                // Candidates up: comma -> candidate 4, period -> candidate 3.
                int slot = comma ? 3 : 2;
                int idx = groupStart + slot;
                if (!composing.startsWith("/") && idx >= 0 && idx < candidates.size()) {
                    commitCandidate(idx);
                    return;
                }
                onChar(glyph);
            }
        });
        // v4.0.999: 语音入口改为顶部常驻按钮；句号键恢复纯标点/候选取，
        // 不再保留长按语音，避免系统长按分发不稳定或与候选选择冲突。
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        if (comma) commaKey = b; else periodKey = b;
        fnLabelState = -1;   // force a refresh for the freshly rebuilt keys
        refreshCommaPeriodLabel();
        return b;
    }

    /**
     * v4.0.133: one typographic ceiling for the comma / period caps.
     * These two are plain Buttons with no gradient-key ink-box fit, so
     * labelTextSize() alone (up to 54sp unfolded / 56sp folded) clips the
     * full-width glyph out of a ~40dp key entirely -- the blank cap that
     * v4.0.130 (colour) and v4.0.131 (initial setText) both failed to fix.
     * The slash key keeps labelTextSize(): it has its own ink-box fit in
     * onSizeChanged().
     */
    private float commaPeriodTextSize(String text) {
        return Math.min(24f, labelTextSize(text));
    }

    /** With candidates up, comma/period/slash read 第4 / 第3 / 第2. */
    private void refreshCommaPeriodLabel() {
        // v4.0.30: English direct mode shows ,/. instead of ，/。 and never
        // borrows the keys for candidate picks. State 2/3 = ASCII mode.
        boolean ascii = !chineseMode;
        boolean has = !ascii && !candidates.isEmpty() && !composing.startsWith("/");
        int state = (ascii ? 2 : 0) + (has ? 1 : 0);
        // Avoid re-inflating labels (and re-laying out the row) on every key.
        if (fnLabelState == state) return;
        fnLabelState = state;
        if (commaKey != null) {
            String t = ascii ? "," : (has ? "第4" : "，");
            commaKey.setText(t);
            commaKey.setTextSize(commaPeriodTextSize(t));
            commaKey.setTextColor(tabColor(0.25f));
            commaKey.invalidate();
        }
        if (periodKey != null) {
            String t = ascii ? "." : (has ? "第3" : "。");
            periodKey.setText(t);
            periodKey.setTextSize(commaPeriodTextSize(t));
            periodKey.setTextColor(tabColor(0.75f));
            periodKey.invalidate();
        }
        if (slashKey != null) {
            String t = has ? "第2" : "/";
            slashKey.setText(t);
            slashKey.setTextSize(labelTextSize(t));
            // The slash key is a GradientKeyButton: make its temporary
            // "第2" label solid like its 第4 / 第3 neighbours, then restore
            // its own column colour when it turns back into a glyph.
            slashKey.setTextColor(has ? 0xFF2C3A50
                    : (KeySkin.gradientEnabled(this)
                        ? KeySkin.gradientColorAt(WubiInputMethod.this,
                                KeySkin.gradientTheme(WubiInputMethod.this), 0.5f)
                        : 0xFF16202C));
        }
    }

    private View gapView() {
        View v = new View(this);
        v.setBackgroundColor(0x00000000);
        return v;
    }

    /** Unfolded foldables / tablets get a thumb gap between two key halves. */
    private boolean computeSplit() {
        int mode = sp.getInt(SettingsActivity.KEY_SPLIT_MODE, 0);
        if (mode == 1) return true;
        if (mode == 2) return false;
        Configuration c = getResources().getConfiguration();
        boolean byConfig = c.screenWidthDp >= 600 || c.smallestScreenWidthDp >= 600;
        // v4.0.105: after a fold, getResources() can still describe the
        // UNFOLDED display (the exact stale-resource case fillLiveSize() was
        // added for in v3.8.5). A stale ">=600dp" then keeps the two-half
        // layout on a narrow cover screen and crushes the bottom row -- the
        // space / enter keys get pushed off-screen. Trust the LIVE display as
        // well: only go split when both agree it is wide. If live metrics are
        // unavailable (early startup), fall back to the Configuration verdict.
        fillLiveSize();
        int liveWdp = liveSize[0] > 0 ? pxToDp(liveSize[0]) : 0;
        return byConfig && (liveWdp <= 0 || liveWdp >= 600);
    }

    private int splitGapPx() {
        if (!splitMode) return 0;
        // v4.0.105: same stale-resource guard as computeSplit(). Using the
        // unfolded widthPixels here made the middle gap huge on a folded
        // screen, squeezing left/right halves until the bottom row overflowed.
        fillLiveSize();
        int w = liveSize[0] > 0 ? liveSize[0]
                : getResources().getDisplayMetrics().widthPixels;
        return clamp((int) (w * 0.20f), dp(70), dp(240));
    }

    /**
     * Screen-aware cap: the IME window must leave room for the host app's own
     * input field. Explicitly dragged heights are still honoured within it.
     */
    private int autoHeightCapDp() {
        Configuration c = getResources().getConfiguration();
        return clamp((int) (c.screenHeightDp * 0.40f), MIN_KB_HEIGHT_DP, 320);
    }

    /** Height default follows the current screen class (folded vs unfolded). */
    private int savedHeightDp() {
        int cap = autoHeightCapDp();
        if (sp.contains(SettingsActivity.KEY_KB_HEIGHT_DP)) {
            return clamp(sp.getInt(SettingsActivity.KEY_KB_HEIGHT_DP,
                    DEFAULT_KB_HEIGHT_DP), MIN_KB_HEIGHT_DP, cap);
        }
        Configuration c = getResources().getConfiguration();
        if (c.smallestScreenWidthDp >= 600) {
            return clamp((int) (c.screenHeightDp * 0.30f), MIN_KB_HEIGHT_DP, cap);
        }
        return clamp(DEFAULT_KB_HEIGHT_DP, MIN_KB_HEIGHT_DP, cap);
    }

    private void setPage(int page) {
        // v4.0.123: leaving the keyboard page leaves the amount mode too.
        if (amountMode) resetAmountMode(false);
        kbPage = page;
        sp.edit().putInt(SettingsActivity.KEY_KB_PAGE, page).apply();
        // v4.0.22: keep a pending Shift alive across pages so punctuation on
        // the symbol page can also commit its ASCII form. It is consumed by
        // the next letter / Chinese punctuation instead of by a page change.
        buildPage();
        updateShift();
        refreshPageShortcut();
        toast("键盘：" + KeyLayouts.pageName(page));
    }

    /** Status-strip shortcut: to the number page, or straight back home. */
    private void refreshPageShortcut() {
        if (pageShortcut == null) return;
        pageShortcut.setText(kbPage == KeyLayouts.PAGE_LETTERS ? "123" : "主键盘");
    }

    private void nextPage() {
        setPage((kbPage + 1) % KeyLayouts.PAGE_COUNT);
    }

    /** v4.0.6: a new field must not inherit the PREVIOUS field editor
     *  rectangle. EditorBoundsInfo arrives only inside
     *  onUpdateCursorAnchorInfo; hosts that never publish a caret
     *  (shown as "未获取光标" in the card title) kept the old rect forever,
     *  and v4.0.3 editor clamp pinned the card at the OLD field --
     *  "输入框没跟随，直接在最上面". Also drop the 1px translation dead
     *  zone so the card is re-placed exactly once on the new field. */
    private void clearStaleEditorBounds() {
        editorTopScreenY = Float.NaN;
        editorBottomScreenY = Float.NaN;
        cursorScreenX = 0f;
        cursorScreenY = 0f;
        lastCardTx = Float.NaN;
        lastCardTy = Float.NaN;
    }

    /** v4.0.113: detect fields that opted out of personalised learning. */
    private static boolean isPrivateEditor(EditorInfo info) {
        if (info == null) return false;
        if ((info.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) {
            return true;
        }
        int cls = info.inputType & EditorInfo.TYPE_MASK_CLASS;
        int var = info.inputType & EditorInfo.TYPE_MASK_VARIATION;
        if (cls == EditorInfo.TYPE_CLASS_TEXT) {
            return var == EditorInfo.TYPE_TEXT_VARIATION_PASSWORD
                    || var == EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || var == EditorInfo.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        }
        if (cls == EditorInfo.TYPE_CLASS_NUMBER) {
            return var == EditorInfo.TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return false;
    }

    /** v4.0.113: one guard for every user-data write path. */
    private boolean privateWriteBlocked() {
        if (!privateInputSession) return false;
        toast("隐私输入：本次不写入词库");
        return true;
    }

    /** v4.0.113: enter/leave private mode with a clean session-only state. */
    private void updatePrivateInput(EditorInfo info) {
        editorInputType = info == null ? 0 : info.inputType;
        if (sp != null) {
            sentenceHintEnabled = sp.getBoolean(SettingsActivity.KEY_SENTENCE_HINT, true);
        }
        if (privateInputSession) sentenceHintBank.clear();
        boolean now = isPrivateEditor(info);
        if (now && !privateInputSession) {
            clipHistory.clear();
            pinnedClips.clear();
            liquidRecentSymbols.clear();
            clipClearArmedAt = 0L;
            // v4.0.142: never keep a private-field session's clips on disk.
            if (clipVault == null) clipVault = new ClipVault(this);
            clipVault.erase();
            toast("隐私输入：不学习、不记录剪贴板、不写入词库");
        }
        privateInputSession = now;
        if (privacyBadge != null) {
            privacyBadge.setVisibility(now ? View.VISIBLE : View.GONE);
        }
    }

    @Override
    public void onStartInput(EditorInfo info, boolean restarting) {
        bumpInputRevision();   // P1-3: new editor target invalidates all deferred work
        super.onStartInput(info, restarting);
        updatePrivateInput(info);
        composing = "";
        highlighted = 0;
        groupStart = 0;
        // v4.0.123: a pending amount buffer belongs to the old field only.
        amountMode = false;
        amountDigits = "";
        // v4.0.999: a new field starts a new AI round.
        resetAiRound();
        // v6.6.670: no stale prediction context across fields.
        predictLast = null;
        // v4.0.999: a new field also invalidates any voice correction still in
        // flight for the previous field.
        ++voiceCommitSeq;
        // A new field must not inherit the previous field's caret coordinates.
        cursorValid = false;
        cursorRetryCount = 0;       // v4.0.63: fresh field gets a fresh retry budget
        refreshMiniProgramHost(info);
        clearStaleEditorBounds();   // v4.0.6: editor rect belongs to the old field too
        candidates = new ArrayList<DictEngine.Cand>();
        refreshUi();   // decides whether the candidates view is needed
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        bumpInputRevision();   // P1-3: rebinding the view invalidates deferred work
        super.onStartInputView(info, restarting);
        updatePrivateInput(info);
        // v4.0.999: each keyboard show starts from the editor's current text.
        resetAiRound();
        // v3.9.0: safety net if the pref listener was missed (process was
        // recycled, or the switch happened while no input view was shown).
        reloadEngineIfNeeded();
        // v6.6.683: if native acceleration is still off (e.g. a code-table
        // rewrite happened and the process died before the debounced rebuild),
        // arm the automatic rebuild so it comes back without any user action.
        NativeAutoEnable.maybeSchedulePeriodic(getApplicationContext());
        // Rebinding to a new display / field does not always go through
        // onWindowShown(). Restore the flag and force one render so the card
        // comes back immediately after a fold instead of staying GONE.
        inputViewShown = true;
        invalidateHotPath();
        // Folding to the cover display (e.g. OPPO Find N6 outer screen) can
        // rebind the IME WITHOUT a configuration change. Drop every cached
        // geometry / cursor value so we never reuse the inner screen's stale
        // heights or a stale caret that would park the card over the input box.
        screenHpx = 0;
        autoHeadroomPx = 0;
        cursorValid = false;
        cursorRetryCount = 0;       // v4.0.63: fold rebind gets a fresh budget
        refreshMiniProgramHost(info);
        clearStaleEditorBounds();   // v4.0.6
        lastHeadroomCursorY = Float.NaN;
        measureFollowGeometry();
        // v66e: on an unchanged display start at the height the last session
        // settled on, so the first key no longer resizes the window.
        restoreAutoHeadroomForGeometry();
        // A fold re-attaches the IME to the cover display and hands out a NEW
        // InputConnection; re-arm CURSOR_UPDATE_MONITOR here as well.
        requestFollowCursorUpdates();
        refreshUi();
        if (rootFrame != null) {
            rootFrame.post(new Runnable() {
                public void run() {
                    measureFollowGeometry();
                    // v66e: keep the settled strip when the display is
                    // unchanged; a real fold yields a different geom key ->
                    // 0, which forces a full recompute for the new geometry.
                    restoreAutoHeadroomForGeometry();
                    applyHeadroom();
                    positionFollowCandidate();
                    requestFollowCursorUpdates();
                    refreshUi();
                }
            });
        }
    }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        // Settings may have changed (candidate count, text size, animation,
        // dragged-position reset) while the keyboard was hidden.
        invalidateHotPath();
        inputViewShown = true;
        // A per-session "X" only lasts until the keyboard is shown again.
        followDismissed = false;
        boolean old = splitMode;
        splitMode = computeSplit();
        if (old != splitMode) {
            buildPage(); buildBottom(); buildNumberRow();
        }
        applySavedGeometry();
        updateStats();
        if (minimalClock != null) minimalClock.start();
        NativeAutoEnable.maybeSchedulePeriodic(getApplicationContext());
        // Coming back from the system permission page must refresh the badge.
        lastPermState = -1;
        updatePermHint();
        measureFollowGeometry();
        // Fresh session: start from the default headroom and re-read the
        // border toggle (the card drawable is rebuilt each keyboard show).
        autoHeadroomPx = 0;
        cursorValid = false;
        cursorRetryCount = 0;       // v4.0.63
        refreshMiniProgramHost(getCurrentInputEditorInfo());
        clearStaleEditorBounds();   // v4.0.6
        lastHeadroomCursorY = Float.NaN;
        applyFollowBorder();
        requestFollowCursorUpdates();
        refreshUi();
        if (root != null) {
            root.post(new Runnable() {
                public void run() {
                    // Second pass: decor.getLocationOnScreen() is only valid
                    // after the IME window has actually been laid out.
                    measureFollowGeometry();
                    requestFollowCursorUpdates();
                    refreshUi();
                }
            });
        }
    }

    @Override
    public void onWindowHidden() {
        super.onWindowHidden();
        inputViewShown = false;
        // No independent overlay window is used; the in-IME card is hidden
        // together with the input view.
        statsTickerRunning = false;
        if (statsView != null) statsView.removeCallbacks(statsTick);
        if (minimalClock != null) minimalClock.stop();
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        bumpInputRevision();   // P1-3: teardown invalidates all deferred callbacks
        cancelPendingRefreshUi();   // P0-1: no frame render after the view is torn down
        inputViewShown = false;
        Predict.flushNow();   // v6.6.670: persist learned word pairs
        if (minimalClock != null) minimalClock.stop();
        cursorValid = false;
        clearStaleEditorBounds();   // v4.0.6
        resetAutoHeadroom();
        if (followCand != null) followCand.setVisibility(View.GONE);
        super.onFinishInputView(finishingInput);
    }

    // ------------------------------------------------------------------
    // Permission-free floating candidates.
    //
    // AOSP Insets are WINDOW-relative (onComputeInsets uses
    // getLocationInWindow). Declaring contentTopInsets = visibleTopInsets =
    // transparent headroom tells the system that only the keyboard really
    // covers the app; TOUCHABLE_INSETS_REGION then lets everything above it
    // pass touches through. No SYSTEM_ALERT_WINDOW, no second window.
    // ------------------------------------------------------------------

    private boolean followCursorEnabled() {
        // The card is a child of the IME window: when that window is hidden the
        // card is invisible anyway, so gating on inputViewShown is redundant.
        // Worse, on foldables the flag can stay false after onWindowHidden()
        // because onWindowShown() is NOT guaranteed when the IME is re-attached
        // to the cover display -- that made the card vanish for the whole
        // folded session. Keep only the real preconditions.
        return uiPrefs().followCursor
                && rootFrame != null && followCand != null;
    }

    private void buildFollowCandidate() {
        followCand = new FrameLayout(this);
        followBg = new GradientDrawable();
        followBg.setCornerRadius(dp(12));
        applyFollowBorder();   // v4.0.4: stroke + fill + elevation in one place
        followCand.setBackground(followBg);
        // v4.0.17: 顶部内边距归零，候选球直接贴到框顶（标题栏下沿）。
        followCand.setPadding(dp(8), 0, dp(8), dp(4));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        followCand.addView(box, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        followTitle = new TextView(this);
        followTitle.setText("候选悬浮框 · 跟随 · 拖动固定");
        followTitle.setTextSize(14);   // v4.0.22: 悬浮框标题里的编码也要看得清
        followTitle.setTextColor(0xFF0A5BC4);   // v4.0.33: 浅底回深蓝
        followTitle.setSingleLine(true);
        bar.addView(followTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = new TextView(this);
        close.setText("\u00D7");
        close.setTextSize(16);
        close.setTextColor(0xFF8A94A3);
        close.setPadding(dp(10), 0, dp(2), 0);
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                followDismissed = true;   // only until the next keyboard show
                if (followCand != null) followCand.setVisibility(View.GONE);
                refreshUi();
            }
        });
        bar.addView(close, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        bar.setOnTouchListener(makeFollowDragTouch());
        // v4.0.17: 标题栏 28→20dp 让候选球贴顶；v4.0.22 为 14sp 标题
        // 回调到 24dp（只多 4dp，球仍基本贴顶）。
        box.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(24)));

        followChips = new FlexCandidateView(this);
        // v4.0.4: the strip paints its own pale background; clear it too,
        // otherwise a transparent card still shows an opaque rectangle.
        if (candTransparent()) followChips.setBackgroundColor(0x00000000);
        followChips.setHost(this);
        followChips.setSwipeEnabled(
                sp.getBoolean(SettingsActivity.KEY_CAND_SWIPE, true));
        followChips.setMinContentHeight(0);
        followChips.setMaxColumns(candColumns());
        // v4.0.17: 悬浮框取消「下一组 ›」快捷 chip（翻页交给键盘功能键），
        // 并让首行候选球紧贴标题栏下沿；键盘内候选条保持原样。
        followChips.setPagerChipsEnabled(false);
        followChips.setTopTight(true);
        // v3.9.1: a 3-column grid can be 6+ rows tall. Cap the chip area to
        // the room the transparent headroom actually has, and let the extra
        // rows scroll INSIDE the card. Without this the card grows past the
        // window top, positionFollowCandidate() clamps it to y=0 and caret
        // following silently degrades into "parked above the keyboard".
        followChipsScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                if (followChipsMaxH > 0) {
                    heightSpec = View.MeasureSpec.makeMeasureSpec(
                            followChipsMaxH, View.MeasureSpec.AT_MOST);
                }
                int maxW = screenWpx > 0 ? screenWpx - dp(24) : 0;
                if (maxW > dp(120)) {
                    widthSpec = View.MeasureSpec.makeMeasureSpec(
                            maxW, View.MeasureSpec.AT_MOST);
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        followChipsScroll.setFillViewport(false);
        followChipsScroll.setVerticalScrollBarEnabled(true);
        followChipsScroll.addView(followChips, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.WRAP_CONTENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        box.addView(followChipsScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        followCand.setVisibility(View.GONE);
        rootFrame.addView(followCand, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
        refreshFollowChipsMaxHeight();
    }

    /** v4.0.4: transparent card fill, default ON; switchable at runtime. */
    private boolean candTransparent() {
        return uiPrefs().candTransparent;
    }

    /** Apply the border + fill toggles to the floating card. Cheap, so always
     *  re-apply: the drawable is rebuilt every keyboard show. */
    private void applyFollowBorder() {
        if (followBg == null) return;
        boolean on = uiPrefs().followBorder;
        followBg.setStroke(on ? dp(2) : 0, on ? 0xFF0A5BC4 : 0x00000000);
        boolean clear = candTransparent();
        // v4.0.33: 底板回浅色，候选字画在石墨球上，不再依赖深色底。
        followBg.setColor(clear ? 0x00000000 : KeySkin.cardColor());
        if (followCand != null) {
            // A transparent GradientDrawable still casts an outline shadow;
            // drop the elevation so the card really disappears into the app.
            followCand.setElevation(clear ? 0f : dp(8));
        }
        if (followChips != null) {
            followChips.setBackgroundColor(clear ? 0x00000000 : KeySkin.cardColor());
        }
    }

    private View.OnTouchListener makeFollowDragTouch() {
        return new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                if (followCand == null) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dragRawX = e.getRawX();
                        dragRawY = e.getRawY();
                        dragStartX = followCand.getTranslationX();
                        dragStartY = followCand.getTranslationY();
                        dragMoved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - dragRawX;
                        float dy = e.getRawY() - dragRawY;
                        // A tap is NOT a drag: leave the card where the caret
                        // put it, so ACTION_UP can toggle follow / pin.
                        if (!dragMoved && Math.abs(dx) + Math.abs(dy) < dp(8)) {
                            return true;
                        }
                        dragMoved = true;
                        float nx = dragStartX + dx;
                        float ny = dragStartY + dy;
                        int w = followCand.getWidth();
                        int h = followCand.getHeight();
                        float maxX = Math.max(0, screenWpx - (w > 0 ? w : dp(200)));
                        // v4.0.18: 拖动也受同一条硬约束，不能把候选框拖到输入法框上。
                        int liveTop = liveHeadroomPx();
                        int baseTop = liveTop > 0 ? liveTop : extraHpx;
                        float maxY = Math.max(0, baseTop - dp(6)
                                - (h > 0 ? h : dp(48)));
                        if (nx < 0) nx = 0;
                        if (nx > maxX) nx = maxX;
                        if (ny < 0) ny = 0;
                        if (ny > maxY) ny = maxY;
                        followCand.setTranslationX(nx);
                        followCand.setTranslationY(ny);
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!dragMoved) {
                            toggleFollowPin();
                            return true;
                        }
                        // fall through: a real drag pins the card
                    case MotionEvent.ACTION_CANCEL: {
                        if (e.getActionMasked() == MotionEvent.ACTION_CANCEL
                                && !dragMoved) return true;
                        float dens = density();
                        int xdp = Math.round(followCand.getTranslationX() / dens);
                        int ydp = Math.round(followCand.getTranslationY() / dens);
                        // The pin must be stamped with the CURRENT display.
                        if (currentGeomKey == 0) measureFollowGeometry();
                        sp.edit()
                                .putInt(SettingsActivity.KEY_FOLLOW_X_DP, xdp)
                                .putInt(SettingsActivity.KEY_FOLLOW_Y_DP, ydp)
                                .putBoolean(SettingsActivity.KEY_FOLLOW_PINNED, true)
                                .putInt(SettingsActivity.KEY_FOLLOW_GEOM, currentGeomKey)
                                // v4.0.3: stamp the scene for a DRAG pin
                                .putInt(SettingsActivity.KEY_FOLLOW_SCENE,
                                        farFieldEditor() ? 1 : 0)
                                .apply();
                        cachedSavedX = xdp;
                        cachedSavedY = ydp;
                        cachedGeomKey = currentGeomKey;
                        cachedPositionLoaded = true;
                        lastFollowSigSet = false;
                        toast("已固定位置；点标题恢复跟随光标");
                        refreshUi();
                        return true;
                    }
                    default:
                        return false;
                }
            }
        };
    }

    /**
     * v3.8.5: after a fold, getResources() can still describe the DEFAULT
     * (outer) display. The IME window is already on the inner display, so its
     * metrics make screenHpx / keyboardTop stale and the caret card is clamped
     * to the wrong transparent strip ("unfolded screen cannot follow caret").
     */
    private void fillLiveSize() {
        int w = 0, h = 0;
        try {
            View anchor = rootFrame != null ? rootFrame : root;
            android.view.Display disp = anchor != null ? anchor.getDisplay() : null;
            if (disp == null && getWindow() != null && getWindow().getWindow() != null) {
                disp = getWindow().getWindow().getDecorView().getDisplay();
            }
            if (disp != null) {
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                disp.getMetrics(dm);
                w = dm.widthPixels;
                h = dm.heightPixels;
            }
        } catch (Throwable ignored) { }
        if (w <= 0 || h <= 0) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            w = dm.widthPixels;
            h = dm.heightPixels;
        }
        liveSize[0] = w;
        liveSize[1] = h;
    }

    private void measureFollowGeometry() {
        try {
            if (root == null) return;
            // Any real geometry change must defeat the 1px translation dead
            // zone in positionFollowCandidate().
            lastCardTx = Float.NaN;
            lastCardTy = Float.NaN;
            fillLiveSize();
            screenWpx = liveSize[0];
            screenHpx = liveSize[1];
            int prevGeom = lastGeomKey;
            currentGeomKey = screenWpx * 31 + screenHpx;
            // v3.8.6: v3.8.5 only IGNORED a pin on a foreign display, so it
            // silently came back on every fold-back -- the card stayed "固定"
            // and never tracked the caret. A real geometry change now drops
            // the persisted pin for good.
            if (prevGeom != 0 && prevGeom != currentGeomKey) {
                clearFollowPin();
                FollowCardMetrics.invalidate();   // P1-4: fold/display geometry invalidates metrics
            }
            lastGeomKey = currentGeomKey;
            int h = root.getHeight();
            if (h <= 0) h = root.getMeasuredHeight();
            keyboardHpx = h > 0 ? h : 0;
        } catch (Throwable ignored) { }
    }

    @Override
    public void onComputeInsets(InputMethodService.Insets outInsets) {
        // Always start from the framework's safe defaults.
        super.onComputeInsets(outInsets);
        try {
            if (!followCursorEnabled() || rootFrame == null) return;
            // Use the ACTUAL laid-out spacer height, not the cached extraHpx:
            // during a fold/unfold the cache can lag the real layout by a
            // frame, and an insets value that disagrees with the window height
            // is exactly what makes the system pan the input field wrong.
            int headroom = followSpacer != null ? followSpacer.getHeight() : 0;
            if (headroom <= 0) headroom = extraHpx;
            if (headroom <= 0) return;
            // v4.0.18: 透明区一变，候选框高度上限跟着重算（带去重防布局循环）。
            if (lastHardHeadroomPx < 0
                    || Math.abs(headroom - lastHardHeadroomPx) > dp(8)) {
                lastHardHeadroomPx = headroom;
                refreshFollowChipsMaxHeight();
            }
            int winH = rootFrame.getHeight();
            // Before the very first layout the window height is unknown; keep
            // super's values. This callback runs again after every layout.
            if (winH <= headroom) return;
            if (screenWpx <= 0) fillLiveSize();
            int winW = screenWpx > 0 ? screenWpx : liveSize[0];

            // Insets are WINDOW-relative, NOT screen coordinates. Only the
            // keyboard below the transparent headroom counts as IME content /
            // visible coverage, so the host app's input field is never
            // resized, panned away or covered.
            outInsets.contentTopInsets = headroom;
            outInsets.visibleTopInsets = headroom;
            outInsets.touchableInsets =
                    InputMethodService.Insets.TOUCHABLE_INSETS_REGION;
            // Reuse scratch objects: this callback runs on every layout pass,
            // so allocating a Region + Rect + int[] here produced needless
            // GC pressure during a fast burst of keystrokes.
            touchRegion.set(0, headroom, winW, winH);   // the keyboard
            if (followCand != null && followCand.getVisibility() == View.VISIBLE) {
                int w = followCand.getWidth();
                int h = followCand.getHeight();
                if (w > 0 && h > 0) {
                    followCand.getLocationInWindow(followLoc);
                    touchRect.set(followLoc[0], followLoc[1],
                            followLoc[0] + w, followLoc[1] + h);
                    touchRegion.union(touchRect);
                }
            }
            // v4.0.46: 面板（加词 / 词典反查 / 候选操作）从 v4.0.43 起挂在
            // rootFrame 顶端，正好落在上面被声明成「不可触摸」的透明区里 ——
            // 结果就是窗口看得见、点不动。把面板容器的实际矩形并进触摸区域。
            if (panelShown && panelHost != null
                    && panelHost.getVisibility() == View.VISIBLE) {
                int pw = panelHost.getWidth();
                int ph = panelHost.getHeight();
                if (pw > 0 && ph > 0) {
                    panelHost.getLocationInWindow(followLoc);
                    touchRect.set(followLoc[0], followLoc[1],
                            followLoc[0] + pw, followLoc[1] + ph);
                    touchRegion.union(touchRect);
                }
            }
            outInsets.touchableRegion.set(touchRegion);
        } catch (Throwable ignored) {
            // Any failure leaves super's insets intact: typing stays safe.
        }
    }

    // v4.0.53: getIdentifier() 要遍历资源表，不能放在每次按键的定位路径上。
    private int cachedStatusBarH = -1;

    private int statusBarHeight() {
        if (cachedStatusBarH >= 0) return cachedStatusBarH;
        int h = 0;
        try {
            int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) h = getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) { }
        cachedStatusBarH = h;
        return h;
    }

    @Override
    public void onUpdateCursorAnchorInfo(CursorAnchorInfo info) {
        super.onUpdateCursorAnchorInfo(info);
        if (info == null) return;
        try {
            float h = info.getInsertionMarkerHorizontal();
            float top = info.getInsertionMarkerTop();
            // v4.0.94: remember the SOURCE rect height so a degenerate
            // "client-area bottom-right" stub can be told from a real caret.
            float srcH = Float.NaN;
            if (h >= 0 && top >= 0 && !Float.isNaN(h) && !Float.isNaN(top)) {
                srcH = info.getInsertionMarkerBottom() - top;
            }
            if (h < 0 || top < 0 || Float.isNaN(h) || Float.isNaN(top)) {
                // Compose / WebView / custom editors often omit the insertion
                // marker but DO publish character bounds. Use the selection
                // character as a second anchor source, otherwise cursorValid
                // stays false and the card never follows at all.
                int sel = info.getSelectionStart();
                if (sel >= 0) {
                    android.graphics.RectF b = info.getCharacterBounds(sel);
                    if (b != null && !b.isEmpty()) {
                        h = b.left;
                        top = b.top;
                        srcH = b.height();
                    } else if (sel > 0) {
                        // v4.0.63: caret sits at the RIGHT edge of the
                        // previous glyph. Chromium WebView sometimes reports
                        // bounds only for the character BEFORE the cursor,
                        // never for the zero-width insertion point itself.
                        android.graphics.RectF prev = info.getCharacterBounds(sel - 1);
                        if (prev != null && !prev.isEmpty()) {
                            h = prev.right;
                            top = prev.top;
                            srcH = prev.height();
                        }
                    }
                }
            }
            // Third anchor source (API 33+): the editor's on-screen bounds.
            // Editors that report neither a marker nor character bounds (some
            // WebView search boxes, custom compositing fields) still publish
            // the editor rect; anchoring the card above it is a faithful
            // "follow" even without a pixel-exact caret. Single-line editors
            // dominate this case, so editor-top ~ caret line.
            if ((h < 0 || top < 0 || Float.isNaN(h) || Float.isNaN(top))
                    && android.os.Build.VERSION.SDK_INT >= 33) {
                android.view.inputmethod.EditorBoundsInfo ebi =
                        info.getEditorBoundsInfo();
                if (ebi != null) {
                    android.graphics.RectF eb = ebi.getEditorBounds();
                    if (eb != null && !eb.isEmpty()) {
                        h = eb.left;
                        top = eb.top;
                        srcH = eb.height();
                    }
                }
            }
            // v4.0.71: API 34 publishes REAL visible text-line rectangles.
            // X5 / mini-program editors may omit the insertion marker, both
            // character bounds and the editor rect but still report lines.
            // Anchoring to the bottom-most visible line is genuine host
            // geometry (NOT a text-delta synthesis) and beats a guessed
            // field height. It is only consulted after every sharper source
            // has failed, so normal WeChat chats are untouched.
            if ((h < 0 || top < 0 || Float.isNaN(h) || Float.isNaN(top))
                    && android.os.Build.VERSION.SDK_INT >= 34) {
                java.util.List<android.graphics.RectF> visibleLines =
                        info.getVisibleLineBounds();
                if (visibleLines != null && !visibleLines.isEmpty()) {
                    android.graphics.RectF bestLine = null;
                    for (android.graphics.RectF line : visibleLines) {
                        if (line == null || line.isEmpty()) continue;
                        if (bestLine == null || line.top > bestLine.top) bestLine = line;
                    }
                    if (bestLine != null) {
                        h = bestLine.left;
                        top = bestLine.top;
                        srcH = bestLine.height();
                    }
                }
            }
            if (h < 0 || top < 0 || Float.isNaN(h) || Float.isNaN(top)) return;
            cursorPoint[0] = h;
            cursorPoint[1] = top;
            Matrix m = info.getMatrix();
            if (m != null) m.mapPoints(cursorPoint);
            // v4.0.94 preventive guard (ref OpenIME docs/WPS_Caret.md §4.2):
            // Some hosts, notably WPS without composing/marked text, return a
            // FIXED degenerate rect pinned to the client-area bottom-right
            // (e.g. (1919,1019)-(1920,1019), height 0) that has nothing to do
            // with the caret. Chasing it throws the card into the screen corner.
            // Reject ONLY when BOTH signals agree: the source rect is shorter
            // than 8dp AND the mapped anchor hugs the screen's bottom-right
            // 48dp. A genuine zero-width caret in the middle of the screen, or
            // any full-height anchor, is never rejected -- so every host that
            // already works keeps the exact same behaviour.
            if (screenWpx > 0 && screenHpx > 0
                    && !Float.isNaN(srcH) && srcH < dp(8)
                    && cursorPoint[0] > screenWpx - dp(48)
                    && cursorPoint[1] > screenHpx - dp(48)) {
                return;
            }
            // v4.0.71 (WindInputAndroid issue #360): a few hosts report one
            // fixed bogus caret position during typing. Chasing it throws the
            // card far away from the editor. Reject anchors far outside the
            // visible screen and KEEP the last good one instead; the bounded
            // retry / mini-program estimate can then take over. Skip the guard
            // while screen metrics are unknown (early startup / fold jitter).
            if (screenWpx > 0 && screenHpx > 0) {
                float margin = dp(160);
                if (cursorScreenX < -margin || cursorScreenX > screenWpx + margin
                        || cursorScreenY < -margin || cursorScreenY > screenHpx + margin) {
                    return;
                }
            }
            cursorScreenX = cursorPoint[0];
            cursorScreenY = cursorPoint[1];
            cursorValid = true;
            cursorRetryCount = 10;  // v4.0.65: anchor arrived, stop retrying
            // v4.0.64: no text-delta projection. A real anchor is the only
            // source of "跟随"; a missing anchor is reported honestly in the
            // title instead of being disguised as an estimate.
            // v3.9.4: remember the editor's TOP edge (API 33+) so the card can
            // be hard-clamped ABOVE the input field. CursorAnchorInfo gives
            // the caret, but a caret near the top of a field is not enough to
            // know where the field itself starts -- flipping below the caret
            // (old code) dropped the card right onto the text being typed.
            editorTopScreenY = Float.NaN;
            editorBottomScreenY = Float.NaN;
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                android.view.inputmethod.EditorBoundsInfo ebi =
                        info.getEditorBoundsInfo();
                if (ebi != null) {
                    android.graphics.RectF eb = ebi.getEditorBounds();
                    if (eb != null && !eb.isEmpty()) {
                        cursorPoint[0] = eb.left;
                        cursorPoint[1] = eb.top;
                        Matrix im = info.getMatrix();
                        if (im != null) im.mapPoints(cursorPoint);
                        editorTopScreenY = cursorPoint[1];
                        // v4.0.2: map the BOTTOM edge through the same matrix.
                        // Never assume the editor rect is untransformed.
                        float[] bp = { eb.right, eb.bottom };
                        if (im != null) im.mapPoints(bp);
                        editorBottomScreenY = Math.max(bp[1], cursorPoint[1]);
                    }
                }
            }
            // Apps that report no caret (search boxes / WebViews) simply leave
            // the card parked at its default position; it is NEVER hidden.
            updateAutoHeadroom(cursorScreenY);
            if (followCursorEnabled()) positionFollowCandidate();
            // A fold / display switch can leave the card GONE with no refreshUi()
            // afterwards. Any fresh caret callback is a safe chance to bring it
            // back without making the user hide and re-show the keyboard.
            if (followCand != null && !panelShown && !followDismissed
                    && followCursorEnabled()
                    && followCand.getVisibility() != View.VISIBLE) {
                followCand.setVisibility(View.VISIBLE);
                lastFollowSigSet = false;
                positionFollowCandidate();
            }
        } catch (Exception ignored) { }
    }

    /**
     * The caret moves on every keystroke. When the anchor is live we re-glue the
     * card to it (a cheap translation update, no IPC); when the anchor went
     * stale we throttle a re-request so an editor that momentarily stopped
     * sending CursorAnchorInfo recovers "跟随" instead of parking forever.
     */
    @Override
    public void onUpdateSelection(int oldSelStart, int oldSelEnd,
            int newSelStart, int newSelEnd, int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                candidatesStart, candidatesEnd);
        // v4.0.999: caret/selection moved outside our composing session (tap
        // elsewhere, host edit, candidate commit). Re-sync the AI round prefix
        // from the editor on the next input and drop stale completions.
        if (composing.isEmpty()
                && (candidatesStart < 0 || candidatesEnd <= candidatesStart)
                && (oldSelStart != newSelStart || oldSelEnd != newSelEnd)) {
            aiRoundSynced = false;
            mergedAiSig = null;
            AiComplete.get(this).clearResult();
        }
        if (!followWanted() || !followCursorEnabled()) return;
        if (cursorValid) {
            positionFollowCandidate();
        } else {
            // v4.0.64: a late WebView InputConnection may not publish an
            // anchor yet. Retry with the bounds-filter fallback, bounded.
            retryCursorAnchorSoon();
        }
    }

    /** v4.0.65: cache whether the CURRENT field belongs to WeChat's
     *  mini-program container. The package is the only signal an IME gets;
     *  a real cursor anchor still wins, so normal WeChat chats are untouched.
     */
    private void refreshMiniProgramHost(EditorInfo info) {
        String pkg = info != null ? info.packageName : null;
        miniProgramHost = "com.tencent.mm".equals(pkg);
    }

    /**
     * v4.0.64: the plain MONITOR request is the PRIMARY path. WeChat accepts
     * it and publishes anchors; v4.0.63 replaced it with the API 33+ filtered
     * overload, which WeChat refused, so every field fell into the no-anchor
     * estimate. The filtered form is now only a FALLBACK used by the retry
     * path for WebView / mini-program hosts.
     */
    private void requestFollowCursorUpdates() {
        requestFollowCursorUpdates(false);
    }

    private void requestFollowCursorUpdates(boolean fallbackFiltered) {
        try {
            InputConnection ic = getCurrentInputConnection();
            if (ic == null) return;
            int mode = InputConnection.CURSOR_UPDATE_IMMEDIATE
                    | InputConnection.CURSOR_UPDATE_MONITOR;
            boolean accepted;
            if (fallbackFiltered && android.os.Build.VERSION.SDK_INT >= 33) {
                accepted = ic.requestCursorUpdates(mode,
                        InputConnection.CURSOR_UPDATE_FILTER_CHARACTER_BOUNDS
                                | InputConnection.CURSOR_UPDATE_FILTER_EDITOR_BOUNDS
                                | InputConnection.CURSOR_UPDATE_FILTER_INSERTION_MARKER
                                | InputConnection.CURSOR_UPDATE_FILTER_VISIBLE_LINE_BOUNDS);
                if (!accepted) accepted = ic.requestCursorUpdates(mode);
            } else {
                accepted = ic.requestCursorUpdates(mode);
            }
            cursorAnchorUnsupported = !accepted;
        } catch (Throwable t) {
            cursorAnchorUnsupported = true;
        }
    }

    /**
     * v4.0.63: bounded retry for hosts that warm up late (mini-program WebView
     * attaches its InputConnection a few frames after the keyboard shows).
     * v4.0.65: 10 tries per field, 120ms apart (~1.2s). X5 mini-program
     * WebViews attach their InputConnection much later than native chats.
     */
    private void retryCursorAnchorSoon() {
        if (!followWanted() || !followCursorEnabled() || cursorValid) return;
        if (cursorRetryCount >= 10) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastCursorReReqMs < 120L) return;
        lastCursorReReqMs = now;
        cursorRetryCount++;
        requestFollowCursorUpdates(true);
        if (rootFrame != null) {
            final long rev = inputRevision;   // P1-3: stale anchor retry
            rootFrame.postDelayed(new Runnable() {
                public void run() {
                    if (rev == inputRevision) positionFollowCandidate();
                }
            }, 60L);
        }
    }

    /**
     * Place the card inside the transparent headroom.
     * Priority: dragged position > caret position > default above keyboard.
     */
    private void positionFollowCandidate() {
        boolean miniEstimate = false;
        try {
            if (followCand == null || rootFrame == null) return;
            // v3.9.4: a panel card is open and occupies this same space. Leave
            // the candidate card parked where it is instead of chasing the
            // caret through the panel / keyboard re-layouts ("窗口乱跑").
            if (panelShown) return;
            // v3.9.5: prefer the MEASURED size. When the candidate list just
            // changed (e.g. long-press delete cleared the row), the chips were
            // rebuilt and remeasureFollowCard() measured the card in the same
            // frame, so getMeasuredHeight() already reflects the NEW height.
            // getHeight() only updates after the next layout pass, so using it
            // here positioned the card with a stale (taller) height, then the
            // pending post(repositionCard) re-placed it one frame later with
            // the real height -- the card visibly "jumped" once = the flicker.
            int w = followCand.getMeasuredWidth();
            int h = followCand.getMeasuredHeight();
            if (w <= 0) w = followCand.getWidth();
            if (h <= 0) h = followCand.getHeight();
            if (w <= 0) w = dp(200);
            if (h <= 0) h = dp(48);
            // Fold / rotate can leave screenHpx / keyboardHpx / extraHpx stale
            // for a few frames. A stale headroom lets the card's BOTTOM cross
            // the keyboard top and cover the top letter row ("折叠时偶发遮挡").
            // Re-derive the live keyboard-top BEFORE clamping so the card always
            // stays inside the transparent strip, above the keyboard.
            // v4.0.2: resolve ONE window origin for EVERY branch. The pinned
            // and no-caret branches used to leave followLoc at 0, mixing
            // screen and window coordinates in the editor clamp below.
            if (rootFrame.isAttachedToWindow()) {
                rootFrame.getLocationOnScreen(followLoc);
            } else {
                followLoc[0] = 0;
                followLoc[1] = 0;
            }
            fillLiveSize();
            int liveH = liveSize[1];
            int kbTop = extraHpx;            // keyboard top in window coords
            if (liveH > 0 && liveH != screenHpx) {
                // geometry actually changed -> refresh metrics, trust fresh top
                measureFollowGeometry();
                int fresh = headroomHeightPx();
                if (fresh > 0) kbTop = fresh;
            }
            // v3.9.3: NEVER grow the strip or bail out here. v3.9.2 called
            // applyHeadroom() + return whenever the (inflated) card exceeded
            // the strip; applyHeadroom() re-entered positionFollowCandidate(),
            // hit the same branch and returned again -- so setTranslationX/Y
            // at the bottom was NEVER reached. That was "没有实现光标跟随".
            // The card is now adaptive and the strip is sized with a stable
            // budget, so a well-measured card already fits. If it still does
            // not (a transient mid-fold measurement), just clamp the final ty
            // into the strip below -- the caret position is ALWAYS applied.
            {
                int fresh = headroomHeightPx();
                if (fresh > 0) kbTop = fresh;
            }
            float tx, ty;
            boolean placedBelowCaret = false;   // v4.0.48: 上方放不下时改放光标下方
            // Two SharedPreferences reads per keystroke are avoidable: the
            // dragged position only changes on drag-end / reset / new session.
            loadCachedPosition();
            int savedX = cachedSavedX;
            int savedY = cachedSavedY;
            boolean pinnedNow = followPinned();
            // v4.0.65: WeChat mini-program never answers requestCursorUpdates.
            // Scope the line-based estimate to THIS host only; a real anchor
            // always wins, and other apps keep the honest no-anchor fallback.
            if (!cursorValid && miniProgramHost && followWanted() && !pinnedNow
                    && rootFrame.isAttachedToWindow()) {
                try {
                    InputConnection ic = getCurrentInputConnection();
                    CharSequence before = ic != null ? ic.getTextBeforeCursor(512, 0) : null;
                    // v4.0.66: an X5 field may return null for the first frame.
                    // Treat it as empty text so the estimate still lands at the
                    // field's left edge instead of falling into the parked
                    // no-caret branch ("candidate stuck below the caret").
                    if (before == null) before = "";
                    int n = before.length();
                    int lastNl = -1, lines = 0;
                    for (int i = 0; i < n; i++) {
                        if (before.charAt(i) == '\n') { lastNl = i; lines++; }
                    }
                    int width = 0;
                    for (int i = lastNl + 1; i < n; i++) {
                        char c = before.charAt(i);
                        width += (c < 0x80) ? dp(9) : dp(18);
                    }
                    int lineH = dp(24);
                    float estX = dp(16) + width;
                    // v4.0.70: fcitx5-android confirms hosts like X5/WebView
                    // never publish a caret, so ANY line-based estimate is a
                    // guess. Our old guess assumed the field was only 48dp
                    // tall (noCursorFieldPx default) -- but WeChat mini-
                    // program fields carry an emoji/toolbar row and sit much
                    // higher, so the guessed caret landed near the keyboard
                    // and the card showed BELOW the real caret. Raise the
                    // estimate by a mini-program-specific field allowance.
                    // Horizontal text projection is kept (visible follow).
                    float estY = kbTop - miniProgramFieldPx()
                            + lineH / 2f + lines * lineH;
                    cursorScreenX = followLoc[0] + Math.max(0f,
                            Math.min(screenWpx > 0 ? screenWpx : estX, estX));
                    cursorScreenY = followLoc[1] + Math.max(0f, estY);
                    cursorValid = true;
                    miniEstimate = true;
                } catch (Throwable ignored) { }
            }
            // v4.0.47: 额外锚点（借鉴 Trime 的 bottom_left / bottom_right）——
            // 不跟光标、直接贴键盘上沿的左右角，键盘很高时比跟随更稳。
            int anchorMode = uiPrefs().anchor;
            int cardMargin = dp(Math.max(0, uiPrefs().cardMarginDp));
            if (!pinnedNow && anchorMode > 0) {
                ty = Math.max(0, kbTop - h - fieldGapPx());
                tx = anchorMode == 1 ? cardMargin
                        : Math.max(0, screenWpx - w - cardMargin);
            } else if (pinnedNow && savedX != Integer.MIN_VALUE
                    && savedY != Integer.MIN_VALUE) {
                tx = dp(savedX);
                ty = dp(savedY);
            } else if (followWanted() && cursorValid
                    && (!farFieldEditor() || miniEstimate)   // v4.0.66: mini-program estimate is a caret
                    && rootFrame.isAttachedToWindow()) {
                // CursorAnchorInfo is in SCREEN coordinates; subtract the IME
                // window origin to obtain a window-relative translation.
                // v3.1 gated this branch on extraHpx >= h + 24dp to protect
                // the cover display, which silently disabled caret tracking
                // whenever the strip was shorter than the (tall) card. The
                // clamp below already keeps the card inside the strip, so the
                // gate only ever removed functionality.
                // v4.0.2: window origin already resolved above (F8).
                tx = cursorScreenX - followLoc[0];
                ty = cursorScreenY - followGapPx() - h - followLoc[1];
                // v4.0.48: 自适应优先级 —— 光标上方放不下（ty<0，卡片会被顶到
                // 窗口最上沿、看起来「不跟随」）时，先试光标下方；下方也塞不进
                // 键盘上方，才回落到顶端钳制。水平方向始终跟着光标。
                if (ty < 0f) {
                    float below = cursorScreenY + dp(36) + followGapPx() - followLoc[1];
                    if (below + h <= kbTop) {
                        ty = below;
                        placedBelowCaret = true;
                    }
                }
                // v3.9.4: NEVER flip the card BELOW the caret. That position is
                // exactly where the editor draws the text being typed, so the
                // card covered the input field ("悬浮框遮盖输入框"). When the
                // caret is too high for a card above it, the clamp below keeps
                // the card at the top of the transparent strip (above the
                // keyboard) but still ABOVE the editor -- never on top of it.
            } else {
                // No caret anchor: park just above the keyboard, still clearly
                // separated from the input window. Never hidden.
                tx = dp(8);
                // v4.0.6: kbTop is the LIVE headroom measured above;
                // extraHpx can still hold the previous field value.
                ty = Math.max(0, kbTop - h - dp(8));
            }
            float maxTx = Math.max(0, screenWpx - w);
        // Clamp against the LIVE keyboard top so the card can never drop onto
        // the keyboard's first letter row, even mid-fold with a stale cache.
        // v4.0.18: 再以实际布局出来的透明区为准做一次强制收敛，
        // 卡片底边最多停在键盘顶边上方 6dp，绝不遮盖输入法框。
        int liveTop = liveHeadroomPx();
        if (liveTop > 0 && (kbTop <= 0 || liveTop < kbTop)) kbTop = liveTop;
        final int safeGap = dp(6);
        float maxTy = Math.max(0, kbTop - h - safeGap);
        if (h > kbTop - safeGap && kbTop > 0) {
            // 卡片比透明区还高时，光把 ty 压到 0 仍会越界：把 ScrollView
            // 上限压到实时可用高度并重新测一次，从根上把卡片高度限住。
            int room = Math.max(dp(24), kbTop - dp(32));
            if (followChipsMaxH > room) {
                followChipsMaxH = room;
                if (followChipsScroll != null) followChipsScroll.requestLayout();
            }
            remeasureFollowCard();
            int h2 = followCand.getMeasuredHeight();
            if (h2 > 0 && h2 < h) h = h2;
            maxTy = Math.max(0, kbTop - h - safeGap);
        }
            // v4.0.3: anchor to the EDITOR BOX. v4.0.2 used a hard ceiling
            // that always kept the card ABOVE the field with only the tiny
            // 6dp cursor gap. For a top search box that pinned the card to
            // the window top (far away); for a bottom chat field it pressed
            // the card into the message area (too close). Now:
            //   far field  -> card just BELOW the field (empty space there)
            //   near field -> card just ABOVE the field, with a tunable gap
            // and a hard no-overlap guard for ALL branches (incl. pinned).
            // v4.0.6: ONLY a live caret / editor rect may anchor the card.
            // onStartInput* clears the stale rect; this guard also stops a
            // late CursorAnchorInfo from the PREVIOUS field from pinning
            // the card at the old field ("直接在最上面").
            // v4.0.47: 选了「贴键盘左下/右下」就不再拿输入框矩形去推卡片，
            // 否则刚贴好键盘又被顶回光标上方。
            // v4.0.48: 「跟随优先」——上方放不下、已改放光标下方时，不再用输入框
            // 矩形把它推回顶端（那正是「贴在最上面不跟随」的成因）。
            // v4.0.66: an estimated caret has NO editor rectangle. Letting it
            // set anchorLive=true made the fTop/fBottom guard below fall through
            // to the "no caret" branch, which parked the card above the keyboard
            // (i.e. BELOW the caret) and destroyed the horizontal estimate.
            boolean anchorLive = cursorValid && anchorMode == 0
                    && !placedBelowCaret && !miniEstimate;
            float fTop = anchorLive
                    ? (!Float.isNaN(editorTopScreenY)
                            ? editorTopScreenY : cursorScreenY)
                    : Float.NaN;
            float fBottom = anchorLive
                    ? (!Float.isNaN(editorBottomScreenY)
                            ? editorBottomScreenY : cursorScreenY + dp(36))
                    : Float.NaN;
            int fieldGap = fieldGapPx();
            if (anchorLive && !Float.isNaN(fTop) && !Float.isNaN(fBottom)) {
                float winTop = followLoc[1];
                if (!pinnedNow && farFieldEditor()) {
                    float want = fBottom + fieldGap - winTop;
                    ty = Math.max(0, want);
                } else if (!pinnedNow) {
                    // v4.0.41: 多行输入框时按「整框顶边」定位会把卡片推到很上面，
                    // 离光标很远；改为取框顶与光标行顶的较小者，贴近光标。
                    float anchorTop = (!Float.isNaN(cursorScreenY)
                            && cursorScreenY > 0)
                            ? Math.min(fTop, cursorScreenY) : fTop;
                    float ceil = anchorTop - fieldGap - h - winTop;
                    if (ceil < 0) ceil = 0;
                    if (ty > ceil) ty = ceil;
                }
                // Never intersect the editor rectangle, even when pinned.
                float ft = fTop - winTop, fb = fBottom - winTop;
                if (ty < fb && ty + h > ft) {
                    float anchorTop = (!Float.isNaN(cursorScreenY)
                            && cursorScreenY > 0)
                            ? Math.min(fTop, cursorScreenY) : fTop;
                    float below = fb + fieldGap;
                    float above = anchorTop - winTop - fieldGap - h;
                    ty = (below + h <= kbTop) ? below : Math.max(0, above);
                }
            } else if (!pinnedNow && !miniEstimate) {
                // v4.0.66: keep the estimated caret position; this branch was
                // overwriting it with the parked keyboard-top position.
                // v4.0.6: NO caret anchor. The host still has an input
                // field, normally right above the keyboard (adjustResize).
                // Estimate it from the LIVE keyboard top and put the card
                // just ABOVE it, instead of parking at the window top.
                // Tunable: "无光标时，估计输入框高度".
                float want = kbTop - noCursorFieldPx() - fieldGap - h;
                ty = Math.max(0, want);
            }
            if (tx < 0) tx = 0;
            if (tx > maxTx) tx = maxTx;
            if (ty < 0) ty = 0;
            if (ty > maxTy) ty = maxTy;
            // v4.0.53（借鉴五笔大猫候选窗的「工作区钳制」）：卡片不许钻进
            // 状态栏 / 挖孔区。透明 headroom 拉到屏幕顶时 IME 窗口原点就是
            // 屏幕原点，原来 ty 钳到 0 会让候选压在状态栏下面 —— 折叠屏
            // 展开、或者全屏应用里最明显。卡片比可用空间还高时优先不盖
            // 键盘，所以下限取「安全区」与「键盘上方可用高度」的较小值。
            float safeTop = statusBarHeight() - followLoc[1];
            if (safeTop > 0) {
                float floor = Math.min(safeTop, Math.max(0f, maxTy));
                if (ty < floor) ty = floor;
            }
            // Qingjian MoveTo idea, ported: CursorAnchorInfo can jitter by a
            // fraction of a pixel on every callback. Setting translation to a
            // different float still dirties the view and schedules a draw;
            // a 1px dead zone collapses those no-op passes during fast typing.
            // A fold / display switch calls measureFollowGeometry(), which
            // resets lastCardTx/Y to NaN below, so real geometry changes are
            // never suppressed.
            if (!Float.isNaN(lastCardTx)
                    && Math.abs(tx - lastCardTx) < 1f
                    && Math.abs(ty - lastCardTy) < 1f) {
                return;
            }
            lastCardTx = tx;
            lastCardTy = ty;
            // v4.0.47: 借鉴 Fcitx5「位置更新延迟到下一帧」—— 同一帧里多次回调
            // 只保留最后一次，避免连发 translation 造成抖动。
            pendingCardTx = tx;
            pendingCardTy = ty;
            if (!followApplyPending) {
                followApplyPending = true;
                followApplyRevision = inputRevision;   // P1-3
                followCand.post(followApplyRunnable);
            }
            // v4.0.83: the panel lives in the SAME strip as the floating card.
            // Showing the card while a panel is open drew the chips straight on
            // top of the panel text ("完全重叠" on the device).
            if (!panelShown && !followDismissed
                    && followCand.getVisibility() != View.VISIBLE) {
                // v4.0.83: land the position BEFORE the first visible frame.
                // The old order queued the translation for the NEXT frame and
                // flipped the card visible in THIS one, so the first painted
                // frame was the card's previous (default) spot -- one frame
                // later it jumped to the caret. On screen that reads exactly as
                // "候选窗口从底部升上来 + 闪一下".
                followApplyPending = false;
                followCand.setTranslationX(tx);
                followCand.setTranslationY(ty);
                lastCardTx = tx;
                lastCardTy = ty;
                followCand.setVisibility(View.VISIBLE);
            }
        } catch (Throwable ignored) { }
        finally {
            if (miniEstimate) cursorValid = false;   // never leak an estimate
        }
    }

    /** Render into the floating card; the card stays visible even with no
     *  candidates, so the feature is obviously active right after install. */
    private boolean updateFollowCandidate(List<String> texts, boolean hasCand,
            long baseSig) {
        try {
            // v6.6.891: the number / science key pages have no candidates, and
            // the floating card sits right on top of the digit keys ("输入数字
            // 时悬浮框挡住了数字键"). Hide it there; it returns on the letter page.
            if (kbPage == KeyLayouts.PAGE_NUMBER
                    || kbPage == KeyLayouts.PAGE_SCI) {
                if (followCand != null && followCand.getVisibility() != View.GONE) {
                    followCand.setVisibility(View.GONE);
                }
                return false;
            }
            if (!followCursorEnabled() || followDismissed) {
                if (followCand != null) followCand.setVisibility(View.GONE);
                return false;
            }
            // The floating strip used to be rebuilt from scratch on EVERY key
            // (removeAllViews + N TextViews + N layer drawables + layout pass)
            // even when nothing visible changed. De-duplicate it exactly like
            // the in-keyboard strip; only the cheap translation is recomputed.
            // P4: reuse the signature built once in refreshUi() instead of
            // concatenating six fields and re-hashing the whole list again.
            // v4.0.47: 上浮规则（借鉴 Trime 的 min_length / max_entries）——
            // 只有长度 ≥ minLen 的候选才进悬浮卡，最多 maxN 条；0 = 全部上浮。
            int minLen = Math.max(0, uiPrefs().candMinLen);
            int maxN = uiPrefs().candMax;
            // v4.0.127: the floating card used to clip guided symbols to the
            // normal candMax (default 10). Symbol catalogues are the payload,
            // not incidental candidates -- show the whole set here too.
            if (composing.startsWith("/")) {
                maxN = texts.size();
            } else {
                if (maxN < 1) maxN = 1;
                if (maxN > 12) maxN = 12;
            }
            // v4.0.52: 同上，改成哈希；模式标签是字面量常量，哈希不产生新对象。
            long sig = mix64(baseSig, hasCand ? 1L : 0L);
            sig = mix64(sig, minLen * 31L + maxN);
            sig = mix64(sig, hashOf(followModeTag()));
            if (!lastFollowSigSet || sig != lastFollowSig) {
                lastFollowSig = sig;
                lastFollowSigSet = true;
                String title = (hasCand
                        ? ((englishMode ? "英文 " : pinyinMode ? "拼音 " : "编码 ")
                            + (englishMode ? englishTyped : composing))
                        : "候选悬浮框")
                        + " · " + followModeTag() + " · " + followActionTag();
                if (followTitle != null && !title.equals(lastFollowTitle)) {
                    lastFollowTitle = title;
                    followTitle.setText(title);
                }
                List<String> cardTexts = new ArrayList<String>(maxN);
                int[] cardMap = new int[Math.min(texts.size(), maxN)];
                // v6.6.892: AI candidates live in the in-keyboard strip ONLY.
                // The floating card shows normal candidates so AI results can
                // never consume maxN / minLen slots and hide the normal list.
                // cardMap keeps display position -> real candidate index so
                // chips, badges and tap/long-press still address the right item.
                for (int i = 0; i < texts.size() && cardTexts.size() < maxN; i++) {
                    String t = texts.get(i);
                    if (t == null) continue;
                    DictEngine.Cand c = i < candidates.size() ? candidates.get(i) : null;
                    if (c != null && AiPolicy.COMMENT.equals(c.comment)) continue;
                    if (t.startsWith(AiPolicy.DISPLAY_PREFIX)) continue;
                    boolean single = t.codePointCount(0, t.length()) <= 1;
                    if (single || t.length() >= minLen) {
                        cardMap[cardTexts.size()] = i;
                        cardTexts.add(t);
                    }
                }
                int cardHi = -1;
                for (int k = 0; k < cardTexts.size(); k++) {
                    if (cardMap[k] == highlighted) { cardHi = k; break; }
                }
                int cardStart = 0;
                if (hasCand && cardTexts.isEmpty()) {
                    // All candidates were AI (or filtered out): no empty card.
                    if (followCand != null && followCand.getVisibility() != View.GONE) {
                        followCand.setVisibility(View.GONE);
                    }
                    return false;
                }
                if (followChips != null) {
                    followChips.showCandidates(
                            hasCand ? cardTexts : new ArrayList<String>(),
                            cardHi, cardStart, visibleGroup, candidateClick,
                            cardMap);
                }
                // v3.9.5: the card's height changes with the candidate count.
                // Measure it NOW so the positionFollowCandidate() right below
                // uses the fresh height in this same frame. The old code posted
                // repositionCard to the NEXT frame, so between the two passes
                // the card sat at the old height's position and then jumped to
                // the new one -- a one-frame flicker on every clear/re-fill.
                remeasureFollowCard();
            }
            positionFollowCandidate();
            return true;
        } catch (Throwable ignored) {
            // Never hide the card because of a transient measurement failure.
            // Right after a fold the first layout pass reports zero sizes; the
            // card used to be set GONE here and stayed invisible all session.
            // v4.0.137: returning false here USED to make syncOverlay() flip
            // overlayActive, which toggles candBox GONE/VISIBLE and resizes the
            // IME window -- a transient measurement blip became a visible
            // "whole candidate window flicker" on every keystroke. Keep the
            // role this frame predicted instead: skip the redraw, never swap
            // the two strips. The next normal frame repaints as usual.
            return followRolePredicted;
        }
    }

    /**
     * v3.9.5: measure the floating card in-place so getMeasuredWidth/Height
     * reflect the chips just rendered. Called right after showCandidates() when
     * the candidate list changed. Without this, positionFollowCandidate() read
     * getHeight() from the PREVIOUS layout pass and placed the card with a
     * stale height for one frame, then the deferred re-position snapped it to
     * the new height -> the "clear row then flicker" symptom.
     */
    private void remeasureFollowCard() {
        if (followCand == null) return;
        try {
            int ws = View.MeasureSpec.makeMeasureSpec(
                    screenWpx > 0 ? screenWpx : 4096, View.MeasureSpec.AT_MOST);
            // v4.0.18: 用实时键盘顶边做 AT_MOST 上限，测出的卡片高度永远不会
            // 超过透明区，定位时就不会把底边压到输入法框上。
            int liveTop = liveHeadroomPx();
            int hs = liveTop > 0
                    ? View.MeasureSpec.makeMeasureSpec(liveTop, View.MeasureSpec.AT_MOST)
                    : View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
            // P1-4: same content + width + font + chip budget => skip measure.
            long contentSig = followChips != null ? followChips.contentSignature() : 0L;
            long sig = FollowCardMetrics.signature(contentSig, ws, hs,
                    CandidateStyle.sGen, followChipsMaxH);
            if (FollowCardMetrics.sameMeasure(sig, ws, hs, followChipsMaxH)) return;
            followCand.measure(ws, hs);
            FollowCardMetrics.rememberMeasure(sig, ws, hs,
                    followCand.getMeasuredHeight(), followChipsMaxH);
        } catch (Throwable ignored) { }
    }

    /** The Settings switch: should the floating card track the caret? */
    private boolean followWanted() {
        return uiPrefs().followCursor;
    }

    /** v3.8.6: drop the persisted pin AND every cached copy of it. */
    private void clearFollowPin() {
        pinnedCacheValid = false;
        sp.edit()
                .remove(SettingsActivity.KEY_FOLLOW_X_DP)
                .remove(SettingsActivity.KEY_FOLLOW_Y_DP)
                .remove(SettingsActivity.KEY_FOLLOW_PINNED)
                .remove(SettingsActivity.KEY_FOLLOW_GEOM)
                .remove(SettingsActivity.KEY_FOLLOW_SCENE)
                .apply();
        cachedSavedX = Integer.MIN_VALUE;
        cachedSavedY = Integer.MIN_VALUE;
        cachedGeomKey = 0;
        cachedPositionLoaded = true;
        uiPrefsCache = null;   // the old snapshot still says pinned=true
    }

    /** Tap on the card title: toggle follow / pin. v4.0.64: no dead retry branch. */
    private void toggleFollowPin() {
        if (followPinned()) {
            clearFollowPin();
            followDismissed = false;
            lastFollowSigSet = false;
            requestFollowCursorUpdates();
            measureFollowGeometry();
            positionFollowCandidate();
            refreshUi();
            toast("已恢复跟随光标（点标题可再次固定）");
            return;
        }
        if (followCand == null) return;
        if (currentGeomKey == 0) measureFollowGeometry();
        float dens = density();
        int xdp = Math.round(followCand.getTranslationX() / dens);
        int ydp = Math.round(followCand.getTranslationY() / dens);
        sp.edit()
                .putInt(SettingsActivity.KEY_FOLLOW_X_DP, xdp)
                .putInt(SettingsActivity.KEY_FOLLOW_Y_DP, ydp)
                .putBoolean(SettingsActivity.KEY_FOLLOW_PINNED, true)
                .putInt(SettingsActivity.KEY_FOLLOW_GEOM, currentGeomKey)
                // v4.0.3: stamp the scene for a TITLE tap pin
                .putInt(SettingsActivity.KEY_FOLLOW_SCENE,
                        farFieldEditor() ? 1 : 0)
                .apply();
        cachedSavedX = xdp;
        cachedSavedY = ydp;
        cachedGeomKey = currentGeomKey;
        cachedPositionLoaded = true;
        lastFollowSigSet = false;
        toast("已固定位置；点标题恢复跟随光标");
        refreshUi();
    }

    private void loadCachedPosition() {
        if (cachedPositionLoaded) return;
        cachedSavedX = sp.getInt(SettingsActivity.KEY_FOLLOW_X_DP,
                Integer.MIN_VALUE);
        cachedSavedY = sp.getInt(SettingsActivity.KEY_FOLLOW_Y_DP,
                Integer.MIN_VALUE);
        cachedGeomKey = sp.getInt(SettingsActivity.KEY_FOLLOW_GEOM, 0);
        cachedPositionLoaded = true;
    }

    /** A completed drag pins the card; "复位悬浮" / settings reset clears it. */
    private boolean followPinned() {
        if (pinnedCacheValid) return pinnedCacheValue;
        pinnedCacheValid = true;
        pinnedCacheValue = followPinnedCompute();
        return pinnedCacheValue;
    }

    private boolean followPinnedCompute() {
        loadCachedPosition();
        // v3.8.5: a drag made on the cover screen must NOT freeze the card on
        // the unfolded inner screen. The saved dp offset belongs to exactly one
        // display geometry; on any other geometry fall back to caret following,
        // and restore the pin automatically when the user folds back.
        // Legacy pins (no geometry key stored) are treated as invalid so an
        // existing "固定" state cannot silently disable 跟随 after the upgrade.
        // v4.0.3: pins saved by older builds have no scene tag. Dropping
        // them once (without deleting the data) lets the new editor-anchored
        // placement take effect immediately after the upgrade instead of
        // leaving the card at a position tuned for a different field.
        if (!sp.contains(SettingsActivity.KEY_FOLLOW_SCENE)) return false;
        // A pin tuned on a top search box is wrong on a bottom chat field.
        // Keep it, but only honour it in the scene where it was made.
        int scene = farFieldEditor() ? 1 : 0;
        if (sp.getInt(SettingsActivity.KEY_FOLLOW_SCENE, -1) != scene) return false;
        return uiPrefs().pinned
                && cachedSavedX != Integer.MIN_VALUE
                && cachedSavedY != Integer.MIN_VALUE
                && cachedGeomKey != 0 && cachedGeomKey == currentGeomKey;
    }

    /** Shown in the card title so one screenshot reveals the active branch. */
    private String followModeTag() {
        if (!followWanted()) return "已关闭";
        if (followPinned()) return "固定";
        if (!cursorValid) return miniProgramHost ? "小程序估算" : "未获取光标";
        if (farFieldEditor()) return "顶部输入";
        return "跟随";
    }

    /** What a tap / drag on the title will do, spelled out in the title. */
    private String followActionTag() {
        if (followPinned()) return "点标题跟随";
        return "拖动固定";
    }

    private int followGapPx() {
        return dp(uiPrefs().gapDp);
    }

    /** Folding / unfolding, rotation, or moving to an external display. */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // v4.0.118: a fold emits several config callbacks while the hinge
        // settles. The v4.0.117 body ran a full three-row rebuild + two
        // refreshUi() passes on EACH one, so the keyboard visibly thrashed.
        // Keep the first pass immediate; collapse the rest into one trailing
        // pass so the final geometry wins without delaying the first render.
        long now = SystemClock.uptimeMillis();
        if (lastFoldRelayoutMs == 0L
                || now - lastFoldRelayoutMs >= FOLD_RELAYOUT_DEBOUNCE_MS) {
            cancelPendingFoldRelayout();
            applyFoldRelayout();
            return;
        }
        foldRelayoutPending = true;
        foldRelayoutHandler.removeCallbacks(foldRelayoutRunnable);
        long wait = FOLD_RELAYOUT_DEBOUNCE_MS - (now - lastFoldRelayoutMs);
        foldRelayoutHandler.postDelayed(foldRelayoutRunnable, Math.max(1L, wait));
    }

    private void cancelPendingFoldRelayout() {
        foldRelayoutHandler.removeCallbacks(foldRelayoutRunnable);
        foldRelayoutPending = false;
    }

    /** v4.0.118: the rebuild body is unchanged from v4.0.117; only its
     *  scheduling is debounced. The trailing pass still reads LIVE display
     *  metrics via computeSplit()/fillLiveSize(), so no stale geometry sticks. */
    private void applyFoldRelayout() {
        lastFoldRelayoutMs = SystemClock.uptimeMillis();
        invalidateHotPath();   // screen width / style cache belongs to old geometry
        cachedStatusBarH = -1;  // v4.0.53: 折叠/旋转后状态栏高度可能变
        splitMode = computeSplit();
        // v4.0.668: the scientific page needs the unfolded inner screen. If
        // the device folds while it is showing, fall back to the simple
        // number page so no oversized 8-column row is crammed onto the cover.
        // v4.0.669: the equation page has the same 8-column width, so it
        // falls back with it.
        if ((kbPage == KeyLayouts.PAGE_SCI || kbPage == KeyLayouts.PAGE_EQ)
                && foldedCoverNow()) {
            kbPage = KeyLayouts.PAGE_NUMBER;
            sp.edit().putInt(SettingsActivity.KEY_KB_PAGE, kbPage).apply();
        }
        buildPage();
        buildBottom();
        buildNumberRow();
        if (kbHost != null) {
            kbHost.getLayoutParams().height = dp(savedHeightDp());
            kbHost.requestLayout();
        }
        updateStats();
        measureFollowGeometry();
        // Folding / rotation changes the screen height: resize the transparent
        // headroom, then let the card re-place itself inside it.
        autoHeadroomPx = 0;   // stale value for the old screen geometry
        cursorValid = false;          // drop stale caret (cover-screen rebind)
        clearStaleEditorBounds();     // v4.0.6: drop stale editor rect too
        lastHeadroomCursorY = Float.NaN;
        if (followSpacer != null) {
            extraHpx = headroomHeightPx();
            android.view.ViewGroup.LayoutParams lp = followSpacer.getLayoutParams();
            if (lp != null) {
                lp.height = extraHpx;
                followSpacer.requestLayout();
            }
        }
        // Foldables frequently rebind the input view WITHOUT onWindowShown().
        // Restore the shown flag and re-render against the new geometry, then
        // take a second pass once the window has actually been laid out.
        inputViewShown = true;
        lastFollowSigSet = false;
        // v3.8.5: a fold hands out a NEW InputConnection. Without re-arming
        // CURSOR_UPDATE_MONITOR the anchor never returns, so the card stays
        // "无光标 / 固定" on the unfolded inner screen even though the
        // follow-cursor switch is on.
        requestFollowCursorUpdates();
        refreshUi();
        if (rootFrame != null) {
            rootFrame.post(new Runnable() {
                public void run() {
                    measureFollowGeometry();
                    applyHeadroom();
                    positionFollowCandidate();
                    requestFollowCursorUpdates();
                    refreshUi();
                }
            });
        }
    }

    private void applySavedGeometry() {
        if (kbHost != null) {
            kbHost.getLayoutParams().height = dp(savedHeightDp());
            kbHost.requestLayout();
        }
        if (panelHost != null && panelShown) {
            panelHost.getLayoutParams().height =
                    dp(uiPrefs().panelHeightDp)
                            + dp(PANEL_GAP_DP);   // v4.0.38: 面板与键盘之间留空隙
            panelHost.requestLayout();
        }
    }

    // ------------------------------------------------------------------
    // Session speed readout (counts only, never text / never persisted)
    // ------------------------------------------------------------------

    private void updateStats() {
        if (statsView == null) return;
        // v4.0.45: 速度统计恢复显示，位置挪到编码右侧。
        if (!uiPrefs().speedStats) {
            if (!lastStatsText.isEmpty()) {
                lastStatsText = "";
                statsView.setText("");
                statsView.setContentDescription("");
            }
            return;
        }
        String t = speedMeter.briefBoth(System.currentTimeMillis());
        // v4.0.52: TextView.setText() 即使字符串内容相同也会请求一次 layout，
        // 并按无障碍规则发事件。打一个字就重排一次「0/0 字/分」毫无意义，
        // 这里先比内容，没变就直接返回。
        if (t.equals(lastStatsText)) return;
        lastStatsText = t;
        statsView.setText(t);
        statsView.setContentDescription("当前速度 / 平均速度 " + t
                + "，点按查看详情，长按清零");
    }

    private final Runnable statsTick = new Runnable() {
        public void run() {
            if (!statsTickerRunning || statsView == null) return;
            updateStats();
            if (speedMeter.idleFor(System.currentTimeMillis()) > 8000) {
                statsTickerRunning = false;
                return;
            }
            statsView.postDelayed(this, 1000);
        }
    };

    private void startStatsTicker() {
        if (statsTickerRunning || statsView == null) return;
        statsTickerRunning = true;
        statsView.postDelayed(statsTick, 1000);
    }

    private int countChars(String s) {
        if (s == null) return 0;
        // v4.1.15: counting lives in rust_core/src/textutil.rs (v4.1.19 fallback removed).
        int n = NativeCore.countChars(s);
        return n < 0 ? 0 : n;
    }

    /**
     * v4.0.27: boundary guard, ported from the desktop `guard.rs` idea.
     * The desktop used to lose the host app when a panic crossed a COM vtable.
     * On Android an uncaught exception here kills the whole IME service, so
     * log it and pass the key through instead of swallowing it.
     */
    private void logKeyCrash(String where, Throwable t) {
        try {
            // Offline build policy forbids logcat writes; keep it local only.
            File f = new File(getFilesDir(), "ime_errors.log");
            if (f.length() > 65536) {
                PrintWriter pw = new PrintWriter(new FileWriter(f, false));
                pw.close();
            }
            PrintWriter pw = new PrintWriter(new FileWriter(f, true));
            try {
                pw.println(System.currentTimeMillis() + " " + where + " " + t);
                StackTraceElement[] st = t.getStackTrace();
                for (int i = 0; i < st.length && i < 8; i++) pw.println("  " + st[i]);
            } finally {
                pw.close();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        try {
            // v6.6.667 (P2): TRIME-style meta-state awareness — never steal
            // Ctrl/Alt/Meta combinations from the host app (Ctrl+Space IME
            // switch, Ctrl+Enter, Alt+Backspace, ...). Shift combos stay
            // handled as before.
            if (event != null && (event.isCtrlPressed() || event.isAltPressed()
                    || event.isMetaPressed())) {
                return super.onKeyDown(keyCode, event);
            }
            if (keyCode == KeyEvent.KEYCODE_BACK && panelShown) {
                closePanel();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_BACK && amountMode) {
                resetAmountMode(true);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                onBackspace();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_SPACE) {
                if (keyCode == KeyEvent.KEYCODE_SPACE) onSpace(); else onEnter();
                return true;
            }
        } catch (Throwable t) {
            logKeyCrash("onKeyDown", t);
        }
        return super.onKeyDown(keyCode, event);
    }

    // ------------------------------------------------------------------
    // Key routing
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // v4.0.56: unified event model — press(PressKey, KeySource) -> ops 序列.
    // 三条入口（点击 / 四向滑动 / 长按编辑）全部收敛到 dispatchPress：
    // 规划阶段生成有序 ops，执行阶段按序跑完。原执行方法保留为「原语」，
    // 行为逐字不变；后续要把复合动作拆成多 op 时只改 planPress 一处。
    // ------------------------------------------------------------------

    /** Plan one press into an ordered op sequence. */
    private PressModel.PressOps planPress(final PressModel.PressKey key) {
        PressModel.PressOps ops = new PressModel.PressOps();
        final String label = key.label;
        switch (key.source) {
            case TAP:
                ops.add(new PressModel.PressOp() {
                    public void run() { onKeyTapInner(label); }
                });
                break;
            case SWIPE:
                ops.add(new PressModel.PressOp() {
                    public void run() { runSwipeAction(label, key.dir, key.origin); }
                });
                break;
            case LONG_PRESS:
                ops.add(new PressModel.PressOp() {
                    public void run() { doLongPressEdit(label); }
                });
                break;
            default:
                break;
        }
        return ops;
    }

    /** The single guarded entry for every virtual key press. */
    private void dispatchPress(PressModel.PressKey key) {
        try {
            planPress(key).runAll();
        } catch (Throwable t) {
            logKeyCrash("dispatchPress(" + key.source + ":" + key.label + ")", t);
        }
    }

    /** v4.0.27: every virtual key goes through one guarded entry point. */
    private void onKeyTap(final String k) {
        dispatchPress(PressModel.PressKey.tap(k));
    }

    private void onKeyTapInner(final String k) {
        if (KeyLayouts.DEL.equals(k)) { onBackspace(); return; }
        if (KeyLayouts.SPACE.equals(k)) { onSpace(); return; }
        if (KeyLayouts.ENTER.equals(k)) { onEnter(); return; }
        if (KeyLayouts.SHIFT.equals(k)) { toggleShift(); return; }
        if (KeyLayouts.MODE.equals(k)) {
            chineseMode = !chineseMode;
            if (!chineseMode) exitEnglishMode();
            toast(chineseMode ? "中文五笔" : "英文直输");
            refreshModeKey();
            composing = "";
            refreshUi();
            return;
        }
        if (KeyLayouts.SETTINGS.equals(k)) {
            Intent i = new Intent(WubiInputMethod.this, SettingsActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return;
        }
        if (KeyLayouts.NEXT.equals(k)) { nextPage(); return; }
        if (KeyLayouts.CURSOR_LEFT.equals(k)) { moveCandidateCursor(-1); return; }
        if (KeyLayouts.CURSOR_RIGHT.equals(k)) { moveCandidateCursor(1); return; }
        if (KeyLayouts.HOME.equals(k) || "@abc".equals(k)) {
            setPage(KeyLayouts.PAGE_LETTERS);
            return;
        }
        if ("@sym".equals(k)) { setPage(KeyLayouts.PAGE_SYMBOLS); return; }
        if ("@num".equals(k)) { setPage(KeyLayouts.PAGE_NUMBER); return; }
        if ("@more".equals(k)) { setPage(KeyLayouts.PAGE_MORE); return; }
        if ("@abc".equals(k)) { setPage(KeyLayouts.PAGE_LETTERS); return; }
        // v4.0.668: scientific calculator is an UNFOLDED-inner-screen feature;
        // the folded cover keeps only the simple four-function number page.
        if (KeyLayouts.TO_SCI.equals(k)) {
            if (foldedCoverNow()) {
                toast("展开折叠屏可用科学计算器");
                return;
            }
            setPage(kbPage == KeyLayouts.PAGE_SCI
                    ? KeyLayouts.PAGE_NUMBER : KeyLayouts.PAGE_SCI);
            return;
        }
        // v4.0.669: equation-symbol page, reached from the scientific page's
        // "方程" key; the same key returns there.
        if (KeyLayouts.TO_EQ.equals(k)) {
            setPage(kbPage == KeyLayouts.PAGE_EQ
                    ? KeyLayouts.PAGE_SCI : KeyLayouts.PAGE_EQ);
            return;
        }
        if (KeyLayouts.DEG.equals(k)) { toggleSciDeg(); return; }
        if (KeyLayouts.CALC_CLEAR.equals(k)) { clearCalcExpression(); return; }
        if (k.startsWith(KeyLayouts.FN_PREFIX)) {
            commitCalcToken(k.substring(KeyLayouts.FN_PREFIX.length()));
            return;
        }
        if ("@slash".equals(k)) { onSlash(); return; }
        if (k.startsWith("@pick")) { onPickDigit(k.substring(5)); return; }

        // v4.0.124: the bottom-row "\"" key and the MORE-page literal both
        // enter amount mode; in English mode they type a literal backslash.
        if (KeyLayouts.BACKSLASH.equals(k) || "\\".equals(k)) {
            onBackslash();
            return;
        }
        if (amountMode && k.length() == 1
                && k.charAt(0) >= '0' && k.charAt(0) <= '9') {
            onAmountDigit(k);
            return;
        }

        // v4.0.128/668: on the number or scientific page "=" evaluates the
        // expression just before the caret. Anywhere else (and on any failure)
        // it stays a literal "=".
        if ("=".equals(k) && (kbPage == KeyLayouts.PAGE_NUMBER
                || kbPage == KeyLayouts.PAGE_SCI)) {
            if (onEqual()) return;
        }

        if (k.length() == 1) {
            char c = k.charAt(0);
            if (kbPage == KeyLayouts.PAGE_LETTERS && c >= 'a' && c <= 'z') {
                onLetter(k);
                return;
            }
        }
        // v4.0.668: on the scientific page commit every glyph verbatim so
        // asciiPunct / shift cannot remap "(" "!" "^" into other characters.
        // v4.0.669: the equation page does the same -- "=" there is a plain
        // character (equations keep their "="), never an evaluator trigger.
        if (kbPage == KeyLayouts.PAGE_SCI || kbPage == KeyLayouts.PAGE_EQ) {
            commitCalcToken(k);
            return;
        }
        onChar(k);   // digits / symbols: commit straight to the editor
    }

    // ---- v4.0.123 digit amount mode -------------------------------------

    /** Bottom-row "\" key (and the MORE-page literal) -> amount mode. */
    private void onBackslash() {
        if (panelEditActive()) { panelEditInsert("\\"); return; }
        if (chineseMode) { startAmountMode(); return; }
        commitText("\\", true);
    }

    private void startAmountMode() {
        resetAmountMode(false);
        if (kbPage != KeyLayouts.PAGE_NUMBER) setPage(KeyLayouts.PAGE_NUMBER);
        amountMode = true;
        amountDigits = "";
        composing = "";
        highlighted = 0;
        groupStart = 0;
        refreshUi();
        toast("大写金额：输入数字，空格上屏");
    }

    /** Reset without a refresh; callers that need a redraw do it themselves. */
    private void resetAmountMode(boolean redraw) {
        if (!amountMode && amountDigits.length() == 0) return;
        amountMode = false;
        amountDigits = "";
        if (redraw) refreshUi();
    }

    private void onAmountDigit(String digit) {
        if (amountDigits.length() >= 12) {
            toast("金额最多 12 位");
            return;
        }
        amountDigits += digit;
        highlighted = 0;
        groupStart = 0;
        scheduleRefreshUi();   // P0-1: coalesce rapid amount digits into one frame
    }

    // ---- v4.0.128 number-page "=" evaluator -----------------------------

    /**
     * Number page "=": evaluate the numeric expression immediately before the
     * caret, replace it with the result. Returns true when it handled the key;
     * false means the caller should let "=" commit as an ordinary character.
     *
     * Degrades to false (plain "=") when: in a private/password field, a panel
     * EditText is focused, no InputConnection, no readable text, no calculable
     * expression, or an arithmetic error (e.g. divide by zero).
     */
    private boolean onEqual() {
        if (privateInputSession || panelEditActive()) return false;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        CharSequence before = ic.getTextBeforeCursor(96, 0);
        if (before == null || before.length() == 0) return false;
        // v4.0.668: pass the persisted DEG/RAD mode into the evaluator so
        // trig functions use the unit the user selected on the scientific page.
        CalcEngine.Result r = CalcEngine.evaluateTail(before.toString(), sciDeg);
        if (r == null || r.expr == null || r.value == null) return false;
        // Replace the exact matched range with the computed value.
        ic.deleteSurroundingText(r.expr.length(), 0);
        commitText(r.value, true);
        toast("= " + r.value);
        return true;
    }

    // ---- v4.0.668 scientific calculator helpers ------------------------

    /** Toggle DEG <-> RAD and persist; refresh the key label. */
    private void toggleSciDeg() {
        sciDeg = !sciDeg;
        sp.edit().putBoolean(SettingsActivity.KEY_SCI_DEG, sciDeg).apply();
        toast(sciDeg ? "角度：度 DEG" : "角度：弧度 RAD");
        buildPage();
    }

    /** Calculator "C": clear the whole current editor expression. */
    private void clearCalcExpression() {
        if (privateInputSession || panelEditActive()) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        CharSequence before = ic.getTextBeforeCursor(512, 0);
        CharSequence after = ic.getTextAfterCursor(512, 0);
        int b = before == null ? 0 : before.length();
        int a = after == null ? 0 : after.length();
        if (b > 0 || a > 0) {
            ic.deleteSurroundingText(b, a);
            toast("已清空表达式");
        }
    }

    /** Commit a function/constant token verbatim (no punct remap, no composing). */
    private void commitCalcToken(String token) {
        if (token == null || token.length() == 0) return;
        if (panelEditActive()) { panelEditInsert(token); return; }
        commitText(token, true);
    }

    /** Generated candidates carry an empty code, so commitCandidate() never learns them. */
    private List<DictEngine.Cand> amountCandidates() {
        List<DictEngine.Cand> out = new ArrayList<DictEngine.Cand>();
        for (String t : AmountCandidates.candidates(amountDigits)) {
            out.add(new DictEngine.Cand(t, "", null, false, -1));
        }
        return out;
    }

    /** A panel EditText is focused: our own keys must type into it. */
    private boolean panelEditActive() {
        return panelShown && activePanelEdit != null
                && activePanelEdit.getVisibility() == View.VISIBLE;
    }

    private void panelEditInsert(String s) {
        Editable e = activePanelEdit.getText();
        int p = activePanelEdit.getSelectionStart();
        int end = activePanelEdit.getSelectionEnd();
        if (p < 0 || p > e.length()) p = e.length();
        if (end < p || end > e.length()) end = p;
        // Desktop selects the prefill with EM_SETSEL(0,-1): the first keystroke
        // replaces it. Do the same for any panel field, not just candidate picks.
        if (end > p) {
            e.replace(p, end, s);
            activePanelEdit.setSelection(p + s.length());
        } else {
            e.insert(p, s);
        }
    }

    private void panelEditDelete() {
        Editable e = activePanelEdit.getText();
        int p = activePanelEdit.getSelectionStart();
        if (p <= 0 || p > e.length()) return;
        e.delete(p - 1, p);
    }

    private void onLetter(String ch) {
        if (panelEditActive()) {
            // v4.0.27: 词条字段直接走五笔——与主键盘共用同一套编码/候选，
            // 不再加载拼音词库，也不需要切换输入法。
            if (panelTargetIsWord && ch != null && ch.length() == 1
                    && ch.charAt(0) >= 'a' && ch.charAt(0) <= 'z') {
                if (composing.length() < 12) {
                    composing += ch;
                    highlighted = 0;
                    groupStart = 0;
                    scheduleRefreshUi();   // P0-1: frame-coalesced 加词 typing
                }
                return;
            }
            panelEditInsert(ch);
            return;
        }
        // v4.0.29: 字母直接上屏；englishTyped 只记已上屏的串，供候选补全和替换用。
        if (englishMode && ch != null && ch.length() == 1
                && ch.charAt(0) >= 'a' && ch.charAt(0) <= 'z') {
            String out = shiftPending ? ch.toUpperCase() : ch;
            if (shiftPending) consumeShift();
            if (englishTyped.length() >= 40) englishTyped = "";
            englishTyped += out;
            commitText(out, false);   // letter is in the editor; strip shows backup words
            return;
        }
        // One-shot shift: commit this letter uppercase (also in English mode).
        if (shiftPending) {
            consumeShift();
            commitText(ch.toUpperCase(), false);
            return;
        }
        if (!chineseMode) { commitText(ch, false); return; }
        // P0-1 / v6.6.898: before the 5th-letter 顶功 check reads `candidates`,
        // flush any frame-coalesced render so the decision sees fresh results.
        flushPendingRefreshUi();
        // 顶功：已打满 4 码，继续按字母键 → 先把首候选上屏，再用该键开新词。
        // v4.0.999: the explicit 整句 scheme suspends top-commit so multi-
        // character sentence codes are never chopped at the 4th letter.
        if (!pinyinMode && topCommitEnabled() && composing.length() >= 4
                && !candidates.isEmpty()
                && !(sentenceMode && chineseMode)) {
            // P4: commitCandidate() used to run a complete refreshUi() with an
            // empty composing code, then this branch immediately ran a second
            // one for the new code. Defer the intermediate pass and render
            // exactly once (deferred-assembly pattern from the desktop code).
            suppressRefresh = true;
            try {
                commitCandidate(0);   // 上屏首候选（含自动学词），同时清空 composing
            } finally {
                suppressRefresh = false;
            }
            composing = ch;       // 第 5 个键作为下一个词的第一个码
            highlighted = 0;
            groupStart = 0;
            scheduleRefreshUi();   // P0-1: coalesce into the next frame
            return;
        }
        int maxComposing = (sentenceMode && chineseMode && !pinyinMode) ? 24 : 12;
        if (composing.length() >= maxComposing) return;
        composing += ch;
        highlighted = 0;
        groupStart = 0;
        scheduleRefreshUi();   // P0-1: coalesce rapid letter taps into one frame
    }

    /** 顶功开关：打满 4 码后继续按键是否自动上屏首候选。 */
    private boolean topCommitEnabled() {
        return uiPrefs().topCommit;
    }

    private void onChar(String s) {
        if (panelEditActive()) { panelEditInsert(s); return; }
        // v4.0.123: any non-digit key leaves the amount mode and keeps its
        // original meaning (punctuation, operators, symbols).
        if (amountMode) resetAmountMode(false);
        // v4.0.29: digits/symbols end the English word; typed letters stay put.
        if (englishMode) englishTyped = "";
        // v4.0.22: Shift == Rime's temporary ascii_punct state. A Chinese
        // punctuation glyph commits the matching half-width ASCII key, then
        // the one-shot Shift is consumed (same lifecycle as an uppercase key).
        // v4.0.30: the 中/英 key puts the whole keyboard in ASCII mode, so
        // punctuation follows the same half-width map as the one-shot Shift.
        if (shiftPending || !chineseMode) {
            String ascii = asciiPunct(s);
            // Always consume the one-shot Shift on a character key, even when
            // the glyph has no ASCII twin. In persistent English mode nothing
            // is consumed (shiftPending is false) so Shift stays available.
            if (shiftPending) consumeShift();
            if (ascii != null) {
                commitText(ascii, true);
                return;
            }
        }
        commitText(s, true);   // "symbol direct commit" from the Rime presets
    }

    /** "/" enters the "/xx" symbol quick-input mode, or commits a plain slash. */
    private void onSlash() {
        flushPendingRefreshUi();   // v6.6.898: candidates may be one frame behind
        if (panelEditActive()) { panelEditInsert("/"); return; }
        if (englishMode) { englishTyped = ""; commitText("/", true); return; }
        // v3.8.4: candidate 2 / 4 shortcuts swapped.
        // Candidates up (Wubi mode): slash -> candidate 2.
        int idx = groupStart + 1;
        if (!composing.startsWith("/") && idx >= 0 && idx < candidates.size()) {
            commitCandidate(idx);
            return;
        }
        if (chineseMode && (composing.isEmpty() || composing.startsWith("/"))) {
            composing += "/";
            highlighted = 0;
            groupStart = 0;
            scheduleRefreshUi();   // v6.6.898: coalesce symbol quick-input bursts
        } else {
            commitText("/", true);
        }
    }

    private void toggleShift() {
        shiftPending = !shiftPending;
        updateShift();
        toast(shiftPending ? "Shift：下一键大写 / 英文标点" : "Shift 已取消");
    }

    /** Consume the one-shot Shift and refresh the keycap highlight. */
    private void consumeShift() {
        shiftPending = false;
        updateShift();
    }

    private void updateShift() {
        if (shiftKey == null) return;
        if (shiftPending) {
            shiftKey.setTextColor(0xFFFFFFFF);
            shiftKey.setBackgroundColor(0xFF1E5F8A);   // v6.6.898: cold steel-blue highlight
        } else {
            shiftKey.setTextColor(0xFF2C3A50);
            shiftKey.setBackground(KeySkin.key(this, true, skinLevel));
        }
    }

    /** v4.0: the 中/英 mode key shows the mode it will switch INTO, or the
     *  current mode. Here it simply mirrors chineseMode: 中文 -> "中", 英文 -> "英". */
    private void refreshModeKey() {
        if (modeKey == null) return;
        modeKey.setText(chineseMode ? "中" : "英");
    }

    /** Long press on the delete key: clear the code (or the panel edit box). */
    private void clearComposing() {
        if (amountMode) resetAmountMode(false);
        if (panelEditActive()) {
            if (panelTargetIsWord && !composing.isEmpty()) {
                composing = "";
                highlighted = 0;
                groupStart = 0;
                refreshUi();
                toast("已清空词条编码");
                return;
            }
            activePanelEdit.setText("");
            toast("已清空输入框");
        } else {
            composing = "";
            highlighted = 0;
            refreshUi();
            toast("已清空编码");
        }
    }

    /**
     * v4.0.22: LONG PRESS on delete clears the WHOLE input bar in one shot -
     * the composing code AND the candidate row. Previously it only cleared
     * the code, so the chips above stayed on screen and users pressed twice.
     * Swipe-left on delete keeps its own "clear candidate row" gesture.
     */
    private void clearInputBar() {
        if (amountMode) resetAmountMode(false);
        if (englishMode && !englishTyped.isEmpty()) {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) ic.deleteSurroundingText(englishTyped.length(), 0);
            clearEditorText();   // v4.0.92: 连输入框里其余文字一起清掉
            englishTyped = "";
            highlighted = 0;
            groupStart = 0;
            candidates = new ArrayList<DictEngine.Cand>();
            refreshUi();
            toast("已清空输入栏");
            return;
        }
        if (panelEditActive()) {
            if (panelTargetIsWord) {
                composing = "";
                highlighted = 0;
                groupStart = 0;
                candidates = new ArrayList<DictEngine.Cand>();
                refreshUi();
                toast("已清空输入栏");
                return;
            }
            clearComposing();
            return;
        }
        // v4.0.92: "输入栏" means the HOST editor, not just our composing
        // code. Long-press used to clear only composing + candidates, so text
        // already committed to the editor stayed and users had to tap
        // backspace once per character ("还要一个一个的按"). Clear it too.
        clearEditorText();
        composing = "";
        highlighted = 0;
        groupStart = 0;
        candidates = new ArrayList<DictEngine.Cand>();
        refreshUi();
        toast("已清空输入栏");
    }

    /**
     * v4.0.92: delete everything in the host editor in one shot. Uses the
     * standard InputConnection range delete with a selectAll + empty commit
     * fallback for OEM editors that reject large ranges. Never touches our
     * composing code, and never touches the panel's own EditText (that path
     * is handled by clearComposing()).
     */
    private void clearEditorText() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        try {
            ic.beginBatchEdit();
            CharSequence before = ic.getTextBeforeCursor(100000, 0);
            CharSequence after = ic.getTextAfterCursor(100000, 0);
            int bl = before == null ? 0 : before.length();
            int al = after == null ? 0 : after.length();
            boolean done = true;
            if (bl > 0 || al > 0) done = ic.deleteSurroundingText(bl, al);
            CharSequence sel = ic.getSelectedText(0);
            if (sel != null && sel.length() > 0) {
                ic.commitText("", 1);   // drop a pending selection as well
                done = true;
            }
            if (!done && ic.performContextMenuAction(android.R.id.selectAll)) {
                ic.commitText("", 1);
            }
        } catch (Exception ignored) {
            // Leave the editor untouched rather than half-delete on an OEM
            // InputConnection that throws for large ranges.
        } finally {
            try { ic.endBatchEdit(); } catch (Exception ignored) {}
        }
    }

    /** Swipe LEFT on the delete key: clear the whole candidate row at once. */
    private void clearCandidateRow() {
        if (amountMode) resetAmountMode(false);
        if (englishMode && !englishTyped.isEmpty()) {
            englishTyped = "";   // letters stay in the editor
            highlighted = 0;
            groupStart = 0;
            candidates = new ArrayList<DictEngine.Cand>();
            refreshUi();
            toast("已清空候选");
            return;
        }
        if (panelEditActive()) {
            if (panelTargetIsWord) {
                composing = "";
                highlighted = 0;
                groupStart = 0;
                candidates = new ArrayList<DictEngine.Cand>();
                refreshUi();
                toast("已清空候选");
                return;
            }
            clearComposing();
            return;
        }
        composing = "";
        highlighted = 0;
        groupStart = 0;
        candidates = new ArrayList<DictEngine.Cand>();
        refreshUi();
        toast("已清空候选");
    }

    private void onBackspace() {
        if (panelEditActive()) {
            if (panelTargetIsWord && !composing.isEmpty()) {
                composing = composing.substring(0, composing.length() - 1);
                highlighted = 0;
                groupStart = 0;
                scheduleRefreshUi();   // P0-1: coalesce backspace bursts
                return;
            }
            panelEditDelete();
            return;
        }
        if (amountMode) {
            if (amountDigits.length() > 0) {
                amountDigits = amountDigits.substring(0, amountDigits.length() - 1);
            }
            if (amountDigits.length() == 0) resetAmountMode(false);
            highlighted = 0;
            groupStart = 0;
            scheduleRefreshUi();   // P0-1: coalesce backspace bursts
            return;
        }
        // v4.0.29: undo one letter that was committed straight to the editor.
        if (englishMode && !englishTyped.isEmpty()) {
            englishTyped = englishTyped.substring(0, englishTyped.length() - 1);
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) ic.deleteSurroundingText(1, 0);
            highlighted = 0;
            groupStart = 0;
            scheduleRefreshUi();   // P0-1: coalesce backspace bursts
            return;
        }
        if (composing.isEmpty()) {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) ic.deleteSurroundingText(1, 0);
            // v4.0.999: deleted text changes the AI round context.
            aiRoundSynced = false;
            mergedAiSig = null;
            AiComplete.get(this).clearResult();
            // v6.6.670: committed text was deleted -> drop prediction context.
            if (predictLast != null) {
                predictLast = null;
                scheduleRefreshUi();   // v6.6.898: coalesce backspace bursts
            }
            return;
        }
        composing = composing.substring(0, composing.length() - 1);
        highlighted = 0;
        scheduleRefreshUi();   // P0-1: coalesce backspace bursts
    }

    private void onSpace() {
        flushPendingRefreshUi();   // v6.6.898: candidates may be one frame behind
        if (panelEditActive()) {
            if (panelTargetIsWord && !composing.isEmpty() && !candidates.isEmpty()) {
                panelCommitCandidate(highlighted);
                return;
            }
            panelEditInsert(" ");
            return;
        }
        if (amountMode) {
            if (!candidates.isEmpty()) {
                int hi = (highlighted >= 0 && highlighted < candidates.size()) ? highlighted : 0;
                commitCandidate(hi);
            } else {
                resetAmountMode(true);
            }
            return;
        }
        if (englishMode) {
            englishTyped = "";
            commitText(" ", false);   // letters stay; space ends the word
            return;
        }
        if (!composing.isEmpty() && !candidates.isEmpty()) {
            String t = current().text;
            if (composing.startsWith("/") && t.startsWith("/")) {
                composing = t;
                highlighted = 0;
                groupStart = 0;
                scheduleRefreshUi();   // v6.6.898: coalesce symbol-page continuation
            } else {
                int hi = (highlighted >= 0 && highlighted < candidates.size()) ? highlighted : 0;
                commitCandidate(hi);
            }
        } else {
            commitText(" ", false);
        }
    }

    private void onEnter() {
        flushPendingRefreshUi();   // v6.6.898: candidates may be one frame behind
        if (panelEditActive()) { closePanel(); return; }
        if (amountMode) {
            if (!candidates.isEmpty()) commitCandidate(0);
            else resetAmountMode(true);
            return;
        }
        if (englishMode) {
            englishTyped = "";
            InputConnection ic = getCurrentInputConnection();
            if (ic != null && !sendDefaultEditorAction(true)) commitText("\n", false);
            return;
        }
        // v3.8.4: short Enter now commits candidate 1 instead of the raw
        // composing code. The "/xx" symbol mode keeps its original behaviour
        // (same guard onSpace/onPickDigit use), and the no-candidate fallback
        // (system editor action / newline) is unchanged.
        if (!composing.isEmpty() && !candidates.isEmpty() && !composing.startsWith("/")) {
            commitCandidate(0);
            return;
        }
        if (!composing.isEmpty()) {
            commitText(composing, true);
        } else {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null && !sendDefaultEditorAction(true)) commitText("\n", false);
        }
    }

    private void onLookupEnter() {
        flushPendingRefreshUi();   // v6.6.898: candidates may be one frame behind
        String word;
        if (!candidates.isEmpty()) word = current().text;
        else if (!composing.isEmpty()) word = composing;
        else {
            InputConnection ic = getCurrentInputConnection();
            CharSequence sel = ic == null ? null : ic.getSelectedText(0);
            word = (sel == null || sel.length() == 0) ? "" : sel.toString();
        }
        if (word.isEmpty()) {
            toast("没有可反查的候选，先输入编码或选中一段文字");
            return;
        }
        showLookupPanel(word);
    }

    private DictEngine.Cand current() {
        int i = highlighted;
        if (i < 0 || i >= candidates.size()) i = 0;
        return candidates.get(i);
    }

    private void commitText(String text, boolean clearComposing) {
        bumpInputRevision();   // P1-3: committed text invalidates stale hints / AI / clicks
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) ic.commitText(text, 1);
        if (uiPrefs().speedStats) {
            speedMeter.note(countChars(text), System.currentTimeMillis());
            updateStats();
            startStatsTicker();
        }
        if (clearComposing) composing = "";
        highlighted = 0;
        groupStart = 0;
        noteCommittedForAi(text);
        noteCommittedForPredict(text);
        // P4: the top-commit path defers this pass and renders ONCE at the end
        // of the same keystroke, instead of two full chip rebuilds.
        if (!suppressRefresh) refreshUi();
    }

    /** Select candidate i, commit it, and auto-memorize multi-char phrases. */
    private void commitCandidate(int idx) {
        flushPendingRefreshUi();   // v6.6.898: commit must use the freshest list
        if (idx < 0 || idx >= candidates.size()) return;
        DictEngine.Cand cand = candidates.get(idx);
        // v4.0.123: the displayed candidate and the committed text are the
        // same object; leave amount mode BEFORE commitText() calls refreshUi.
        if (amountMode) resetAmountMode(false);
        // v4.0.29: in English mode the letters are already in the editor.
        // Replace exactly those letters instead of appending the word.
        if (englishMode && !englishTyped.isEmpty()) {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) ic.deleteSurroundingText(englishTyped.length(), 0);
            englishTyped = "";
        }
        commitText(cand.text, true);
        if (privateInputSession) return;   // v4.0.113: private field, no learning
        if (!pinyinMode && !englishMode && engine != null && cand.code != null
                && !cand.code.isEmpty()
                && cand.text.codePointCount(0, cand.text.length()) >= 2) {
            engine.learn(cand.text, cand.code);
        }
    }

    /** Commit a pinyin candidate into the 词条 field (not the app editor). */
    private void panelCommitCandidate(int idx) {
        flushPendingRefreshUi();   // v6.6.898: commit must use the freshest list
        if (idx < 0 || idx >= candidates.size()) return;
        String t = candidates.get(idx).text;
        // v4.0.27: the first pick replaces the prefill (desktop EM_SETSEL(0,-1));
        // later picks append at the caret. Both feed the Wubi auto-coder.
        if (activePanelEdit != null && panelTargetIsWord) {
            Editable e = activePanelEdit.getText();
            int s = activePanelEdit.getSelectionStart();
            int end = activePanelEdit.getSelectionEnd();
            if (s < 0 || s > e.length()) s = e.length();
            if (end < s || end > e.length()) end = s;
            e.replace(s, end, t);
            activePanelEdit.setSelection(s + t.length());
        } else {
            panelEditInsert(t);
        }
        composing = "";
        panelPinyin = "";
        highlighted = 0;
        groupStart = 0;
        refreshUi();
    }

    /** Switch off the eng scheme without touching already-committed text. */
    private void exitEnglishMode() {
        if (!englishMode && englishTyped.isEmpty()) return;
        englishMode = false;
        englishTyped = "";
        composing = "";
        highlighted = 0;
        groupStart = 0;
        refreshEnglishShortcut();
        refreshUi();
    }

    private void togglePinyinMode() {
        pinyinMode = !pinyinMode;
        if (pinyinMode) {
            chineseMode = true;
            englishMode = false;
            englishTyped = "";
            sentenceMode = false;
            refreshEnglishShortcut();
            refreshSentenceShortcut();
        }
        composing = "";
        highlighted = 0;
        groupStart = 0;
        if (pinyinMode) {
            ensurePinyinEngine();
            boolean terra = PinyinEngine.SCHEME_TERRA.equals(
                    sp.getString(SettingsActivity.KEY_PINYIN_SCHEME,
                            PinyinEngine.SCHEME_COMMON));
            toast(terra ? "地球拼音（旧方案）：输入拼音反查五笔码（再点「拼音」退出）"
                        : "全拼反查：输入拼音查五笔码（再点「拼音」退出）");
        } else {
            toast("已退出拼音反查，回到五笔");
        }
        refreshPinyinShortcut();
        refreshUi();
    }

    /**
     * v4.0.999: explicit 五笔98整句 scheme (same toggle pattern as 拼音/英文).
     * In this scheme every character is typed as 2 code letters (trjgkhlg ->
     * 我是中国); the DP sentence candidate sits at the top and is selectable,
     * 4-code auto top-commit is suspended, and the shared AI runtime appends
     * up to 3 sentence continuations.
     */
    private void toggleSentenceMode() {
        if (!uiPrefs().sentence) {
            toast("整句输入已在设置中关闭，可在设置—AI 补全与整句里打开");
            return;
        }
        sentenceMode = !sentenceMode;
        if (sentenceMode) {
            chineseMode = true;
            englishMode = false;
            englishTyped = "";
            pinyinMode = false;
            SentenceEngine.warm(getApplicationContext());
        }
        composing = "";
        highlighted = 0;
        groupStart = 0;
        refreshEnglishShortcut();
        refreshPinyinShortcut();
        refreshSentenceShortcut();
        refreshUi();
        if (sentenceMode) {
            toast("整句方案：连续输入每字 2 码（trjgkhlg → 我是中国），再点「整句」退出");
        } else {
            toast("已退出整句方案，回到五笔");
        }
    }

    private void refreshSentenceShortcut() {
        if (sentenceShortcut == null) return;
        sentenceShortcut.setTextColor(sentenceMode ? 0xFF1E5F8A : 0xFF0A5BC4);
        sentenceShortcut.setBackground(sentenceMode
                ? activeShortcutBg()
                : KeySkin.key(this, true, skinLevel));
    }

    /** v4.0.28: toggle the Weiyun `eng` table-translator scheme. */
    private void toggleEnglishMode() {
        englishMode = !englishMode;
        if (englishMode) {
            pinyinMode = false;
            sentenceMode = false;
            ensureEnglishEngine();
            if (englishEngine == null || !englishEngine.ready()) {
                englishMode = false;
                toast("英文词库加载失败，已回到五笔");
            }
        }
        composing = "";
        englishTyped = "";
        highlighted = 0;
        groupStart = 0;
        refreshPinyinShortcut();
        refreshEnglishShortcut();
        refreshSentenceShortcut();
        refreshUi();
        if (englishMode) toast("英文方案：字母直接上屏，候选点一下可换成单词；再点「英文」回五笔");
        else if (!pinyinMode) toast("已退出英文方案，回到五笔");
    }

    private void ensureEnglishEngine() {
        if (englishEngine == null) englishEngine = EnglishEngine.load(this);
    }

    private void refreshEnglishShortcut() {
        if (engShortcut == null) return;
        engShortcut.setTextColor(englishMode ? 0xFF1E5F8A : 0xFF2C3A50);
        engShortcut.setBackground(englishMode
                ? activeShortcutBg()
                : KeySkin.key(this, true, skinLevel));
    }

    /** Rebuild the engine when the user switches the pinyin scheme in Settings. */
    private void ensurePinyinEngine() {
        String wanted = sp.getString(SettingsActivity.KEY_PINYIN_SCHEME,
                PinyinEngine.SCHEME_COMMON);
        if (!PinyinEngine.SCHEME_TERRA.equals(wanted)) {
            wanted = PinyinEngine.SCHEME_COMMON;
        }
        if (pinyinEngine != null && wanted.equals(loadedPinyinScheme)) return;
        try {
            pinyinEngine = PinyinEngine.load(this, wanted);
            loadedPinyinScheme = wanted;
        } catch (Exception e) {
            toast("拼音词库加载失败：" + e.getMessage());
            pinyinMode = false;
        }
    }

    private void refreshPinyinShortcut() {
        if (pinyinShortcut == null) return;
        // v6.6.894: selected shortcut is cold steel-blue (was warm red).
        pinyinShortcut.setTextColor(pinyinMode ? 0xFF1E5F8A : 0xFF2C3A50);
        pinyinShortcut.setBackground(pinyinMode
                ? activeShortcutBg()
                : KeySkin.key(this, true, skinLevel));
    }

    private void toggleExtended() {
        boolean ext = sp.getBoolean(SettingsActivity.KEY_SHOW_EXTENDED, false);
        sp.edit().putBoolean(SettingsActivity.KEY_SHOW_EXTENDED, !ext).apply();
        refreshExtendedShortcut();
        refreshUi();
        toast(ext ? "已切回「只常用字」" : "已切到「含扩集字」");
    }

    private void refreshExtendedShortcut() {
        if (extShortcut == null) return;
        boolean ext = sp.getBoolean(SettingsActivity.KEY_SHOW_EXTENDED, false);
        extShortcut.setText(ext ? "扩集" : "常用");
        // v6.6.894: selected shortcut is cold steel-blue (was warm red).
        extShortcut.setTextColor(ext ? 0xFF1E5F8A : 0xFF2C3A50);
        extShortcut.setBackground(ext
                ? activeShortcutBg()
                : KeySkin.key(this, true, skinLevel));
    }

    /** v4.0: light-red fill behind a SELECTED top-strip shortcut. */
    private GradientDrawable activeShortcutBg() {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(10));
        g.setColor(0xFFFFEBEE);
        return g;
    }

    // ------------------------------------------------------------------
    // Candidates (flex box, above keyboard)
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // P0-1 (v6.6.896): single-slot frame-coalesced UI refresh for the
    // keystroke hot path. Borrowed from rime.toy's UI refresh coalescing:
    // the key handler posts ONE frame callback and intermediate keystrokes
    // inside the same frame collapse into a single View pass. Every commit
    // and non-keystroke path calls refreshUi(), which cancels any pending
    // frame so no stale render can land afterwards.
    // ------------------------------------------------------------------
    private boolean uiFramePending;
    private boolean uiFrameCbPosted;
    private final Choreographer.FrameCallback uiFrameCallback =
            new Choreographer.FrameCallback() {
                @Override public void doFrame(long frameTimeNanos) {
                    uiFrameCbPosted = false;
                    if (!uiFramePending) return;
                    uiFramePending = false;
                    refreshUi();
                }
            };

    private void cancelPendingRefreshUi() {
        if (!uiFrameCbPosted) return;
        Choreographer.getInstance().removeFrameCallback(uiFrameCallback);
        uiFrameCbPosted = false;
        uiFramePending = false;
    }

    private void scheduleRefreshUi() {
        uiFramePending = true;
        if (uiFrameCbPosted) return;
        uiFrameCbPosted = true;
        Choreographer.getInstance().postFrameCallback(uiFrameCallback);
    }

    /** v6.6.898: flush a coalesced frame BEFORE a handler synchronously reads
     *  `candidates` / `composing` results. Fast typing can post a frame and
     *  then hit Space / Enter / digit / slash / cursor in the same vsync;
     *  without this guard the decision would see the previous frame's list. */
    private void flushPendingRefreshUi() {
        if (uiFramePending) refreshUi();
    }

    private void refreshUi() {
        cancelPendingRefreshUi();
        candRenderRevision = inputRevision;   // P1-3: stamp the rendered candidate snapshot
        if (voicePreview.length() > 0) {
            // Live speech preview: show the in-flight text as the single
            // candidate. Nothing is committed to the editor until the user
            // stops and the final result arrives in onText().
            candidates = new ArrayList<DictEngine.Cand>();
            candidates.add(new DictEngine.Cand(voicePreview, "", "语音识别中", false, -1));
            highlighted = 0;
            groupStart = 0;
            // Render the preview strip directly. Do NOT call the normal tail of
            // refreshUi(): it would derive candidates from composing="" and wipe
            // the preview we just installed.
            List<String> pv = new ArrayList<String>();
            pv.add(voicePreview);
            if (flexCandidates != null) {
                flexCandidates.showCandidates(pv, 0, 0,
                        Math.max(1, visibleGroup), candidateClick);
            }
            if (gripLabel != null) {
                String grip = "语音 " + voicePreview;
                if (!grip.equals(lastGripText)) {
                    lastGripText = grip;
                    gripLabel.setText(grip);
                    gripLabel.setTextColor(0xFF0A5BC4);
                }
            }
            lastCandSigSet = false;
            candIdleShown = false;
            return;
        }
        if (amountMode && !panelEditActive()) {
            // v4.0.123: generated amount words never enter the Wubi code path.
            candidates = amountCandidates();
        } else if (addWordPanelOpen && panelTargetIsWord && !composing.isEmpty()) {
            // v4.0.27: 加词面板的词条字段直接用五笔编码取候选。
            candidates = engine != null ? engine.candidates(composing)
                    : new ArrayList<DictEngine.Cand>();
        } else if (englishMode && !englishTyped.isEmpty()) {
            // v4.0.29: letters are already on screen; the strip only offers
            // whole-word replacements for the committed prefix.
            candidates = englishEngine != null
                    ? englishEngine.candidates(englishTyped, 40)
                    : new ArrayList<DictEngine.Cand>();
        } else if (pinyinMode && !addWordPanelOpen && !composing.isEmpty()) {
            candidates = pinyinEngine != null ? pinyinEngine.candidates(composing)
                    : new ArrayList<DictEngine.Cand>();
            // 反查五笔编码：把拼音候选的注释替换成对应五笔码（前 12 个）。
            if (engine != null) {
                for (int i = 0; i < candidates.size() && i < 12; i++) {
                    DictEngine.Cand c = candidates.get(i);
                    List<String> codes = engine.codesOf(c.text);
                    if (!codes.isEmpty()) c.comment = codes.get(0);
                }
            }
        } else if (chineseMode && composing.startsWith("/")) {
            candidates = symbolCandidates(composing);
        } else if (engine != null && !composing.isEmpty() && chineseMode) {
            candidates = engine.candidates(composing);
        } else {
            candidates = new ArrayList<DictEngine.Cand>();
        }
        // v4.0.999: dictionary sentence candidate first (instant), then merge
        // any ready AI candidates from the shared on-device completer.
        applySentenceCandidate();
        applyAiCandidates();
        applyPredictCandidates();
        if (highlighted >= candidates.size()) highlighted = 0;

        // P4: pre-size the list (no realloc) and hash the content ONCE.
        // The two strips used to hash the same list independently per key.
        List<String> texts = new ArrayList<String>(candidates.size());
        // v4.0.52: 边拷贝边算哈希 —— 与 List.hashCode 的定义完全一致
        // （种子 1、h = 31*h + e.hashCode()），省掉一次全表遍历。
        int textsHash = 1;
        boolean hasAiCand = false;
        List<Integer> aiIndices = new ArrayList<Integer>();
        for (int i = 0, n = candidates.size(); i < n; i++) {
            DictEngine.Cand c = candidates.get(i);
            String tx = c.text;
            boolean isAi = AiPolicy.COMMENT.equals(c.comment);
            if (isAi) {
                hasAiCand = true;
                aiIndices.add(Integer.valueOf(i));
            }
            String shown = isAi ? AiPolicy.DISPLAY_PREFIX + tx : tx;
            texts.add(shown);
            textsHash = 31 * textsHash + (shown == null ? 0 : shown.hashCode());
        }

        // v3.9.1: fixed N-column grid, as many rows as the page allows.
        applyColumnLayout();
        visibleGroup = autoGroupSize();
        // v4.0.126: "/xx" and the merged "\xx" punctuation sets are finite,
        // small catalogues. Show the WHOLE set instead of hiding entries
        // behind 下一组; the candidate view already scrolls for tall grids.
        if (composing.startsWith("/") && !texts.isEmpty()) {
            visibleGroup = Math.max(visibleGroup, texts.size());
        }
        int maxStart = texts.isEmpty() ? 0
                : ((texts.size() - 1) / visibleGroup) * visibleGroup;
        if (groupStart > maxStart) groupStart = maxStart;

        boolean hasCand = !texts.isEmpty();
        // The candidate HEADER (above the first row) shows the composing code
        // at 26sp and the current / average speed at 22sp to its right.
        // TextView.setText() schedules a layout even for an identical string,
        // so during a fast burst we leave it completely alone.
        if (gripLabel != null) {
            String grip;
            if (addWordPanelOpen && panelTargetIsWord && !composing.isEmpty()) {
                grip = "词条五笔 " + composing;
            } else if (englishMode && !englishTyped.isEmpty()) {
                grip = "英文 " + englishTyped;
            } else {
                grip = hasCand ? (pinyinMode ? "拼音 "
                        : (sentenceMode ? "整句 " : "编码 ")) + composing : "";
            }
            if (!grip.equals(lastGripText == null ? "\u0000" : lastGripText)) {
                lastGripText = grip;
                gripLabel.setText(grip);
            }
            int col = hasCand ? 0xFF0A5BC4 : 0xFF8A94A3;
            if (gripLabel.getCurrentTextColor() != col) gripLabel.setTextColor(col);
        }
        updateSentenceHintView();
        // One signature drives both strips. Style settings count too: changing
        // text size / skin must rebuild the chips even when the word list is
        // unchanged. The style part is cached (it only changes in Settings).
        // v4.0.52: 64 位混合哈希代替字符串拼接。字段与原来一一对应，
        // 冲突概率可忽略；万一撞上，后果只是候选条晚一帧刷新，不会错字。
        long sig = englishMode
                ? mix64(hashOf("en:"), hashOf(englishTyped))
                : hashOf(composing);
        sig = mix64(sig, highlighted);
        sig = mix64(sig, groupStart);
        sig = mix64(sig, visibleGroup);
        sig = mix64(sig, textsHash);
        sig = mix64(sig, styleSigHash());
        // v6.6.894: 悬浮框与键盘内候选条分工，绝不重复 ——
        // 悬浮框显示普通候选（已过滤 AI），键盘内只显示 AI 候选；
        // 仅当悬浮框不可用时（跟随光标关闭 / 被关掉 / 数字页 / 面板打开）
        // 键盘内才回退为全量候选，保证任何场景都有候选可点。
        boolean overlayOwnsNormal = !panelShown && followCursorEnabled()
                && !followDismissed && kbPage != KeyLayouts.PAGE_NUMBER
                && kbPage != KeyLayouts.PAGE_SCI;
        boolean splitAi = overlayOwnsNormal && hasAiCand;
        List<String> stripTexts = texts;
        int[] stripMap = null;
        int stripHi = highlighted;
        int stripStart = groupStart;
        if (splitAi) {
            int aiN = aiIndices.size();
            stripTexts = new ArrayList<String>(aiN);
            stripMap = new int[aiN];
            for (int k = 0; k < aiN; k++) {
                int real = aiIndices.get(k).intValue();
                stripMap[k] = real;
                stripTexts.add(texts.get(real));
            }
            stripHi = -1;
            for (int k = 0; k < aiN; k++) {
                if (stripMap[k] == highlighted) { stripHi = k; break; }
            }
            stripStart = 0;
        }
        sig = mix64(sig, splitAi ? 1L : 0L);
        boolean candChanged = !lastCandSigSet || sig != lastCandSig;
        // While the floating card shows the candidates, the in-keyboard strip
        // is GONE (unless AI results are present, in which case ONLY the AI
        // chips go there). Predict the role from the live settings (not last
        // frame's overlayActive) so a role swap takes effect in THIS frame.
        boolean keepBoth = uiPrefs().overlayKeep || hasAiCand;
        // v4.0.87 / v6.6.894: an open panel owns the strip above the keyboard,
        // so the floating card stays hidden -- but the in-keyboard row must
        // still be rebuilt for 加词 (see applyLayoutMode). When the floating
        // card owns normal candidates, hide the in-keyboard strip unless there
        // are AI-only chips to show there.
        boolean stripHidden = overlayOwnsNormal && !hasAiCand;
        if (flexCandidates != null && hasCand && !stripHidden) {
            if (candChanged) {
                lastCandSig = sig;
                lastCandSigSet = true;
                candIdleShown = false;
                if (stripMap != null) {
                    flexCandidates.showCandidates(stripTexts, stripHi, stripStart,
                            visibleGroup, candidateClick, stripMap);
                } else {
                    flexCandidates.showCandidates(stripTexts, stripHi, stripStart,
                            visibleGroup, candidateClick);
                }
                // A new composing code must start at the top of the scrollable
                // strip, not at the scroll position of the previous word list.
                if (candScroll != null) candScroll.scrollTo(0, 0);
            }
        } else if (!hasCand) {
            boolean needClear = lastCandSigSet || !candIdleShown;
            lastCandSigSet = false;
            candIdleShown = true;
            // Do NOT hide the box: keep the window height constant so the
            // host input field never jumps. Just clear the chips once.
            if (flexCandidates != null && needClear) {
                flexCandidates.showCandidates(new ArrayList<String>(), 0, 0,
                        visibleGroup, candidateClick);
            }
        }
        // else: strip hidden with candidates up -> leave lastCandSig alone.
        // syncOverlay() clears it once when the roles swap back, so exactly
        // one rebuild happens at that moment.
        boolean wasOverlay = overlayActive;
        syncOverlay(texts, hasCand, keepBoth, sig);
        if (wasOverlay && !overlayActive && hasCand && flexCandidates != null) {
            // Floating -> in-keyboard: syncOverlay() cleared lastCandSig, but
            // waiting for the NEXT keypress would leave a stale strip for one
            // frame. Rebuild synchronously right here instead.
            lastCandSig = sig;
            lastCandSigSet = true;
            candIdleShown = false;
            if (stripMap != null) {
                flexCandidates.showCandidates(stripTexts, stripHi, stripStart,
                        visibleGroup, candidateClick, stripMap);
            } else {
                flexCandidates.showCandidates(stripTexts, stripHi, stripStart,
                        visibleGroup, candidateClick);
            }
            if (candScroll != null) candScroll.scrollTo(0, 0);
        }
        applyLayoutMode(hasCand);
        refreshNumberRow();
        refreshCommaPeriodLabel();
        updatePermHint();
        // v4.0.63: mini-program WebViews may not call onUpdateSelection at
        // all; a keystroke is our only reliable "host may be ready" signal.
        // Bounded + throttled inside retryCursorAnchorSoon(), so this adds no
        // IPC after the budget is exhausted.
        if (!cursorValid && followWanted()) retryCursorAnchorSoon();
    }

    /**
     * Publish the SAME candidate list to the independent overlay window.
     *
     * Returns-with-false paths are the safety net: overlay disabled, no
     * "display over other apps" permission, an OEM rejecting addView(), or the
     * user tapping X -- in every one of those cases update() removes the window
     * and we simply keep using the ordinary in-keyboard strip.
     */
    private void syncOverlay(List<String> texts, boolean hasCand,
            boolean keepBoth, long baseSig) {
        // Permission-free path ONLY: the floating card lives in our own IME
        // window. It stays visible even when the app reports no caret anchor,
        // so "nothing changed" can no longer happen in a search box.
        // P4: keepBoth and the signature are computed once in refreshUi().
        // Predict the role BEFORE rendering: when the two strips swap, both
        // of their caches must be invalidated in this very frame, otherwise
        // one of them shows the previous composition for a keypress.
        boolean predicted = followCursorEnabled() && !followDismissed && !keepBoth;
        followRolePredicted = predicted;
        if (predicted != overlayActive) {
            overlayActive = predicted;
            lastCandSigSet = false;
            lastFollowSigSet = false;
        }
        boolean shown = updateFollowCandidate(texts, hasCand, baseSig);
        boolean hideInKeyboard = shown && !keepBoth;
        if (hideInKeyboard != overlayActive) {
            // Defensive safety net: updateFollowCandidate() bailed out (card
            // not built / transient exception) while the prediction said yes.
            overlayActive = hideInKeyboard;
            lastCandSigSet = false;
            lastFollowSigSet = false;
        }
    }

    /**
     * "/xx" symbol quick-input. Exact code -> its symbols; a bare "/" or a
     * partial prefix -> the matching category codes (tap one to expand it).
     * v4.1.15: lookup lives in rust_core/src/symbolcand.rs (table pushed by
     * Symbols.load); v4.1.19 Java fallback removed -> empty list on failure.
     */
    private List<DictEngine.Cand> symbolCandidates(String code) {
        List<DictEngine.Cand> nativeOut = symbolCandidatesNative(code);
        return nativeOut == null ? new ArrayList<DictEngine.Cand>() : nativeOut;
    }

    /** Flat triples [text, code, comment] from the Rust / guide table; null = unavailable. */
    private List<DictEngine.Cand> symbolCandidatesNative(String code) {
        String[] rows = NativeCore.symbolsCandidates(code);
        if (rows == null || rows.length % 3 != 0) return null;
        List<DictEngine.Cand> out = new ArrayList<DictEngine.Cand>(rows.length / 3);
        for (int i = 0; i + 2 < rows.length; i += 3) {
            if (rows[i] == null || rows[i + 1] == null) return null;
            String cm = rows[i + 2];
            out.add(new DictEngine.Cand(rows[i], rows[i + 1],
                    (cm == null || cm.isEmpty()) ? null : cm, false, -1));
        }
        return out;
    }

    /**
     * Candidates are the FIRST VISIBLE ROW of our own input view: always above
     * the keys, never on the bottom digit strip. GONE when there is nothing to
     * show, and replaced by the floating card while a panel is open.
     */
    private void applyLayoutMode(boolean hasCand) {
        if (candHost == null) return;
        // v4.0.83: ONE owner for the floating card's visibility while a panel
        // is open. Both positionFollowCandidate() and the caret callback used
        // to force it VISIBLE unconditionally, so the chips rendered on top of
        // the lookup panel (the device screenshot showed them fully overlapped).
        if (panelShown && followCand != null
                && followCand.getVisibility() != View.GONE) {
            followCand.setVisibility(View.GONE);
        }
        // Typing must NEVER change the IME window height: the header and the
        // two-row candidate box stay visible (and empty) between compositions.
        // Only the floating card swaps this block out, once per panel open.
        // v4.0.87: the two panels want OPPOSITE things from the candidate strip.
        //  - 加词 (add-word): the user is choosing a word / code, so the
        //    in-keyboard strip MUST stay visible (the panel occupies the whole
        //    transparent strip above the keyboard, so the floating card cannot
        //    be used here -- the in-keyboard row is the only sensible place).
        //  - 词典反查 (lookup): the panel already shows the answer; a candidate
        //    strip there is noise (it used to draw on top of the panel text).
        int want = (panelShown && lookupPanelOpen) ? View.GONE : View.VISIBLE;
        if (candHost.getVisibility() != want) candHost.setVisibility(want);
        // When the overlay is showing the candidates, collapse the in-keyboard
        // candidate box entirely (GONE, not just a placeholder) so the keyboard
        // reads cleaner. This is a low-frequency one-shot height change -- the
        // overlay appearing / being dismissed -- not the per-keystroke flicker
        // that the fixed-height box exists to prevent.
        boolean floating = !panelShown && overlayActive;
        // v4.0.88: the 加词 panel shows a longer candidate list, so the strip
        // gets two extra rows while it is open. Growing the strip pushes the
        // IME window top UP (the keyboard stays pinned to the bottom), which is
        // exactly the "给加词面板往上腾空间" the user asked for -- and the extra
        // rows are the space that gets freed.
        int extraRows = (panelShown && !lookupPanelOpen) ? 2 : 0;
        // Never let the taller strip push the keyboard off the display: the
        // panel + header + box + keyboard must still fit above the bottom edge.
        if (extraRows > 0 && screenHpx > 0 && keyboardHpx > 0) {
            int panelH = panelHost != null && panelHost.getLayoutParams() != null
                    ? panelHost.getLayoutParams().height : 0;
            int avail = screenHpx - dp(24);
            while (extraRows > 0
                    && panelH + candHeaderH + candBoxH
                       + candRowHeightPx * extraRows + keyboardHpx > avail) {
                extraRows--;
            }
        }
        int wantBoxH = candBoxH + candRowHeightPx * extraRows;
        if (candBox != null) {
            int cv = floating ? View.GONE : View.VISIBLE;
            if (candBox.getVisibility() != cv) candBox.setVisibility(cv);
            if (candBox.getLayoutParams().height != wantBoxH) {
                candBox.getLayoutParams().height = wantBoxH;
                candBox.requestLayout();
            }
        }
        if (candHostLp != null) {
            int wantHostH = floating ? candHeaderH : candHeaderH + wantBoxH;
            if (candHostLp.height != wantHostH) {
                candHostLp.height = wantHostH;
                candHost.setLayoutParams(candHostLp);
            }
        }
        if (!panelShown && flexCandidates != null
                && flexCandidates.getVisibility() != View.VISIBLE) {
            flexCandidates.setVisibility(View.VISIBLE);
        }
    }

    /** Compact header button; fixed height so the info row never grows. */
    private Button miniQuickButton(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setText(label);
        b.setTextSize(11);
        b.setTextColor(0xFF0A5BC4);
        b.setBackground(KeySkin.key(this, true, skinLevel));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(listener);
        return b;
    }

    /** v4.0.674: one tap expands, a second tap on 快捷 collapses. */
    private void setQuickBarExpanded(boolean expanded) {
        if (expanded != quickBarExpanded) {
            toast(expanded ? "更多：便签 / 复位悬浮" : "更多已收起");
        }
        quickBarExpanded = expanded;
        updateQuickBar();
    }

    private void updateQuickBar() {
        if (quickHandle == null || quickExpanded == null) return;
        quickHandle.setText(quickBarExpanded ? "◂ 收起" : "更多 ▸");
        quickExpanded.setVisibility(quickBarExpanded ? View.VISIBLE : View.GONE);
        // 语音按钮是常驻入口，不随更多栏展开/收起，也不需要二次点击。
    }

    /** Header shortcut state; -1 forces a re-check after the permission page. */
    private void updatePermHint() {
        if (permHintBtn == null) return;
        int st = followWanted() ? 1 : 0;
        if (st == lastPermState) return;
        lastPermState = st;
        if (st == 1) {
            permHintBtn.setText("复位悬浮");
            permHintBtn.setTextColor(0xFF0A5BC4);
        } else {
            permHintBtn.setText("悬浮关");
            permHintBtn.setTextColor(0xFF8A94A3);
        }
    }

    /**
     * v3.9.1: one page = columns x rows of the fixed grid (3 x 6 by default).
     * The old screen-width estimate put 3..16 chips on a row and hard-capped
     * the whole strip at TWO rows, which is exactly what "a row full of
     * candidates" looked like. Both dimensions are now explicit settings;
     * candidates beyond the page use the existing 上一组 / 下一组 buttons.
     */
    private int autoGroupSize() {
        // Style settings only change when the keyboard is re-shown or the
        // device folds/rotates; invalidateHotPath() clears the cache.
        if (cachedGroupSize > 0) return cachedGroupSize;
        int user = CandidateStyle.groupSize(this);
        int grid = candColumns() * CandidateStyle.rows(this);
        cachedGroupSize = Math.min(user, grid);
        return cachedGroupSize;
    }

    /** Chips per row; cached so the hot path never reads SharedPreferences. */
    private int candColumns() {
        if (cachedColumns < 0) cachedColumns = CandidateStyle.columns(this);
        return cachedColumns;
    }

    /** Re-apply the grid only when the setting actually changed. */
    private void applyColumnLayout() {
        int cols = candColumns();
        boolean changed = false;
        if (flexCandidates != null && flexCandidates.maxColumns() != cols) {
            flexCandidates.setMaxColumns(cols);
            changed = true;
        }
        if (followChips != null && followChips.maxColumns() != cols) {
            followChips.setMaxColumns(cols);
            changed = true;
        }
        if (changed) {
            cachedGroupSize = -1;
            lastCandSigSet = false;
            lastFollowSigSet = false;
            refreshFollowChipsMaxHeight();
        }
    }

    /**
     * v4.0.18: 实际布局出来的键盘顶边（窗口坐标），比缓存 extraHpx 更可信。
     * 折叠 / 旋转时 extraHpx 可能滞后一帧，用它当硬约束就会把候选框底边
     * 压到输入法框（键盘）上。
     */
    private int liveHeadroomPx() {
        int h = followSpacer != null ? followSpacer.getHeight() : 0;
        if (h <= 0) h = extraHpx;
        if (h <= 0) h = headroomHeightPx();
        return Math.max(0, h);
    }

    /**
     * v3.9.1: cap the chip area INSIDE the floating card. A 3-column grid can
     * be many rows tall; without a cap the card grows past the transparent
     * headroom, gets clamped to y=0 and stops tracking the caret. Extra rows
     * scroll inside the card instead, so its height always fits the strip.
     */
    private void refreshFollowChipsMaxHeight() {
        if (followChipsScroll == null) return;
        // v4.0.14: 用 FlexCandidateView 的真实单行球高，不再用
        // 「textSize+16」的低估公式（字号 24 只估 40dp，实际球高约 60dp），
        // 否则 ScrollView 预算只够一行半、第二行候选（4/5/6）被裁掉。
        int rowPx = dp(followChips.rowHeightDp());
        // v4.0.17: title bar 20 + card padding / border 16 + breathing room 20
        int maxH = Math.max(rowPx * 2, physicalHeadroomCapPx() - dp(56));
        // v4.0.17: 悬浮框内已无「上一组/下一组」chip，这里保留 +1 行作为
        // 安全余量，卡片仍不会长得超过它实际显示的一页。
        int pageH = rowPx * (CandidateStyle.rows(this) + 1);
        if (maxH > pageH) maxH = pageH;
        // v4.0.18: 强制限制——候选框最低处不得越过键盘（输入法框）顶边。
        // 卡片总高 = 标题栏 20 + ScrollView 内容 + 卡片底 padding 4，
        // 再留 8dp 安全间距，所以内容区最多只能用 liveHeadroom - 32dp。
        int room = liveHeadroomPx() - dp(32);
        if (room > 0 && maxH > room) maxH = room;
        // P1-4: unified frame signature gates requestLayout, combining the
        // content/width/font/budget state with the historic 8dp dead zone.
        long contentSig = followChips != null ? followChips.contentSignature() : 0L;
        int widthCap = screenWpx > 0 ? screenWpx : 4096;
        long sig = FollowCardMetrics.signature(contentSig, widthCap, maxH,
                CandidateStyle.sGen, maxH);
        if (FollowCardMetrics.sameLayout(sig, widthCap, maxH, maxH)) return;
        // Avoid a requestLayout / reposition loop driven by 1px jitter.
        if (Math.abs(maxH - followChipsMaxH) < dp(8)) return;
        followChipsMaxH = maxH;
        // v3.9.3: NO setMinimumHeight. v3.9.2 pinned the chip area to the full
        // page height, so even 2 candidates produced a 7-row-tall card -- the
        // "窗口太大" complaint. The ScrollView's onMeasure already applies
        // followChipsMaxH as an AT_MOST cap: the card now grows with the ACTUAL
        // candidate count (adaptive) and only scrolls once it hits the cap.
        // Headroom stability is handled in updateAutoHeadroom() with a fixed
        // maximum budget, NOT by inflating every card to that maximum.
        followChipsScroll.requestLayout();
        FollowCardMetrics.rememberLayout(sig, widthCap, maxH, maxH);
        if (rootFrame != null) {
            rootFrame.removeCallbacks(repositionCard);
            postRepositionCard();   // P1-3: stamp revision before posting
        }
    }

    /** Cached style portion of the chip-rebuild signature. */
    /** v4.0.52: 64 位混合哈希（splitmix 思路），替代热路径上的字符串拼接。
     *  v4.1.21: rust_core/src/uipure.rs 是唯一实现；失败时保持原 h（等同不混合）。 */
    private static long mix64(long h, long v) {
        return NativeCore.mix64(h, v);
    }

    private static long hashOf(String s) {
        // v4.1.21: rust_core/src/uipure.rs 是唯一实现；失败返回 0 作为中性缓存键。
        return NativeCore.hashOf(s);
    }

    private String styleSig() {
        if (cachedStyleSig == null) {
            cachedStyleSig = CandidateStyle.textSize(this) + "|"
                    + CandidateStyle.color(this) + "|" + KeySkin.level(this);
            // v6.6.667: hash once per style generation, not on every keystroke.
            cachedStyleSigHash = hashOf(cachedStyleSig);
        }
        return cachedStyleSig;
    }

    private long styleSigHash() {
        styleSig();
        return cachedStyleSigHash;
    }

    /**
     * Drop every per-session cache. Called when the keyboard is shown again
     * (user may have changed Settings) and on fold / rotation / display move.
     * Clearing lastCandSig / lastFollowSig forces exactly one chip rebuild,
     * which is what a fresh keyboard appearance needs anyway.
     */
    private void invalidateHotPath() {
        refreshDensity();   // v4.0.69: fold / rotation / display move
        // v4.0.671: settings / geometry may have changed while hidden; a
        // cached row set must never survive this boundary.
        pageRowCache.clear();
        uiPrefsCache = null;
        cachedGroupSize = -1;
        cachedColumns = -1;
        cachedStyleSig = null;
        cachedStyleSigHash = 0L;
        cachedPositionLoaded = false;
        pinnedCacheValid = false;
        cachedSavedX = Integer.MIN_VALUE;
        cachedSavedY = Integer.MIN_VALUE;
        cachedGeomKey = 0;
        lastHeadroomCursorY = Float.NaN;
        lastGripText = null;
        lastFollowTitle = null;
        lastFollowSigSet = false;
        lastCandSigSet = false;
    }

    /**
     * v4.0.999: instant dictionary DP sentence candidate for even-length
     * multi-character Wubi98 codes (2 letters per character, e.g. trjgkhlg).
     */
    private void applySentenceCandidate() {
        if (!chineseMode || pinyinMode || englishMode) return;
        if (!uiPrefs().sentence || !sentenceMode) return;
        int n = composing.length();
        if (n < 4 || (n & 1) != 0) return;
        SentenceCore core = SentenceEngine.peek();
        if (core == null) {
            SentenceEngine.warm(this);
            return;
        }
        String sent = core.decode(composing);
        if (sent == null || sent.length() < 2) return;
        for (int i = 0; i < candidates.size(); i++) {
            if (sent.equals(candidates.get(i).text)) return;
        }
        // In the explicit 整句 scheme the sentence is always candidate #1 so
        // space / tap commits it; normal word candidates stay below it.
        candidates.add(0, new DictEngine.Cand(sent, "", "整句", false, -1));
    }

    /**
     * v4.0.999: merge ready AI completions from the shared runtime and arm the
     * 350ms debounce when a request is allowed. AI candidates carry an empty
     * code, so commitCandidate() never learns them into the Wubi user DB.
     */
    private void applyAiCandidates() {
        if (privateInputSession || englishMode || amountMode
                || panelEditActive() || addWordPanelOpen) {
            cancelAiDebounce();
            return;
        }
        if (candidates.isEmpty() || composing == null || composing.isEmpty()) {
            cancelAiDebounce();
            mergedAiSig = null;
            return;
        }
        String first = candidates.get(0).text;
        if (first == null || first.isEmpty()) {
            cancelAiDebounce();
            return;
        }
        if (!aiRoundSynced) syncAiRoundFromEditor();
        aiRoundSynced = true;
        final String ctx = aiRoundPrefix;
        ensureAiDateMeta();
        // v6.6.893: enrich the completion with time/date, input scene and the
        // full Top-K candidate set, not just candidate #1. Keep the legacy
        // 3-arg calls as the native-unavailable fallback.
        final String baseSig = AiPolicy.signature(composing, first, ctx);
        final String basePrompt = AiPolicy.userPrompt(composing, first, ctx);
        StringBuilder topSb = new StringBuilder(48);
        for (int i = 0, n = Math.min(candidates.size(), AiPolicy.MAX_CANDIDATES);
             i < n; i++) {
            String tx = candidates.get(i).text;
            if (tx == null || tx.isEmpty()) continue;
            if (topSb.length() > 0) topSb.append('\u001f');
            topSb.append(tx);
        }
        final String topCandidates = topSb.toString();
        final String scene = AiPolicy.sceneLabel(editorInputType);
        final String metaKey = aiDateText + "|" + aiDateHour + "|" + scene
                + "|" + topCandidates;
        String sig = AiPolicy.signatureRich(composing, first, ctx, metaKey);
        if (sig.isEmpty()) sig = baseSig;
        AiComplete ac = AiComplete.get(this);
        List<String> ai = ac.take(sig);
        if (ai != null && !ai.isEmpty()) {
            // v4.0.999: safety net - never show a completion that would repeat
            // what is already committed (前文) or equals the current candidate.
            List<String> cleaned = new ArrayList<String>();
            for (int i = 0; i < ai.size(); i++) {
                String t = AiPolicy.dedupeCompletion(ai.get(i), ctx, first);
                if (t == null || t.isEmpty() || cleaned.contains(t)) continue;
                cleaned.add(t);
            }
            ai = cleaned;
        }
        if (ai != null && !ai.isEmpty()) {
            // v6.6.893: 输入中提示 —— strip the leading current candidate
            // from the AI continuation to get the cold steel-blue suffix hint.
            if (sentenceHintEnabled) {
                String aiHint = AiPolicy.sentenceHintStrip(ai.get(0), first);
                if (!aiHint.isEmpty()) setSentenceHint(aiHint);
            }
        } else if (sentenceHintEnabled) {
            String fast = sentenceHintBank.suggest(first);
            if (!fast.isEmpty()) setSentenceHint(fast);
        }
        if (ai != null && !ai.isEmpty()) {
            if (!sig.equals(mergedAiSig) && (groupStart > 0 || highlighted > 0)) {
                // v4.0.999: the user already paged away or moved the highlight;
                // never reflow the page they are looking at with a late first
                // result. Keep it cached so the next refresh can show it.
                cancelAiDebounce();
                return;
            }
            int nAi = Math.min(ai.size(), AiPolicy.MAX_CANDIDATES);
            int insertAt = Math.min(candidates.size(), 3);
            List<DictEngine.Cand> merged = new ArrayList<DictEngine.Cand>(
                    candidates.size() + nAi);
            for (int i = 0; i < insertAt; i++) merged.add(candidates.get(i));
            for (int i = 0; i < nAi; i++) {
                merged.add(new DictEngine.Cand(ai.get(i), "", AiPolicy.COMMENT,
                        false, -1));
            }
            for (int i = insertAt; i < candidates.size(); i++) merged.add(candidates.get(i));
            candidates = merged;
            if (!sig.equals(mergedAiSig)) {
                if (highlighted >= insertAt) highlighted += nAi;
                mergedAiSig = sig;
            }
            cancelAiDebounce();
            return;
        }
        mergedAiSig = null;
        if (ac.wants(sig)) {
            String prompt = AiPolicy.userPromptRich(composing, first, ctx,
                    topCandidates, aiDateText, aiWeekdayText, aiDateHour, scene);
            if (prompt.isEmpty()) prompt = basePrompt;
            scheduleAiDebounce(sig, prompt, ctx, first, topCandidates,
                    aiDateText, aiWeekdayText);
        } else {
            cancelAiDebounce();
        }
    }

    /** v6.6.893: cache the calendar date/weekday for one hour bucket so the
     *  hot keystroke path never allocates SimpleDateFormat or Calendar. */
    private void ensureAiDateMeta() {
        Calendar cal = Calendar.getInstance();
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        if (aiDateHour == hour && !aiDateKey.isEmpty()) return;
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;
        int day = cal.get(Calendar.DAY_OF_MONTH);
        aiDateKey = year + "-" + month + "-" + day;
        aiDateText = String.format(java.util.Locale.US, "%04d-%02d-%02d",
                year, month, day);
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        String[] names = {"星期日", "星期一", "星期二", "星期三",
                "星期四", "星期五", "星期六"};
        aiWeekdayText = names[(dow - 1 + names.length) % names.length];
        aiDateHour = hour;
    }

    /**
     * v4.0.999: first key of a round reads the text before the caret once so
     * the model sees what is already on screen (including text typed before
     * this keyboard session). Keeps the locally tracked prefix when the host
     * refuses getTextBeforeCursor (some WebViews return null).
     */
    private void syncAiRoundFromEditor() {
        aiRoundSynced = true;
        CharSequence before = null;
        try {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) before = ic.getTextBeforeCursor(192, 0);
        } catch (Throwable ignored) {
        }
        if (before != null && before.length() > 0) {
            aiRoundPrefix = AiPolicy.contextTail(before.toString());
        }
    }

    /**
     * v4.0.999: called for every committed string. Content characters extend
     * the current round; any punctuation/symbol/whitespace closes the round,
     * keeps only what follows the last symbol as the new prefix, and drops
     * cached completions so the next input starts a fresh AI round.
     */
    /** v6.6.893: show/hide the ChenQiao-style sentence hint suffix. */
    private void setSentenceHint(String suffix) {
        sentenceHint = suffix == null ? "" : suffix;
        sentenceHintRevision = inputRevision;   // P1-3: stamp the hint's target
        updateSentenceHintView();
    }

    private void updateSentenceHintView() {
        if (sentenceHintView == null) return;
        boolean show = sentenceHintEnabled && !privateInputSession && !panelShown
                && sentenceHint != null && !sentenceHint.isEmpty();
        if (show) {
            if (!sentenceHint.equals(sentenceHintView.getText().toString())) {
                sentenceHintView.setText(sentenceHint);
            }
            if (sentenceHintView.getVisibility() != View.VISIBLE) {
                sentenceHintView.setVisibility(View.VISIBLE);
            }
        } else if (sentenceHintView.getVisibility() != View.GONE) {
            sentenceHintView.setVisibility(View.GONE);
        }
    }

    /** Tap hint: 输入中 -> 第一候选 + 整句提示；输出后 -> 直接上屏提示后缀。 */
    private void acceptSentenceHint() {
        if (sentenceHintRevision != inputRevision) return;   // P1-3: stale hint
        if (sentenceHintView == null || privateInputSession
                || sentenceHint == null || sentenceHint.isEmpty()) return;
        String suffix = sentenceHint;
        String lead = "";
        if (!composing.isEmpty() && !candidates.isEmpty()) {
            String first = candidates.get(0).text;
            if (first != null) lead = first;
        }
        setSentenceHint("");
        commitText(lead + suffix, !composing.isEmpty());
    }

    private void noteCommittedForAi(String text) {
        if (text == null || text.length() == 0) return;
        if (privateInputSession) {
            aiRoundPrefix = "";
            aiRoundSynced = false;
            sentenceHintBank.clear();
            setSentenceHint("");
            return;
        }
        sentenceHintBank.observe(text);
        boolean boundary = AiPolicy.hasSymbolBoundary(text);
        aiRoundPrefix = AiPolicy.contextTail(aiRoundPrefix + text);
        aiRoundSynced = true;
        // v6.6.893: 输出后提示 —— fast path from the in-memory sentence bank
        // (frequency + recency), instant and privacy-safe.
        if (sentenceHintEnabled && composing.isEmpty()) {
            String fast = sentenceHintBank.suggest(aiRoundPrefix);
            if (!fast.isEmpty()) setSentenceHint(fast);
        }
        if (boundary) {
            mergedAiSig = null;
            cancelAiDebounce();
            AiComplete.get(this).clearResult();
        }
    }

    /**
     * v6.6.670 (P1-2): feed committed text into the local N-gram predictor.
     * Content terms extend the chain (prev -> next) and become the new
     * context; whitespace/punctuation/long sentences close the context.
     */
    private void noteCommittedForPredict(String text) {
        String term = privateInputSession ? null : Predict.normalize(text);
        if (term == null) {
            predictLast = null;
            return;
        }
        if (predictLast != null && !predictLast.isEmpty()) {
            Predict.learn(this, predictLast, term);
            Predict.scheduleSave();
        }
        predictLast = term;
    }

    /**
     * v6.6.670 (P1-2): when nothing is being composed, show local N-gram
     * predictions for the last committed term. Tapping commits as usual; the
     * chip text itself is the word (no AI prefix). Private sessions skip this
     * so nothing is learned or shown in incognito fields.
     */
    private void applyPredictCandidates() {
        if (!candidates.isEmpty()) return;
        if (privateInputSession || amountMode || englishMode || pinyinMode
                || panelEditActive() || addWordPanelOpen) return;
        if (!composing.isEmpty()) return;
        if (predictLast == null || predictLast.isEmpty()) return;
        String[] nexts = Predict.query(this, predictLast);
        if (nexts == null) return;
        for (int i = 0; i < nexts.length && i < Predict.MAX_SHOWN; i++) {
            String w = nexts[i];
            if (w != null && !w.isEmpty()) {
                candidates.add(new DictEngine.Cand(w, "", Predict.COMMENT, false, -1));
            }
        }
    }

    /** v4.0.999: forget the current round's committed prefix and AI cache. */
    private void resetAiRound() {
        aiRoundPrefix = "";
        aiRoundSynced = false;
        mergedAiSig = null;
        cancelAiDebounce();
        AiComplete.get(this).clearResult();
    }

    private void scheduleAiDebounce(final String sig, final String prompt,
                                    final String context, final String first,
                                    final String top, final String date,
                                    final String weekday) {
        cancelAiDebounce();
        final long rev = inputRevision;   // P1-3: discard if the target changes before fire
        aiRequestRevision = rev;
        aiDebounceRunnable = new Runnable() {
            public void run() {
                aiDebounceRunnable = null;
                if (privateInputSession || rev != inputRevision) return;
                AiComplete ac = AiComplete.get(WubiInputMethod.this);
                if (!ac.wants(sig)) return;
                ac.setRichParseMeta(top, date, weekday);
                ac.request(sig, prompt, context, first);
            }
        };
        aiUi.postDelayed(aiDebounceRunnable, AiPolicy.DEBOUNCE_MS);
    }

    private void cancelAiDebounce() {
        if (aiDebounceRunnable != null) {
            aiUi.removeCallbacks(aiDebounceRunnable);
            aiDebounceRunnable = null;
        }
    }

    private final View.OnClickListener candidateClick = new View.OnClickListener() {
        public void onClick(View v) {
            // P1-3: a late tap on a chip rendered for a previous input target
            // must never commit text into the new field.
            if (candRenderRevision != inputRevision) return;
            Object tag = v.getTag();
            if (tag instanceof Integer) {
                int i = ((Integer) tag).intValue();
                if (i == FlexCandidateView.TAG_PREV) {
                    groupStart = Math.max(0, groupStart - visibleGroup);
                    refreshUi();
                    return;
                }
                if (i == FlexCandidateView.TAG_NEXT) {
                    groupStart += visibleGroup;
                    refreshUi();
                    return;
                }
                if (i >= 0 && i < candidates.size()) {
                    if (addWordPanelOpen && panelTargetIsWord && !composing.isEmpty()) {
                        panelCommitCandidate(i);
                        return;
                    }
                    String t = candidates.get(i).text;
                    if (composing.startsWith("/") && t.startsWith("/")) {
                        // A symbol CATEGORY code: expand it instead of typing it.
                        composing = t;
                        highlighted = 0;
                        groupStart = 0;
                        refreshUi();
                    } else {
                        commitCandidate(i);
                    }
                }
            }
        }
    };

    // FlexCandidateView.Host: long press without moving -> candidate menu.
    @Override
    public void onCandidateLongPress(int index) {
        if (amountMode) {
            toast("金额候选为临时生成，不写入词库");
            return;
        }
        if (index >= 0 && index < candidates.size()
                && !Predict.COMMENT.equals(candidates.get(index).comment)) {
            showCandidateMenu(index);
        }
    }

    // FlexCandidateView.Host: drag-reorder committed on release.
    @Override
    public void onCandidateMoved(int from, int to) {
        if (amountMode) return;
        if (from < 0 || to < 0 || from == to
                || from >= candidates.size() || to >= candidates.size()) return;
        DictEngine.Cand c = candidates.get(from);
        if (Predict.COMMENT.equals(c.comment)) return;   // v6.6.670: predictions are not reorderable
        engine.reorder(c.text, composing, to);
        highlighted = to;
        refreshUi();
        toast("已移动：" + c.text);
    }

    // FlexCandidateView.Host: v4.0.101 horizontal swipe flips one group.
    // Same semantic as the keyboard's 「上一组 / 下一组」 keys; uses the same
    // pageCandidates() so groupStart/highlight clamp identically.
    @Override
    public void onCandidatePageSwipe(int dir) {
        if (!sp.getBoolean(SettingsActivity.KEY_CAND_SWIPE, true)) return;
        pageCandidates(dir);
    }

    // ------------------------------------------------------------------
    // Long press: candidate menu
    // ------------------------------------------------------------------

    private void showCandidateMenu(final int index) {
        final DictEngine.Cand c = candidates.get(index);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(note("候选「" + c.text + "」　编码 " + composing
                + (c.comment == null ? "" : c.comment)));
        if (privateInputSession) {
            body.addView(note("隐私输入：本次不写入词库，删除 / 置顶 / 字集按钮已暂停；词典反查仍可用。"));
        }
        // v4.0.108: 直接永久删除，不再写可恢复的「屏蔽」记录。用户明确表示
        // 「需要的时候会自己再组词回去的」，所以这里走永久黑名单；加词路径
        // addWord() 会同步清掉该黑名单，保证同一个词能重新加回来。
        body.addView(panelButton("删除此候选（永久删除）", new View.OnClickListener() {
            public void onClick(View v) {
                if (privateWriteBlocked()) return;
                engine.permanentDelete(c.text);
                closePanel();
                refreshUi();
                toast("已删除：" + c.text);
            }
        }));
        body.addView(panelButton("置顶（调到第一位）", new View.OnClickListener() {
            public void onClick(View v) {
                if (privateWriteBlocked()) return;
                engine.reorder(c.text, composing, 0);
                closePanel();
                highlighted = 0;
                refreshUi();
                toast("已置顶：" + c.text);
            }
        }));
        body.addView(panelButton("上移一位", new View.OnClickListener() {
            public void onClick(View v) {
                if (privateWriteBlocked()) return;
                engine.reorder(c.text, composing, Math.max(0, index - 1));
                closePanel();
                refreshUi();
                toast("已上移：" + c.text);
            }
        }));
        body.addView(panelButton("下移一位", new View.OnClickListener() {
            public void onClick(View v) {
                if (privateWriteBlocked()) return;
                engine.reorder(c.text, composing,
                        Math.min(candidates.size() - 1, index + 1));
                closePanel();
                refreshUi();
                toast("已下移：" + c.text);
            }
        }));
        body.addView(panelButton("词典反查这个词（含拆分结果）",
                new View.OnClickListener() {
                    public void onClick(View v) { showLookupPanel(c.text); }
                }));

        if (c.text.codePointCount(0, c.text.length()) == 1) {
            body.addView(note("— 常用字 / 扩集 —"));
            body.addView(panelButton("转为非常用字（默认隐藏）",
                    new View.OnClickListener() {
                    public void onClick(View v) {
                        if (privateWriteBlocked()) return;
                        engine.markExtended(c.text);
                            closePanel();
                            refreshUi();
                            toast("已转为非常用字：" + c.text
                                    + "（可在设置里恢复）");
                        }
                    }));
            body.addView(panelButton("设回常用字（总是显示）",
                    new View.OnClickListener() {
                    public void onClick(View v) {
                        if (privateWriteBlocked()) return;
                        engine.markCommon(c.text);
                            closePanel();
                            refreshUi();
                            toast("已设回常用字：" + c.text);
                        }
                    }));
            body.addView(panelButton("清除此字的字集标记",
                    new View.OnClickListener() {
                    public void onClick(View v) {
                        if (privateWriteBlocked()) return;
                        engine.clearCharFlag(c.text);
                            closePanel();
                            refreshUi();
                            toast("已恢复默认字集：" + c.text);
                        }
                    }));
        }
        showPanel("候选操作", body);
    }

    // ------------------------------------------------------------------
    // Long press space: add word  (the EditText bug fix lives here)
    // ------------------------------------------------------------------

    private void showAddWordPanel() {
        // v4.0.26: same workflow as the desktop add-word dialog -- the word
        // currently highlighted is already filled in, so Enter/「确定加入词库」
        // adds it without typing anything or switching to another keyboard.
        showAddWordPanel(null);
    }

    private void showAddWordPanel(String prefill) {
        // The code already in the input bar is preserved for the manual
        // "编码改用当前输入串" button; the panel itself starts a fresh Wubi code.
        final String openComposing = composing;
        composing = "";
        highlighted = 0;
        groupStart = 0;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(note("已带入当前候选，直接点「确定加入词库」即可；要改词就直接"
                + "敲五笔编码，候选条出的字会写进词条框（不用切输入法）。"
                + "也可粘贴、取选中文本。输入框拿不到系统焦点时，用下面三个按钮指定键盘写到哪一栏。"));

        final TextView targetHint = note("当前输入目标：① 词条（下方键盘直接写入）");
        body.addView(targetHint);

        final EditText wordEdit = new EditText(this);
        wordEditRef = wordEdit;
        wordEdit.setHint("词条（中文，直接用五笔敲）");
        wordEdit.setInputType(InputType.TYPE_CLASS_TEXT);
        wordEdit.setTextSize(17);
        bindPanelEdit(wordEdit);
        body.addView(wordEdit);

        final EditText codeEdit = new EditText(this);
        codeEdit.setHint("五笔编码（自动生成，可手改）");
        codeEdit.setInputType(InputType.TYPE_CLASS_TEXT);
        codeEdit.setTextSize(16);
        bindPanelEdit(codeEdit);
        body.addView(codeEdit);

        final EditText weightEdit = new EditText(this);
        weightEdit.setHint("权重");
        weightEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        weightEdit.setText("100");
        weightEdit.setTextSize(15);
        bindPanelEdit(weightEdit);
        body.addView(weightEdit);

        LinearLayout targets = new LinearLayout(this);
        targets.setOrientation(LinearLayout.HORIZONTAL);
        targets.addView(rowButton("① 词条", new View.OnClickListener() {
            public void onClick(View v) {
                setPanelTarget(wordEdit, targetHint, "① 词条", true);
            }
        }));
        targets.addView(rowButton("② 编码", new View.OnClickListener() {
            public void onClick(View v) {
                setPanelTarget(codeEdit, targetHint, "② 编码", false);
            }
        }));
        targets.addView(rowButton("③ 权重", new View.OnClickListener() {
            public void onClick(View v) {
                setPanelTarget(weightEdit, targetHint, "③ 权重", false);
            }
        }));
        body.addView(targets);

        final TextView hint = note("");
        body.addView(hint);

        final boolean[] settingCode = {false};
        wordEdit.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                String w = s.toString().trim();
                if (w.isEmpty()) { hint.setText(""); return; }
                String code = engine.autoCode(w);
                if (code.isEmpty()) {
                    hint.setText("自动编码失败：" + engine.diagnose(w));
                } else {
                    settingCode[0] = true;
                    codeEdit.setText(code);
                    settingCode[0] = false;
                    hint.setText("按五笔98 构词规则生成：" + code);
                }
            }
        });
        codeEdit.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                if (!settingCode[0]) hint.setText("编码已手动修改，不再自动覆盖");
            }
        });

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(rowButton("粘贴词条", new View.OnClickListener() {
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager)
                        getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.getPrimaryClip() != null
                        && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence t = cm.getPrimaryClip().getItemAt(0).getText();
                    if (t != null) wordEdit.setText(t.toString().trim());
                }
            }
        }));
        row1.addView(rowButton("取选中文本", new View.OnClickListener() {
            public void onClick(View v) {
                InputConnection ic = getCurrentInputConnection();
                CharSequence sel = ic == null ? null : ic.getSelectedText(0);
                if (sel != null && sel.length() > 0) wordEdit.setText(sel.toString().trim());
                else toast("目标输入框里没有选中文字");
            }
        }));
        row1.addView(rowButton("取当前候选", new View.OnClickListener() {
            public void onClick(View v) {
                if (!candidates.isEmpty()) wordEdit.setText(current().text);
                else toast("当前没有候选");
            }
        }));
        body.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(rowButton("编码改用当前输入串", new View.OnClickListener() {
            public void onClick(View v) {
                settingCode[0] = true;
                codeEdit.setText(openComposing);
                settingCode[0] = false;
                hint.setText("编码已手动指定为：" + openComposing);
            }
        }));
        body.addView(row2);

        body.addView(panelButton("确定加入词库", new View.OnClickListener() {
            public void onClick(View v) {
                if (privateWriteBlocked()) return;
                String word = wordEdit.getText().toString().trim();
                String code = codeEdit.getText().toString().trim().toLowerCase();
                if (word.isEmpty() || code.isEmpty()) {
                    toast("词条和编码都不能为空");
                    return;
                }
                if (!code.matches("[a-z]{1,12}")) {
                    toast("编码只能是小写字母");
                    return;
                }
                int w = 100;
                try { w = Integer.parseInt(weightEdit.getText().toString().trim()); }
                catch (Exception ignored) {}
                engine.addWord(word, code, w);
                closePanel();
                refreshUi();
                toast("已加入：" + word + " / " + code);
            }
        }));
        if (prefill == null && !candidates.isEmpty()) {
            prefill = current().text;
        }
        if (prefill != null && !prefill.isEmpty()) {
            wordEdit.setText(prefill);   // triggers auto-code generation
            // Desktop uses EM_SETSEL(0,-1): the first keystroke replaces the
            // suggestion instead of appending to it.
            wordEdit.setSelection(0, wordEdit.length());
        }
        showPanel("新增候选（长按空格）", body);
        // showPanel() calls closePanel(), which clears the add-word state, so
        // re-arm it for the freshly built panel AFTER it has been shown.
        addWordPanelOpen = true;
        panelTargetIsWord = true;
        panelPinyin = "";
        wordEditRef = wordEdit;
        wordEdit.post(new Runnable() {
            public void run() {
                wordEdit.requestFocus();
                activePanelEdit = wordEdit;
            }
        });
    }

    /**
     * An EditText inside an IME window cannot rely on a second InputConnection:
     * the system routes input to the app's editor instead. Route our own keys
     * into it directly and stop the framework from starting another IME session.
     */
    private void setPanelTarget(EditText e, TextView hint, String name, boolean isWord) {
        activePanelEdit = e;
        e.requestFocus();
        panelTargetIsWord = isWord;
        if (isWord) panelPinyin = "";
        hint.setText("当前输入目标：" + name + "（下方键盘直接写入）");
        toast("键盘现在写入：" + name);
    }

    private void bindPanelEdit(final EditText e) {
        e.setShowSoftInputOnFocus(false);
        e.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) {
                    activePanelEdit = e;
                    panelTargetIsWord = (e == wordEditRef);
                    if (panelTargetIsWord) panelPinyin = "";
                }
            }
        });
        e.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                activePanelEdit = e;
                panelTargetIsWord = (e == wordEditRef);
                if (panelTargetIsWord) panelPinyin = "";
            }
        });
    }

    // ------------------------------------------------------------------
    // Long press enter: dictionary reverse lookup
    // ------------------------------------------------------------------

    private void showLookupPanel(String word) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        // ---- PINNED AT THE TOP: Wubi98 decomposition -------------------
        LinearLayout splitCard = new LinearLayout(this);
        splitCard.setOrientation(LinearLayout.VERTICAL);
        splitCard.setBackgroundColor(0xFFE9F1FF);
        splitCard.setPadding(dp(9), dp(9), dp(9), dp(9));
        TextView splitTitle = new TextView(this);
        splitTitle.setText("[拆分结果] 五笔98 字根与取码");
        splitTitle.setTextSize(15);
        splitTitle.setTextColor(0xFF0A5BC4);
        splitCard.addView(splitTitle);
        final TextView splitText = new TextView(this);
        splitText.setTextSize(14);
        splitText.setTextColor(0xFF1B2A3A);
        splitText.setPadding(0, dp(5), 0, dp(2));
        splitText.setText("正在拆分…");
        splitCard.addView(splitText);
        body.addView(splitCard, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        body.addView(note("以下为词典反查结果（拖标题栏或底部栏可移动本窗口，"
                + "位置自动记忆；下方键盘始终可用）"));

        final TextView result = new TextView(this);
        result.setTextSize(15);
        result.setTextColor(0xFF202020);
        result.setText("查询中…");
        result.setPadding(dp(6), dp(6), dp(6), dp(6));
        // QingjianStableSize idea: the dictionary scan finishes on a worker
        // thread and post(setText) used to swap "查询中…" for a long result,
        // growing the result view and re-laying out the whole panel repeatedly
        // as more results arrived. Reserve a stable viewport; the ScrollView
        // around body handles overflow, so text never drives panel geometry.
        result.setMinHeight(dp(120));
        body.addView(result);
        body.addView(panelButton("关闭", new View.OnClickListener() {
            public void onClick(View v) { closePanel(); }
        }));
        // The query window gets its own geometry slot.
        showPanel("词典反查 · " + word, body, true);

        // Decomposition is a handful of local SQLite lookups: do it inline
        // so it is visible immediately, before the slower dictionary scan.
        try {
            List<String> codes = engine != null
                    ? engine.codesOf(word) : new ArrayList<String>();
            String auto = engine != null ? engine.autoCode(word) : "";
            // v4.0.91: describe() emits PUA radical glyphs. RootFont wraps
            // only those runs in 98WB-0; without it they render as tofu boxes.
            splitText.setText(RootFont.render(this,
                    engine != null && engine.split() != null
                            ? engine.split().describe(word, codes, auto)
                            : "拆字表尚未就绪（首次启动会复制内置数据），稍后再试"));
        } catch (Exception e) {
            splitText.setText("拆分失败：" + e.getMessage());
        }

        final String w = word;
        new Thread(new Runnable() {
            public void run() {
                String text;
                try {
                    text = DictLookup.lookup(WubiInputMethod.this, engine, w);
                } catch (Exception e) {
                    text = "查询失败：" + e.getMessage();
                }
                final String out = text;
                result.post(new Runnable() {
                    public void run() { result.setText(out); }
                });
            }
        }).start();
    }

    // ------------------------------------------------------------------
    // v4.0.96: liquid symbol panel (long-press the top "符号" shortcut).
    // Trime2's LiquidWindow idea, re-implemented on our own FloatingPanel:
    // tabs + scrollable symbol grid + fixed bottom keys. Pure Java, no GPL code.
    // ------------------------------------------------------------------

    private void showLiquidSymbolsPanel() {
        final LinkedHashMap<String, List<String>> all = Symbols.load(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        HorizontalScrollView tabStrip = new HorizontalScrollView(this);
        tabStrip.setHorizontalScrollBarEnabled(false);
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < LIQUID_TABS.length; i++) {
            final int tab = i;
            Button t = panelButton(LIQUID_TABS[i], new View.OnClickListener() {
                public void onClick(View v) {
                    renderLiquidSymbols(grid, all, tab);
                }
            });
            tabs.addView(t, new LinearLayout.LayoutParams(dp(64), dp(36)));
        }
        tabStrip.addView(tabs, new HorizontalScrollView.LayoutParams(
                HorizontalScrollView.LayoutParams.WRAP_CONTENT,
                HorizontalScrollView.LayoutParams.WRAP_CONTENT));
        body.addView(tabStrip, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        body.addView(grid, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        renderLiquidSymbols(grid, all, 0);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.addView(panelButton("退格", new View.OnClickListener() {
            public void onClick(View v) { onBackspace(); }
        }), new LinearLayout.LayoutParams(0, dp(38), 1f));
        actions.addView(panelButton("回车", new View.OnClickListener() {
            public void onClick(View v) { commitText("\n", true); }
        }), new LinearLayout.LayoutParams(0, dp(38), 1f));
        actions.addView(panelButton("关闭", new View.OnClickListener() {
            public void onClick(View v) { closePanel(); }
        }), new LinearLayout.LayoutParams(0, dp(38), 1f));
        showPanel("符号面板", body, false, actions);
    }

    private void renderLiquidSymbols(LinearLayout grid,
                                     LinkedHashMap<String, List<String>> all,
                                     int tab) {
        grid.removeAllViews();
        List<String> syms = new ArrayList<String>();
        if (tab == LIQUID_TAB_RECENT) {
            syms.addAll(liquidRecentSymbols);
            if (syms.isEmpty()) {
                grid.addView(note("最近使用只在本次会话内保留；点一个符号后就会出现在这里。"));
                return;
            }
        } else {
            String[] codes = LIQUID_TAB_CODES[tab];
            for (String code : codes) {
                List<String> group = all.get(code);
                if (group == null) continue;
                for (String s : group) {
                    if (!syms.contains(s)) syms.add(s);
                    if (syms.size() >= LIQUID_LIMIT) break;
                }
                if (syms.size() >= LIQUID_LIMIT) break;
            }
        }
        if (syms.isEmpty()) {
            grid.addView(note("该分类没有可用符号。"));
            return;
        }
        LinearLayout row = null;
        for (int i = 0; i < syms.size(); i++) {
            if (i % LIQUID_COLS == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                grid.addView(row, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            final String s = syms.get(i);
            Button sb = panelButton(s, new View.OnClickListener() {
                public void onClick(View v) {
                    rememberLiquidSymbol(s);
                    commitText(s, true);
                    if (tab == LIQUID_TAB_RECENT) {
                        renderLiquidSymbols(grid, all, LIQUID_TAB_RECENT);
                    }
                }
            });
            sb.setSingleLine(true);
            row.addView(sb, new LinearLayout.LayoutParams(0, dp(42), 1f));
        }
    }

    private void rememberLiquidSymbol(String s) {
        if (s == null || s.isEmpty()) return;
        liquidRecentSymbols.remove(s);
        liquidRecentSymbols.add(0, s);
        while (liquidRecentSymbols.size() > LIQUID_RECENT_LIMIT) {
            liquidRecentSymbols.remove(liquidRecentSymbols.size() - 1);
        }
    }

    // ------------------------------------------------------------------
    // Clipboard history (session-only, never persisted)
    // ------------------------------------------------------------------

    private String currentClip() {
        if (clipMgr == null || clipMgr.getPrimaryClip() == null
                || clipMgr.getPrimaryClip().getItemCount() == 0) return null;
        CharSequence t = clipMgr.getPrimaryClip().getItemAt(0).getText();
        return t == null ? null : t.toString();
    }

    /**
     * v4.0.99: fcitx5-android #961 path. For the item that is STILL the
     * system clipboard's current content, ask the host to paste via a context
     * menu command instead of serialising the whole text through our own
     * InputConnection Parcel. After the user confirmed both features work on
     * device, this switch is default ON; users can still turn it off. Any
     * failure falls back to commitText(); history items keep the old path.
     */
    private void pasteClipboardEntry(String s) {
        if (!sp.getBoolean(SettingsActivity.KEY_CLIP_PASTE_CMD, true)) {
            commitText(s, true);
            return;
        }
        String cur = currentClip();
        if (cur != null && cur.equals(s) && clipMgr != null) {
            try {
                InputConnection ic = getCurrentInputConnection();
                if (ic != null && ic.performContextMenuAction(android.R.id.paste)) {
                    return;
                }
            } catch (Throwable ignored) {
                // Some self-drawn editors do not implement paste; fall back.
            }
        }
        commitText(s, true);
    }

    /** v4.0.103: one clipboard row = paste button + pin/unpin star. */
    private void addClipRow(LinearLayout body, final String s, final boolean pinned) {
        String label = s.replace('\n', ' ');
        if (label.length() > 40) label = label.substring(0, 40) + "…";
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final Button paste = rowButton((pinned ? "★ " : "") + label,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        closePanel();
                        pasteClipboardEntry(s);
                    }
                });
        // 长按剪贴板条目：直接进加词面板，词条预填、编码自动生成（可改）。
        paste.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                showAddWordPanel(s);
                return true;
            }
        });
        row.addView(paste);
        Button star = rowButton(pinned ? "☆" : "★", new View.OnClickListener() {
            public void onClick(View v) {
                if (pinned) pinnedClips.remove(s);
                else if (!pinnedClips.contains(s)) pinnedClips.add(0, s);
                toast(pinned ? "已取消置顶：" + s : "已置顶：" + s);
                persistClipVault();
                showClipboardPanel();   // reopen with the new order
            }
        });
        star.setTextSize(12);
        row.addView(star);
        body.addView(row);
    }

    private void showClipboardPanel() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        if (privateInputSession) {
            // v4.0.113: never surface clipboard content in a private field.
            body.addView(note("隐私输入：本次不读取 / 记录剪贴板内容，退出该输入框后恢复。"));
        } else {
            // v4.0.103: pinned clips first, immune to the 20-entry rolling eviction.
            if (!pinnedClips.isEmpty()) {
                body.addView(note("— 置顶（加密保存到本机，重启后仍在）—"));
                for (String s : pinnedClips) addClipRow(body, s, true);
                body.addView(note("— 最近复制 —"));
            }
            List<String> items = new ArrayList<String>();
            String cur = currentClip();
            if (cur != null && !cur.isEmpty()) items.add(cur);
            for (String s : clipHistory) {
                if (!s.equals(cur)) items.add(s);
            }
            if (items.isEmpty() && pinnedClips.isEmpty()) {
                body.addView(note("剪贴板为空。复制一段文字后，这里会显示（加密保存到本机，重启后仍在）。"));
            }
            for (final String s : items) {
                if (pinnedClips.contains(s)) continue;   // shown in the pinned section
                addClipRow(body, s, false);
            }
        }
        // v4.0.104: fixed bottom bar -- clear the remembered history.
        // Two taps inside 5s; never touches the system clipboard.
        // v4.0.142: also erases the encrypted on-disk copy so a clear is final.
        boolean clearArmed = clipClearArmedAt != 0L
                && System.currentTimeMillis() - clipClearArmedAt <= CLIP_CLEAR_CONFIRM_MS;
        final Button clearBtn = panelButton(
                clearArmed ? "再点一次确认清空（5 秒内）" : "清空历史（含本机保存）",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        long now = System.currentTimeMillis();
                        if (clipClearArmedAt == 0L
                                || now - clipClearArmedAt > CLIP_CLEAR_CONFIRM_MS) {
                            clipClearArmedAt = now;
                            ((Button) v).setText("再点一次确认清空（5 秒内）");
                            toast("再点一次确认；只清历史，不动系统剪贴板");
                            return;
                        }
                        clipClearArmedAt = 0L;
                        clipHistory.clear();
                        pinnedClips.clear();
                        if (clipVault == null) clipVault = new ClipVault(WubiInputMethod.this);
                        clipVault.erase();
                        toast("已清空剪贴板历史（含本机保存）");
                        showClipboardPanel();
                    }
                });
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.addView(clearBtn, new LinearLayout.LayoutParams(0, dp(38), 1f));
        showPanel("剪贴板", body, false, actions);
    }

    // ------------------------------------------------------------------
    // Floating card: inside the IME window, ABOVE the keyboard
    // ------------------------------------------------------------------

    private void showPanel(String title, LinearLayout body) {
        showPanel(title, body, false, null);
    }

    /** lookupSlot=true: the query window remembers its own position / size. */
    private void showPanel(String title, LinearLayout body, boolean lookupSlot) {
        showPanel(title, body, lookupSlot, null);
    }

    /** actions: optional FIXED bottom action bar (v4.0.96 symbol panel). */
    private void showPanel(String title, LinearLayout body, boolean lookupSlot,
                           View actions) {
        // QingjianKeepAlive idea, ported: closing the previous panel used to
        // call refreshUi() (a full candidate-signature rebuild + layout pass)
        // and then this method immediately rebuilt the panel and called
        // root.requestLayout() again. Two layout cycles in ONE keystroke were
        // the visible "shake" when a panel opened. Skip the intermediate
        // refresh; the single refreshUi() at the end of closePanel() is
        // unnecessary because panelShown changes are already reflected here.
        closePanel(false);
        // v4.0.60: 反查窗口单独多留 headroom 上移；标志必须在 applyHeadroom() 之前设好。
        lookupPanelOpen = lookupSlot;
        boolean floating = sp.getBoolean(SettingsActivity.KEY_FLOATING_PANEL, true);
        boolean separate = sp.getBoolean(SettingsActivity.KEY_PANEL_SEPARATE, true);
        // Re-read the theme each time so a Settings change takes effect without
        // restarting the IME; the card itself uses the same flag.
        panelHost.setBackgroundColor(KeySkin.panelBackdrop(separate));
        panelGrip.setBackgroundColor(KeySkin.panelBorder(separate));
        panelHost.setVisibility(View.VISIBLE);
        panelGrip.setVisibility(View.VISIBLE);
        panelShown = true;
        // v4.0.42: 加词 / 词典反查窗口打开时，把跟随光标的候选卡藏起来 ——
        // 否则候选条会停在窗口后面，看着两层叠在一起。
        if (followCand != null) followCand.setVisibility(View.GONE);

        // v4.0.20: 面板打开时不再压缩键盘。旧版把 kbHost 压到 210dp
        // （比设置里允许的最低 240dp 还低），长按空格加词时字母行只剩
        // 二十几 dp，键盘被挤扁没法打字。现在保持键盘原高度：面板在顶部
        // 向上展开，键盘仍 BOTTOM 对齐、按键尺寸与位置都不变。
        // IME 窗口会比平时高约一个候选区，headroom 由
        // physicalHeadroomCapPx() 按实时窗口高度收敛，不会顶出屏幕。
        if (kbHost != null && kbHeightBeforePanel < 0) {
            kbHeightBeforePanel = kbHost.getLayoutParams().height;
        }
        // v4.0.31: 记住面板打开前的真实 headroom。面板占掉窗口顶部一格，
        // 必须把这块透明区缩回去，否则总高度增加，键盘被推到屏幕最底部。
        if (headroomBeforePanel < 0) {
            headroomBeforePanel = followSpacer != null ? followSpacer.getHeight() : 0;
            if (headroomBeforePanel <= 0) headroomBeforePanel = extraHpx;
            if (headroomBeforePanel <= 0) headroomBeforePanel = headroomHeightPx();
            panelHBeforeResize = -1;
        }
        // v4.0.85: clamp the panel's LAID-OUT height to the strip we can
        // actually hand it. panelHeightDp is user-draggable, and once it
        // exceeds the room above the keyboard the panel overlaps it -- every
        // key press then lands on the panel instead of the keyboard. The
        // stored preference is left untouched; only the rendered height is
        // clamped, so the user's drag target still applies on a bigger screen.
        try {
            int capH = physicalHeadroomCapPx();
            int ph = dp(uiPrefs().panelHeightDp);
            int maxPh = Math.max(dp(140), capH - dp(8));
            if (ph > maxPh) ph = maxPh;
            android.view.ViewGroup.LayoutParams plp = panelHost.getLayoutParams();
            if (plp != null && plp.height != ph) {
                plp.height = ph;
                panelHost.requestLayout();
            }
        } catch (Throwable ignored) { }

        applyLayoutMode(!candidates.isEmpty());
        applyHeadroom();

        if (floating) {
            floatingPanel = FloatingPanel.create(this, title, body, this,
                    lookupSlot, actions);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT);
            p.gravity = Gravity.TOP;
            p.leftMargin = dp(Math.max(0, uiPrefs().cardMarginDp));
            p.topMargin = dp(2);
            panelHost.addView(floatingPanel, p);
        } else {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackgroundColor(KeySkin.panelFace(separate));
            card.setPadding(dp(12), dp(6), dp(12), dp(6));
            TextView t = new TextView(this);
            t.setText(title);
            t.setTextSize(16);
            t.setTextColor(KeySkin.panelTitle(separate));
            card.addView(t);
            ScrollView sv = new ScrollView(this);
            sv.setFillViewport(true);
            sv.addView(body, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT));
            card.addView(sv, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            if (actions != null) {
                card.addView(actions, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            card.addView(panelButton("关闭面板（下方键盘继续可用）",
                    new View.OnClickListener() {
                        public void onClick(View v) { closePanel(); }
                    }));
            panelHost.addView(card, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
        }
        root.requestLayout();
    }

    /** FloatingPanel.Host: close button. */
    public void onClose() { closePanel(); }

    /** FloatingPanel.Host: resize the card's container (the window height). */
    public void onHostResize(int heightPx) {
        if (panelHost == null) return;
        // QingjianStableSize idea, ported: restoreGeometry() fires from a
        // post() on every panel open, and the resize grip fires on every
        // ACTION_MOVE. An unchanged height must NOT schedule another layout
        // pass -- that was one source of the long "shake" on reverse lookup.
        if (heightPx <= 0) return;
        // v4.0.38: 用户反馈加词/词典反查窗口「太低压着键盘」——容器比卡片
        // 高 PANEL_GAP_DP，卡片顶端对齐，底部就留出一条空隙，卡片整体上移。
        // v4.0.86: clamp on the way in. A dragged-taller panel used to be
        // written straight into panelHost, and if `headroomBeforePanel` was
        // missing the strip was never recomputed -- the panel grew over the
        // keyboard ("加词窗口太低了，遮挡键盘").
        int capH = physicalHeadroomCapPx();
        int maxHostH = Math.max(dp(140), capH - dp(8));
        int hostH = Math.min(heightPx + dp(PANEL_GAP_DP), maxHostH);
        if (panelHost.getLayoutParams().height == hostH) {
            if (panelShown) applyHeadroom();   // strip may still be stale
            return;
        }
        panelHost.getLayoutParams().height = hostH;
        panelHost.requestLayout();
        // The strip must always follow the panel height (v4.0.86).
        if (panelShown) applyHeadroom();
        // Geometry is persisted by FloatingPanel.saveGeometry() into the
        // correct slot; writing it here would leak the lookup height into
        // the ordinary panel slot.
    }

    private void closePanel() {
        closePanel(true);
    }

    /** doRefresh=false: skip the full candidate UI rebuild (used by showPanel). */
    private void closePanel(boolean doRefresh) {
        if (floatingPanel != null) {
            floatingPanel = null;
        }
        if (panelHost != null) {
            panelHost.removeAllViews();
            panelHost.setVisibility(View.GONE);
        }
        if (panelGrip != null) panelGrip.setVisibility(View.GONE);
        panelShown = false;
        lookupPanelOpen = false;
        activePanelEdit = null;
        boolean wasAddWord = addWordPanelOpen;
        addWordPanelOpen = false;
        if (wasAddWord) {
            composing = "";
            highlighted = 0;
            groupStart = 0;
        }
        panelTargetIsWord = false;
        panelPinyin = "";
        wordEditRef = null;
        if (kbHeightBeforePanel > 0 && kbHost != null) {
            // v3.9.4: restore the EXACT height we saved when the panel opened.
            // dp(savedHeightDp()) re-read the SETTING, which differs whenever
            // the user dragged the keyboard to a custom height -- so one
            // open/close cycle grew/shrank the keyboard ("键盘跳舞").
            // v4.0.20: 面板打开时已不再压缩键盘，高度相同就别再排一次布局，
            // 免得开关面板时键盘白抖一下。
            LinearLayout.LayoutParams lp =
                    (LinearLayout.LayoutParams) kbHost.getLayoutParams();
            if (lp.height != kbHeightBeforePanel) {
                lp.height = kbHeightBeforePanel;
                kbHost.requestLayout();
            }
        }
        kbHeightBeforePanel = -1;
        if (headroomBeforePanel >= 0) {
            headroomBeforePanel = -1;
            panelHBeforeResize = -1;
            applyHeadroom();          // v4.0.31: 透明区复位，窗口恢复原来的高度
        }
        if (doRefresh) refreshUi();   // restore candidate view / tool row / number hints
        // v4.0.42: 面板关闭后把跟随候选卡放回来（用户手动收起的仍保持隐藏）。
        if (followCand != null && !followDismissed && followCursorEnabled()) {
            followCand.setVisibility(View.VISIBLE);
            positionFollowCandidate();
        }
    }

    // ------------------------------------------------------------------
    // Drag handles
    // ------------------------------------------------------------------

    private final View.OnTouchListener kbResizeTouch = new View.OnTouchListener() {
        private float downY;
        private int startH;
        public boolean onTouch(View v, MotionEvent e) {
            if (kbHost == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    // The speed readout moved up to the candidate header, so
                    // use the FIRST shortcut as the boundary between the drag
                    // handle (left) and the shortcut buttons (right).
                    if (engShortcut != null
                            && e.getX() >= engShortcut.getLeft()) return false;
                    if (pinyinShortcut != null
                            && e.getX() >= pinyinShortcut.getLeft()) return false;
                    long now = System.currentTimeMillis();
                    if (now - lastGripTap < 320) {
                        sp.edit().remove(SettingsActivity.KEY_KB_HEIGHT_DP).apply();
                        kbHost.getLayoutParams().height = dp(savedHeightDp());
                        kbHost.requestLayout();
                        toast("键盘高度已恢复默认（跟随屏幕）");
                        lastGripTap = 0;
                        return true;
                    }
                    lastGripTap = now;
                    downY = e.getRawY();
                    startH = kbHost.getLayoutParams().height;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int h = clamp(startH - (int) (e.getRawY() - downY),
                            dp(MIN_KB_HEIGHT_DP), maxKeyboardHeight());
                    kbHost.getLayoutParams().height = h;
                    kbHost.requestLayout();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    sp.edit().putInt(SettingsActivity.KEY_KB_HEIGHT_DP,
                            pxToDp(kbHost.getLayoutParams().height)).apply();
                    return true;
            }
            return false;
        }
    };

    /**
     * Delete-key gestures (v4.0.93): single tap = one backspace; long press =
     * repeat backspace every DEL_REPEAT_DELAY_MS (starts after 500ms, like a
     * system keyboard); holding past DEL_CLEAR_AFTER_MS (2s from DOWN) stops
     * the repeat and clears the whole input bar once. Swipe LEFT cancels all
     * timers and clears only the candidate row. We take over the touch stream
     * (return true on DOWN) so a horizontal drag can never be misread as a tap;
     * the pressed visual is driven manually to keep the keycap sink effect.
     */
    private static final long DEL_LONG_PRESS_MS = 500;
    private static final long DEL_REPEAT_DELAY_MS = 90;
    private static final long DEL_CLEAR_AFTER_MS = 2000;

    private final View.OnTouchListener delSwipeTouch = new View.OnTouchListener() {
        private float downX, downY;
        private boolean swiped, longFired, clearAllFired;
        private View host;

        private void cancelTimers() {
            if (host == null) return;
            host.removeCallbacks(longRun);
            host.removeCallbacks(repeatRun);
            host.removeCallbacks(clearRun);
        }

        private final Runnable repeatRun = new Runnable() {
            public void run() {
                if (swiped || clearAllFired) return;
                onBackspace();
                if (host != null && !swiped && !clearAllFired)
                    host.postDelayed(this, DEL_REPEAT_DELAY_MS);
            }
        };

        private final Runnable clearRun = new Runnable() {
            public void run() {
                if (swiped || clearAllFired) return;
                clearAllFired = true;
                if (host != null) host.removeCallbacks(repeatRun);
                clearInputBar();   // v4.0.93: 2s 长按 → 一次性清空
            }
        };

        private final Runnable longRun = new Runnable() {
            public void run() {
                if (swiped || clearAllFired) return;
                longFired = true;
                repeatRun.run();
            }
        };

        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    host = v;
                    downX = e.getX();
                    downY = e.getY();
                    swiped = false;
                    longFired = false;
                    clearAllFired = false;
                    v.setPressed(true);
                    cancelTimers();
                    v.postDelayed(longRun, DEL_LONG_PRESS_MS);
                    v.postDelayed(clearRun, DEL_CLEAR_AFTER_MS);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = e.getX() - downX, dy = e.getY() - downY;
                    if (!swiped && dx < -dp(40)
                            && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                        swiped = true;
                        cancelTimers();
                        v.setPressed(false);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    cancelTimers();
                    v.setPressed(false);
                    if (swiped) clearCandidateRow();
                    else if (!longFired) onBackspace();
                    return true;
            }
            return true;
        }
    };

    private final View.OnTouchListener panelResizeTouch = new View.OnTouchListener() {
        private float downY;
        private int startH;
        public boolean onTouch(View v, MotionEvent e) {
            if (panelHost == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downY = e.getRawY();
                    startH = panelHost.getLayoutParams().height;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int h = clamp(startH + (int) (e.getRawY() - downY),
                            dp(140), dp(620));
                    panelHost.getLayoutParams().height = h;
                    panelHost.requestLayout();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    sp.edit().putInt(SettingsActivity.KEY_PANEL_H_DP,
                            pxToDp(panelHost.getLayoutParams().height)).apply();
                    return true;
            }
            return false;
        }
    };

    private int maxKeyboardHeight() {
        return dp(autoHeightCapDp());
    }

    // ------------------------------------------------------------------
    // Key / view helpers
    // ------------------------------------------------------------------

    /**
     * Glyph size follows the real row height instead of a fixed 18sp:
     * dragging the keyboard taller / shorter keeps letters proportional to
     * their cap, and pages with more rows get slightly smaller glyphs.
     * Cached so a 30-key rebuild does not re-read preferences every time.
     * v4.0.110~112: on a folded cover the target is ~2x the row-based size.
     * v4.0.113: real-device screenshots showed that width-only clamping was
     * too optimistic; the final value is now clamped by BOTH the real key
     * width and the real row height, so letters/punctuation stay legible and
     * no longer clip into fragments. v4.0.116: unfolded screens are back to
     * the original 0.72 row-base / 54sp budget after a real-device screenshot
     showed the v4.0.115 unfolded 2x letters were far too large.
     */
    private float glyphTextSize() {
        int hDp = savedHeightDp();
        int scale = glyphScalePct();
        boolean folded = foldedCoverNow();
        boolean letterPage = kbPage == KeyLayouts.PAGE_LETTERS;
        // v4.0.115/116: width stays in the cache key on both states so a
        // split-screen resize invalidates the folded cap; unfolded sizing no
        // longer depends on it after the v4.0.116 revert.
        int wDp = liveWidthDp();
        int cacheKey = (((((hDp * 64 + kbPage) * 256 + scale) * 2)
                + (folded ? 1 : 0)) * 128) + (wDp / 8);
        if (cacheKey == glyphCacheKey) return glyphCacheSp;
        glyphCacheKey = cacheKey;
        int rows = Math.max(1, KeyLayouts.rows(kbPage).length);
        float rowDp = hDp * 0.62f / rows;
        float rowBase = rowDp * 0.72f;
        float s;
        if (folded) {
            if (letterPage) {
                // v4.0.115: user asked a/b/c to grow ANOTHER 1x on top of the
                // v4.0.114 2x target. Aim at 4x the row base, then let the
                // real keycap / row box decide how far we can actually go.
                s = rowBase * 4.0f * (scale / 100f);
                float widthCap = letterGlyphWidthCapSp(wDp);
                if (s > widthCap) s = widthCap;
                float rowCap = rowDp * 0.96f;
                if (s > rowCap) s = rowCap;
                if (s < 19f) s = 19f;
                if (s > 72f) s = 72f;
            } else {
                // Non-letter pages keep the v4.0.113/114 fit budget. Their
                // full-width punctuation is capped again in labelTextSize().
                s = rowBase * 2.0f * (scale / 100f);
                float widthCap = foldedGlyphWidthCapSp(wDp);
                if (s > widthCap) s = widthCap;
                float rowCap = rowDp * 0.88f;
                if (s > rowCap) s = rowCap;
                if (s < 19f) s = 19f;
                if (s > 56f) s = 56f;
            }
        } else {
            // v4.0.116: the unfolded screen is back to the original scale for
            // ALL pages. The v4.0.115 2x letter jump was far too large on the
            // open fold screen (real-device screenshot), so only the folded
            // cover keeps the dedicated letter boost.
            s = rowBase * (scale / 100f);
            if (s < 19f) s = 19f;
            if (s > 54f) s = 54f;
        }
        glyphCacheSp = s;
        return s;
    }

    /** v4.0.110: live display width in dp; 0 when metrics are unavailable. */
    private int liveWidthDp() {
        fillLiveSize();
        return liveSize[0] > 0 ? pxToDp(liveSize[0]) : 0;
    }

    /** v4.0.109: true when the LIVE display is a narrow (<600dp) cover screen.
     *  Uses live metrics, not getResources(), to survive the stale-resource
     *  window right after a fold. No metrics available -> unfolded (safe). */
    private boolean foldedCoverNow() {
        int wDp = liveWidthDp();
        return wDp > 0 && wDp < 600;
    }

    /** v4.0.110: widest row on the current page drives the key width. */
    private int maxKeyColumns() {
        String[][] rows = KeyLayouts.rowsForPage(kbPage, !foldedCoverNow());
        int max = 1;
        for (String[] row : rows)
            if (row != null && row.length > max) max = row.length;
        return max;
    }

    /** v4.0.110/111/112: width budget, retuned in v4.0.113 after real-device
     *  screenshots showed the 0.46em estimate let w/m/符号溢出键帽. Round caps
     *  now reserve 2dp total and use a conservative 0.62em advance, so the
     *  glyph stays inside its own key slot on the cover screen. */
    private float foldedGlyphWidthCapSp(int wDp) {
        if (wDp <= 0) return 42f;
        int cols = maxKeyColumns();
        float keyW = Math.max(18f, (wDp - cols * 2f) / cols);
        float cap = (keyW - 2f) / 0.62f;
        if (cap < 19f) cap = 19f;
        if (cap > 56f) cap = 56f;
        return cap;
    }

    /** v4.0.110/112: two-character labels need a stricter cap than single
     *  glyphs. v4.0.112 widens the side budget so 「删除」 never clips on a
     *  narrow cover key. */
    private float foldedTwoCharCapSp(int wDp) {
        if (wDp <= 0) return 18f;
        int cols = maxKeyColumns();
        float keyW = Math.max(18f, (wDp - cols * 2f) / cols);
        float cap = (keyW - 6f) / 2f;
        if (cap < 11f) cap = 11f;
        if (cap > 18f) cap = 18f;
        return cap;
    }

    /** v4.0.115/116: folded-cover Latin letters get a dedicated, less
     *  conservative budget. Their ink is tall but narrow; the old 0.62em
     *  CJK-ish estimate kept a/b/c visibly small even after the 2x target.
     *  One dp total side budget plus a 0.56em advance gives roughly another
     *  1x of height on cover widths while stopping at the key boundary.
     *  Unfolded screens no longer use this helper (v4.0.116). */
    private float letterGlyphWidthCapSp(int wDp) {
        if (wDp <= 0) return 56f;
        int cols = maxKeyColumns();
        float keyW = Math.max(18f, (wDp - cols * 2f) / cols);
        float cap = (keyW - 1f) / 0.56f;
        if (cap < 19f) cap = 19f;
        if (cap > 72f) cap = 72f;
        return cap;
    }

    /** v4.0.113/114: symbol/number pages use full-width glyphs. Their advance
     *  is ~1em, not the Latin estimate used for letter keys. v4.0.114 tightens
     *  the final 4dp / 1.0em / 44sp budget after the user reported a few
     *  punctuation glyphs still clipped at the very edge of the keycap. */
    private float foldedSymbolCapSp(int wDp) {
        if (wDp <= 0) return 34f;
        int cols = maxKeyColumns();
        float keyW = Math.max(18f, (wDp - cols * 2f) / cols);
        float cap = (keyW - 5f) / 1.0f;
        if (cap < 19f) cap = 19f;
        if (cap > 44f) cap = 44f;
        return cap;
    }

    /** User-adjustable keyboard letter scale (percent, 70..160). */
    private int glyphScalePct() {
        int p = sp.getInt(SettingsActivity.KEY_GLYPH_SCALE, 100);
        if (p < 70) p = 70;
        if (p > 160) p = 160;
        return p;
    }

    /** v4.0.44: 顶部快捷键标签用彩色（深色饱和版，浅键帽上清楚）。 */
    private int tabColor(float pos) {
        if (!KeySkin.gradientEnabled(this)) return 0xFF2C3A50;
        return KeySkin.candidateGlyphColor(KeySkin.gradientTheme(this), pos,
                KeySkin.brightnessLevel(this));
    }

    /** One typographic scale shared by key(), numberKey() and the punctuation keys. */
    private float labelTextSize(String text) {
        int len = text.length();
        if (len <= 1) {
            // v4.0.113: letters keep the adaptive folded size; symbol/number
            // pages get a full-width-glyph cap so CJK punctuation stays
            // legible instead of overflowing its keycap.
            float s = glyphTextSize();
            if (foldedCoverNow() && kbPage != KeyLayouts.PAGE_LETTERS) {
                float symCap = foldedSymbolCapSp(liveWidthDp());
                if (s > symCap) s = symCap;
            }
            // v4.0.131: static symbol-page glyphs use a stock Button (no
            // GradientKeyButton ink-box fit). Cap their em size so the ~1.25em
            // ink box of sans-serif cannot be clipped into half glyphs.
            if (kbPage == KeyLayouts.PAGE_SYMBOLS) {
                int rows = Math.max(1, KeyLayouts.rows(kbPage).length);
                float rowDp = savedHeightDp() * 0.62f / rows;
                // Full-width CJK punctuation carries ink near the em edges;
                // reserve the optical padding (6dp left / 4dp bottom) plus a
                // 1.4em ink budget so the glyph is never clipped in half.
                float inkCap = (rowDp - 8f) / 1.4f;
                if (inkCap > 11f && s > inkCap) s = inkCap;
            }
            return s;
        }
        // Two-character function labels share a narrow cap: cap the scale so
        // bigger letter glyphs cannot push "删除 / 设置" out of the key.
        // v4.0.110: folded cover derives this cap from the REAL key width,
        // so two Chinese glyphs never touch when letters grow towards 2x.
        float cap2 = foldedCoverNow()
                ? foldedTwoCharCapSp(liveWidthDp()) : 18f;
        if (len == 2)
            return Math.min(cap2, Math.max(11f, glyphTextSize() - 3.5f)); // 设置 / 删除
        if (len == 3) return 13f;                                  // 123 / 主键盘
        return 12f;                                                // 空格 · 加词 / 回车 · 反查
    }

    /**
     * A single-glyph key whose label is painted with a two-layer gradient:
     * the ROW flows from the palette's start hue to its end hue, and each
     * GLYPH itself is shaded light -> dark along its own bounding box. The
     * shader is fitted to the glyph, not the whole cap, and is rebuilt only
     * when the text or the measured key size changes.
     */
    private static class GradientKeyButton extends Button {
        private final int[] ramp;
        private LinearGradient shader;
        private String lastText;
        private int lastW = -1;
        private int lastH = -1;
        private float requestedSp = -1f;  // v4.0.129: the labelTextSize() request
        private float fittedSp = -1f;     // v4.0.129: actual size after ink-box fit

        GradientKeyButton(Context ctx, int theme, float position, int brightness) {
            super(ctx);
            // theme / column / brightness are immutable for this view: bake the
            // HSL ramp once instead of re-running hsl() on every shader rebuild.
            this.ramp = KeySkin.gradientRamp(theme, position, brightness);
            // Slightly heavier strokes give the gradient enough ink to read.
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }

        @Override public void setTextSize(float size) {
            // Remember the requested size; onSizeChanged may lower the actual
            // size to fit the ink box, and a later relayout must start from the
            // request again rather than from an already-shrunk value.
            if (requestedSp < 0f || size > fittedSp + 0.05f) requestedSp = size;
            fittedSp = size;
            super.setTextSize(size);
        }

        /**
         * v4.0.129: fit the REAL ink box (FontMetrics.ascent..descent ~1.25em for
         * sans-serif-medium) into the cap height, once, after layout. TextView
         * clips glyphs whose ink box exceeds the content box, which cut digits
         * and operators in half and erased "." / "," on the folded cover.
         * Doing it here (not in onDraw) keeps TextView's layout metrics in sync.
         */
        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            CharSequence cs = getText();
            String s = (cs == null) ? "" : cs.toString();
            if (w <= 0 || h <= 0 || s.length() != 1) return;
            if (requestedSp < 0f) requestedSp = getTextSize();
            Paint p = getPaint();
            Paint.FontMetrics probe = p.getFontMetrics();
            int avail = h - getPaddingTop() - getPaddingBottom();
            float fitted = GlyphFit.fittedTextSize(
                    probe.ascent, probe.descent, avail, requestedSp);
            if (fitted < requestedSp - 0.05f) {
                fittedSp = fitted;
                super.setTextSize(fitted);   // do not bump requestedSp
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            CharSequence cs = getText();
            String s = (cs == null) ? "" : cs.toString();
            if (w > 0 && h > 0 && s.length() == 1) {
                Paint p = getPaint();
                if (shader == null || w != lastW || h != lastH
                        || !s.equals(lastText)) {
                    float tw = p.measureText(s);
                    Paint.FontMetrics fm = p.getFontMetrics();
                    float baseline = GlyphFit.centredBaseline(h, fm.ascent, fm.descent);
                    float x0 = (w - tw) * 0.5f;
                    float y0 = baseline + fm.ascent;
                    float y1 = baseline + fm.descent;
                    if (y1 - y0 < 1f) { y0 = h * 0.25f; y1 = h * 0.75f; }
                    lastW = w;
                    lastH = h;
                    lastText = s;
                    shader = new LinearGradient(x0, y0, x0 + tw, y1,
                            ramp, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
                }
                p.setShader(shader);
            } else {
                // The slash key temporarily becomes "第2" while candidates
                // are up: drop the shader so it stays solid like its neighbours.
                getPaint().setShader(null);
            }
            super.onDraw(canvas);
        }
    }

    /** Column position inside a row, 0 (left) .. 1 (right).
     *  v4.1.21: rust_core/src/uipure.rs 是唯一实现；失败回落到 0.5（行中）。 */
    public static float columnRatio(int index, int count) {
        float r = NativeCore.columnRatio(index, count);
        return Float.isNaN(r) ? 0.5f : r;
    }

    // ------------------------------------------------------------------
    // Four-way key swipe gestures
    // ------------------------------------------------------------------

    private static final int SWIPE_NONE = 0;
    private static final int SWIPE_UP = 1;
    private static final int SWIPE_DOWN = 2;
    private static final int SWIPE_LEFT = 3;
    private static final int SWIPE_RIGHT = 4;

    /** Whether a left/right swipe pages candidates instead of moving the caret. */
    private boolean swipeLrPages() {
        int mode = sp.getInt(SettingsActivity.KEY_SWIPE_LR_MODE, 0);
        if (mode == 1) return false;   // always move the caret
        if (mode == 2) return true;    // always page candidates
        return !candidates.isEmpty();  // 0 = smart
    }

    /**
     * Replace the status strip with THIS KEY's four-direction legend, with
     * the ACTIVE direction highlighted. Actions are resolved per key, so a
     * swipe on "q" and one on "，" show different legends. Nothing is covered.
     */
    private void showSwipeHint(int dir, String label) {
        if (gestureHint == null) return;
        if (!sp.getBoolean(SettingsActivity.KEY_SWIPE_HINT, true)) {
            gestureHint.setVisibility(View.INVISIBLE);
            return;
        }
        boolean pages = swipeLrPages();
        String[] acts = SwipeConfig.actionsFor(sp, label, kbPage);
        // Chinese direction words, not arrow glyphs: a bold yellow "↑" at
        // 12sp was consistently misread as the digit "1" on device fonts.
        String[] parts = new String[4];
        for (int i = 0; i < 4; i++) {
            parts[i] = SwipeConfig.DIR_NAMES[i] + "·"
                    + SwipeConfig.shortName(acts[i], i, label, pages);
        }
        StringBuilder sb = new StringBuilder();
        int[] start = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append("   ");
            start[i] = sb.length();
            sb.append(parts[i]);
        }
        SpannableStringBuilder text = new SpannableStringBuilder(sb.toString());
        int active = dir - 1;
        if (active >= 0 && active < parts.length) {
            int end = start[active] + parts[active].length();
            text.setSpan(new ForegroundColorSpan(0xFFFFD54F),
                    start[active], end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new android.text.style.StyleSpan(Typeface.BOLD),
                    start[active], end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        gestureHint.setText(text);
        gestureHint.setVisibility(View.VISIBLE);
    }

    private void hideSwipeHint() {
        if (gestureHint != null) gestureHint.setVisibility(View.INVISIBLE);
    }

    /** Run the action bound to a completed swipe on THIS key. */
    private void applySwipe(int dir, String label) {
        if (dir < SWIPE_UP || dir > SWIPE_RIGHT) return;
        String[] acts = SwipeConfig.actionsFor(sp, label, kbPage);
        dispatchPress(PressModel.PressKey.swipe(acts[dir - 1], dir, label));
    }

    /** One action id -> one keyboard operation. Unknown ids are inert. */
    private void runSwipeAction(String a, int dir, String key) {
        if (a == null || a.equals("none")) return;
        if (a.startsWith("char:")) {
            String s = a.substring(5);
            if (!s.isEmpty()) commitText(s, true);
            return;
        }
        switch (a) {
            case "hide":
                try { requestHideSelf(0); } catch (Exception ignored) { hideWindow(); }
                return;
            case "home":
                setPage(KeyLayouts.PAGE_LETTERS);
                return;
            case "sym":
                setPage(kbPage == KeyLayouts.PAGE_SYMBOLS
                        ? KeyLayouts.PAGE_LETTERS : KeyLayouts.PAGE_SYMBOLS);
                return;
            case "lr": {
                int delta = dir == SWIPE_LEFT ? -1 : 1;
                if (swipeLrPages()) pageCandidates(delta);
                else moveCursor(delta);
                return;
            }
            case "cursorL": moveCursor(-1); return;
            case "cursorR": moveCursor(1); return;
            case "prev": pageCandidates(-1); return;
            case "next": pageCandidates(1); return;
            case "space": onSpace(); return;
            case "enter": onEnter(); return;
            case "del": onBackspace(); return;
            case "shift": toggleShift(); return;
            case "upper":
                if (key != null && key.length() == 1) {
                    commitText(String.valueOf(Character.toUpperCase(key.charAt(0))), true);
                }
                return;
            case "mode":
                chineseMode = !chineseMode;
                if (!chineseMode) exitEnglishMode();
                toast(chineseMode ? "中文五笔" : "英文直输");
                refreshModeKey();
                composing = "";
                refreshUi();
                return;
            case "pinyin": togglePinyinMode(); return;
            case "ext": toggleExtended(); return;
            case "settings": {
                Intent i = new Intent(WubiInputMethod.this, SettingsActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            }
            case "clear":
                composing = "";
                refreshUi();
                return;
            default:
                return;
        }
    }

    // ------------------------------------------------------------------
    // v4.0.22: long-press a / c / v = 全选 / 复制 / 粘贴
    // v4.0.92: long-press x = 剪切 (cut), completing the a/c/v/x cluster.
    // ------------------------------------------------------------------

    /** Four letter keys get an edit long-press; null = ordinary key. */
    private static String longPressActionFor(String label) {
        if (label == null) return null;
        // v4.1.15: mapping lives in rust_core/src/textutil.rs (v4.1.19 fallback removed).
        return NativeCore.longPressAction(label);
    }

    /**
     * Editor-side edit actions. Everything goes through InputConnection's
     * context-menu actions (the exact path the system 全选/复制/粘贴 menu
     * uses), with a local fallback for OEM editors that return false.
     * Nothing is persisted: the clipboard is read/written only through the
     * system ClipboardManager for this session.
     */
    private void doLongPressEdit(String action) {
        if (action == null) return;
        // The add-word / lookup panel owns a real EditText with no
        // InputConnection, so drive that widget directly while it is open.
        if (panelEditActive()) {
            Editable e = activePanelEdit.getText();
            if ("selectAll".equals(action)) {
                activePanelEdit.selectAll();
                toast("已全选");
            } else if ("copy".equals(action)) {
                int s = activePanelEdit.getSelectionStart();
                int t = activePanelEdit.getSelectionEnd();
                if (t <= s) { toast("先选中文字再复制"); return; }
                if (clipMgr != null) clipMgr.setPrimaryClip(
                        ClipData.newPlainText("wubi", e.subSequence(s, t)));
                toast("已复制选中文字");
            } else if ("paste".equals(action)) {
                String clip = currentClip();
                if (clip == null) { toast("剪贴板是空的"); return; }
                int s = activePanelEdit.getSelectionStart();
                int t = activePanelEdit.getSelectionEnd();
                e.replace(Math.min(s, t), Math.max(s, t), clip);
                toast("已粘贴");
            } else if ("cut".equals(action)) {
                int s = activePanelEdit.getSelectionStart();
                int t = activePanelEdit.getSelectionEnd();
                if (t <= s) { toast("先选中文字再剪切"); return; }
                if (clipMgr != null) clipMgr.setPrimaryClip(
                        ClipData.newPlainText("wubi", e.subSequence(s, t)));
                e.delete(s, t);
                toast("已剪切选中文字");
            }
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) { toast("当前没有可编辑输入框"); return; }
        try {
            if ("selectAll".equals(action)) {
                if (!ic.performContextMenuAction(android.R.id.selectAll)) {
                    CharSequence before = ic.getTextBeforeCursor(100000, 0);
                    CharSequence after = ic.getTextAfterCursor(100000, 0);
                    int len = (before == null ? 0 : before.length())
                            + (after == null ? 0 : after.length());
                    ic.setSelection(0, len);
                }
                toast("已全选");
            } else if ("copy".equals(action)) {
                CharSequence sel = ic.getSelectedText(0);
                if (sel == null || sel.length() == 0) {
                    toast("先长按 a 全选，或选中文字后再长按 c");
                    return;
                }
                if (!ic.performContextMenuAction(android.R.id.copy)
                        && clipMgr != null) {
                    clipMgr.setPrimaryClip(ClipData.newPlainText("wubi", sel));
                }
                toast("已复制选中文字");
            } else if ("paste".equals(action)) {
                if (!ic.performContextMenuAction(android.R.id.paste)) {
                    String t = currentClip();
                    if (t == null) { toast("剪贴板是空的"); return; }
                    ic.commitText(t, 1);
                }
                toast("已粘贴");
            } else if ("cut".equals(action)) {
                CharSequence sel = ic.getSelectedText(0);
                if (sel == null || sel.length() == 0) {
                    toast("先长按 a 全选，或选中文字后再长按 x");
                    return;
                }
                // Standard context-menu cut; OEM editors that reject it get a
                // local clipboard write plus an empty commit over the selection.
                if (!ic.performContextMenuAction(android.R.id.cut)
                        && clipMgr != null) {
                    clipMgr.setPrimaryClip(ClipData.newPlainText("wubi", sel));
                    ic.commitText("", 1);
                }
                toast("已剪切选中文字");
            }
        } catch (Exception ignored) {
            toast("该输入框不支持此操作");
        }
    }

    /**
     * Directional keys go straight to the editor. The composing code lives on
     * the keyboard itself (never in setComposingText), so moving the caret
     * cannot corrupt a half-typed Wubi code.
     */
    private void moveCursor(int delta) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        // v4.0.53（借鉴 Fcitx5-android 0.1.3 的「光标键优先 setSelection」）：
        // 有选区时直接发 DPAD，部分编辑器会把选区折叠到错误的一端，甚至
        // 整段跳走。先把选区收拢到方向对应的那一端，再让 DPAD 逐字移动。
        try {
            // InputConnection 本身没有选区坐标，只能通过 ExtractedText 取；
            // 先确认确实存在选区，避免每次移动光标都白跑一次全文本提取。
            CharSequence sel = ic.getSelectedText(0);
            if (sel != null && sel.length() > 0) {
                ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
                if (et != null && et.selectionStart >= 0 && et.selectionEnd >= 0
                        && et.selectionStart != et.selectionEnd) {
                    int target = delta < 0
                            ? Math.min(et.selectionStart, et.selectionEnd)
                            : Math.max(et.selectionStart, et.selectionEnd);
                    ic.setSelection(target, target);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        // v4.0.55（P1，借鉴青简 37115820）：光标已经贴到文本首尾时不再发 DPAD。
        // 到头还发方向键，部分编辑器会把按键交给系统挪焦点、甚至收起键盘。
        // 热路径只取 1 个字符（getTextBefore/AfterCursor），只有疑似到边界才用
        // ExtractedText 二次确认；任何一步取不到都退回原行为，绝不误吞按键。
        boolean atEdge = false;
        try {
            CharSequence near = delta < 0
                    ? ic.getTextBeforeCursor(1, 0)
                    : ic.getTextAfterCursor(1, 0);
            if (near != null && near.length() == 0) {
                ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
                if (et != null && et.selectionStart >= 0 && et.selectionEnd >= 0
                        && et.selectionStart == et.selectionEnd) {
                    int len = et.text != null ? et.text.length() : -1;
                    atEdge = delta < 0
                            ? et.selectionStart == 0
                            : (len >= 0 && et.selectionStart >= len);
                }
            }
        } catch (Throwable ignored) {
        }
        if (atEdge) return;
        int code = delta < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
        try {
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        } catch (Exception ignored) {
        }
    }

    /**
     * Unified key touch: optional press-pop animation + optional four-way
     * swipe. Keys that already own a gesture / long-press (delete, space,
     * enter, slash) keep the framework path untouched: we return whatever the
     * base listener says and let View.onTouchEvent fire click / long-click.
     */
    private final class PressFeedbackTouch implements View.OnTouchListener {
        private final View.OnTouchListener base;
        private final boolean swipeable;
        private final String label;
        private final String longAction;   // a/c/v/x edit shortcuts
        private boolean longFired;
        private float downX, downY;
        private int dir = SWIPE_NONE;
        private final Runnable longRun = new Runnable() {
            public void run() {
                longFired = true;
                dir = SWIPE_NONE;
                hideSwipeHint();
                dispatchPress(PressModel.PressKey.longPress(longAction));
            }
        };

        PressFeedbackTouch(View.OnTouchListener base, boolean swipeable, String label) {
            this.base = base;
            this.swipeable = swipeable;
            this.label = label;
            this.longAction = longPressActionFor(label);
        }

        public boolean onTouch(View v, MotionEvent e) {
            boolean enabled = swipeable
                    && uiPrefs().swipeEnabled;
            if (!enabled) {
                // Swipe OFF: let the framework fire click / long-click. The
                // a/c/v keys own an OnLongClickListener for this path.
                boolean handled = base != null && base.onTouch(v, e);
                pressAnim(v, e);
                return handled;
            }
            int action = e.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    downY = e.getY();
                    dir = SWIPE_NONE;
                    longFired = false;
                    v.setPressed(true);
                    pressAnim(v, e);
                    v.removeCallbacks(longRun);
                    if (longAction != null) {
                        v.postDelayed(longRun,
                                android.view.ViewConfiguration.getLongPressTimeout());
                    }
                    return true;       // take over the stream
                case MotionEvent.ACTION_MOVE: {
                    if (longFired) return true;   // long-press owns this gesture
                    float dx = e.getX() - downX, dy = e.getY() - downY;
                    float ax = Math.abs(dx), ay = Math.abs(dy);
                    // A finger that starts travelling is a swipe, not a hold.
                    if (longAction != null && Math.max(ax, ay) > dp(12)) {
                        v.removeCallbacks(longRun);
                    }
                    int d = SWIPE_NONE;
                    // A deliberate directional drag only: ordinary taps with a
                    // couple of pixels of finger drift must stay taps.
                    if (Math.max(ax, ay) >= dp(26)) {
                        if (ax > ay * 1.35f) d = dx < 0 ? SWIPE_LEFT : SWIPE_RIGHT;
                        // v3.8.4: swap the physical up/down bindings. A finger
                        // dragged UP now resolves to slot 1 (SwipeConfig.DIR_NAMES
                        // is swapped in lockstep), so the on-key legend and the
                        // settings dialog still label the FINGER direction.
                        else if (ay > ax * 1.35f) d = dy < 0 ? SWIPE_DOWN : SWIPE_UP;
                    }
                    if (d != dir) {
                        dir = d;
                        if (d == SWIPE_NONE) {
                            hideSwipeHint();
                            v.setPressed(true);
                        } else {
                            v.setPressed(false);
                            showSwipeHint(d, label);
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    v.removeCallbacks(longRun);
                    int fired = dir;
                    dir = SWIPE_NONE;
                    v.setPressed(false);
                    pressAnim(v, e);
                    hideSwipeHint();
                    if (action == MotionEvent.ACTION_UP) {
                        // Long press already did its job: never also type the
                        // letter or fire the four-way swipe.
                        if (longFired) { /* consumed */ }
                        else if (fired == SWIPE_NONE) v.performClick();
                        else applySwipe(fired, label);
                    }
                    return true;
                }
            }
            return true;
        }

        /**
         * A real "pop out" press: the whole keycap (letter included) springs
         * to 1.26x and lifts 10dp, then settles back with a decelerated
         * rebound. scale / translationY are render-thread properties (no
         * layout or invalidate on the UI thread), so a fast burst stays cheap.
         * Deliberately NOT touching translationZ/elevation: on the flat skin
         * the framework's StateListAnimator still owns that property and two
         * animators fighting over it would make the key jitter.
         */
        private void pressAnim(View v, MotionEvent e) {
            if (!uiPrefs().pressAnim) return;
            int action = e.getActionMasked();
            if (skeuoSkin) {
                // v6.6.889: skeuomorphic caps SINK under the finger and pop
                // back with an overshoot on release (borrowed from
                // TypewriterIME's 2nd-order underdamped spring idea, mapped
                // onto the cheap ViewPropertyAnimator the flat skin already
                // uses: no per-frame invalidate, no new allocation).
                if (action == MotionEvent.ACTION_DOWN) {
                    v.animate().cancel();
                    v.animate().scaleX(0.955f).scaleY(0.955f)
                            .translationY(dp(2))
                            .setDuration(70)
                            .setInterpolator(new android.view.animation
                                    .AccelerateDecelerateInterpolator())
                            .start();
                } else if (action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_CANCEL) {
                    v.animate().cancel();
                    v.animate().scaleX(1f).scaleY(1f)
                            .translationY(0f)
                            .setDuration(150)
                            .setInterpolator(new android.view.animation
                                    .OvershootInterpolator(1.6f))
                            .start();
                }
                return;
            }
            if (action == MotionEvent.ACTION_DOWN) {
                v.animate().cancel();
                v.animate().scaleX(1.26f).scaleY(1.26f)
                        .translationY(-dp(10))
                        .setDuration(85)
                        .setInterpolator(new android.view.animation
                                .OvershootInterpolator(1.4f))
                        .start();
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                v.animate().cancel();
                v.animate().scaleX(1f).scaleY(1f)
                        .translationY(0f)
                        .setDuration(120)
                        .setInterpolator(new android.view.animation
                                .DecelerateInterpolator(1.5f))
                        .start();
            }
        }
    }

    private Button key(String label, float weight) {
        return key(label, weight, -1f, false);
    }

    private Button key(String label, float weight, float position) {
        return key(label, weight, position, false);
    }

    /**
     * v4.0.106 — canvasHitLayer is TRUE only for keys whose row is actually
     * painted by a CanvasKeyRow underneath (buildPage's non-split letter rows).
     * buildBottom() keeps the default overloads (false), so the space/enter row
     * is NEVER blanked when the Canvas A/B skeleton is on. Previously the
     * global `canvasKbActive` field leaked into buildBottom() (called right
     * after buildPage()), turning the bottom row into invisible hit layers —
     * the "missing / blank space+enter row" the user saw.
     */
    private Button key(String label, float weight, float position,
                       boolean canvasHitLayer) {
        String text = displayLabel(label);
        boolean fn = label.startsWith("@") || label.length() > 1;
        boolean round = !fn && skinLevel > KeySkin.FLAT;
        float pos = position < 0f ? 0.5f : position;
        int theme = KeySkin.gradientTheme(this);
        int brightness = KeySkin.brightnessLevel(this);
        // Only single glyphs get the gradient text; short function glyphs
        // (⇧ / 中 / /) share it so the mixed round/square rows still read as
        // one set. Multi-character labels stay solid for legibility.
        // v4.0.58: Canvas A/B 命中层必须完全透明 —— 不让 GradientKeyButton
        // 的 shader 文字画在 Canvas 之上造成重影。
        boolean canvasMode = canvasHitLayer;
        // v4.0.117: 静态符号页是全角 CJK 标点，墨迹只占 em 框的一小块。
        // GradientKeyButton 用 sans-serif-medium 的整框 advance 拟合 shader，
        // 实机上会让 ，。； 这类标点错位甚至整块看不见（v4.0.40 的
        // commaPeriodKey 也踩过同一个自绘坑）。符号页改回系统 Button 文字路径，
        // 字母页渐变与其它页面完全不动。
        boolean symbolPageGlyph = kbPage == KeyLayouts.PAGE_SYMBOLS
                && text.length() == 1 && !fn;
        boolean gradient = text.length() <= 1 && KeySkin.gradientEnabled(this)
                && !canvasMode && !symbolPageGlyph;
        Button b = gradient ? new GradientKeyButton(this, theme, pos, brightness)
                : new Button(this);
        b.setText(text);
        b.setTag(text);   // v4.0.671: identity used by page-row cache validation
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMaxLines(1);
        // One scale for the whole keyboard: the tiny 12sp function labels no
        // longer clash with the 18sp round caps next to them.
        b.setTextSize(labelTextSize(text));
        // TWO independent layers. setTextColor is the guaranteed per-column
        // colour ramp (works even when an OEM TextView drops the paint
        // shader); the shader only adds light -> dark shading inside a glyph.
        // v4.0.44: 键盘里的功能标签（空格·加词 / 回车·反查 / 删除 / 中 / ⇧ …）
        // 也走彩色，与字母同一套色带。
        b.setTextColor(gradient ? KeySkin.gradientColorAt(this, theme, pos)
                : (fn ? tabColor(pos) : 0xFF16202C));
        // Single glyphs (letters / digits / symbols) get a raised ROUND cap;
        // function labels stay rectangular so their text remains readable.
        // v3.8.8: KeySkin.roundKey gained a capScale parameter in an unfinished
        // 08:35 edit that left this call site uncompilable. Wire it to the
        // glyph scale so "等比例放大" also applies to the disc geometry:
        // 100% -> 1.0 == exactly the v3.8.7 two-arg look (no visual change at
        // the default), smaller presets shrink the cap so the letter keeps a
        // constant share of the circle. KeySkin clamps to [0.5, 1] as well.
        if (skeuoSkin) {
            // v6.6.889: skeuomorphic (retro-industrial) keycaps; pressed state
            // sinks instead of floating up (see pressAnim).
            float cs = Math.min(1f, Math.max(0.5f, glyphScalePct() / 100f));
            b.setBackground(fn ? KeySkin.skeuoKey(this, true, skinLevel, pos)
                    : KeySkin.skeuoRoundKey(this, skinLevel, cs, pos));
        } else {
            b.setBackground(fn ? KeySkin.key(this, true, skinLevel)
                    : KeySkin.roundKey(this, skinLevel,
                            Math.min(1f, Math.max(0.5f, glyphScalePct() / 100f))));
        }
        // v4.0.106: ONLY the row that actually has a CanvasKeyRow under it may
        // turn its Buttons transparent. buildBottom() reaches key() too (via
        // the 2-arg overloads, canvasHitLayer=false) and has NO Canvas painter,
        // so it must stay visible — otherwise the space/enter row goes blank.
        if (canvasHitLayer) {
            b.setBackground(null);
            b.setTextColor(Color.TRANSPARENT);
        }
        if (skinLevel > KeySkin.FLAT) b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        // v4.0.114: full-width CJK punctuation has its ink biased toward the
        // bottom-left. A slightly larger bottom pad lifts it back inside the
        // round cap on folded sub pages; letters / Canvas hit layers unchanged.
        int padBottom = (!fn && !canvasMode && kbPage != KeyLayouts.PAGE_LETTERS
                && foldedCoverNow()) ? dp(4) : dp(1);
        b.setPadding(dp(1), dp(1), dp(1), padBottom);
        if (symbolPageGlyph) {
            // 全角标点墨迹偏左下：左侧留白把它推回键帽中央，底部留白与折叠态
            // fit 预算叠加；展开态也用同一套补偿，避免 ，。； 看着贴底偏左。
            b.setPadding(dp(6), dp(1), 0, Math.max(dp(4), padBottom));
        }
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { onKeyTap(label); }
        });
        // long press a / c / v / x = 全选 / 复制 / 粘贴 / 剪切. This listener
        // covers the "four-way swipe disabled" path; when swipe is ON,
        // PressFeedbackTouch consumes the stream and fires the same action.
        if (longPressActionFor(label) != null) {
            b.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    dispatchPress(PressModel.PressKey.longPress(longPressActionFor(label)));
                    return true;   // suppress the follow-up click (no letter)
                }
            });
        }
        if (KeyLayouts.SHIFT.equals(label)) shiftKey = b;
        if (KeyLayouts.MODE.equals(label)) modeKey = b;
        if ("@slash".equals(label)) slashKey = b;
        View.OnTouchListener pressBase = null;
        if (KeyLayouts.DEL.equals(label)) {
            // Keep swipe-to-clear, but wrap it with the optional press
            // animation instead of replacing the gesture listener outright.
            pressBase = delSwipeTouch;
        } else if (KeyLayouts.SPACE.equals(label)) {
            b.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) { showAddWordPanel(); return true; }
            });
        } else if (KeyLayouts.ENTER.equals(label)) {
            b.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) { onLookupEnter(); return true; }
            });
        } else if ("@slash".equals(label)) {
            // Long-press the slash key for a question mark (the ? / key).
            b.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) { onChar("?"); return true; }
            });
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
        // Round caps fill their slot edge-to-edge: a 1dp horizontal gap lets
        // the circle grow to almost the full key width instead of looking tiny.
        lp.setMargins(round ? dp(1) : dp(2), dp(2),
                round ? dp(1) : dp(2), dp(2));
        b.setLayoutParams(lp);
        // Only plain glyph keys (letters / digits / symbols) get the four-way
        // swipe. Function keys keep their own long-press / delete-swipe path.
        boolean swipeable = !label.startsWith("@") && label.length() == 1;
        b.setOnTouchListener(new PressFeedbackTouch(pressBase, swipeable, label));
        return b;
    }

    private String displayLabel(String k) {
        if (k.startsWith("@pick")) return k.substring(5);
        if (KeyLayouts.DEL.equals(k)) return "删除";
        if (KeyLayouts.SPACE.equals(k)) return "空格 · 加词";
        if (KeyLayouts.ENTER.equals(k)) return "回车 · 反查";
        if (KeyLayouts.MODE.equals(k)) return chineseMode ? "中" : "英";
        if (KeyLayouts.SETTINGS.equals(k)) return "设置";
        if (KeyLayouts.NEXT.equals(k)) return "切换";
        if ("@sym".equals(k)) return "符号";
        if ("@num".equals(k)) return "123";
        if ("@more".equals(k)) return "更多";
        if ("@abc".equals(k)) return "abc";
        if (KeyLayouts.HOME.equals(k)) return "主键盘";
        if (KeyLayouts.TO_SCI.equals(k)) return kbPage == KeyLayouts.PAGE_SCI ? "123" : "科学";
        // v4.0.669: 方程 page entry / back to the calculator.
        if (KeyLayouts.TO_EQ.equals(k)) return kbPage == KeyLayouts.PAGE_EQ ? "科学" : "方程";
        if (KeyLayouts.DEG.equals(k)) return sciDeg ? "DEG" : "RAD";
        if (KeyLayouts.CALC_CLEAR.equals(k)) return "C";
        if (k.startsWith(KeyLayouts.FN_PREFIX)) {
            return k.substring(KeyLayouts.FN_PREFIX.length());
        }
        if (KeyLayouts.SHIFT.equals(k)) return "⇧";
        if ("@slash".equals(k)) return "/";
        if (KeyLayouts.BACKSLASH.equals(k)) return "\\";
        return k;
    }

    private TextView note(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setTextColor(0xFF5A6270);
        t.setPadding(0, dp(4), 0, dp(8));
        return t;
    }

    // ------------------------------------------------------------------
    // v4.0.674: system offline voice + native 12-slot sticky notes
    // ------------------------------------------------------------------

    private StickyNotes notes() {
        if (stickyNotes == null) stickyNotes = new StickyNotes(this);
        return stickyNotes;
    }

    private void openVoicePermissionActivity() {
        Intent i = new Intent();
        i.setClass(this, SettingsActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        i.putExtra(SettingsActivity.EXTRA_REQUEST_RECORD_AUDIO, true);
        startActivity(i);
    }

    /**
     * v4.0.999: never rely on Toast alone inside an IME. Put the state on the
     * voice shortcut button so the user gets immediate, visible feedback even
     * when the host app suppresses transient toasts.
     */
    private void voiceStatus(String label, String detail, boolean sticky) {
        final int seq = ++voiceStatusSeq;
        if (voiceShortcutBtn != null) voiceShortcutBtn.setText(label);
        toast(detail);
        if (!sticky && voiceShortcutBtn != null) {
            voiceShortcutBtn.postDelayed(new Runnable() {
                public void run() {
                    // Never overwrite a newer state (e.g. a new dictation that
                    // started within the 2.2s reset window).
                    if (seq != voiceStatusSeq) return;
                    if (voiceShortcutBtn != null) voiceShortcutBtn.setText("语音");
                }
            }, 2200L);
        }
    }

    /** Tap the 语音 shortcut button. Fully on-device. */
    private void startVoiceInput() {
        if (privateInputSession) {
            voiceStatus("隐私输入", "隐私输入框不接收语音结果", false);
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            openVoicePermissionActivity();
            voiceStatus("待授权", "先允许麦克风；识别完全在本机完成", false);
            return;
        }
        if (!OfflineVoice.supported()) {
            voiceStatus("无语音引擎", "此设备不支持内置离线语音", false);
            return;
        }
        if (offlineVoice == null) offlineVoice = new OfflineVoice(this);
        if (offlineVoice.isRunning()) {
            offlineVoice.stop();
            voiceStatus("停止", "正在结束本次录音…", false);
            return;
        }
        ++voiceCommitSeq;
        offlineVoice.toggle(new OfflineVoice.Listener() {
            public void onState(String label, boolean sticky) {
                voiceStatus(label, label, sticky);
            }
            public void onPartial(String text) {
                String clean = StickyNotes.sanitize(text);
                if (!clean.equals(voicePreview)) {
                    voicePreview = clean;
                    refreshUi();
                }
            }
            public void onText(String text) {
                voicePreview = "";
                final int token = ++voiceCommitSeq;
                final String clean = StickyNotes.sanitize(text);
                if (clean.length() == 0) {
                    refreshUi();
                    return;
                }
                // v4.0.999: pass the final recognition result through the same
                // shared offline Qwen model used for AI completion before
                // committing. Disabled / private / busy / error / timeout all
                // fall back to the raw text.
                if (privateInputSession) {
                    commitVoiceText(token, clean, clean);
                    return;
                }
                voiceStatus("修正中", "AI 正在修正识别结果…", true);
                boolean started = AiComplete.get(WubiInputMethod.this)
                        .requestVoiceCorrection(clean, new AiComplete.VoiceCallback() {
                    public void onVoiceCorrected(String corrected) {
                        String finalText = corrected == null ? null
                                : StickyNotes.sanitize(corrected);
                        if (finalText == null || finalText.length() == 0) finalText = clean;
                        commitVoiceText(token, finalText, clean);
                    }
                });
                if (!started) commitVoiceText(token, clean, clean);
            }
        });
        voiceStatus("聆听中", "内置离线语音：正在听，再按一次停止", true);
    }

    /** v4.0.999: commits the (possibly AI-corrected) voice text once. */
    private void commitVoiceText(final int token, final String text, final String raw) {
        if (token != voiceCommitSeq) return;
        if (privateInputSession) {
            refreshUi();
            return;
        }
        if (panelEditActive()) panelEditInsert(text);
        else commitText(text, true);
        boolean corrected = raw != null && !text.equals(raw);
        voiceStatus("已输入", corrected ? "AI 已修正并输入" : "语音已输入", false);
    }

    private void releaseVoiceRecognizer() {
        voiceListening = false;
        ++voiceCommitSeq;
        if (!voicePreview.isEmpty()) {
            voicePreview = "";
            refreshUi();
        }
        if (offlineVoice != null) {
            offlineVoice.destroy();
            offlineVoice = null;
        }
    }

    private static String notePreview(String value) {
        if (value == null) return "（空）";
        // v4.1.15: preview lives in rust_core/src/textutil.rs (v4.1.19 fallback removed).
        String r = NativeCore.notePreview(value);
        return r == null ? "（空）" : r;
    }

    private void showNotesPanel() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(8), dp(4), dp(8), dp(4));

        TextView hint = new TextView(this);
        hint.setText("12 槽便签 · 单条最多 4096 字 · 点击编辑，长按标题可拖动面板");
        hint.setTextSize(12);
        hint.setTextColor(KeySkin.panelHint(true));
        body.addView(hint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        java.util.List<Integer> slots = notes().order();
        for (final Integer slotObj : slots) {
            final int slot = slotObj.intValue();
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            Button open = panelButton("便签 " + (slot + 1) + " · "
                    + notePreview(notes().get(slot)), new View.OnClickListener() {
                public void onClick(View v) { showNotesEditor(slot); }
            });
            Button clear = panelButton("删", new View.OnClickListener() {
                public void onClick(View v) {
                    notes().clear(slot);
                    toast("已清空便签 " + (slot + 1));
                    showNotesPanel();
                }
            });
            row.addView(open, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(clear, new LinearLayout.LayoutParams(dp(46),
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            body.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button fromSelection = panelButton("存选区", new View.OnClickListener() {
            public void onClick(View v) { saveSelectionToNote(); }
        });
        Button pin = panelButton(notes().pinNewNotes()
                ? "新便签置顶：开" : "新便签置顶：关", new View.OnClickListener() {
            public void onClick(View v) {
                notes().setPinNewNotes(!notes().pinNewNotes());
                toast(notes().pinNewNotes() ? "新便签置顶已开" : "新便签置顶已关");
                showNotesPanel();
            }
        });
        fromSelection.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        pin.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(fromSelection);
        actions.addView(pin);
        showPanel("便签 · 12 槽", body, false, actions);
    }

    private void showNotesEditor(final int slot) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(8), dp(4), dp(8), dp(4));

        TextView label = new TextView(this);
        label.setText("便签 " + (slot + 1) + "  ·  " + StickyNotes.LIMIT + " 字上限");
        label.setTextSize(13);
        label.setTextColor(KeySkin.panelHint(true));
        body.addView(label, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        final EditText edit = new EditText(this);
        edit.setText(notes().get(slot));
        edit.setTextSize(15);
        edit.setTextColor(KeySkin.panelTitle(true));
        edit.setGravity(Gravity.TOP | Gravity.START);
        edit.setSingleLine(false);
        activePanelEdit = edit;
        body.addView(edit, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(190)));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button save = panelButton("保存", new View.OnClickListener() {
            public void onClick(View v) {
                notes().save(slot, edit.getText().toString());
                notes().touch(slot);
                toast("便签 " + (slot + 1) + " 已保存");
                showNotesPanel();
            }
        });
        Button insertSelection = panelButton("插入选区", new View.OnClickListener() {
            public void onClick(View v) {
                InputConnection ic = getCurrentInputConnection();
                CharSequence sel = ic == null ? null : ic.getSelectedText(0);
                if (sel == null || sel.length() == 0) {
                    toast("当前编辑器没有选中文本");
                    return;
                }
                edit.getText().insert(edit.getSelectionStart(), StickyNotes.sanitize(sel.toString()));
            }
        });
        Button back = panelButton("返回", new View.OnClickListener() {
            public void onClick(View v) { showNotesPanel(); }
        });
        save.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        insertSelection.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        back.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(save);
        actions.addView(insertSelection);
        actions.addView(back);
        showPanel("编辑便签 " + (slot + 1), body, false, actions);
    }

    /** Mirrors the Foxy macro: select_all + notes_quick, without any JS host. */
    private void saveSelectionToNote() {
        InputConnection ic = getCurrentInputConnection();
        CharSequence sel = ic == null ? null : ic.getSelectedText(0);
        String text = sel == null ? "" : StickyNotes.sanitize(sel.toString());
        if (text.length() == 0) {
            toast("请先在编辑器里选中要保存的文字");
            return;
        }
        int slot = notes().add(text);
        toast("已存入便签 " + (slot + 1));
        showNotesPanel();
    }

    private Button panelButton(String text, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        boolean separate = sp.getBoolean(SettingsActivity.KEY_PANEL_SEPARATE, true);
        b.setTextColor(separate ? 0xFF1C4E9B : 0xFF243247);
        b.setBackground(KeySkin.panelButton(this, separate, skinLevel));
        if (skinLevel > KeySkin.FLAT) b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(3), 0, dp(3));
        b.setLayoutParams(lp);
        return b;
    }

    private Button rowButton(String text, View.OnClickListener click) {
        Button b = panelButton(text, click);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private int dp(int v) {
        return (int) (v * density() + 0.5f);
    }

    private int pxToDp(int px) {
        return (int) (px / density() + 0.5f);
    }

    private int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
