package com.ergou.wubiime;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Schema / dictionary / keyboard / panel settings. */
public class SettingsActivity extends Activity {

    /** v4.0.674: the IME service asks this Activity to request mic permission. */
    public static final String EXTRA_REQUEST_RECORD_AUDIO = "request_record_audio";
    private static final int REQ_RECORD_AUDIO = 4174;

    public static final String KEY_DICT_PATH = "dict_path";
    public static final String CUSTOM_DICT_NAME = "custom_dict.db";
    public static final String KEY_USE_CUSTOM_SCHEMA = "use_custom_schema";
    /** Set once deploy() rewrites the built-in DB; the Rust index is then stale. */
    public static final String KEY_NATIVE_DISABLED = "native_disabled";
    /** Set when the on-device index was rebuilt from the current code table. */
    public static final String KEY_NATIVE_REBUILT = "native_rebuilt";
    /** Optional press-down "pop" feedback (scale up + lift) on every key. */
    public static final String KEY_PRESS_ANIM = "press_anim";
    /** Four-direction swipe gestures on plain glyph keys (default on). */
    public static final String KEY_SWIPE_ENABLED = "swipe_enabled";
    /** Floating four-way action hint while a swipe is in progress. */
    public static final String KEY_SWIPE_HINT = "swipe_hint";
    /** 0 = smart (page candidates / move cursor), 1 = cursor, 2 = pager. */
    public static final String KEY_SWIPE_LR_MODE = "swipe_lr_mode";
    /** true = per-key swipe maps, false = one uniform map for every key. */
    public static final String KEY_SWIPE_PER_KEY = SwipeConfig.KEY_PER_KEY;
    public static final String KEY_SCHEMA_FILE = "schema_file";
    /** v3.9.0: id of the active schema in SchemaStore (builtin = builtin). */
    public static final String KEY_ACTIVE_SCHEMA = "active_schema";
    /** Bumped on every schema switch / table replacement so the IME reloads. */
    public static final String KEY_SCHEMA_REV = "schema_rev";
    public static final String KEY_FLOATING_PANEL = "floating_panel";
    /** Keep the floating card's colors independent of the 3D keycap skin. */
    public static final String KEY_PANEL_SEPARATE = "panel_separate";
    public static final String KEY_SKIN_ENABLED = "skin_enabled";
    public static final String KEY_SKIN_LEVEL = "skin_level";
    /** v6.6.889: skeuomorphic (retro-industrial) keycaps; default off. */
    public static final String KEY_SKEUO_SKIN = "skeuo_skin";
    /** v6.6.893: ChenQiao-style sentence hint (in-memory bank + local AI). */
    public static final String KEY_SENTENCE_HINT = "sentence_hint";
    /** Diagonal gradient fill for the GLYPH text on single-character keys. */
    public static final String KEY_GRADIENT_LETTERS = "gradient_letters";
    /** Palette index into KeySkin.GRADIENT_NAMES. */
    public static final String KEY_GRADIENT_THEME = "gradient_theme";
    /** 0 = soft, 1 = bright (default), 2 = vivid. */
    public static final String KEY_GRADIENT_BRIGHTNESS = "gradient_brightness";

    // Typography / candidate groups / symbol rail
    public static final String KEY_CAND_TEXT_SIZE = "cand_text_size";
    public static final String KEY_CAND_FONT = "cand_font";
    public static final String KEY_CAND_COLOR = "cand_color";
    /** v4.0.6: paint candidate glyphs with the keyboard gradient ramp. */
    public static final String KEY_CAND_GRADIENT = "cand_gradient";
    /** v4.0.7: candidate "球" rendering borrowed from PC 青简 (sphere/雕球). */
    public static final String KEY_CAND_SPHERE = "cand_sphere";
    /** v4.0.6: estimated host input-field height when no caret is published. */
    public static final String KEY_NO_CURSOR_FIELD_DP = "no_cursor_field_dp";
    /** v4.0.70: taller field allowance for WeChat mini-program (X5) fields. */
    public static final String KEY_MINI_FIELD_DP = "mini_field_dp";
    public static final String KEY_CAND_GROUP_SIZE = "cand_group_size";
    /** v3.9.1: chips per row / max rows of the multi-line candidate grid. */
    public static final String KEY_CAND_COLUMNS = "cand_columns";
    public static final String KEY_CAND_ROWS = "cand_rows";
    public static final String KEY_SYMBOL_RAIL = "symbol_rail";
    public static final String KEY_SPEED_STATS = "speed_stats";
    /** 0 = auto (unfolded / tablet), 1 = always split, 2 = never split. */
    public static final String KEY_SPLIT_MODE = "split_mode";

    // Common / extended character sets (GB2312 vs GBK-only)
    public static final String KEY_COMMON_ONLY = "common_only";
    public static final String KEY_SHOW_EXTENDED = "show_extended";
    /** v4.0.135: candidate order. false = learned-first (default, unchanged);
     *  true = common/frequency-first: auto-learned words sink back by frequency. */
    public static final String KEY_CAND_SORT_PREF = "cand_sort_pref";
    /** v4.0.135: master switch for auto-learning writes. Default on; turning
     *  it off stops learn() from touching the user DB (existing words stay). */
    public static final String KEY_AUTO_LEARN = "auto_learn";
    /** v4.0.138: stable headroom. Default on: the transparent strip stays at
     *  a FIXED height so the IME window never rises while typing (kills the
     *  "candidate window slides up from the bottom" flicker). The card floats
     *  freely inside the fixed strip. Turning it off restores the old
     *  caret-driven dynamic resize. */
    public static final String KEY_STABLE_HEADROOM = "stable_headroom";

    // 顶功：打满 4 码后继续按键，自动上屏首候选并用该键开新词
    public static final String KEY_TOP_COMMIT = "top_commit";

    /** v4.0.999: 五笔98整句（词库 DP 即时 + AI 续写），默认开。 */
    public static final String KEY_SENTENCE_ENABLED = "sentence_enabled";

    // Resizable geometry, remembered across keyboard restarts
    public static final String KEY_KB_HEIGHT_DP = "kb_height_dp";
    /** User-adjustable keyboard letter scale (percent, 70..160; 100 = auto). */
    public static final String KEY_GLYPH_SCALE = "glyph_scale";
    public static final String KEY_KB_PAGE = "kb_page";
    /** v4.0.668: scientific calculator angle mode (true=DEG, false=RAD). */
    public static final String KEY_SCI_DEG = "sci_deg";
    /** v4.0.58: Canvas A/B skeleton for the keyboard glyph area (default off). */
    public static final String KEY_CANVAS_KB = "canvas_kb";
    /** v4.0.58: draw slot outlines in the Canvas skeleton for visual A/B. */
    public static final String KEY_CANVAS_KB_DEBUG = "canvas_kb_debug";
    public static final String KEY_PANEL_X_DP = "panel_x_dp";
    public static final String KEY_PANEL_Y_DP = "panel_y_dp";
    public static final String KEY_PANEL_W_DP = "panel_w_dp";
    public static final String KEY_PANEL_H_DP = "panel_h_dp";
    /** v4.0.100: liquid symbol panel. Default ON; no history persisted. */
    public static final String KEY_LIQUID_SYMBOLS = "liquid_symbols";
    /** v4.0.99: clipboard current-entry paste command. Default ON, can be turned off. */
    public static final String KEY_CLIP_PASTE_CMD = "clip_paste_cmd";
    /** v4.0.142: encrypted on-device clipboard history. Default ON; off erases it. */
    public static final String KEY_CLIP_KEEP = "clip_keep";
    /** v4.0.101: candidate-strip horizontal swipe paging. Default ON. */
    public static final String KEY_CAND_SWIPE = "cand_swipe";

    // The reverse-lookup window remembers its own position / size.
    public static final String KEY_LOOKUP_X_DP = "lookup_x_dp";
    public static final String KEY_LOOKUP_Y_DP = "lookup_y_dp";
    public static final String KEY_LOOKUP_W_DP = "lookup_w_dp";
    public static final String KEY_LOOKUP_H_DP = "lookup_h_dp";

    // Independent overlay candidate window (SYSTEM_ALERT_WINDOW). Default off:
    // the follow-cursor card is the primary float and needs no permission.
    public static final String KEY_OVERLAY_ENABLED = "overlay_enabled";
    /** Also keep a copy of the candidates inside the keyboard. */
    public static final String KEY_OVERLAY_KEEP_IN_KB = "overlay_keep_in_kb";
    /** Estimated height of the host app's input field, in dp. */
    public static final String KEY_OVERLAY_FIELD_DP = "overlay_field_dp";
    /** Dragged position, in dp; POS_DEFAULT means "use the computed default". */
    public static final String KEY_OVERLAY_X_DP = "overlay_x_dp";
    public static final String KEY_OVERLAY_Y_DP = "overlay_y_dp";

    // Permission-free floating candidates INSIDE the IME window: a transparent
    // headroom above the keyboard + correct window-relative insets.
    public static final String KEY_FOLLOW_CURSOR = "follow_cursor";
    /** Gap (dp) between the cursor's marker top and the card's bottom edge. */
    public static final String KEY_FOLLOW_GAP_DP = "follow_gap_dp";
    /** Height (dp) of the transparent headroom above the keyboard. */
    public static final String KEY_FOLLOW_HEADROOM_DP = "follow_headroom_dp";
    /** Dragged card position in dp; absent = default / caret-following. */
    public static final String KEY_FOLLOW_X_DP = "follow_x_dp";
    public static final String KEY_FOLLOW_Y_DP = "follow_y_dp";
    /** A completed drag pins the card until "复位悬浮" / "恢复默认位置". */
    public static final String KEY_FOLLOW_PINNED = "follow_pinned";
    /** v3.8.5: display geometry the pin was made on (screenW*31+screenH). */
    public static final String KEY_FOLLOW_GEOM = "follow_geom";
    /** v3.8.6: one-shot migration dropping a "固定" pin saved by old builds. */
    public static final String KEY_FOLLOW_PIN_MIGRATED = "follow_pin_v386_migrated";
    /** Show the blue outline around the floating candidate card. */
    public static final String KEY_FOLLOW_BORDER = "follow_border";
    /** v4.0.4: transparent floating-card fill (default ON, off = white card). */
    public static final String KEY_CAND_TRANSPARENT_BG = "cand_transparent_bg";
    /** Grow the transparent headroom to follow the caret (auto-height). */
    public static final String KEY_FOLLOW_AUTO_HEADROOM = "follow_auto_headroom";
    /** v4.0.3: gap (dp) between the editor box and the candidate card. */
    public static final String KEY_FOLLOW_FIELD_GAP_DP = "follow_field_gap_dp";
    // v4.0.47（借鉴 Trime / Fcitx5）：
    //  - 锚点模式：0 跟随光标、1 贴键盘左下、2 贴键盘右下
    //  - 候选条透明度（0..255）
    //  - 悬浮卡左右留白（dp）
    //  - 候选上浮规则：最短词长 / 最多条数
    public static final String KEY_FOLLOW_ANCHOR = "follow_anchor";
    public static final String KEY_STRIP_ALPHA = "cand_strip_alpha";
    public static final String KEY_CARD_MARGIN_DP = "card_margin_dp";
    public static final String KEY_CAND_MIN_LEN = "cand_min_len";
    public static final String KEY_CAND_MAX = "cand_max";
    /** v4.0.3: far-field strip reach preset (0 = 35%, 1 = 45%, 2 = 55%). */
    public static final String KEY_FARFIELD_REACH = "farfield_reach";
    /** v4.0.3: 0 = near field / 1 = far field; a pin only applies in its scene. */
    public static final String KEY_FOLLOW_SCENE = "follow_scene";

    /** Pinyin reverse-lookup dictionary: PinyinEngine.SCHEME_COMMON / _TERRA. */
    public static final String KEY_PINYIN_SCHEME = "pinyin_scheme";

    private static final int REQ_PICK_DICT = 1001;
    private static final int REQ_PICK_SCHEMA = 1002;
    private static final int REQ_EXPORT = 1003;
    private static final int REQ_PICK_FONT = 1004;
    private static final int REQ_IMPORT_YAML = 1005;
    private static final int REQ_EXPORT_ALL = 1006;
    /** Replace ONLY the active schema's code table, keeping its config. */
    private static final int REQ_PICK_DICT_REPLACE = 1007;
    /** v4.0.89: import a .db into the multi-dictionary library. */
    private static final int REQ_IMPORT_DICT_LIB = 1008;

    private EditText pathEdit;
    private TextView status;
    private LinearLayout schemaListBox;
    private TextView dictStatus;
    /** v4.0.89: container rebuilt by refreshDictList() on every reorder/edit. */
    private LinearLayout dictListBox;
    private TextView skinStatus;
    private TextView gradientStatus;
    private TextView stylePreview;
    private TextView styleStatus;
    private TextView kbHeightStatus;
    private TextView glyphSizeStatus;
    private TextView charsetStatus;
    private TextView dictMgrStatus;
    private EditText batchAddEdit;
    private EditText permDeleteEdit;
    private SharedPreferences sp;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = PreferenceManager.getDefaultSharedPreferences(this);

        // v4.0.674: an InputMethodService cannot reliably host a runtime
        // permission dialog. The service launches this Activity with an extra;
        // we request RECORD_AUDIO here and return to the keyboard immediately.
        if (getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_REQUEST_RECORD_AUDIO, false)) {
            requestRecordAudioIfNeeded();
        }

        // No ActionBar + an in-page fixed title: the previous version relied on
        // the platform title bar and the first section was cut off at the top.
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(0xFFF7F9FC);
        // Let the framework apply status-bar / notch insets to the content,
        // instead of drawing the title underneath them.
        outer.setFitsSystemWindows(true);

        TextView title = new TextView(this);
        title.setText("五笔候选工具 · 设置");
        title.setTextSize(21);
        title.setTextColor(0xFF17212E);
        title.setPadding(dp(16), dp(16), dp(16), dp(14));
        title.setBackgroundColor(0xFFF7F9FC);
        outer.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // Visible build stamp: an input-method service can stay alive across
        // an overwrite install, so this is how to confirm on-device WHICH apk
        // is really running. lastUpdateTime comes from the system installer.
        TextView versionLine = new TextView(this);
        String vName = "?";
        long updated = 0L;
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            vName = pi.versionName;
            updated = pi.lastUpdateTime;
        } catch (Exception ignored) { }
        String stamp = updated > 0
                ? new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                        .format(new Date(updated))
                : "未知";
        // v6.6.917: show the heavy-asset tier state — a first-install
        // package bundles everything; an update package reuses the device
        // copies (and says so when something is missing).
        String tier;
        if (AssetTier.isFirstInstallPackage(this)) {
            tier = "完整包";
        } else {
            String[] missing = AssetTier.missingHeavy(this);
            tier = missing.length == 0
                    ? "更新包 · 沿用本机资产"
                    : "更新包 · 缺 " + missing.length + " 项资产，请安装完整包";
        }
        versionLine.setText("版本 " + vName + "  ·  安装/更新于 " + stamp
                + "  ·  " + tier);
        versionLine.setTextSize(12);
        versionLine.setTextColor(0xFF60708A);
        versionLine.setPadding(dp(16), dp(2), dp(16), dp(10));
        versionLine.setBackgroundColor(0xFFF7F9FC);
        outer.addView(versionLine, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        View line = new View(this);
        line.setBackgroundColor(0xFFD9DFE8);
        outer.addView(line, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(10), pad, dp(32));
        scroll.addView(root);
        outer.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(outer);

        // v4.0.62: two-level settings — each section becomes a collapsible
        // group with a clickable header + one-line summary. Same build methods,
        // same order; only the parent container changes (root -> group body).
        buildOverlaySection(addGroup(root, "免权限悬浮候选（无需任何授权）",
                "悬浮候选开关、位置跟随与透明度，无需任何授权"));
        buildLayoutSection(addGroup(root, "键盘高度与悬浮窗口",
                "键盘高度、候选条与功能窗口几何"));
        buildCharsetSection(addGroup(root, "常用字与扩集",
                "GB2312 三档排序与常用字 / 扩集"));
        buildStyleSection(addGroup(root, "候选外观（网格 / 多行）",
                "候选行列、字号、配色与 chip 样式"));
        buildSchemaSection(addGroup(root, "输入方案（小狼毫 / Rime 原格式）",
                "导入 / 切换 Rime 方案，管理内置词库"));
        buildPinyinSection(addGroup(root, "拼音反查方案",
                "拼音反查编码与提示"));
        buildTopCommitSection(addGroup(root, "顶功（四码顶字上屏）",
                "四码顶字与顶功延时"));
        buildAiSection(addGroup(root, "AI 补全与整句（全局共享）",
                "所有输入模式共用：离线 Qwen3.5-2B、整句输入、预热与释放"));
        buildDictSection(addGroup(root, "反查词典",
                "内置词典与自定义反查"));
        buildDictManagerSection(addGroup(root, "词库管理",
                "恢复内置词库、导入导出用户词"));
        buildSkinSection(addGroup(root, "键盘立体皮肤",
                "键帽圆角、渐变、光晕与 Canvas A/B"));
        buildHelpSection(addGroup(root, "按键与长按操作",
                "四向滑动、长按编辑与按键反馈"));
        buildExportSection(addGroup(root, "词库回写",
                "用户词 / 删除记录写回设备端"));
        buildCandidateDeleteSection(addGroup(root, "候选删除与调整",
                "永久删除候选、清空本机调整"));

        refresh();
        refreshLayout();
    }

    // ------------------------------------------------------------------
    // 1. Permission-free floating candidate card
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Pinyin reverse-lookup scheme (standard 全拼 vs legacy 地球拼音)
    // ------------------------------------------------------------------

    private void buildPinyinSection(LinearLayout root) {
        root.addView(label(
                "键盘上的「拼音」键可临时输入拼音、反查对应字词的五笔码。\n"
                        + "· 【标准全拼】无声调全拼 + 简体词频排序，与朙月拼音 / "
                        + "搜狗 / 微软 / 百度拼音一致：nihao 出「你好」、"
                        + "diannao 出「电脑」、ba 出「吧 / 把 / 八 / 爸」。"
                        + "词库由 GitHub 朙月拼音官方码表（LGPL-3.0）与带词频的"
                        + "简体通用词库合并裁剪而成\n"
                        + "· 【地球拼音】Rime 的带声调方案，官方说明明确写着它"
                        + "「与注音共享词典，却不与朙月拼音相通」；词库由 "
                        + "CC-CEDICT 改编、面向汉语学习者，常用词反而查不到，"
                        + "仅适合查冷僻字读音\n"
                        + "· 两者都支持 nv / lv 等 v 键写法，也兼容 nu / lu 打法；"
                        + "均不做简拼和模糊音，避免歧义候选\n"
                        + "· 词库来源与许可见安装包内 PINYIN_COMMON_LICENSE.txt",
                12, 0xFF666666));

        final Switch common = new Switch(this);
        common.setText("使用标准全拼（默认开；关闭则回到地球拼音）");
        common.setTextSize(14);
        common.setChecked(!PinyinEngine.SCHEME_TERRA.equals(
                sp.getString(KEY_PINYIN_SCHEME, PinyinEngine.SCHEME_COMMON)));
        common.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putString(KEY_PINYIN_SCHEME,
                                v ? PinyinEngine.SCHEME_COMMON
                                  : PinyinEngine.SCHEME_TERRA).apply();
                        toast(v ? "已切换到标准全拼（下次按「拼音」键生效）"
                                : "已切换到地球拼音·旧方案（下次按「拼音」键生效）");
                    }
                });
        root.addView(common);

        LinearLayout stateRow = row();
        stateRow.addView(rowButton("查看当前方案", new View.OnClickListener() {
            public void onClick(View v) {
                boolean terra = PinyinEngine.SCHEME_TERRA.equals(
                        sp.getString(KEY_PINYIN_SCHEME, PinyinEngine.SCHEME_COMMON));
                toast(terra ? "当前：地球拼音（旧方案，词库偏书面 / 生僻）"
                            : "当前：标准全拼（朙月拼音系，约 22 万条常用词）");
            }
        }));
        root.addView(stateRow);
    }

    private void buildTopCommitSection(LinearLayout root) {
        root.addView(label(
                "五笔单字码最多 4 码。开启后：打满 4 码不自动上屏，仍可翻页选字；"
                        + "但若继续按第 5 个字母键，先把当前 4 码的【第一个候选】上屏，"
                        + "再用第 5 个键开始下一个词的编码，省掉一次空格/选字。\n"
                        + "· 若首候选不是你要的字，请在按第 5 键之前先点选\n"
                        + "· 仅五笔中文模式生效；拼音反查、英文直输不受影响",
                12, 0xFF666666));
        final Switch top = new Switch(this);
        top.setText("启用顶功（默认开）");
        top.setTextSize(14);
        top.setChecked(sp.getBoolean(KEY_TOP_COMMIT, true));
        top.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_TOP_COMMIT, v).apply();
                        toast(v ? "顶功已开：4 码后继续按键自动上屏首候选"
                                : "顶功已关：4 码后继续按键照常加码");
                    }
                });
        root.addView(top);
    }

    private void buildAiSection(LinearLayout root) {
        root.addView(label(
                "离线 AI（Qwen3.5-2B-Q4_K_M，1.28GB）与五笔98整句。\n"
                        + "· 全局共享：五笔、拼音反查、整句输入共用同一套离线模型和缓存，"
                        + "默认常开、无需手动启用（显示键盘后自动加载）\n"
                        + "· 整句：点顶部「整句」按钮进入整句方案，连续输入 2 码/字（如 trjgkhlg → 我是中国），词库 DP 立即给"
                        + "整句候选；停顿约 150ms 后由 AI 再给最多 3 条整句续写/补全，标有「AI·」\n"
                        + "· AI 候选只显示在候选栏，不自动上屏；空格仍上屏原生首候选，点选或数字键"
                        + "才会提交 AI 候选\n"
                        + "· 完整包首次使用会把模型解压到应用私有目录（约 1.28GB）；模型未更新时"
                        + "的轻量更新包不再携带模型，直接复用已有模型；空闲 2 分钟或系统"
                        + "后台回收内存时自动释放，下次再自动加载\n"
                        + "· 全程本机推理，不联网、不需要 INTERNET 权限",
                12, 0xFF666666));

        final Switch sentence = new Switch(this);
        sentence.setText("启用五笔98整句（默认开；开启时 4 码顶功暂停，最多连打 12 码）");
        sentence.setTextSize(14);
        sentence.setChecked(sp.getBoolean(KEY_SENTENCE_ENABLED, true));
        sentence.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_SENTENCE_ENABLED, v).apply();
                        if (v) SentenceEngine.warm(getApplicationContext());
                        toast(v ? "整句已开：连续输入 2 码/字 自动组句"
                                : "整句已关：恢复单字/词组与顶功");
                    }
                });
        root.addView(sentence);


        // v6.6.681: surface the zero-logcat stall isolation counter.
        final TextView status = label("AI 状态：" + AiComplete.get(this).status()
                + "　·　卡死隔离 " + AiComplete.get(this).stallCount() + " 次",
                12, 0xFF0A5BC4);
        root.addView(status);

        LinearLayout row = row();
        row.addView(rowButton("释放 AI 内存", new View.OnClickListener() {
            public void onClick(View v) {
                AiComplete.get(SettingsActivity.this).releaseIfIdle();
                status.setText("AI 状态：" + AiComplete.get(SettingsActivity.this).status()
                        + "　·　卡死隔离 "
                        + AiComplete.get(SettingsActivity.this).stallCount() + " 次");
                toast("已尝试释放 AI 模型内存");
            }
        }));
        root.addView(row);

    }

    private void buildOverlaySection(LinearLayout root) {
        root.addView(label(
                "候选框浮在输入窗口上方，与键盘分离。它画在输入法自己的窗口里"
                        + "（键盘上方的一段透明区域），不申请「显示在其他应用上层」，"
                        + "安装后直接可用，不需要打开任何系统开关。\n"
                        + "· 透明区域不计入输入法占位、也不拦截触摸：下面的应用照常可见可点\n"
                        + "· 框的大小随候选数量自适应：候选少就小、多才变宽，高度自动\n"
                        + "· 应用上报光标位置时浮到光标左上角并跟随；搜索框等不上报时"
                        + "停在键盘上方，绝不会消失\n"
                        + "· 默认跟着光标走：标题栏显示「跟随 / 固定 / 无光标」当前状态\n"
                        + "· 拖标题栏即固定位置（不再跟随）；点键盘上「复位悬浮」恢复跟随\n"
                        + "· 点 × 只临时收起本次；使用悬浮框时键盘内候选默认隐藏",
                12, 0xFF666666));
        final Switch follow = new Switch(this);
        follow.setText("启用免权限悬浮候选（默认开）");
        follow.setTextSize(14);
        follow.setChecked(sp.getBoolean(KEY_FOLLOW_CURSOR, true));
        follow.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_FOLLOW_CURSOR, v).apply();
                        toast(v ? "悬浮候选：开（无需权限）" : "悬浮候选：关（回到键盘内候选）");
                    }
                });
        root.addView(follow);

        final Switch border = new Switch(this);
        border.setText("悬浮框蓝色边框（默认开，关闭后无描边）");
        border.setTextSize(14);
        border.setChecked(sp.getBoolean(KEY_FOLLOW_BORDER, true));
        border.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_FOLLOW_BORDER, v).apply();
                        toast(v ? "悬浮框边框：开" : "悬浮框边框：关（下次弹键盘生效）");
                    }
                });
        root.addView(border);

        final Switch clearBg = new Switch(this);
        clearBg.setText("悬浮框背景透明（默认开，关闭恢复白底）");
        clearBg.setTextSize(14);
        clearBg.setChecked(sp.getBoolean(KEY_CAND_TRANSPARENT_BG, true));
        clearBg.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_CAND_TRANSPARENT_BG, v).apply();
                        toast(v ? "悬浮框背景：透明（即时生效）"
                                : "悬浮框背景：白色（即时生效）");
                    }
                });
        root.addView(clearBg);

        final Switch autoHead = new Switch(this);
        autoHead.setText("悬浮区高度自适应（跟随光标，默认开）");
        autoHead.setTextSize(14);
        autoHead.setChecked(sp.getBoolean(KEY_FOLLOW_AUTO_HEADROOM, true));
        autoHead.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_FOLLOW_AUTO_HEADROOM, v).apply();
                        toast(v ? "悬浮区高度自适应：开" : "悬浮区高度自适应：关（改用下方固定高度）");
                    }
                });
        root.addView(autoHead);

        final Switch stableHead = new Switch(this);
        stableHead.setText("固定候选区高度（消除打字时窗口上跳，默认开）");
        stableHead.setTextSize(14);
        stableHead.setChecked(sp.getBoolean(KEY_STABLE_HEADROOM, true));
        stableHead.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_STABLE_HEADROOM, v).apply();
                        toast(v ? "固定候选区：开（窗口不再跳动，透明区略占屏）"
                                : "固定候选区：关（恢复自适应，可能看到窗口上跳）");
                    }
                });
        root.addView(stableHead);
        root.addView(label("打字时候选窗口从底部上跳，是因为透明区跟着光标反复伸缩。"
                + "固定高度后窗口不再变高，候选卡改为在固定区域里跟随光标；"
                + "代价是候选区会长期占用键盘上方大部分空间。关掉可恢复旧的自适应行为。", 12, 0xFF777777));

        final Switch both = new Switch(this);
        both.setText("键盘内同时保留一份候选");
        both.setTextSize(14);
        both.setChecked(sp.getBoolean(KEY_OVERLAY_KEEP_IN_KB, false));
        both.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_OVERLAY_KEEP_IN_KB, v).apply();
                        toast(v ? "键盘内保留候选：开" : "键盘内保留候选：关");
                    }
                });
        root.addView(both);

        root.addView(label("悬浮区固定高度 / 高度上限（dp，自适应关闭时生效）", 13, 0xFF1A1A1A));
        LinearLayout headRow = row();
        // v3.8.8: the old 260dp ceiling was too low for a caret near the top
        // of a document, which made the floating card press into the IME
        // window. Add two taller presets; fixedHeadroomPx() was raised from
        // half-screen to 60% so these presets actually take effect.
        final int[] headVals = {100, 140, 170, 210, 260, 320, 380};
        for (int i = 0; i < headVals.length; i++) {
            final int v = headVals[i];
            headRow.addView(rowButton(String.valueOf(v), new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_FOLLOW_HEADROOM_DP, v).apply();
                    toast("悬浮区高度：" + v + " dp（下次弹键盘生效）");
                }
            }));
        }
        root.addView(headRow);
        root.addView(label(
                "v3.8.8 已把悬浮框高度上限提高：紧凑屏（外屏）物理上限由屏幕 40% 放宽到 55%，"
                        + "固定高度上限由半屏放宽到 60%，档位新增 320 / 380。\n"
                        + "自适应开启时：透明区高度跟着光标自动伸缩，保证候选框能浮到"
                        + "光标左上角且不遮挡输入框，这里的固定高度作为最小值。\n"
                        + "自适应关闭时：透明区始终用这个固定高度。透明区不会遮挡应用，"
                        + "只占用绘制空间；任何档位都不会超过键盘上方的真实物理空间。",
                12, 0xFF777777));

        root.addView(label("候选框与光标的间距（dp）", 13, 0xFF1A1A1A));
        LinearLayout gapRow = row();
        final int[] gapVals = {2, 6, 10, 16};
        for (int i = 0; i < gapVals.length; i++) {
            final int v = gapVals[i];
            gapRow.addView(rowButton(String.valueOf(v), new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_FOLLOW_GAP_DP, v).apply();
                    toast("间距：" + v + " dp");
                }
            }));
        }
        root.addView(gapRow);

        root.addView(label("候选框与输入框的距离（dp）", 13, 0xFF1A1A1A));
        LinearLayout fieldGapRow = row();
        final int[] fieldGapVals = {8, 16, 32, 56, 88};
        for (int i = 0; i < fieldGapVals.length; i++) {
            final int v = fieldGapVals[i];
            fieldGapRow.addView(rowButton(String.valueOf(v),
                    new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_FOLLOW_FIELD_GAP_DP, v).apply();
                    toast("与输入框距离：" + v + " dp");
                }
            }));
        }
        root.addView(fieldGapRow);
        root.addView(label(
                "v4.0.3：顶部搜索框时候选框落在输入框下方，普通输入框时落在上方；"
                        + "这个距离同时用于两者。默认 32dp，觉得太近就调大。",
                12, 0xFF777777));

        // ---- v4.0.47：借鉴 Trime / Fcitx5 的四组可调项 ----
        root.addView(label("候选框锚点（Trime bottom_left / bottom_right）", 13, 0xFF1A1A1A));
        LinearLayout anchorRow = row();
        final String[] anchorNames = {"跟随光标", "贴键盘左下", "贴键盘右下"};
        for (int i = 0; i < anchorNames.length; i++) {
            final int v = i;
            anchorRow.addView(rowButton(anchorNames[i], new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_FOLLOW_ANCHOR, v).apply();
                    toast("候选框锚点：" + anchorNames[v]);
                }
            }));
        }
        root.addView(anchorRow);
        root.addView(label("不跟光标时，候选框直接贴键盘上沿的左右角，键盘很高时更稳。",
                12, 0xFF777777));

        root.addView(label("候选框与输入框的距离（可为负 = 压住键盘上沿）", 13, 0xFF1A1A1A));
        LinearLayout signedGapRow = row();
        final int[] signedGapVals = {-12, -6, 0, 10, 20, 32};
        for (int i = 0; i < signedGapVals.length; i++) {
            final int v = signedGapVals[i];
            signedGapRow.addView(rowButton(String.valueOf(v), new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_FOLLOW_FIELD_GAP_DP, v).apply();
                    toast("与输入框距离：" + v + " dp");
                }
            }));
        }
        root.addView(signedGapRow);
        root.addView(label("借鉴 Trime 的 signed spacing：负值让候选框往输入框方向压，"
                + "可故意覆盖键盘上沿一点；正值保持距离。", 12, 0xFF777777));

        root.addView(label("候选条底色透明度（192=默认半透冷白底，托住候选字；0=全透；255=纯白）", 13, 0xFF1A1A1A));
        LinearLayout alphaRow = row();
        final int[] alphaVals = {0, 96, 160, 192, 224, 255};
        for (int i = 0; i < alphaVals.length; i++) {
            final int v = alphaVals[i];
            alphaRow.addView(rowButton(String.valueOf(v), new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_STRIP_ALPHA, v).apply();
                    toast("候选条透明度：" + v + "（切换一次输入法后生效）");
                }
            }));
        }
        root.addView(alphaRow);

        root.addView(label("悬浮卡左右留白（dp）", 13, 0xFF1A1A1A));
        LinearLayout cardMarginRow = row();
        final int[] cardMarginVals = {4, 8, 12, 16};
        for (int i = 0; i < cardMarginVals.length; i++) {
            final int v = cardMarginVals[i];
            cardMarginRow.addView(rowButton(String.valueOf(v), new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_CARD_MARGIN_DP, v).apply();
                    toast("悬浮卡留白：" + v + " dp");
                }
            }));
        }
        root.addView(cardMarginRow);

        root.addView(label("上浮最短词长（Trime min_length）", 13, 0xFF1A1A1A));
        LinearLayout minLenRow = row();
        final int[] minLenVals = {0, 2, 3, 4};
        final String[] minLenNames = {"全部", "≥2", "≥3", "≥4"};
        for (int i = 0; i < minLenVals.length; i++) {
            final int v = minLenVals[i];
            final String nm = minLenNames[i];
            minLenRow.addView(rowButton(nm, new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_CAND_MIN_LEN, v).apply();
                    toast("上浮最短词长：" + nm);
                }
            }));
        }
        root.addView(minLenRow);
        // v4.0.51: 上一版这里坑过人 —— 档位调到 ≥2 后 ui 的 冰/阔/瘠（都是单字）
        // 整组消失，被误判成「词库被搞坏了」。现在代码里单字永远放行，这里写清楚。
        root.addView(label("单字始终上浮，不受此项限制；此项只约束词组。"
                + "若发现候选变少，先确认这里是不是没选「全部」。", 12, 0xFF777777));

        root.addView(label("上浮最多条数（Trime max_entries）", 13, 0xFF1A1A1A));
        LinearLayout maxNRow = row();
        final int[] maxNVals = {4, 6, 8, 10};
        for (int i = 0; i < maxNVals.length; i++) {
            final int v = maxNVals[i];
            maxNRow.addView(rowButton(String.valueOf(v), new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_CAND_MAX, v).apply();
                    toast("上浮最多条数：" + v);
                }
            }));
        }
        root.addView(maxNRow);
        root.addView(label("只限制跟随光标的悬浮卡；键盘内候选条仍显示全部候选。",
                12, 0xFF777777));

        root.addView(label("顶部输入时，候选框贴近程度", 13, 0xFF1A1A1A));
        LinearLayout reachRow = row();
        final String[] reachNames = {"靠键盘 35%", "适中 45%", "贴输入框 55%"};
        final int[] reachVals = {0, 1, 2};
        for (int i = 0; i < reachVals.length; i++) {
            final int v = reachVals[i];
            final String nm = reachNames[i];
            reachRow.addView(rowButton(nm, new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_FARFIELD_REACH, v).apply();
                    toast("顶部输入贴近程度：" + nm);
                }
            }));
        }
        root.addView(reachRow);
        root.addView(label(
                "v4.0.140：默认「固定候选区高度」开启时，顶部输入已自动贴住输入框，"
                        + "无需再手动调这一档（下面的按钮此时不起作用）。"
                        + "只有关掉「固定候选区高度」回到旧自适应模式时，"
                        + "这组档位才生效：35% 窗口最矮、55% 最高。",
                12, 0xFF777777));

        root.addView(label("无光标时，估计输入框高度（dp）", 13, 0xFF1A1A1A));
        LinearLayout noCaretRow = row();
        final int[] noCaretVals = {32, 48, 72, 96};
        for (final int v : noCaretVals) {
            noCaretRow.addView(rowButton(String.valueOf(v),
                    new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_NO_CURSOR_FIELD_DP, v).apply();
                    toast("无光标输入框高度估计：" + v + " dp");
                }
            }));
        }
        root.addView(noCaretRow);
        root.addView(label(
                "v4.0.6：微信 / 浏览器 / 自绘输入框不上报光标时，按「键盘上沿 - 这个高度」"
                        + "估算输入框位置，把候选框贴在它上方。默认 48dp；"
                        + "候选框压到正文就调小，离输入框太远就调大。",
                12, 0xFF777777));

        root.addView(label("小程序输入框高度估计（dp，默认 120）", 13, 0xFF1A1A1A));
        LinearLayout miniFieldRow = row();
        final int[] miniFieldVals = {72, 96, 120, 160, 200};
        for (final int mv : miniFieldVals) {
            miniFieldRow.addView(rowButton(String.valueOf(mv),
                    new View.OnClickListener() {
                public void onClick(View view) {
                    sp.edit().putInt(KEY_MINI_FIELD_DP, mv).apply();
                    toast("小程序输入框高度估计：" + mv + " dp");
                }
            }));
        }
        root.addView(miniFieldRow);
        root.addView(label(
                "v4.0.70：微信小程序输入框带表情 / 工具条，比普通聊天框高得多。"
                        + "它不提供光标坐标，只能按这个高度把候选估到框上方。"
                        + "候选压住输入内容就调小，离得太远就调大；普通微信聊天不受影响。",
                12, 0xFF777777));

        root.addView(label("悬浮框候选个数（每组 / 每屏，数字输入）", 13, 0xFF1A1A1A));
        LinearLayout candCountRow = row();
        final EditText countEdit = new EditText(this);
        countEdit.setHint("1-60，默认 20");
        countEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        countEdit.setText(String.valueOf(CandidateStyle.groupSize(this)));
        candCountRow.addView(countEdit, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        candCountRow.addView(rowButton("应用", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    int n = Integer.parseInt(countEdit.getText().toString().trim());
                    if (n < 1 || n > 60) { toast("范围 1-60"); return; }
                    sp.edit().putInt(KEY_CAND_GROUP_SIZE, n).apply();
                    toast("候选个数：每屏 " + n + " 个（下次弹键盘生效）");
                } catch (Exception e) { toast("请输入数字"); }
            }
        }));
        root.addView(candCountRow);
        root.addView(label(
                "控制悬浮框（与键盘内候选）一屏显示多少个候选，个数越少悬浮框越小；"
                        + "候选超过一屏用「上一组 / 下一组」翻页。",
                12, 0xFF777777));

        // v3.9.1: a real grid instead of "as many chips as fit in one row".
        root.addView(label("候选网格（每行最多几个 / 最多几行）", 13, 0xFF1A1A1A));
        LinearLayout gridRow = row();
        final EditText colEdit = new EditText(this);
        colEdit.setHint("每行 1-6，默认 3");
        colEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        colEdit.setText(String.valueOf(CandidateStyle.columns(this)));
        gridRow.addView(colEdit, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final EditText rowEdit = new EditText(this);
        rowEdit.setHint("行数 2-10，默认 6");
        rowEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        rowEdit.setText(String.valueOf(CandidateStyle.rows(this)));
        gridRow.addView(rowEdit, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        gridRow.addView(rowButton("应用", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    int cols = Integer.parseInt(colEdit.getText().toString().trim());
                    int rows = Integer.parseInt(rowEdit.getText().toString().trim());
                    if (cols < 1 || cols > 6) { toast("每行个数范围 1-6"); return; }
                    if (rows < 2 || rows > 10) { toast("行数范围 2-10"); return; }
                    sp.edit().putInt(KEY_CAND_COLUMNS, cols)
                            .putInt(KEY_CAND_ROWS, rows).apply();
                    toast("候选网格：每行最多 " + cols + " 个、最多 " + rows
                            + " 行（下次弹键盘生效）");
                } catch (Exception e) { toast("请输入数字"); }
            }
        }));
        root.addView(gridRow);
        root.addView(label(
                "每行最多 3 个候选、可自动排成多行；超出的候选在悬浮卡片内上下滚动，"
                        + "或用「上一组 / 下一组」翻页。卡片高度被限制在透明留白内，"
                        + "因此始终贴着光标，不会遮住输入框或键盘。",
                12, 0xFF777777));

        LinearLayout posRow = row();
        posRow.addView(rowButton("恢复默认位置", new View.OnClickListener() {
            public void onClick(View v) {
                sp.edit().remove(KEY_FOLLOW_X_DP).remove(KEY_FOLLOW_Y_DP)
                        .remove(KEY_FOLLOW_PINNED)
                        .remove(KEY_FOLLOW_SCENE).apply();
                toast("已清除固定位置，下次弹键盘恢复跟随光标");
            }
        }));
        posRow.addView(rowButton("查看位置状态", new View.OnClickListener() {
            public void onClick(View v) {
                toast(sp.getBoolean(KEY_FOLLOW_PINNED, false)
                        ? "当前：固定位置（不跟随光标）" : "当前：跟随光标");
            }
        }));
        root.addView(posRow);
        root.addView(label(
                "本版已从 AndroidManifest 移除 SYSTEM_ALERT_WINDOW，"
                        + "输入法不申请任何特殊权限；系统设置里也不会再出现悬浮窗授权项。",
                12, 0xFF777777));
    }

    // ------------------------------------------------------------------
    // 1a. Common / extended character sets
    // ------------------------------------------------------------------

    private void buildCharsetSection(LinearLayout root) {
        root.addView(label("字集取自本机大猫方案自带的字符集标记：GB2312 的 6763 个字"
                + "为常用字，仅 GBK / 超集收录的为扩集字。默认只出常用单字，"
                + "重码里的生僻字不再占位；词组和自建词始终保留。",
                12, 0xFF777777));

        final Switch commonOnly = new Switch(this);
        commonOnly.setText("默认只出常用字（常用字模式）");
        commonOnly.setTextSize(14);
        commonOnly.setChecked(sp.getBoolean(KEY_COMMON_ONLY, true));
        commonOnly.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean on) {
                        sp.edit().putBoolean(KEY_COMMON_ONLY, on).apply();
                        refreshCharsetStatus();
                    }
                });
        root.addView(commonOnly);

        final Switch showExt = new Switch(this);
        showExt.setText("常用字模式下也显示扩集字（标〔扩〕并排在后面）");
        showExt.setTextSize(14);
        showExt.setChecked(sp.getBoolean(KEY_SHOW_EXTENDED, false));
        showExt.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean on) {
                        sp.edit().putBoolean(KEY_SHOW_EXTENDED, on).apply();
                        refreshCharsetStatus();
                    }
                });
        root.addView(showExt);

        final Switch sortPref = new Switch(this);
        sortPref.setText("候选排序：常用优先（关=学习优先，选过的词靠前）");
        sortPref.setTextSize(14);
        sortPref.setChecked(sp.getBoolean(KEY_CAND_SORT_PREF, false));
        sortPref.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean on) {
                        sp.edit().putBoolean(KEY_CAND_SORT_PREF, on).apply();
                    }
                });
        root.addView(sortPref);

        final Switch autoLearn = new Switch(this);
        autoLearn.setText("自动学词：把选过的词组记下来排到前面");
        autoLearn.setTextSize(14);
        autoLearn.setChecked(sp.getBoolean(KEY_AUTO_LEARN, true));
        autoLearn.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean on) {
                        sp.edit().putBoolean(KEY_AUTO_LEARN, on).apply();
                    }
                });
        root.addView(autoLearn);
        root.addView(label("候选排序与自动学词只影响本机候选次序：关闭自动学词后不再写入新词，"
                + "已学过的词仍会显示；随时可恢复。", 12, 0xFF777777));
        root.addView(label("长按候选可以把某个字「转为非常用字」（默认隐藏），"
                + "或把生僻字「设回常用字」（总是显示）。标记只写进本机私有覆盖库，"
                + "不改动原始码表，随时可恢复。", 12, 0xFF777777));
        charsetStatus = label("", 13, 0xFF0A6E3C);
        root.addView(charsetStatus);
        root.addView(button("恢复全部字集标记（清除手动标记）",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        DictEngine e = null;
                        try {
                            e = DictEngine.open(SettingsActivity.this);
                            e.clearCharFlags();
                            toast("已清除全部常用 / 扩集手动标记");
                            refreshCharsetStatus();
                        } catch (Exception ex) {
                            toast("清理失败：" + ex.getMessage());
                        } finally {
                            if (e != null) e.close();
                        }
                    }
                }));
        refreshCharsetStatus();
    }

    private void refreshCharsetStatus() {
        if (charsetStatus == null) return;
        boolean only = sp.getBoolean(KEY_COMMON_ONLY, true);
        boolean ext = sp.getBoolean(KEY_SHOW_EXTENDED, false);
        charsetStatus.setText(only
                ? (ext ? "当前：常用字 + 扩集字（扩集字排在后面）"
                       : "当前：只出常用字，重码里的生僻字已隐藏")
                : "当前：扩集全开，所有单字都显示");
    }

    // ------------------------------------------------------------------
    // 1. Keyboard height / floating panel
    // ------------------------------------------------------------------

    private void buildLayoutSection(LinearLayout root) {
        root.addView(label("键盘顶部把手可直接上下拖动改高度，双击恢复默认。"
                + "自动布局会按屏幕高度限制键盘总高、候选最多显示两行；"
                + "候选出现时自动收起键盘最上方的符号工具行、无候选时收起空白候选区，"
                + "给应用自己的输入框留出空间。键盘最下方固定一行数字键，"
                + "输入编码后按 1-9 / 0 直接选取对应候选。",
                12, 0xFF777777));
        root.addView(label("悬浮面板默认贴在键盘上方，不遮挡按键，拖标题可移动、"
                + "拖右下角或底部细条可改大小，位置和尺寸都会被记住。",
                12, 0xFF777777));
        kbHeightStatus = label("", 13, 0xFF0A6E3C);
        root.addView(kbHeightStatus);

        LinearLayout row = row();
        row.addView(rowButton("高度 -20", new View.OnClickListener() {
            public void onClick(View v) { changeHeight(-20); }
        }));
        row.addView(rowButton("高度 +20", new View.OnClickListener() {
            public void onClick(View v) { changeHeight(20); }
        }));
        row.addView(rowButton("恢复默认", new View.OnClickListener() {
            public void onClick(View v) { resetHeight(); }
        }));
        root.addView(row);

        root.addView(label("键盘字母字号（等比例放大）", 14, 0xFF333333));
        root.addView(label("这就是「等比例放大」：字母按键盘行高等比例缩放，"
                + "外屏 / 内屏、键盘调高调低都会一起等比变化，这里再乘一个倍率；"
                + "默认 100% 已比旧版更大。改动下次弹出键盘生效。",
                12, 0xFF777777));
        glyphSizeStatus = label("", 13, 0xFF0A6E3C);
        root.addView(glyphSizeStatus);
        LinearLayout glyphRow = row();
        final int[] glyphScales = {80, 100, 120, 140};
        final String[] glyphScaleNames = {"小 80%", "标准 100%", "大 120%", "特大 140%"};
        for (int i = 0; i < glyphScales.length; i++) {
            final int pct = glyphScales[i];
            glyphRow.addView(rowButton(glyphScaleNames[i], new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putInt(KEY_GLYPH_SCALE, pct).apply();
                    refreshLayout();
                    toast("键盘字号：" + pct + "%（下次弹出键盘生效）");
                }
            }));
        }
        root.addView(glyphRow);
        final EditText glyphCustom = new EditText(this);
        glyphCustom.setHint("自定义 70-160（百分比），例如 130");
        glyphCustom.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(glyphCustom);
        root.addView(button("应用自定义字号", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    int p = Integer.parseInt(glyphCustom.getText().toString().trim());
                    if (p < 70 || p > 160) { toast("范围 70-160"); return; }
                    sp.edit().putInt(KEY_GLYPH_SCALE, p).apply();
                    refreshLayout();
                } catch (Exception e) { toast("请输入数字"); }
            }
        }));

        root.addView(label("分体键盘（折叠屏 / 平板）", 14, 0xFF333333));
        root.addView(label("展开态自动把键区分成左右两半、中间留出双手握持间隙；"
                + "折叠、旋转、切换屏幕时实时重建，键盘高度也会跟着屏幕调整。",
                12, 0xFF777777));
        LinearLayout splitRow = row();
        final String[] splitNames = {"自动", "始终分体", "不分体"};
        for (int i = 0; i < splitNames.length; i++) {
            final int m = i;
            splitRow.addView(rowButton(splitNames[i], new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putInt(KEY_SPLIT_MODE, m).apply();
                    refreshLayout();
                    toast("分体键盘：" + splitNames[m] + "（下次弹出键盘生效）");
                }
            }));
        }
        root.addView(splitRow);

        final Switch stats = new Switch(this);
        stats.setText("显示输入速度统计（字数 / 字每分）");
        stats.setTextSize(14);
        stats.setChecked(sp.getBoolean(KEY_SPEED_STATS, true));
        stats.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_SPEED_STATS, on).apply();
            }
        });
        root.addView(stats);
        root.addView(label("只统计本次会话的字数与速度，全部留在内存中："
                + "不记录输入内容、不写文件、不联网，关掉键盘即清零。"
                + "点键盘顶栏数字看详情，长按清零。", 12, 0xFF777777));

        final Switch floating = new Switch(this);
        floating.setText("默认开悬浮框（关掉则内联在键盘上方）");
        floating.setTextSize(14);
        floating.setChecked(sp.getBoolean(KEY_FLOATING_PANEL, true));
        floating.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_FLOATING_PANEL, on).apply();
            }
        });
        root.addView(floating);
        root.addView(label("面板可以用手指拖标题栏或底部提示栏移动，"
                + "拖右下角灰块改大小，位置与大小自动记忆；"
                + "词典反查窗口单独记一套位置，拖到哪里下次还在哪里。"
                + "拖动时键盘始终可见、可用。", 12, 0xFF777777));

        final Switch separate = new Switch(this);
        separate.setText("悬浮框与键盘主题分离（独立配色）");
        separate.setTextSize(14);
        separate.setChecked(sp.getBoolean(KEY_PANEL_SEPARATE, true));
        separate.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_PANEL_SEPARATE, on).apply();
            }
        });
        root.addView(separate);
        root.addView(label("开启时悬浮框使用独立的中性卡片配色（白底、蓝边、蓝标题、"
                + "扁平按钮），键盘立体键帽皮肤的开关与强度不会影响它；"
                + "关闭则让悬浮框沿用键盘配色。下次打开面板生效。", 12, 0xFF777777));

        final Switch liquidSymbols = new Switch(this);
        liquidSymbols.setText("分类符号面板（默认开，可关）");
        liquidSymbols.setTextSize(14);
        liquidSymbols.setChecked(sp.getBoolean(KEY_LIQUID_SYMBOLS, true));
        liquidSymbols.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean on) {
                        sp.edit().putBoolean(KEY_LIQUID_SYMBOLS, on).apply();
                        toast(on ? "符号面板已开：顶栏「液体」键或长按「符号」"
                                : "符号面板已关：顶栏「液体」键不再打开面板");
                    }
                });
        root.addView(liquidSymbols);
        root.addView(label("开启后点顶栏「液体」键直接打开分类符号面板，"
                + "也可长按顶部「符号」键打开（常用 / 数学 / 箭头 / 表情 / 最近）；"
                + "点按「符号」仍是原来的符号页。关掉后这两个入口都不再打开面板。"
                + "最近使用只在本次会话内保留，不写文件、不联网。", 12, 0xFF777777));

        final Switch clipPaste = new Switch(this);
        clipPaste.setText("剪贴板当前条目走系统粘贴命令（默认开）");
        clipPaste.setTextSize(14);
        clipPaste.setChecked(sp.getBoolean(KEY_CLIP_PASTE_CMD, true));
        clipPaste.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean on) {
                        sp.edit().putBoolean(KEY_CLIP_PASTE_CMD, on).apply();
                        toast(on ? "剪贴板当前条目走系统粘贴命令；失败会自动回退"
                                : "剪贴板恢复直接提交文本");
                    }
                });
        root.addView(clipPaste);
        root.addView(label("仅当条目仍是系统剪贴板当前内容时才走系统粘贴命令，"
                + "避免长文本由输入法自己写进 Parcel；历史条目仍走原路径。"
                + "少数自绘输入框不响应时会回退；真机已验证，默认开，可随时关掉。",
                12, 0xFF777777));

        final Switch clipKeep = new Switch(this);
        clipKeep.setText("剪贴板历史跨程序/重启保留（加密存本机）");
        clipKeep.setTextSize(14);
        clipKeep.setChecked(sp.getBoolean(KEY_CLIP_KEEP, true));
        clipKeep.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean on) {
                        sp.edit().putBoolean(KEY_CLIP_KEEP, on).apply();
                        if (!on) {
                            // Best-effort: ask the IME to drop the encrypted
                            // file on its next cycle; the key stays in Keystore.
                            try {
                                new ClipVault(SettingsActivity.this).erase();
                            } catch (Throwable ignored) {
                            }
                            toast("已关闭历史保留，并删除本机保存的剪贴板");
                        } else {
                            toast("剪贴板历史将加密保存到本机，重启后仍在");
                        }
                    }
                });
        root.addView(clipKeep);
        root.addView(label("复制过的条目会加密保存在本机（Keystore 密钥，重启后仍在），"
                + "换程序或重启输入法后点顶栏「剪贴」还能找到。密码/验证码等隐私输入框"
                + "不记录不保存；想彻底清除用面板底部「清空历史」或关掉本开关。"
                + "v6.6.682 起剪贴板接收有闸门：超过 2000 字只保留前段并加省略号；"
                + "带账号密码的网址、长随机令牌、卡号样式的数字串直接跳过；"
                + "已跳过 " + WubiInputMethod.clipRejectCountForSettings() + " 条。",
                12, 0xFF777777));

        root.addView(button("重置悬浮框与反查窗口的位置 / 大小",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        sp.edit().remove(KEY_PANEL_X_DP).remove(KEY_PANEL_Y_DP)
                                .remove(KEY_PANEL_W_DP).remove(KEY_PANEL_H_DP)
                                .remove(KEY_LOOKUP_X_DP).remove(KEY_LOOKUP_Y_DP)
                                .remove(KEY_LOOKUP_W_DP).remove(KEY_LOOKUP_H_DP)
                                .apply();
                        toast("已重置，下次打开面板生效");
                    }
                }));

        root.addView(label("紧凑布局：键盘上方不再放符号条 / 工具行，"
                + "状态条只保留编码、速度与 123 数字页按钮；"
                + "标点在符号页，删除键在字母行。", 12, 0xFF777777));
        root.addView(divider());
    }

    private void changeHeight(int delta) {
        int v = (sp.contains(KEY_KB_HEIGHT_DP)
                ? sp.getInt(KEY_KB_HEIGHT_DP, 264) : 264) + delta;
        if (v < 240) v = 240;
        if (v > 320) v = 320;
        sp.edit().putInt(KEY_KB_HEIGHT_DP, v).apply();
        refreshLayout();
        toast("键盘高度：" + v + "dp（重开键盘生效，实际还会按屏幕自动限高）");
    }

    private void resetHeight() {
        // Removing the key lets the IME pick a screen-class-aware default.
        sp.edit().remove(KEY_KB_HEIGHT_DP).apply();
        refreshLayout();
        toast("已恢复默认高度（折叠屏自适应）");
    }

    // ------------------------------------------------------------------
    // 2. Candidate typography
    // ------------------------------------------------------------------

    private void buildStyleSection(LinearLayout root) {
        root.addView(label("候选按「每行最多 3 个」的网格自动换成多行，"
                + "超出一组时用「下一组」翻页。字号、字体、颜色、每组条数、"
                + "每行个数和最多行数都能改。",
                12, 0xFF777777));

        stylePreview = new TextView(this);
        stylePreview.setText("候选预览：中国　五笔98　物理");
        stylePreview.setPadding(dp(10), dp(8), dp(10), dp(8));
        stylePreview.setBackgroundColor(0xFFE9EFF8);
        root.addView(stylePreview);
        styleStatus = label("", 13, 0xFF0A6E3C);
        root.addView(styleStatus);

        root.addView(label("字号（sp）", 14, 0xFF333333));
        LinearLayout sizes = row();
        final int[] spSizes = {16, 20, 24, 28, 32};
        for (final int s : spSizes) {
            sizes.addView(rowButton(String.valueOf(s), new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putInt(KEY_CAND_TEXT_SIZE, s).apply();
                    refreshLayout();
                }
            }));
        }
        root.addView(sizes);
        final EditText customSize = new EditText(this);
        customSize.setHint("自定义 10-34，例如 20");
        customSize.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(customSize);
        root.addView(button("应用自定义字号", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    int s = Integer.parseInt(customSize.getText().toString().trim());
                    if (s < 10 || s > 34) { toast("范围 10-34"); return; }
                    sp.edit().putInt(KEY_CAND_TEXT_SIZE, s).apply();
                    refreshLayout();
                } catch (Exception e) { toast("请输入数字"); }
            }
        }));

        root.addView(label("字体", 14, 0xFF333333));
        LinearLayout fonts = row();
        final String[] fontNames = {"默认", "无衬线", "衬线", "等宽"};
        for (int i = 0; i < fontNames.length; i++) {
            final int idx = i;
            fonts.addView(rowButton(fontNames[i], new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putInt(KEY_CAND_FONT, idx).apply();
                    refreshLayout();
                }
            }));
        }
        root.addView(fonts);
        root.addView(button("导入自己的字体（.ttf / .otf）", new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try { startActivityForResult(i, REQ_PICK_FONT); }
                catch (Exception e) { toast("打不开文件选择器：" + e.getMessage()); }
            }
        }));

        final Switch candGrad = new Switch(this);
        candGrad.setText("候选文字也用渐变彩色（默认开，和键盘字母同一色带）");
        candGrad.setTextSize(14);
        candGrad.setChecked(sp.getBoolean(KEY_CAND_GRADIENT, true));
        candGrad.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_CAND_GRADIENT, v).apply();
                        toast(v ? "候选文字：渐变彩色（下次弹键盘生效）"
                                : "候选文字：恢复字体颜色里选的纯色");
                    }
                });
        root.addView(candGrad);
        root.addView(label(
                "v4.0.6：关掉「启用字母渐变色」会同时关掉候选彩色；"
                        + "只关这里则键盘仍是彩色、候选变纯色。",
                12, 0xFF777777));

        final Switch candSphere = new Switch(this);
        candSphere.setText("候选球·青简雕球样式（默认开，彩色圆角球+柔影）");
        candSphere.setTextSize(14);
        candSphere.setChecked(sp.getBoolean(KEY_CAND_SPHERE, true));
        candSphere.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_CAND_SPHERE, v).apply();
                        toast(v ? "候选球：青简雕球（下次弹键盘生效）"
                                : "候选球：关（退回经典键帽样式）");
                    }
                });
        root.addView(candSphere);
        root.addView(label(
                "v4.0.7：借鉴 PC 青简 BitmapRenderer 的球体渲染——每颗候选是一颗带顶光、"
                        + "底厚与柔影的圆角球，按色带着色。关闭则与键盘字母渐变共用同一色带、文字彩色。",
                12, 0xFF777777));

        final Switch candSwipe = new Switch(this);
        candSwipe.setText("候选栏左右滑动翻页（默认开，可关）");
        candSwipe.setTextSize(14);
        candSwipe.setChecked(sp.getBoolean(KEY_CAND_SWIPE, true));
        candSwipe.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                        sp.edit().putBoolean(KEY_CAND_SWIPE, v).apply();
                        toast(v ? "候选栏滑动翻页：开（下次弹键盘生效）"
                                : "候选栏滑动翻页：关（保留「上一组 / 下一组」键）");
                    }
                });
        root.addView(candSwipe);
        root.addView(label(
                "在候选栏上快速左滑看下一组、右滑看上一组，与键盘翻页键等价。"
                        + "长按候选的拖动排序 / 菜单不受影响；关闭后只保留翻页键。",
                12, 0xFF777777));

        root.addView(label("字体颜色", 14, 0xFF333333));
        final int[] colors = {
                0xFF17212E, 0xFF0A5BC4, 0xFFB00020, 0xFF0A6E3C,
                0xFF7B3FA1, 0xFF9A5B10
        };
        final String[] colorNames = {"墨黑", "深蓝", "朱红", "墨绿", "紫", "棕"};
        LinearLayout c1 = row();
        for (int i = 0; i < 3; i++) {
            final int c = colors[i];
            Button b = rowButton(colorNames[i], new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putInt(KEY_CAND_COLOR, c).apply();
                    refreshLayout();
                }
            });
            b.setTextColor(0xFFFFFFFF);
            b.setBackgroundColor(c);
            c1.addView(b);
        }
        root.addView(c1);
        LinearLayout c2 = row();
        for (int i = 3; i < colors.length; i++) {
            final int c = colors[i];
            Button b = rowButton(colorNames[i], new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putInt(KEY_CAND_COLOR, c).apply();
                    refreshLayout();
                }
            });
            b.setTextColor(0xFFFFFFFF);
            b.setBackgroundColor(c);
            c2.addView(b);
        }
        root.addView(c2);
        final EditText hex = new EditText(this);
        hex.setHint("自定义 #RRGGBB，例如 #334455");
        root.addView(hex);
        root.addView(button("应用自定义颜色", new View.OnClickListener() {
            public void onClick(View v) {
                String s = hex.getText().toString().trim();
                if (!s.startsWith("#")) s = "#" + s;
                try {
                    int c = Color.parseColor(s);
                    sp.edit().putInt(KEY_CAND_COLOR, c | 0xFF000000).apply();
                    refreshLayout();
                } catch (Exception e) { toast("颜色格式不对"); }
            }
        }));

        root.addView(label("每组候选条数（弹性盒自动换行）", 14, 0xFF333333));
        LinearLayout groups = row();
        final int[] gs = {10, 20, 30, 40};
        for (final int g : gs) {
            groups.addView(rowButton(String.valueOf(g), new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putInt(KEY_CAND_GROUP_SIZE, g).apply();
                    refreshLayout();
                }
            }));
        }
        root.addView(groups);
        root.addView(label("字号 / 字体 / 颜色改动在下次弹出键盘时生效。",
                12, 0xFF777777));
    }

    private void refreshLayout() {
        if (kbHeightStatus != null) {
            Configuration c = getResources().getConfiguration();
            String h = sp.contains(KEY_KB_HEIGHT_DP)
                    ? (sp.getInt(KEY_KB_HEIGHT_DP, 264) + " dp")
                    : "自动（跟随屏幕）";
            String[] splitNames = {"自动", "始终分体", "不分体"};
            int m = sp.getInt(KEY_SPLIT_MODE, 0);
            if (m < 0 || m >= splitNames.length) m = 0;
            int cap = (int) (c.screenHeightDp * 0.40f);
            if (cap < 240) cap = 240;
            if (cap > 320) cap = 320;
            kbHeightStatus.setText("键盘高度：" + h
                    + "　·　屏幕 " + c.screenWidthDp + "×" + c.screenHeightDp
                    + "dp / smallest " + c.smallestScreenWidthDp + "dp\n"
                    + "自动限高 " + cap + " dp（留给应用输入框）"
                    + "　·　数字选候选栏：最底行常驻\n"
                    + "分体键盘：" + splitNames[m]
                    + "　·　速度统计："
                    + (sp.getBoolean(KEY_SPEED_STATS, true) ? "开" : "关")
                    + "　·　悬浮框："
                    + (sp.getBoolean(KEY_FLOATING_PANEL, true) ? "开" : "关")
                    + "　·　主题分离："
                    + (sp.getBoolean(KEY_PANEL_SEPARATE, true) ? "开" : "关")
                    + "　·　布局：紧凑（无顶部符号条）");
        }
        if (glyphSizeStatus != null) {
            int p = sp.getInt(KEY_GLYPH_SCALE, 100);
            if (p < 70) p = 70;
            if (p > 160) p = 160;
            String name = p == 100 ? "标准" : (p < 100 ? "偏小" : "偏大");
            glyphSizeStatus.setText("等比例放大当前：" + p + "%（" + name
                    + "，按行高等比缩放，下次弹出键盘生效）");
        }
        if (stylePreview != null) {
            stylePreview.setTextSize(CandidateStyle.textSize(this));
            stylePreview.setTypeface(CandidateStyle.typeface(this));
            stylePreview.setTextColor(CandidateStyle.color(this));
        }
        if (styleStatus != null) {
            int c = CandidateStyle.color(this);
            styleStatus.setText("当前：字号 " + CandidateStyle.textSizeRaw(this)
                    + "sp　·　" + CandidateStyle.fontName(this)
                    + "　·　颜色 #" + String.format("%06X", c & 0xFFFFFF)
                    + "　·　每组 " + CandidateStyle.groupSize(this) + " 条");
        }
    }

    // ------------------------------------------------------------------
    // 3. Schema / dictionaries / skin / help / export / hidden words
    // ------------------------------------------------------------------

    private void buildSchemaSection(LinearLayout root) {
        root.addView(label("内置方案与导入方案都在下面的列表里：可删除、可切换当前、"
                + "可只换词库。列表状态按真实词库校验，导入失败不会留下坏方案。",
                13, 0xFF555555));
        status = label("", 13, 0xFF0A6E3C);
        root.addView(status);
        root.addView(button("导入新方案（.zip 方案包 / .schema.yaml / .dict.yaml）",
                new View.OnClickListener() {
                    public void onClick(View v) { pickSchema(); }
                }));
        root.addView(button("导入词库替换当前方案词库（.dict.yaml / .zip）",
                new View.OnClickListener() {
                    public void onClick(View v) { pickDictReplace(); }
                }));
        LinearLayout rowA = row();
        rowA.addView(rowButton("恢复内置方案", new View.OnClickListener() {
            public void onClick(View v) {
                SchemaStore.Op op = SchemaStore.restoreBuiltin(getApplicationContext());
                toast(op.msg);
                refresh();
            }
        }));
        rowA.addView(rowButton("重新启用 native 加速（自动：删/改候选后无需再点）",
                new View.OnClickListener() {
            public void onClick(View v) { reenableNative(); }
        }));
        root.addView(rowA);
        root.addView(label("方案列表（点「设为当前」切换；内置方案也可删除后恢复）",
                14, 0xFF333333));
        schemaListBox = new LinearLayout(this);
        schemaListBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(schemaListBox);
        root.addView(label("说明：导入按 translator/dictionary → import_tables 解析码表链，"
                + "兼容 columns 声明与「码在前」的老码表；删除/调序/加词只写覆盖记录，"
                + "不会改动原始 .dict.yaml。替换词库会先备份原词库，失败自动回退。"
                + "内置词库被增删词或替换后 native 加速会自动停用，并在后台自动按当前码表重建索引、"
                + "输入法进程内热生效（下一个按键即刻用上，无需切换输入法，也无需再点「重新启用 native 加速」）。",
                12, 0xFF777777));
    }

    private void buildDictSection(LinearLayout root) {
        dictStatus = label("", 13, 0xFF0A6E3C);
        root.addView(dictStatus);
        // v4.0.89: all 8 built-in dictionaries are back, and the list below is
        // the actual lookup order -- the first dictionary that has a hit leads.
        root.addView(label("反查词典（长按回车逐本查询，按下列顺序）。"
                + "内置 8 本首次启动会铺到本机，也可以导入自己的 .db。", 13, 0xFF555555));

        dictListBox = new LinearLayout(this);
        dictListBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(dictListBox);
        refreshDictList();

        LinearLayout rowT = row();
        rowT.addView(rowButton("导入词典（.db）", new View.OnClickListener() {
            public void onClick(View v) { pickDictForLibrary(); }
        }));
        rowT.addView(rowButton("重新准备内置", new View.OnClickListener() {
            public void onClick(View v) { reprepareBuiltins(); }
        }));
        root.addView(rowT);
        root.addView(label("另指定一本外部词典（可选）", 14, 0xFF333333));
        pathEdit = new EditText(this);
        pathEdit.setHint("/sdcard/Dict/我的词典.db");
        pathEdit.setInputType(InputType.TYPE_CLASS_TEXT);
        pathEdit.setText(sp.getString(KEY_DICT_PATH, ""));
        root.addView(pathEdit);
        LinearLayout rowB = row();
        rowB.addView(rowButton("保存路径", new View.OnClickListener() {
            public void onClick(View v) { savePath(); }
        }));
        rowB.addView(rowButton("选择词典文件", new View.OnClickListener() {
            public void onClick(View v) { pickDict(); }
        }));
        rowB.addView(rowButton("恢复内置", new View.OnClickListener() {
            public void onClick(View v) { restoreBuiltin(); }
        }));
        root.addView(rowB);
    }

    // ---- v4.0.89 dictionary library: list / import / delete / reorder ----

    private void refreshDictList() {
        if (dictListBox == null) return;
        dictListBox.removeAllViews();
        java.util.List<File> list = DictLookup.orderedDicts(this);
        // v6.6.680: show the hard cap and the refusal counter. No logging and
        // no background timer -- the counter is only ever bumped on a refused
        // import, and reading it here costs one SharedPreferences lookup.
        int rejects = DictLookup.importRejectCount(this);
        dictListBox.addView(label("已启用 " + list.size() + "/"
                + DictLookup.MAX_ACTIVE_DICTS + " 本词典"
                + (rejects > 0 ? "，超限导入已拒绝 " + rejects + " 次" : ""),
                12, 0xFF8A94A3));
        if (list.isEmpty()) {
            dictListBox.addView(label("（暂无词典，首次启动会在后台铺开内置 8 本）",
                    12, 0xFF8A94A3));
            return;
        }
        final int last = list.size() - 1;
        for (int i = 0; i < list.size(); i++) {
            final File f = list.get(i);
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(android.view.Gravity.CENTER_VERTICAL);
            line.setPadding(0, dp(4), 0, dp(4));

            TextView t = label((i + 1) + ". " + f.getName()
                    + "   " + String.format(java.util.Locale.US, "%.1f MB",
                    f.length() / 1048576.0), 13, 0xFF333333);
            t.setSingleLine(true);
            t.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            line.addView(t, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            if (i > 0) {
                line.addView(rowButton("↑", new View.OnClickListener() {
                    public void onClick(View v) {
                        DictLookup.moveDict(SettingsActivity.this, f.getName(), -1);
                        refreshDictList();
                    }
                }));
            }
            if (i < last) {
                line.addView(rowButton("↓", new View.OnClickListener() {
                    public void onClick(View v) {
                        DictLookup.moveDict(SettingsActivity.this, f.getName(), 1);
                        refreshDictList();
                    }
                }));
            }
            line.addView(rowButton("删除", new View.OnClickListener() {
                public void onClick(View v) { confirmDeleteDict(f); }
            }));
            dictListBox.addView(line);
        }
    }

    private void confirmDeleteDict(final File f) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("删除词典")
                .setMessage(f.getName() + "\n\n内置词典删除后可点「重新准备内置」恢复，"
                        + "自己导入的文件会从本机移除。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        if (DictLookup.deleteDict(SettingsActivity.this, f)) {
                            toast("已删除 " + f.getName());
                        } else {
                            toast("删除失败（文件可能只读）");
                        }
                        refreshDictList();
                        refresh();
                    }
                })
                .show();
    }

    private void pickDictForLibrary() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_IMPORT_DICT_LIB); }
        catch (Exception e) { toast("打不开文件选择器：" + e.getMessage()); }
    }

    private void reprepareBuiltins() {
        toast("后台准备中…");
        new Thread(new Runnable() {
            public void run() {
                File d = new File(getFilesDir(), "dicts");
                File marker = new File(d, ".ready");
                if (marker.exists()) marker.delete();
                final boolean ok = DictLookup.ensureBuiltinDicts(SettingsActivity.this);
                ui.post(new Runnable() {
                    public void run() {
                        // v3.8.9: no more silent "已就绪" when staging failed.
                        toast(ok ? "内置反查词典已就绪"
                                 : "准备失败：有词典未复制完整，请再点一次或重启输入法");
                        refreshDictList();
                        refresh();
                    }
                });
            }
        }).start();
    }

    private void buildDictManagerSection(LinearLayout root) {
        dictMgrStatus = label("", 13, 0xFF0A6E3C);
        root.addView(dictMgrStatus);
        root.addView(button("部署：把删除/新增直接写入码表文件", new View.OnClickListener() {
            public void onClick(View v) { deployDict(); }
        }));
        root.addView(label("永久词库与内置码表同级生效；加词/导入自动剔除码表已有词组（去重）。"
                + "导出的是「内置码表 + 永久词库 + 自建词」合并去重后的全部在用词组。",
                12, 0xFF777777));

        // 1. 固化新增词入码表
        root.addView(button("把已新增的字词永久写入码表", new View.OnClickListener() {
            public void onClick(View v) { solidifyAdded(); }
        }));

        // 2. 永久删除
        root.addView(label("永久删除词组（从码表彻底移除，导出也不再包含）", 14, 0xFF333333));
        permDeleteEdit = new EditText(this);
        permDeleteEdit.setHint("输入要删除的词，多个用空格或换行分隔");
        permDeleteEdit.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        root.addView(permDeleteEdit);
        root.addView(button("执行永久删除", new View.OnClickListener() {
            public void onClick(View v) { permanentDeleteWords(); }
        }));

        // 3. 批量无码加词
        root.addView(label("批量无码加词（每行一个词，按 98 五笔规则自动编码）", 14, 0xFF333333));
        batchAddEdit = new EditText(this);
        batchAddEdit.setHint("每行一个词，例如：\n你好\n世界\n物理");
        batchAddEdit.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        batchAddEdit.setMinLines(3);
        root.addView(batchAddEdit);
        root.addView(button("批量加词（自动编码 + 去重）", new View.OnClickListener() {
            public void onClick(View v) { batchAutoAdd(); }
        }));

        // 4. 导入 yaml
        root.addView(button("导入 .dict.yaml 词库（批量）", new View.OnClickListener() {
            public void onClick(View v) { pickYamlDict(); }
        }));

        // 6. 导出全部
        root.addView(button("导出全部在用词组为 .dict.yaml", new View.OnClickListener() {
            public void onClick(View v) { pickExportAll(); }
        }));
    }

    /**
     * P1: recovery entry. deploy() used to switch the Rust fast path off
     * permanently; this is only allowed again when the rebuilt built-in DB
     * still matches the shipped index (DictEngine checks the row counts).
     */
    private void reenableNative() {
        // v6.6.673 (weasel-rs deploy_job idea): rebuild off the UI thread, with
        // a single-instance guard so it never races an import. A heavy code
        // table would otherwise freeze settings for seconds.
        if (!ImportGuard.tryEnter("native-rebuild")) {
            toast("正在处理其他导入或重建任务，请稍候");
            return;
        }
        if (dictMgrStatus != null) dictMgrStatus.setText("正在按当前码表重建索引…");
        new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                try {
                    // Rebuild from the current table first: this also covers
                    // user-added words, which the old strict check rejected.
                    ok = DictEngine.rebuildAndEnableNative(getApplicationContext());
                } catch (Throwable ignored) {
                } finally {
                    ImportGuard.leave();
                }
                final String msg = ImportGuard.bounded(
                        ok ? "已按当前码表重建索引并恢复加速；下一个按键立即生效（无需切换输入法）"
                           : "重建失败：请确认当前是内置方案且词库可用，然后重试",
                        ImportGuard.MAX_STATUS_CHARS);
                ui.post(new Runnable() {
                    public void run() {
                        if (dictMgrStatus != null) dictMgrStatus.setText(msg);
                        toast(msg);
                        refresh();
                    }
                });
            }
        }, "native-rebuild").start();
    }

    private void deployDict() {
        DictEngine e = null;
        try {
            e = DictEngine.open(this);
            DictEngine.DeployResult r = e.deploy();
            dictMgrStatus.setText("部署完成：从码表删除 " + r.deleted
                    + " 个词，写入 " + r.added + " 个词。建议重启输入法生效。");
            toast("部署完成：删除 " + r.deleted + "，新增 " + r.added);
        } catch (Exception ex) {
            toast("部署失败：" + ex.getMessage());
        } finally {
            if (e != null) e.close();
        }
    }

    private void solidifyAdded() {
        DictEngine e = null;
        try {
            e = DictEngine.open(this);
            int done = 0, skip = 0;
            for (String[] w : e.userAddedWords()) {
                int weight = 0;
                try { weight = Integer.parseInt(w[2]); } catch (Exception ignored) {}
                if (e.permanentAdd(w[0], w[1], weight)) done++;
                else skip++;
            }
            dictMgrStatus.setText("已固化 " + done + " 条入码表（跳过 " + skip + " 条）。"
                    + "永久词库共 " + e.permanentCount() + " 条。");
            toast(done > 0 ? ("已固化 " + done + " 条入码表") : "没有可固化的新增词");
        } catch (Exception ex) {
            toast("失败：" + ex.getMessage());
        } finally {
            if (e != null) e.close();
        }
    }

    private void permanentDeleteWords() {
        String text = permDeleteEdit == null ? "" : permDeleteEdit.getText().toString();
        if (text.trim().isEmpty()) { toast("先输入要删除的词"); return; }
        String[] words = text.trim().split("[\\s,，、]+");
        DictEngine e = null;
        try {
            e = DictEngine.open(this);
            int n = 0;
            for (String w : words) if (!w.isEmpty()) { e.permanentDelete(w); n++; }
            permDeleteEdit.setText("");
            dictMgrStatus.setText("已永久删除 " + n + " 个词。");
            toast("已永久删除 " + n + " 个词");
        } catch (Exception ex) {
            toast("失败：" + ex.getMessage());
        } finally {
            if (e != null) e.close();
        }
    }

    private void batchAutoAdd() {
        String text = batchAddEdit == null ? "" : batchAddEdit.getText().toString();
        if (text.trim().isEmpty()) { toast("先输入要加的词"); return; }
        List<String> list = new ArrayList<String>();
        for (String w : text.split("[\\r\\n\\s,，、]+")) {
            if (!w.trim().isEmpty()) list.add(w.trim());
        }
        DictEngine e = null;
        try {
            e = DictEngine.open(this);
            DictManager.BatchResult r = DictManager.batchAutoAdd(e, list);
            batchAddEdit.setText("");
            String msg = r.summary();
            if (!r.failedWords.isEmpty()) {
                StringBuilder sb = new StringBuilder(msg).append("\n编码失败：");
                for (int i = 0; i < r.failedWords.size() && i < 8; i++) {
                    sb.append(r.failedWords.get(i)).append("；");
                }
                msg = sb.toString();
            }
            dictMgrStatus.setText(msg);
            toast(msg);
        } catch (Exception ex) {
            toast("失败：" + ex.getMessage());
        } finally {
            if (e != null) e.close();
        }
    }

    private void pickYamlDict() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_IMPORT_YAML); }
        catch (Exception e) { toast("打不开文件选择器：" + e.getMessage()); }
    }

    private void pickExportAll() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE, "wubi_all.dict.yaml");
        try { startActivityForResult(i, REQ_EXPORT_ALL); }
        catch (Exception e) { toast("打不开保存对话框：" + e.getMessage()); }
    }

    private void importYamlDict(final Uri uri) {
        // v6.6.673: preflight on the UI thread, then run the heavy YAML parse
        // on a worker guarded by ImportGuard; completion is always posted back
        // (bounded) even if the message is long.
        String reject = preflightImport(uri);
        if (reject != null) {
            toast(reject);
            return;
        }
        if (!ImportGuard.tryEnter("yaml-import")) {
            toast("正在处理其他导入或重建任务，请稍候");
            return;
        }
        if (dictMgrStatus != null) dictMgrStatus.setText("正在导入词库…");
        new Thread(new Runnable() {
            public void run() {
                DictEngine e = null;
                InputStream in = null;
                String msg;
                try {
                    in = getContentResolver().openInputStream(uri);
                    e = DictEngine.open(SettingsActivity.this);
                    DictManager.BatchResult r = DictManager.importYaml(e, in);
                    msg = r.summary() + "。永久词库共 " + e.permanentCount() + " 条。";
                } catch (Exception ex) {
                    msg = "导入失败：" + ex.getMessage();
                } finally {
                    try { if (in != null) in.close(); } catch (Exception ignored) {}
                    try { if (e != null) e.close(); } catch (Exception ignored) {}
                    ImportGuard.leave();
                }
                final String out = ImportGuard.bounded(msg, ImportGuard.MAX_STATUS_CHARS);
                ui.post(new Runnable() {
                    public void run() {
                        if (dictMgrStatus != null) dictMgrStatus.setText(out);
                        toast(out);
                    }
                });
            }
        }, "dict-import-yaml").start();
    }

    /** v6.6.673: copy an external .db off the UI thread under ImportGuard. */
    private void importDictLibAsync(final Uri uri) {
        if (!ImportGuard.tryEnter("dict-lib")) {
            toast("正在处理其他导入或重建任务，请稍候");
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                String msg;
                try {
                    File dest = DictLookup.importDict(SettingsActivity.this, uri);
                    msg = "已导入：" + dest.getName();
                } catch (Exception e) {
                    msg = "导入失败：" + e.getMessage();
                } finally {
                    ImportGuard.leave();
                }
                final String out = ImportGuard.bounded(msg, ImportGuard.MAX_STATUS_CHARS);
                ui.post(new Runnable() {
                    public void run() {
                        toast(out);
                        refreshDictList();
                        refresh();
                    }
                });
            }
        }, "dict-lib-import").start();
    }

    private void exportAllDict(Uri uri) {
        DictEngine e = null;
        OutputStream os = null;
        try {
            e = DictEngine.open(this);
            os = getContentResolver().openOutputStream(uri);
            int n = DictManager.exportAll(e, os);
            dictMgrStatus.setText("已导出 " + n + " 条词组到 yaml。");
            toast("已导出 " + n + " 条词组");
        } catch (Exception ex) {
            toast("导出失败：" + ex.getMessage());
        } finally {
            if (os != null) try { os.close(); } catch (Exception ignored) {}
            if (e != null) e.close();
        }
    }

    private void buildSkinSection(LinearLayout root) {
        root.addView(label("键帽用 LayerDrawable 叠出右下阴影 + 左上高光，按下时收缩厚度并压暗，"
                + "模拟键帽下沉；不使用逐键 elevation，省 GPU。", 12, 0xFF777777));
        final Switch skin = new Switch(this);
        skin.setText("启用立体键帽（关掉则回到扁平皮肤）");
        skin.setTextSize(14);
        skin.setChecked(sp.getBoolean(KEY_SKIN_ENABLED, true));
        skin.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_SKIN_ENABLED, on).apply();
                updateSkinStatus();
            }
        });
        root.addView(skin);
        skinStatus = label("", 13, 0xFF0A6E3C);
        root.addView(skinStatus);
        LinearLayout rowSkin = row();
        final String[] titles = {"柔和", "标准", "明显"};
        final int[] levels = {KeySkin.SOFT, KeySkin.STANDARD, KeySkin.STRONG};
        for (int i = 0; i < levels.length; i++) {
            final int lv = levels[i];
            final String title = titles[i];
            rowSkin.addView(rowButton(title, new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putBoolean(KEY_SKIN_ENABLED, true)
                            .putInt(KEY_SKIN_LEVEL, lv).apply();
                    skin.setChecked(true);
                    updateSkinStatus();
                    toast("立体强度：" + title);
                }
            }));
        }
        root.addView(rowSkin);
        final Switch skeuo = new Switch(this);
        skeuo.setText("拟物键帽（冷金属：冰银蓝钢 + 冰银高光 + 按下下沉回弹，默认开）");
        skeuo.setTextSize(14);
        skeuo.setChecked(sp.getBoolean(KEY_SKEUO_SKIN, true));
        skeuo.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_SKEUO_SKIN, on).apply();
                toast(on ? "拟物键帽已开：冷金属键面，按下下沉再回弹" : "已回到原立体键帽");
            }
        });
        root.addView(skeuo);
        root.addView(label("拟物键帽：键面用冰银→蓝钢冷金属渐变（枪灰暗边 + 冰银高光带 + 冷色投影），"
                + "按列做明度层次、不含暖红；按下时键帽下沉（缩小并下移）松手回弹，可随时关掉。",
                12, 0xFF777777));
        final Switch sentenceHint = new Switch(this);
        sentenceHint.setText("语句提示（智能陈桥式：点提示一键上屏，仅内存学习）");
        sentenceHint.setTextSize(14);
        sentenceHint.setChecked(sp.getBoolean(KEY_SENTENCE_HINT, true));
        sentenceHint.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_SENTENCE_HINT, on).apply();
                toast(on ? "语句提示已开：点冷钢蓝提示即可一键上屏" : "语句提示已关");
            }
        });
        root.addView(sentenceHint);
        root.addView(label("语句提示用本会话上屏文字建立内存语句库（按频次与最近使用排序），"
                + "并借助端侧 AI 补全给出后续语句；点冷钢蓝提示文字直接上屏，长按隐藏当前提示。"
                + "隐私输入框自动清空、不落盘、不联网。", 12, 0xFF777777));
        root.addView(label("改完下次弹出键盘生效。", 12, 0xFF777777));
        updateSkinStatus();

        root.addView(label("字母渐变色", 16, 0xFF1A1A1A));
        root.addView(label("单字符键（字母 / 数字 / 符号）按所在位置逐个换色，"
                + "一行从左到右走完一条色带，每个字内部还有上浅下深的明暗。"
                + "默认「蓝调」偏冷金属色系，相邻字母颜色明显不同；键帽底色始终为冷金属冰银→蓝钢，不随字母主题偏红。"
                + "文字颜色通过 setTextColor 直接设置，不依赖机型是否支持文字着色器。",
                12, 0xFF777777));
        final Switch grad = new Switch(this);
        grad.setText("启用字母渐变色（关掉则纯深色文字）");
        grad.setTextSize(14);
        grad.setChecked(sp.getBoolean(KEY_GRADIENT_LETTERS, true));
        grad.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_GRADIENT_LETTERS, on).apply();
                updateGradientStatus();
            }
        });
        root.addView(grad);
        gradientStatus = label("", 13, 0xFF0A6E3C);
        root.addView(gradientStatus);
        LinearLayout rowGrad = row();
        for (int i = 0; i < KeySkin.GRADIENT_NAMES.length; i++) {
            final int theme = i;
            final String name = KeySkin.GRADIENT_NAMES[i];
            rowGrad.addView(rowButton(name, new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putBoolean(KEY_GRADIENT_LETTERS, true)
                            .putInt(KEY_GRADIENT_THEME, theme).apply();
                    grad.setChecked(true);
                    updateGradientStatus();
                    toast("字母渐变配色：" + name);
                }
            }));
        }
        root.addView(rowGrad);
        root.addView(label("文字亮度（真机默认按「明亮」上色，比旧版明显更鲜艳）",
                12, 0xFF777777));
        LinearLayout rowBright = row();
        for (int i = 0; i < KeySkin.GRADIENT_BRIGHTNESS_NAMES.length; i++) {
            final int lv = i;
            final String name = KeySkin.GRADIENT_BRIGHTNESS_NAMES[i];
            rowBright.addView(rowButton(name, new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putBoolean(KEY_GRADIENT_LETTERS, true)
                            .putInt(KEY_GRADIENT_BRIGHTNESS, lv).apply();
                    grad.setChecked(true);
                    updateGradientStatus();
                    toast("字母亮度：" + name);
                }
            }));
        }
        root.addView(rowBright);
        root.addView(label("改完下次弹出键盘生效。", 12, 0xFF777777));
        updateGradientStatus();

        root.addView(label("按键放大弹出", 16, 0xFF1A1A1A));
        root.addView(label("按下时键帽连同字母一起弹性放大到 1.26 倍、上浮 10dp，"
                + "松开快速回弹——像键帽真的从键盘里弹出来。动画只走渲染线程，"
                + "不触发布局重算，快速连打不掉帧。关掉则完全保持原有手感。"
                + "开关即时生效，不需要重启输入法。", 12, 0xFF777777));
        final Switch press = new Switch(this);
        press.setText("启用按键放大弹出（默认开）");
        press.setTextSize(14);
        press.setChecked(sp.getBoolean(KEY_PRESS_ANIM, true));
        press.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_PRESS_ANIM, on).apply();
                toast(on ? "按键弹起动画：开" : "按键弹起动画：关");
            }
        });
        root.addView(press);

        // ---- v4.0.58: Canvas A/B skeleton ------------------------------
        root.addView(label("键盘 Canvas 自绘（实验性 A/B）", 16, 0xFF1A1A1A));
        root.addView(label(
                "实验开关，默认关闭。开启后字母区每一行改由一张 Canvas 一次性绘制"
                        + "（原路线是每键一个 Button 各自绘制），按钮保留为透明命中层，"
                        + "因此点击 / 长按 / 四向滑动手感完全不变。仅在主键盘、非分屏时生效。"
                        + "用于对比自绘与原有渲染的首帧和连打延迟；如有异常请关掉本开关。",
                12, 0xFF777777));
        final Switch canvasKb = new Switch(this);
        canvasKb.setText("Canvas 自绘键盘骨架（默认关，实验）");
        canvasKb.setTextSize(14);
        canvasKb.setChecked(sp.getBoolean(KEY_CANVAS_KB, false));
        canvasKb.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_CANVAS_KB, on).apply();
                toast(on ? "Canvas 键盘骨架：开（切回输入法生效）"
                         : "Canvas 键盘骨架：关（恢复原渲染）");
            }
        });
        root.addView(canvasKb);
        final Switch canvasDb = new Switch(this);
        canvasDb.setText("Canvas 骨架显示键位轮廓线（调试用）");
        canvasDb.setTextSize(14);
        canvasDb.setChecked(sp.getBoolean(KEY_CANVAS_KB_DEBUG, false));
        canvasDb.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_CANVAS_KB_DEBUG, on).apply();
                toast(on ? "键位轮廓：开" : "键位轮廓：关");
            }
        });
        root.addView(canvasDb);

        // ---- four-way swipe gestures ----------------------------------
        root.addView(label("按键滑动手势（不同键可有不同动作）", 16, 0xFF1A1A1A));
        root.addView(label(
                "v3.8.4 已将上滑 / 下滑功能对调。默认分键动作：字母第 1 行下滑 = 数字 1~0，"
                        + "第 2 行 = @ # $ % 等符号，第 3 行 = 中文标点；数字键下滑 = ! @ # 等符号，符号页下滑 = 回主键盘；"
                        + "上滑默认收起键盘，左右滑默认跟随下面的「左右滑用途」。\n"
                        + "滑动时状态条显示当前这个键的四个动作并高亮方向；轻点仍是原按键。"
                        + "删除键原有的左滑清空、空格 / 回车 / 斜杠的长按都不受影响。",
                12, 0xFF777777));
        final Switch perKey = new Switch(this);
        perKey.setText("分键动作（关掉则所有键统一，等同旧版）");
        perKey.setTextSize(14);
        perKey.setChecked(sp.getBoolean(KEY_SWIPE_PER_KEY, true));
        perKey.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_SWIPE_PER_KEY, on).apply();
                toast(on ? "分键动作：开（每键可不同）" : "分键动作：关（统一动作）");
            }
        });
        root.addView(perKey);
        final Switch swipe = new Switch(this);
        swipe.setText("启用四方向滑动（默认开）");
        swipe.setTextSize(14);
        swipe.setChecked(sp.getBoolean(KEY_SWIPE_ENABLED, true));
        swipe.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_SWIPE_ENABLED, on).apply();
                toast(on ? "四方向滑动：开" : "四方向滑动：关");
            }
        });
        root.addView(swipe);
        final Switch hint = new Switch(this);
        hint.setText("滑动时显示四方向提示（默认开）");
        hint.setTextSize(14);
        hint.setChecked(sp.getBoolean(KEY_SWIPE_HINT, true));
        hint.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                sp.edit().putBoolean(KEY_SWIPE_HINT, on).apply();
                toast(on ? "滑动提示：开" : "滑动提示：关");
            }
        });
        root.addView(hint);
        root.addView(label("左右滑的用途（动作「智能左右」按此设置生效）", 13, 0xFF1A1A1A));
        LinearLayout lrRow = row();
        final String[] lrNames = {"智能（推荐）", "始终移光标", "始终翻候选"};
        for (int i = 0; i < lrNames.length; i++) {
            final int mode = i;
            lrRow.addView(rowButton(lrNames[i], new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putInt(KEY_SWIPE_LR_MODE, mode).apply();
                    toast("左右滑：" + lrNames[mode]);
                }
            }));
        }
        root.addView(lrRow);
        root.addView(label("按组设置（每行四个方向，点按钮选动作）", 13, 0xFF1A1A1A));
        addSwipeGroupRow(root, SwipeConfig.G_UNIFORM, "q", KeyLayouts.PAGE_LETTERS);
        addSwipeGroupRow(root, SwipeConfig.G_LETTER_TOP, "q", KeyLayouts.PAGE_LETTERS);
        addSwipeGroupRow(root, SwipeConfig.G_LETTER_MID, "a", KeyLayouts.PAGE_LETTERS);
        addSwipeGroupRow(root, SwipeConfig.G_LETTER_BOT, "z", KeyLayouts.PAGE_LETTERS);
        addSwipeGroupRow(root, SwipeConfig.G_NUMBER, "1", KeyLayouts.PAGE_NUMBER);
        addSwipeGroupRow(root, SwipeConfig.G_SYMBOL, "，", KeyLayouts.PAGE_SYMBOLS);
        addSwipeGroupRow(root, SwipeConfig.G_MORE, "@", KeyLayouts.PAGE_MORE);
        root.addView(button("逐键微调：单独设置某个键的某个方向", new View.OnClickListener() {
            public void onClick(View v) { pickSwipeKey(); }
        }));
        root.addView(button("恢复全部默认动作", new View.OnClickListener() {
            public void onClick(View v) { resetSwipeActions(); }
        }));
        root.addView(label(
                "逐键设置优先于按组设置；统一开关关闭时只使用「统一（所有键一样）」那一组。"
                        + "智能 = 有候选时翻「上一组 / 下一组」，无候选时移动光标一格。",
                12, 0xFF777777));
    }

    // ---- per-key swipe action editor ----------------------------------

    /** Compact button caption: direction + the action currently bound. */
    private String swipeSlotText(String value, int dir) {
        String d = SwipeConfig.DIR_NAMES[dir];
        if (value == null || value.equals("@default")) return d + "·默认";
        if (value.equals("lr")) return d + "·智能";
        if (value.startsWith("char:")) {
            String s = value.substring(5);
            if (s.length() > 4) s = s.substring(0, 4);
            return d + "·" + s;
        }
        return d + "·" + SwipeConfig.shortName(value, dir, "", false);
    }

    private void addSwipeGroupRow(LinearLayout root, final int group,
                                  String repKey, int page) {
        root.addView(label(SwipeConfig.groupName(group), 13, 0xFF1A1A1A));
        LinearLayout r = row();
        String[] builtin = SwipeConfig.defaults(group, repKey);
        for (int i = 0; i < 4; i++) {
            final int dir = i;
            String v = SwipeConfig.override(sp, SwipeConfig.groupPrefKey(group, dir));
            String shown = v == null ? builtin[dir] : v;
            final Button b = rowButton(swipeSlotText(shown, dir), null);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { chooseSwipeAction(group, null, dir, b); }
            });
            r.addView(b);
        }
        root.addView(r);
    }

    /** group >= 0 edits a group slot; key != null edits one individual key. */
    private void chooseSwipeAction(final int group, final String key,
                                   final int dir, final Button btn) {
        String owner = group >= 0 ? SwipeConfig.groupName(group) : "键「" + key + "」";
        new AlertDialog.Builder(this)
                .setTitle(owner + " · " + SwipeConfig.DIR_NAMES[dir] + "滑动作")
                .setItems(SwipeConfig.actionNames(), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dlg, int which) {
                        String v = SwipeConfig.actionValues()[which];
                        if (v.equals("char")) askSwipeChar(group, key, dir, btn);
                        else saveSwipeAction(group, key, dir, v, btn);
                    }
                }).show();
    }

    private void askSwipeChar(final int group, final String key,
                              final int dir, final Button btn) {
        final EditText et = new EditText(this);
        et.setHint("输入滑动后直接上屏的内容，如 1 或 ，");
        et.setSingleLine(true);
        et.setTextSize(14);
        new AlertDialog.Builder(this)
                .setTitle("上屏内容")
                .setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String s = et.getText().toString();
                        if (s.length() == 0) { toast("未输入内容，未修改"); return; }
                        saveSwipeAction(group, key, dir, "char:" + s, btn);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void saveSwipeAction(int group, String key, int dir,
                                 String value, Button btn) {
        String slot = group >= 0
                ? SwipeConfig.groupPrefKey(group, dir)
                : SwipeConfig.keyPrefKey(key, dir);
        SwipeConfig.save(sp, slot, value);
        if (btn != null) btn.setText(swipeSlotText(value, dir));
        toast((group >= 0 ? SwipeConfig.groupName(group) : "键「" + key + "」")
                + " " + SwipeConfig.DIR_NAMES[dir] + "滑已设置");
    }

    private void pickSwipeKey() {
        final String[] keys = SwipeConfig.allKeys();
        CharSequence[] names = new CharSequence[keys.length];
        for (int i = 0; i < keys.length; i++) names[i] = keys[i];
        new AlertDialog.Builder(this)
                .setTitle("选择要设置的键（字母 / 数字 / 符号页的单字符键）")
                .setItems(names, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        pickSwipeDir(keys[w]);
                    }
                }).show();
    }

    private void pickSwipeDir(final String key) {
        new AlertDialog.Builder(this)
                .setTitle("键「" + key + "」· 选择方向")
                .setItems(SwipeConfig.DIR_NAMES, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        chooseSwipeAction(-1, key, w, null);
                    }
                }).show();
    }

    private void resetSwipeActions() {
        SwipeConfig.resetAll(sp);
        toast("滑动动作已恢复默认");
        recreate();
    }

    private void buildHelpSection(LinearLayout root) {
        root.addView(label(
                "· 顶部工具行：删除键 + 常用中文标点，点一下直接顶屏\n"
                        + "· 「符号 / 123 / 切换」键：中文符号、更多符号、数字键盘循环切换\n"
                        + "· 长按顶栏「符号」：分类符号面板（默认开，可在设置里关掉）\n"
                        + "· 剪贴板面板：当前条目走系统粘贴命令（失败自动回退，可在设置里关掉）\n"
                        + "· 剪贴板置顶：条目右侧点「★」置顶，置顶区不被 20 条上限挤掉（仅本次会话）\n"
                        + "· 剪贴板清空：面板底部「清空会话历史」，连点两次确认；只清本次会话，不动系统剪贴板\n"
                        + "· 长按候选：删除 / 置顶 / 上移 / 下移 / 词典反查\n"
                        + "· 长按空格：新增候选（编码按五笔98 规则自动生成）\n"
                        + "· 长按回车：反查当前高亮候选（逐本词典列出释义）\n"
                        + "· 长按删除：连续删除光标左侧字符（松手停止）；持续按住满 2 秒则一次性清空输入栏\n"
                        + "· 长按 a / c / v / x：全选 / 复制 / 粘贴 / 剪切（需先选中文字）\n"
                        + "· 候选区：弹性盒多行显示；左右滑动翻页（默认开），或用「上一组 / 下一组」键\n"
                        + "· 单字符键四向滑动：每个键可有不同动作，默认字母行下滑直接上屏数字 / 符号，"
                        + "上滑收起，左右翻候选或移光标（v3.8.4 已对调）\n"
                        + "  （滑动时状态条显示该键的四个动作并高亮；设置页可按组或逐键自定义）\n"
                        + "· 悬浮面板里的输入框直接用下方键盘打字，面板不遮挡按键",
                14, 0xFF333333));
    }

    private void buildExportSection(LinearLayout root) {
        root.addView(button("导出自建词为标准 .dict.yaml", new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TITLE, "user_words.dict.yaml");
                try { startActivityForResult(i, REQ_EXPORT); }
                catch (Exception e) { toast("打不开保存对话框：" + e.getMessage()); }
            }
        }));
        root.addView(label("把导出的文件放进小狼毫方案目录，并在 "
                + "xxx.extended.dict.yaml 的 import_tables 里加一行 user_words，"
                + "即可在电脑端共用自建词。", 12, 0xFF777777));
    }

    private void buildCandidateDeleteSection(LinearLayout root) {
        // v4.0.108: 候选删除改为永久删除，不再维护「已屏蔽候选」清单与恢复入口。
        // 用户要用回某个词时自己重新加词即可。这里只保留「清空所有调整」安全阀。
        root.addView(label("长按候选选「删除此候选（永久删除）」即可彻底去掉该候选。"
                + "以后要用回同一个词，用长按空格加词重新加回来即可。", 12, 0xFF777777));
        root.addView(button("清空所有调整（删除/调序/加词）", new View.OnClickListener() {
            public void onClick(View v) {
                DictEngine e = null;
                try {
                    e = DictEngine.open(SettingsActivity.this);
                    e.clearAll();
                    toast("已清空所有调整");
                } catch (Exception ex) {
                    toast("失败：" + ex.getMessage());
                } finally {
                    if (e != null) e.close();
                }
                refresh();
            }
        }));
    }

    private void updateSkinStatus() {
        if (skinStatus == null) return;
        boolean on = sp.getBoolean(KEY_SKIN_ENABLED, true);
        int lv = sp.getInt(KEY_SKIN_LEVEL, KeySkin.STANDARD);
        String[] names = {"扁平", "柔和", "标准", "明显"};
        String name = (lv >= 0 && lv < names.length) ? names[lv] : names[2];
        skinStatus.setText(on ? ("当前：立体键帽 · " + name + "（下次弹出键盘生效）")
                : "当前：扁平皮肤（下次弹出键盘生效）");
    }

    private void updateGradientStatus() {
        if (gradientStatus == null) return;
        boolean on = sp.getBoolean(KEY_GRADIENT_LETTERS, true);
        int t = sp.getInt(KEY_GRADIENT_THEME, 1);
        if (t < 0 || t >= KeySkin.GRADIENT_NAMES.length) t = 0;
        int b = sp.getInt(KEY_GRADIENT_BRIGHTNESS, 1);
        if (b < 0 || b >= KeySkin.GRADIENT_BRIGHTNESS_NAMES.length) b = 1;
        gradientStatus.setText(on
                ? ("当前：渐变文字 · " + KeySkin.GRADIENT_NAMES[t] + " · "
                        + KeySkin.GRADIENT_BRIGHTNESS_NAMES[b] + "（下次弹出键盘生效）")
                : "当前：纯色文字（下次弹出键盘生效）");
    }

    // ------------------------------------------------------------------
    // schema import
    // ------------------------------------------------------------------

    private void pickSchema() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_PICK_SCHEMA); }
        catch (Exception e) { toast("打不开文件选择器：" + e.getMessage()); }
    }

    private void pickDictReplace() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_PICK_DICT_REPLACE); }
        catch (Exception e) { toast("打不开文件选择器：" + e.getMessage()); }
    }

    private String docName(Uri uri) {
        String s = uri.getLastPathSegment();
        if (s == null) return "";
        return new File(s).getName();
    }

    /** mode 1 = import a new schema, mode 2 = replace the active schema's table. */
    /**
     * v6.6.670 (P2, laoshi ImportPreflight idea): cheap pre-check of the picked
     * file before the heavy YAML parse. Returns null when the import may
     * proceed, or a human-readable reason when it can be rejected outright.
     */
    private String preflightImport(Uri uri) {
        InputStream in = null;
        try {
            in = getContentResolver().openInputStream(uri);
            if (in == null) return "不可导入：无法打开文件";
            byte[] head = new byte[4096];
            int n = 0;
            while (n < head.length) {
                int r = in.read(head, n, head.length - n);
                if (r <= 0) break;
                n += r;
            }
            if (n <= 0) return "不可导入：文件为空";
            if (n >= 4 && head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4) {
                return null;   // ZIP: SchemaStore validates the entries itself
            }
            String text = new String(head, 0, n, "UTF-8");
            if (!text.contains("schema:") && !text.contains("dict")
                    && !text.contains("import_tables") && !text.contains("name:")) {
                return "不可导入：不是 Rime 方案/词库 YAML";
            }
            return null;
        } catch (Exception e) {
            return "不可导入：" + e.getMessage();
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

    private void runSchemaOp(final int mode, final Uri uri, final String hint) {
        String reject = preflightImport(uri);
        if (reject != null) {
            toast(reject);
            return;
        }
        // v6.6.673: single-instance guard while the worker runs.
        if (!ImportGuard.tryEnter("schema-op")) {
            toast("正在处理其他导入或重建任务，请稍候");
            return;
        }
        toast(mode == 1 ? "正在解析方案…（大码表可能要几十秒）"
                        : "正在解析词库…（大码表可能要几十秒）");
        new Thread(new Runnable() {
            public void run() {
                String out = "操作失败";
                try {
                    final android.content.Context app = getApplicationContext();
                    final SchemaStore.Op op = mode == 1
                            ? SchemaStore.importSchema(app, uri, hint)
                            : SchemaStore.replaceDict(app, SchemaStore.activeId(app), uri, hint);
                    String extra = "";
                    if (op.ok && mode == 1 && !op.id.isEmpty()) {
                        SchemaStore.Op sw = SchemaStore.setActive(app, op.id);
                        extra = "\n" + sw.msg;
                    }
                    out = op.msg + extra;
                } catch (Throwable t) {
                    out = "操作失败：" + t.getMessage();
                } finally {
                    ImportGuard.leave();
                }
                final String doneMsg = ImportGuard.bounded(out, ImportGuard.MAX_STATUS_CHARS);
                ui.post(new Runnable() {
                    public void run() { toast(doneMsg); refresh(); }
                });
            }
        }, "schema-op").start();
    }

    private void refreshSchemaList() {
        if (schemaListBox == null) return;
        schemaListBox.removeAllViews();
        final List<SchemaStore.Entry> all = SchemaStore.list(this);
        final String active = SchemaStore.activeId(this);
        for (int i = 0; i < all.size(); i++) {
            final SchemaStore.Entry e = all.get(i);
            final boolean cur = e.id.equals(active);
            String info = (cur ? "【当前】" : "") + e.name + "\n"
                    + (e.valid ? e.entries + " 词条" : "词库不可用")
                    + (e.restoreable ? "（已删除，可恢复）" : "")
                    + (e.builtin ? " · 内置" : " · 导入");
            schemaListBox.addView(label(info, 13,
                    cur ? 0xFF0A6E3C : (e.valid ? 0xFF333333 : 0xFFB00020)));
            LinearLayout r = row();
            if (!cur && e.valid) {
                r.addView(rowButton("设为当前", new View.OnClickListener() {
                    public void onClick(View v) {
                        SchemaStore.Op op = SchemaStore.setActive(
                                getApplicationContext(), e.id);
                        toast(op.msg);
                        refresh();
                    }
                }));
            }
            if (e.restoreable) {
                r.addView(rowButton("恢复", new View.OnClickListener() {
                    public void onClick(View v) {
                        SchemaStore.Op op = SchemaStore.restoreBuiltin(
                                getApplicationContext());
                        toast(op.msg);
                        refresh();
                    }
                }));
            }
            r.addView(rowButton("删除", new View.OnClickListener() {
                public void onClick(View v) { confirmRemoveSchema(e); }
            }));
            schemaListBox.addView(r);
        }
        if (all.isEmpty()) {
            schemaListBox.addView(label("没有方案，请先导入或恢复内置。", 13, 0xFFB00020));
        }
    }

    private void confirmRemoveSchema(final SchemaStore.Entry e) {
        new AlertDialog.Builder(this)
                .setTitle("删除方案")
                .setMessage("确定删除「" + e.name + "」？\n"
                        + (e.builtin
                            ? "APK 内仍保留，可随时用「恢复内置方案」找回。"
                            : "该方案的词库与源文件会一起删掉，不可撤销。"))
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        SchemaStore.Op op = SchemaStore.remove(
                                getApplicationContext(), e.id);
                        toast(op.msg);
                        refresh();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------------
    // dictionary
    // ------------------------------------------------------------------

    private void savePath() {
        String p = pathEdit.getText().toString().trim();
        sp.edit().putString(KEY_DICT_PATH, p).apply();
        if (!p.isEmpty() && !new File(p).canRead())
            toast("路径已保存，但当前读不到，请检查权限");
        else toast(p.isEmpty() ? "已清空，只用内置词典" : "已保存路径");
        refresh();
    }

    private void pickDict() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_PICK_DICT); }
        catch (Exception e) { toast("打不开文件选择器：" + e.getMessage()); }
    }

    private void restoreBuiltin() {
        sp.edit().putString(KEY_DICT_PATH, "").apply();
        pathEdit.setText("");
        File f = new File(getFilesDir(), CUSTOM_DICT_NAME);
        if (f.exists()) f.delete();
        toast("已恢复，只用内置 8 本词典");
        refresh();
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (req == REQ_PICK_DICT) {
            File dest = new File(getFilesDir(), CUSTOM_DICT_NAME);
            if (copyUri(uri, dest)) {
                sp.edit().putString(KEY_DICT_PATH, "").apply();
                pathEdit.setText("");
                toast("已导入：" + dest.getName() + " (" + dest.length() + " 字节)");
            } else toast("导入失败");
            refresh();
        } else if (req == REQ_PICK_SCHEMA) {
            runSchemaOp(1, uri, docName(uri));
        } else if (req == REQ_IMPORT_DICT_LIB) {
            importDictLibAsync(uri);
        } else if (req == REQ_PICK_DICT_REPLACE) {
            runSchemaOp(2, uri, docName(uri));
        } else if (req == REQ_EXPORT) {
            exportUserDict(uri);
        } else if (req == REQ_IMPORT_YAML) {
            importYamlDict(uri);
        } else if (req == REQ_EXPORT_ALL) {
            exportAllDict(uri);
        } else if (req == REQ_PICK_FONT) {
            File dest = new File(getFilesDir(), CandidateStyle.CUSTOM_FONT_FILE);
            if (copyUri(uri, dest)) {
                sp.edit().putInt(KEY_CAND_FONT, CandidateStyle.FONT_CUSTOM).apply();
                toast("字体已导入：" + dest.length() + " 字节");
            } else toast("字体导入失败");
            refreshLayout();
        }
    }

    private boolean copyUri(Uri uri, File dest) {
        InputStream in = null;
        OutputStream os = null;
        try {
            in = getContentResolver().openInputStream(uri);
            os = new FileOutputStream(dest);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (os != null) try { os.close(); } catch (Exception ignored) {}
        }
    }

    private void exportUserDict(Uri uri) {
        DictEngine e = null;
        OutputStream os = null;
        try {
            e = DictEngine.open(this);
            StringBuilder sb = new StringBuilder();
            sb.append("# Rime dictionary - exported by WubiCandidateIME\n")
                    .append("# encoding: utf-8\n---\n")
                    .append("name: user_words\nversion: \"1.0\"\nsort: by_weight\n")
                    .append("columns:\n  - text\n  - code\n  - weight\n...\n");
            int n = 0;
            for (String[] w : e.userAddedWords()) {
                sb.append(w[0]).append('\t').append(w[1]).append('\t')
                        .append(w[2]).append('\n');
                n++;
            }
            os = getContentResolver().openOutputStream(uri);
            os.write(sb.toString().getBytes("UTF-8"));
            os.flush();
            toast("已导出 " + n + " 条自建词");
        } catch (Exception ex) {
            toast("导出失败：" + ex.getMessage());
        } finally {
            if (os != null) try { os.close(); } catch (Exception ignored) {}
            if (e != null) e.close();
        }
    }

    private void refresh() {
        if (status == null) return;
        status.setText("当前方案：" + DictEngine.sourceLabel(this));
        refreshSchemaList();
        File u = DictLookup.resolveUserDict(this);
        int builtin = DictLookup.builtinDicts(this).size();
        dictStatus.setText("反查词典：" + builtin + " 本（含导入）/ "
                + (DictLookup.builtinReady(this) ? "已就绪" : "后台准备中")
                + "\n额外指定：" + (u == null ? "无（只用内置）" : u.getName()));
        // v4.0.108: 「已屏蔽候选」清单与恢复按钮已移除 —— 删除即永久删除，
        // 不再维护可恢复列表。refresh() 只需刷新状态/方案/词典信息。
    }

    // ---- UI helpers ----

    /**
     * v4.0.62: two-level settings. A clickable group header (level 1, with a
     * one-line summary) wraps a collapsible body (level 2) that holds the
     * original controls. Pure view plumbing: no preference key, default value
     * or listener is touched; collapsing only toggles View visibility so the
     * existing refresh()/refreshLayout() keep working on live views.
     */
    private LinearLayout addGroup(LinearLayout root, String title, String summary) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, dp(10), 0, 0);
        card.setLayoutParams(cardLp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setBackgroundColor(0xFFE8EEF6);
        head.setPadding(dp(12), dp(10), dp(12), dp(10));
        head.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(17);
        titleView.setTextColor(0xFF1A1A1A);
        titleView.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final TextView arrow = new TextView(this);
        arrow.setText("▾");
        arrow.setTextSize(14);
        arrow.setTextColor(0xFF60708A);
        LinearLayout titleRow = row();
        titleRow.addView(titleView);
        titleRow.addView(arrow);
        head.addView(titleRow);

        TextView sum = new TextView(this);
        sum.setText(summary);
        sum.setTextSize(12);
        sum.setTextColor(0xFF60708A);
        sum.setPadding(0, dp(2), 0, 0);
        head.addView(sum);

        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(2), dp(4), dp(2), dp(4));

        card.addView(head);
        card.addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(card);

        head.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean open = body.getVisibility() == View.VISIBLE;
                body.setVisibility(open ? View.GONE : View.VISIBLE);
                arrow.setText(open ? "▸" : "▾");
            }
        });
        return body;
    }

    private TextView label(String text, int sizeSp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        t.setPadding(0, dp(6), 0, dp(6));
        return t;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = baseButton(text, l);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return b;
    }

    private Button rowButton(String text, View.OnClickListener l) {
        Button b = baseButton(text, l);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private Button baseButton(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0xFFDDDDDD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        lp.setMargins(0, dp(14), 0, dp(14));
        v.setLayoutParams(lp);
        return v;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void requestRecordAudioIfNeeded() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            toast("麦克风权限已开启，可长按「。」使用系统离线语音");
            finish();
            return;
        }
        requestPermissions(
                new String[]{Manifest.permission.RECORD_AUDIO},
                REQ_RECORD_AUDIO);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        if (requestCode == REQ_RECORD_AUDIO) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            toast(granted ? "已开启麦克风：仅用于系统离线语音"
                    : "未授权麦克风：语音输入保持关闭");
            finish();
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
